package com.mirage.vpn.ui

import com.mirage.vpn.core.PingProbeResult
import com.mirage.vpn.core.PingRouteMonitor
import com.mirage.vpn.core.PingRouteStability
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.LibraryState
import com.mirage.vpn.data.PingMeasurement
import com.mirage.vpn.data.PingMethod
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.PingStatus
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.SubscriptionManager
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.vpn.AutomaticStartVerification
import com.mirage.vpn.vpn.CandidateRejectionReason
import com.mirage.vpn.vpn.CandidateVerificationResult
import com.mirage.vpn.vpn.FailoverPingContext
import com.mirage.vpn.vpn.NetworkMeasurementBoundary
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

    @Test fun wifiToUnvalidatedCellularInsideProbeIsRejectedAsNetworkChanged() = runBlocking {
        var active = PingRouteMonitor.RawRouteState("wifi-a", PingNetworkType.WIFI, validated = true)
        val monitor = PingRouteMonitor(readActive = { active })
        val id = connection.begin(STOPPED, 0)
        val candidateProfile = server.copy(id = "p1", latencyMs = null, pingStatus = PingStatus.UNTESTED, pingMeasurement = null)

        val result = connection.findFastestResult(
            id = id,
            profiles = listOf(candidateProfile),
            boundary = { NetworkMeasurementBoundary.fromSnapshot(monitor.observe(), hy2ViaXray = false, nowMs = 5_000L) },
            test = {
                val before = monitor.observe()
                monitor.onNetworkLost("wifi-a")
                active = PingRouteMonitor.RawRouteState("cell-unval", null, validated = false)
                monitor.onNetworkAvailable("cell-unval")
                val after = monitor.observe()
                val stability = before.compareWith(after)
                mapOf(
                    candidateProfile.id to PingProbeResult(
                        delayMs = 25L,
                        measurement = PingMeasurement(5_000L, networkType = null, method = PingMethod.URL_TEST),
                        routeStability = stability,
                        routeSnapshot = after,
                    ),
                )
            },
            apply = { results, tested ->
                SubscriptionManager.applyPingResults(
                    LibraryState(emptyList(), listOf(candidateProfile), null),
                    results,
                    tested,
                    expectedHy2ViaXray = false,
                    nowMs = 5_000L,
                ).profiles
            },
        )
        assertEquals(AutomaticFindResult.NetworkChanged, result)
        assertNull(connection.pending)
    }

    @Test fun wifiAToWifiBExcludesPreviousBatchAndRouteChangeAfterLastSampleBlocksFinalAdmission() = runBlocking {
        var active = PingRouteMonitor.RawRouteState("wifi-a", PingNetworkType.WIFI, validated = true)
        val monitor = PingRouteMonitor(readActive = { active })
        val p1 = server.copy(id = "p1", latencyMs = null, pingStatus = PingStatus.UNTESTED, pingMeasurement = null)
        val p2 = server.copy(id = "p2", port = 8443, latencyMs = null, pingStatus = PingStatus.UNTESTED, pingMeasurement = null)

        // Смена Wi-Fi A -> Wi-Fi B между пакетами исключает пакет 1 из выбора.
        val id1 = connection.begin(STOPPED, 0)
        val res1 = connection.findFastestResult(
            id = id1,
            profiles = listOf(p1, p2),
            boundary = { NetworkMeasurementBoundary.fromSnapshot(monitor.observe(), hy2ViaXray = false, nowMs = 5_000L) },
            test = {
                val snapA = monitor.observe()
                val batch1 = PingProbeResult(
                    delayMs = 15L,
                    measurement = PingMeasurement(4_900L, PingNetworkType.WIFI, method = PingMethod.URL_TEST),
                    routeStability = PingRouteStability.STABLE_KNOWN,
                    routeSnapshot = snapA,
                )
                monitor.onNetworkLost("wifi-a")
                active = PingRouteMonitor.RawRouteState("wifi-b", PingNetworkType.WIFI, validated = true)
                monitor.onNetworkAvailable("wifi-b")
                monitor.onCapabilitiesChanged("wifi-b", PingNetworkType.WIFI, validated = true)
                val snapB = monitor.observe()
                val batch2 = PingProbeResult(
                    delayMs = 90L,
                    measurement = PingMeasurement(5_000L, PingNetworkType.WIFI, method = PingMethod.SOCKS_HTTPS),
                    routeStability = PingRouteStability.STABLE_KNOWN,
                    routeSnapshot = snapB,
                )
                mapOf(p1.id to batch1, p2.id to batch2)
            },
            apply = { results, tested ->
                SubscriptionManager.applyPingResults(
                    LibraryState(emptyList(), listOf(p1, p2), null),
                    results,
                    tested,
                    expectedHy2ViaXray = false,
                    nowMs = 5_000L,
                ).profiles
            },
        )
        assertEquals(AutomaticFindResult.NetworkChanged, res1)

        // Стабильная проба на Wi-Fi B, но смена сети после последнего замера (перед финальным допуском).
        val id2 = connection.begin(STOPPED, 0)
        val res2 = connection.findFastestResult(
            id = id2,
            profiles = listOf(p2),
            boundary = { NetworkMeasurementBoundary.fromSnapshot(monitor.observe(), hy2ViaXray = false, nowMs = 6_000L) },
            test = {
                val snapB = monitor.observe()
                mapOf(
                    p2.id to PingProbeResult(
                        delayMs = 60L,
                        measurement = PingMeasurement(6_000L, PingNetworkType.WIFI, method = PingMethod.SOCKS_HTTPS),
                        routeStability = PingRouteStability.STABLE_KNOWN,
                        routeSnapshot = snapB,
                    ),
                )
            },
            apply = { results, tested ->
                SubscriptionManager.applyPingResults(
                    LibraryState(emptyList(), listOf(p2), null),
                    results,
                    tested,
                    expectedHy2ViaXray = false,
                    nowMs = 6_000L,
                ).profiles
            },
        )
        val selected = res2 as AutomaticFindResult.Selected
        // После выбора сеть сменилась на Wi-Fi A (или cell) до финального допуска
        monitor.onNetworkLost("wifi-b")
        active = PingRouteMonitor.RawRouteState("wifi-a", PingNetworkType.WIFI, validated = true)
        monitor.onNetworkAvailable("wifi-a")
        monitor.onCapabilitiesChanged("wifi-a", PingNetworkType.WIFI, validated = true)
        val finalBoundary = NetworkMeasurementBoundary.fromSnapshot(monitor.observe(), hy2ViaXray = false, nowMs = 6_100L)
        val verified = AutomaticStartVerification.verifyForSelection(
            profiles = listOf(selected.candidate.profile),
            settings = AppSettings(hy2ViaXray = false),
            candidate = selected.candidate,
            currentBoundary = finalBoundary,
        )
        assertEquals(CandidateVerificationResult.Rejected(CandidateRejectionReason.NETWORK_CHANGED), verified)
    }

    @Test fun d16_automaticStartVerificationAllowsRemarksOnlyChangeAndRejectsRealConfigChange() {
        val baseJson = """{"remarks":"Old","outbounds":[{"tag":"main","protocol":"vless","settings":{"vnext":[{"address":"198.51.100.70","port":443,"users":[{"id":"11111111-1111-1111-1111-111111111111"}]}]}}]}"""
        val remarksOnlyJson = """{"remarks":"New","outbounds":[{"tag":"main","protocol":"vless","settings":{"vnext":[{"address":"198.51.100.70","port":443,"users":[{"id":"11111111-1111-1111-1111-111111111111"}]}]}}]}"""
        val dialerChangedJson = """{"remarks":"New","outbounds":[{"tag":"main","protocol":"vless","settings":{"vnext":[{"address":"198.51.100.70","port":443,"users":[{"id":"11111111-1111-1111-1111-111111111111"}]}]},"streamSettings":{"sockopt":{"dialerProxy":"direct"}}}]}"""

        val baseProfile = VpnProfile(
            id = "p-xray",
            name = "Old",
            protocol = ProfileProtocol.XRAY_JSON,
            address = "198.51.100.70",
            port = 443,
            rawUri = "",
            configJson = baseJson,
            latencyMs = 25L,
            pingStatus = PingStatus.REACHABLE,
            pingMeasurement = PingMeasurement(1_000L, PingNetworkType.WIFI),
        )
        val boundary = NetworkMeasurementBoundary(
            pingContext = FailoverPingContext(
                networkType = PingNetworkType.WIFI,
                hy2ViaXray = true,
                nowMs = 2_000L,
            ),
            networkToken = "wifi-1",
        )
        val candidate = com.mirage.vpn.vpn.AutomaticCandidate(
            profile = baseProfile,
            fromCurrentRun = true,
            boundary = boundary,
        )

        val remarksUpdated = baseProfile.copy(name = "New", configJson = remarksOnlyJson)
        val okRes = AutomaticStartVerification.verifyForSelection(
            profiles = listOf(remarksUpdated),
            settings = AppSettings(hy2ViaXray = true),
            candidate = candidate,
            currentBoundary = boundary,
        )
        assertTrue("Expected Valid on remarks-only change, got $okRes", okRes is CandidateVerificationResult.Valid)

        val realChanged = baseProfile.copy(name = "New", configJson = dialerChangedJson)
        val rejRes = AutomaticStartVerification.verifyForSelection(
            profiles = listOf(realChanged),
            settings = AppSettings(hy2ViaXray = true),
            candidate = candidate,
            currentBoundary = boundary,
        )
        assertEquals(CandidateVerificationResult.Rejected(CandidateRejectionReason.CONFIG_CHANGED), rejRes)
    }
}
