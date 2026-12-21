package com.mirage.vpn.ui

import com.mirage.vpn.core.PingProbeResult
import com.mirage.vpn.data.LibraryState
import com.mirage.vpn.data.PingMeasurement
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.SubscriptionManager
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.vpn.FailoverPingContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import com.mirage.vpn.data.VpnConnectionState.RUNNING
import com.mirage.vpn.data.VpnConnectionState.STOPPED
import com.mirage.vpn.data.VpnConnectionState.STOPPING
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomaticConnectionTest {
    private val connection = AutomaticConnection()
    private var selected = "original"

    private fun deliver(generation: Long, profileId: String): Boolean =
        connection.publish(generation, profileId) { selected = profileId }

    private val server = VpnProfile("p", "Server", ProfileProtocol.VLESS, "example.org", 443, "", "{}",
        latencyMs = 1, pingMeasurement = PingMeasurement(900))

    private fun runSelection(
        delay: Long? = 80,
        latest: List<VpnProfile> = listOf(server),
        whileTesting: () -> Unit = {},
    ) = runBlocking {
        val id = connection.begin(RUNNING, 0)
        val finish = CompletableDeferred<Unit>()
        var runs = 0
        val operation = async(start = CoroutineStart.UNDISPATCHED) {
            val chosen = connection.findFastest(
                id, listOf(server), { FailoverPingContext(nowMs = 1000) },
                test = {
                    runs++
                    finish.await()
                    mapOf(server.id to PingProbeResult(delay, measurement = PingMeasurement(1000)))
                },
                apply = { results, tested ->
                    SubscriptionManager.applyPingResults(
                        LibraryState(emptyList(), latest, null), results, tested,
                    ).profiles
                },
            )
            if (chosen != null) deliver(id, chosen.id)
            connection.finishSelection(id)
            chosen
        }
        assertEquals(1, runs)
        whileTesting()
        finish.complete(Unit)
        operation.await().also { assertEquals(1, runs) }
    }

    @Test fun currentNetworkHitSkipsProbe() = runBlocking {
        val wifi = com.mirage.vpn.data.PingNetworkType.WIFI
        val cached = server.copy(pingMeasurement = PingMeasurement(999, wifi))
        val chosen = connection.findFastest(
            connection.begin(STOPPED, 0), listOf(cached), { FailoverPingContext(wifi, nowMs = 1000) },
            test = { error("Unexpected probe") },
            apply = { _, _ -> error("Unexpected write") },
        )
        assertEquals(cached, chosen)
    }

    @Test fun unknownNetworkUsesOnlyOneNewSuccessfulRound() {
        assertEquals(80L, runSelection()?.latencyMs)
        assertEquals("p", connection.pending?.profileId)
    }

    @Test fun inconclusiveDeletedOrChangedCannotStartConnection() {
        assertNull(runSelection(delay = null))
        assertNull(runSelection(latest = emptyList()))
        assertNull(runSelection(latest = listOf(server.copy(port = 8443))))
        assertNull(connection.pending)
        assertEquals("original", selected)
    }

    @Test fun lateRoundCannotOverrideCancelStopOrManualSelection() {
        assertNull(runSelection { connection.cancel() })
        assertNull(runSelection { connection.cancelIfStopped(RUNNING, 1) })
        assertEquals("original", selected)
        assertNull(runSelection {
            connection.cancel()
            selected = "manual"
        })
        assertEquals("manual", selected)
        assertNull(connection.pending)
    }

    @Test fun resultAfterManualStopCannotSelectOrStart() {
        val old = connection.begin(RUNNING, stopId = 0)
        connection.cancel()

        assertFalse(deliver(old, "fastest"))
        assertEquals("original", selected)
        assertNull(connection.pending)
    }

    @Test fun manualProfileSelectionSupersedesAutomaticSelection() {
        val old = connection.begin(RUNNING, stopId = 0)
        connection.cancel()
        selected = "manual"

        assertFalse(deliver(old, "fastest"))
        assertEquals("manual", selected)
        assertNull(connection.pending)
    }

    @Test fun oldResultAndCleanupCannotAffectNewSelection() {
        val old = connection.begin(RUNNING, stopId = 0)
        val current = connection.begin(RUNNING, stopId = 0)
        connection.startPing(current)
        connection.updateTestingProfiles(current, started = setOf("new"))
        connection.finishSelection(old)

        assertFalse(deliver(old, "old"))
        assertTrue(connection.isPinging)
        assertEquals(setOf("new"), connection.testingProfileIds)
        assertEquals("original", selected)
        assertTrue(deliver(current, "new"))
        assertEquals("new", selected)
    }

    @Test fun selectionWhileVpnIsOffCanStartVpn() {
        val current = connection.begin(STOPPED, stopId = 10)
        assertFalse(connection.cancelIfStopped(STOPPED, stopId = 10))
        assertTrue(deliver(current, "fastest"))
        connection.finishSelection(current)
        val request = checkNotNull(connection.pending)

        assertEquals("fastest", selected)
        assertTrue(connection.claim(request))
        assertTrue(connection.finishStart(request))
    }

    @Test fun externalStopCancelsSelectionBeforeVpnChangesState() {
        val old = connection.begin(RUNNING, stopId = 0)
        assertTrue(connection.cancelIfStopped(RUNNING, stopId = 10))

        assertFalse(deliver(old, "fastest"))
        assertEquals("original", selected)
        assertNull(connection.pending)
    }

    @Test fun stoppedSnapshotRevokesClaimedConnection() {
        val current = connection.begin(RUNNING, stopId = 0)
        assertTrue(deliver(current, "fastest"))
        val request = checkNotNull(connection.pending)
        assertTrue(connection.claim(request))

        assertTrue(connection.cancelIfStopped(STOPPING, stopId = 0))
        assertFalse(connection.finishStart(request))
    }

    @Test fun staleResultAndAlreadyClaimedRequestCannotBeDeliveredAgain() {
        val old = connection.begin(RUNNING, stopId = 0)
        assertTrue(deliver(old, "old"))
        val staleRequest = checkNotNull(connection.pending)
        connection.cancel()
        val current = connection.begin(STOPPED, stopId = 10)
        assertTrue(deliver(current, "new"))
        val request = checkNotNull(connection.pending)

        repeat(2) {
            assertFalse(deliver(old, "old"))
            assertFalse(connection.claim(staleRequest))
        }
        assertEquals("new", selected)
        assertTrue(connection.claim(request))
        assertFalse(deliver(current, "duplicate"))
        assertFalse(connection.claim(request))
        assertTrue(connection.finishStart(request))
        assertFalse(connection.finishStart(request))
    }

    @Test fun cancellingCheckClearsProgressAndIgnoresLateCallbacks() {
        val old = connection.begin(STOPPED, stopId = 0)
        connection.startPing(old)
        connection.updateTestingProfiles(old, started = setOf("first", "second"))
        assertTrue(connection.isPinging)
        assertEquals(setOf("first", "second"), connection.testingProfileIds)

        assertTrue(connection.cancel())
        connection.startPing(old)
        connection.updateTestingProfiles(old, started = setOf("late"))
        assertFalse(connection.isPinging)
        assertTrue(connection.testingProfileIds.isEmpty())
        assertFalse(deliver(old, "fastest"))
    }
}
