package com.mirage.vpn.vpn

import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AdaptiveReason
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnStatusSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnStateSyncTest {

    @Test
    fun lateSnapshotCannotRestoreStoppedTunnel() {
        val stopped = VpnStatusSnapshot(state = VpnConnectionState.STOPPED, servicePid = 7, operationId = 4, updatedAtMs = 20)
        val running = stopped.copy(state = VpnConnectionState.RUNNING, operationId = 3)
        assertFalse(VpnStateSync.accepts(stopped, running))
        assertFalse(VpnStateSync.accepts(stopped, running.copy(servicePid = 8, updatedAtMs = 19)))
        assertTrue(VpnStateSync.accepts(stopped, running.copy(operationId = 1, updatedAtMs = 21)))
    }

    @Test
    fun reconcileSnapshot_deadProcessResetsTransitionalAndRunningStates() {
        val states = listOf(
            VpnConnectionState.STARTING,
            VpnConnectionState.STOPPING,
            VpnConnectionState.RUNNING,
        )
        for (state in states) {
            val saved = VpnStatusSnapshot(
                state = state,
                profileId = "p1",
                profileName = "Node 1",
                servicePid = 4321,
                updatedAtMs = 1_000L,
            )
            val result = VpnStateSync.reconcileSnapshot(
                saved = saved,
                liveVpnPid = null,
                systemVpnActive = false,
                nowMs = 2_000L,
            )
            assertTrue("Expected correction for $state", result.corrected)
            assertEquals(VpnConnectionState.STOPPED, result.snapshot.state)
            assertEquals("vpn_process_dead", result.reason)
        }
    }

    @Test
    fun reconcileSnapshot_mismatchedPidResetsStaleState() {
        val saved = VpnStatusSnapshot(
            state = VpnConnectionState.STARTING,
            profileId = "p1",
            servicePid = 1000,
            updatedAtMs = 5_000L,
        )
        val result = VpnStateSync.reconcileSnapshot(
            saved = saved,
            liveVpnPid = 2000,
            systemVpnActive = false,
            nowMs = 6_000L,
        )
        assertTrue(result.corrected)
        assertEquals(VpnConnectionState.STOPPED, result.snapshot.state)
        assertEquals("stale_pid", result.reason)
    }

    @Test
    fun reconcileSnapshot_staleStartingTimesOutWithError() {
        val saved = VpnStatusSnapshot(
            state = VpnConnectionState.STARTING,
            profileId = "p1",
            servicePid = 2000,
            updatedAtMs = 1_000L,
        )
        val result = VpnStateSync.reconcileSnapshot(
            saved = saved,
            liveVpnPid = 2000,
            systemVpnActive = false,
            nowMs = 1_000L + VpnStateSync.STARTING_STALE_MS + 1L,
        )
        assertTrue(result.corrected)
        assertEquals(VpnConnectionState.STOPPED, result.snapshot.state)
        assertEquals("starting_timeout", result.reason)
        assertEquals("Превышено время подключения", result.snapshot.errorMessage)
    }

    @Test
    fun reconcileSnapshot_staleStoppingResetsToStopped() {
        val saved = VpnStatusSnapshot(
            state = VpnConnectionState.STOPPING,
            profileId = "p1",
            servicePid = 2000,
            updatedAtMs = 1_000L,
        )
        val result = VpnStateSync.reconcileSnapshot(
            saved = saved,
            liveVpnPid = 2000,
            systemVpnActive = false,
            nowMs = 1_000L + VpnStateSync.STOPPING_STALE_MS + 1L,
        )
        assertTrue(result.corrected)
        assertEquals(VpnConnectionState.STOPPED, result.snapshot.state)
        assertEquals("stopping_timeout", result.reason)
    }

    @Test
    fun reconcileSnapshot_healthyRunningWithMatchingPidAndSystemVpnRemainsUnchanged() {
        val saved = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            profileId = "p1",
            profileName = "DE",
            servicePid = 2000,
            updatedAtMs = 1_000L,
        )
        val result = VpnStateSync.reconcileSnapshot(
            saved = saved,
            liveVpnPid = 2000,
            systemVpnActive = true,
            nowMs = 50_000L,
        )
        assertFalse(result.corrected)
        assertEquals(VpnConnectionState.RUNNING, result.snapshot.state)
        assertEquals(null, result.reason)
    }

    @Test
    fun reconcileSnapshot_clearsAdaptiveStateAndRetryDeadlineOnDeadOrChangedPid() {
        val adaptiveRunning = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            profileId = "p1",
            servicePid = 1000,
            updatedAtMs = 5_000L,
            adaptiveActive = true,
            adaptivePhase = AdaptivePhase.BACKOFF,
            adaptiveReason = AdaptiveReason.BUDGET,
            strategy = StrategyId.BASE,
            attemptCount = 4,
            nextRetryAtElapsedMs = 99_000L,
            trafficHeld = true,
        )
        val pidChanged = VpnStateSync.reconcileSnapshot(
            saved = adaptiveRunning,
            liveVpnPid = 2000,
            systemVpnActive = false,
            nowMs = 6_000L,
        )
        assertTrue(pidChanged.corrected)
        assertEquals("stale_pid", pidChanged.reason)
        assertFalse(pidChanged.snapshot.adaptiveActive)
        assertEquals(AdaptivePhase.OFF, pidChanged.snapshot.adaptivePhase)
        assertEquals(AdaptiveReason.NONE, pidChanged.snapshot.adaptiveReason)
        assertEquals(StrategyId.BASE, pidChanged.snapshot.strategy)
        assertEquals(0, pidChanged.snapshot.attemptCount)
        assertEquals(0L, pidChanged.snapshot.nextRetryAtElapsedMs)
        assertFalse(pidChanged.snapshot.trafficHeld)

        val stoppedWithStaleRetry = adaptiveRunning.copy(state = VpnConnectionState.STOPPED)
        val dead = VpnStateSync.reconcileSnapshot(
            saved = stoppedWithStaleRetry,
            liveVpnPid = null,
            systemVpnActive = false,
            nowMs = 6_000L,
        )
        assertTrue(dead.corrected)
        assertEquals("vpn_process_dead", dead.reason)
        assertEquals(0L, dead.snapshot.nextRetryAtElapsedMs)
        assertEquals(AdaptivePhase.OFF, dead.snapshot.adaptivePhase)
        assertFalse(dead.snapshot.trafficHeld)
    }

    @Test
    fun vpnStateConsumerOptimisticStopBlocksStaleSessionButAcceptsNewStart() {
        val consumer = VpnStateConsumer()
        val runningA = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            profileId = "A",
            servicePid = 500,
            operationId = 2L,
            updatedAtMs = 1_000L,
        )
        consumer.onBroadcast(com.mirage.vpn.data.VpnIpc.ParsedVpnSnapshot(runningA, requiresRefresh = false))
        consumer.applyOptimisticStop(runningA)
        assertEquals(VpnConnectionState.STOPPING, consumer.snapshot.state)

        // Late RUNNING from the same session A (same pid, opId <= 2) must be ignored
        val staleOutcome = consumer.onBroadcast(
            com.mirage.vpn.data.VpnIpc.ParsedVpnSnapshot(runningA.copy(updatedAtMs = 1_500L), requiresRefresh = false),
        )
        assertFalse(staleOutcome.changed)
        assertEquals(VpnConnectionState.STOPPING, consumer.snapshot.state)

        // New session C (same pid, opId = 3 > 2) must be accepted
        val startingC = runningA.copy(
            state = VpnConnectionState.STARTING,
            profileId = "C",
            operationId = 3L,
            updatedAtMs = 1_600L,
        )
        val freshOutcome = consumer.onBroadcast(
            com.mirage.vpn.data.VpnIpc.ParsedVpnSnapshot(startingC, requiresRefresh = false),
        )
        assertTrue(freshOutcome.changed)
        assertEquals(VpnConnectionState.STARTING, consumer.snapshot.state)
        assertEquals("C", consumer.snapshot.profileId)
    }
}
