package com.mirage.vpn.vpn

import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AdaptiveReason
import com.mirage.vpn.data.ConnectionHealth
import com.mirage.vpn.data.TrafficStatsSnapshot
import com.mirage.vpn.data.TrafficStatsUpdate
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnStatusSnapshot
import org.junit.Assert.*
import org.junit.Test

class VpnTelemetryTest {
    private val running = VpnStatusSnapshot(
        state = VpnConnectionState.RUNNING, socksPort = 1234, servicePid = 5, operationId = 9, updatedAtMs = 100L,
    )

    @Test fun liveRepliesDoNotRewriteStateAndSemanticChangesStillPersist() {
        val persistence = VpnStatePersistence()
        val writes = mutableListOf<VpnStatusSnapshot>()
        val lockdown = running.copy(lockdown = true, updatedAtMs = 300)
        val blocked = lockdown.copy(socksPort = 0, health = ConnectionHealth.LOCAL_ERROR, updatedAtMs = 400)
        val stopping = blocked.copy(state = VpnConnectionState.STOPPING, operationId = 10, updatedAtMs = 500)
        val stopped = stopping.copy(state = VpnConnectionState.STOPPED, updatedAtMs = 600)
        for (snapshot in listOf(running, running.copy(updatedAtMs = 200), lockdown, blocked, stopping, stopped)) {
            persistence.saveIfChanged(snapshot) { writes.add(it) }
        }
        assertEquals(listOf(running, lockdown, blocked, stopping, stopped), writes)
    }

    @Test fun saveIfChangedPersistsAdaptiveTransitionsAndSkipsIdenticalSnapshots() {
        val persistence = VpnStatePersistence()
        val writes = mutableListOf<VpnStatusSnapshot>()
        val watch = running.copy(adaptiveActive = true, adaptivePhase = AdaptivePhase.WATCH, updatedAtMs = 100)
        val duplicate = watch.copy(updatedAtMs = 200)
        val backoff = watch.copy(
            adaptivePhase = AdaptivePhase.BACKOFF,
            adaptiveReason = AdaptiveReason.BUDGET,
            attemptCount = 2,
            nextRetryAtElapsedMs = 30_000L,
            updatedAtMs = 300,
        )
        val held = backoff.copy(adaptivePhase = AdaptivePhase.HELD, trafficHeld = true, socksPort = 0, updatedAtMs = 400)
        for (snapshot in listOf(watch, duplicate, backoff, backoff.copy(updatedAtMs = 350), held)) {
            persistence.saveIfChanged(snapshot) { writes.add(it) }
        }
        assertEquals(listOf(watch, backoff, held), writes)
    }

    @Test fun failedPersistenceCanBeRetriedByTheNextReply() {
        val persistence = VpnStatePersistence()
        assertThrows(IllegalStateException::class.java) {
            persistence.saveIfChanged(running) { error("disk write failed") }
        }
        val writes = mutableListOf<VpnStatusSnapshot>()
        val retry = running.copy(updatedAtMs = 200)
        persistence.saveIfChanged(retry) { writes.add(it) }
        persistence.saveIfChanged(retry.copy(updatedAtMs = 300)) { writes.add(it) }
        assertEquals(listOf(retry), writes)
    }

    @Test fun activityRenewalPauseAndProcessDeathControlTrafficDelivery() {
        val observation = TrafficObservation()
        val second = 1_000_000_000L
        assertNull(observation.tokenAt(second))
        observation.update(second, true, second)
        observation.update(11 * second, true, 11 * second)
        assertEquals(second, observation.tokenAt(25 * second))
        observation.update(26 * second, false, 26 * second)
        observation.update(25 * second, true, 27 * second)
        assertNull(observation.tokenAt(27 * second))
        observation.update(28 * second, true, 28 * second)
        assertEquals(28 * second, observation.tokenAt(47 * second))
        assertNull(observation.tokenAt(48 * second))
        observation.update(50 * second, true, 50 * second)
        assertEquals(50 * second, observation.tokenAt(50 * second))
    }

    @Test fun notificationUpdatesAreThrottledInBackgroundAndDoze() {
        fun count(observing: Boolean, dozing: Boolean): Int {
            val updates = TrafficNotificationUpdates()
            return (0L until 60_000L step 1_000L).count { now ->
                updates.next(now, observing, dozing, idle = false) { "rate $now" } != null
            }
        }
        assertEquals(20, count(observing = true, dozing = false))
        assertEquals(4, count(observing = false, dozing = false))
        assertEquals(2, count(observing = false, dozing = true))
    }

    @Test fun foregroundIdleIsImmediateAndIdenticalNotificationsAreSuppressed() {
        val updates = TrafficNotificationUpdates()
        assertEquals("active", updates.next(0, observing = true, dozing = false, idle = false) { "active" })
        assertEquals("idle", updates.next(1_000, observing = true, dozing = false, idle = true) { "idle" })
        assertNull(updates.next(4_000, observing = true, dozing = false, idle = true) { "idle" })
    }

    @Test fun lateTrafficCannotPopulateAStoppedBlockedOrDifferentSession() {
        val update = TrafficStatsUpdate(TrafficStatsSnapshot(txBytes = 10), 5, 9)
        assertTrue(update.matches(running))
        assertFalse(update.matches(running.copy(servicePid = 6)))
        assertFalse(update.matches(running.copy(operationId = 10)))
        assertFalse(update.matches(running.copy(socksPort = 0)))
        assertFalse(update.matches(running.copy(state = VpnConnectionState.STOPPED)))
    }

    @Test fun idleDoesNotReformatTheSameRatesOrDelayTheFirstNewTraffic() {
        val updates = TrafficNotificationUpdates()
        var formats = 0
        for (i in 0L..60L) updates.next(i * 1000, false, false, true) { formats++; "idle" }
        assertEquals(1, formats)
        assertEquals("active", updates.next(61_000, false, false, false) { "active" })
    }
}
