package com.mirage.vpn.ui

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
