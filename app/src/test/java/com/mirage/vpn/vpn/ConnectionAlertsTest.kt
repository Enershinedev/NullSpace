package com.mirage.vpn.vpn

import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.ConnectionHealth
import com.mirage.vpn.data.ConnectionHealth.*
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnStatusSnapshot
import org.junit.Assert.*
import org.junit.Test
import java.util.ArrayDeque
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit

class ConnectionAlertsTest {

    private class ManualExecutor : AbstractExecutorService() {
        private val tasks = ArrayDeque<Runnable>()
        @Volatile
        private var shutdown = false

        override fun execute(command: Runnable) {
            if (!shutdown) tasks.addLast(command)
        }

        fun runOne(): Boolean {
            val next = tasks.pollFirst() ?: return false
            next.run()
            return true
        }

        fun drain() {
            while (runOne()) {
                // drain deterministically without sleep
            }
        }

        override fun shutdown() {
            shutdown = true
        }

        override fun shutdownNow(): MutableList<Runnable> {
            shutdown = true
            return tasks.toMutableList().also { tasks.clear() }
        }

        override fun isShutdown(): Boolean = shutdown
        override fun isTerminated(): Boolean = shutdown && tasks.isEmpty()
        override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = isTerminated
    }

    private class QueueHarness {
        val executor = ManualExecutor()
        val events = mutableListOf<String>()
        val posted = mutableListOf<ConnectionHealth>()
        var clearCount = 0
        var activeSession: String? = "s1"

        val queue = ConnectionAlertQueue(
            createChannelAction = { events += "channel" },
            clearAction = {
                clearCount++
                events += "clear"
            },
            canNotifyAction = { true },
            notifyAction = { health, session, _, isStillCurrent ->
                if (!isStillCurrent()) {
                    false
                } else {
                    posted += health
                    events += "notify:${health.name}:${session.orEmpty()}"
                    true
                }
            },
            executor = executor,
        )
    }

    @Test fun switchQueuedWhileReadingLibraryExpiresOnNewSessionOrChangedDiagnosis() {
        val down = VpnStatusSnapshot(state = VpnConnectionState.RUNNING, health = PATH_UNAVAILABLE)
        fun canSwitch(state: VpnStatusSnapshot, active: String = "a") =
            state.acceptsAlertAction(ConnectionAlerts.SWITCH, "a", active)
        assertTrue(canSwitch(down))
        assertFalse(canSwitch(down, "b"))
        assertFalse(canSwitch(down.copy(state = VpnConnectionState.STOPPING)))
        for (next in listOf(CHECKING, RESTORED, RECONNECTING, PROBE_ERROR, OFFLINE, LOCAL_ERROR)) {
            assertFalse(canSwitch(down.copy(health = next)))
        }
        assertTrue(LOCAL_ERROR.allowsAlertAction(ConnectionAlerts.RECONNECT))
        assertFalse(OFFLINE.allowsAlertAction(ConnectionAlerts.RECONNECT))
        assertFalse(down.acceptsAlertAction(ConnectionAlerts.RECONNECT, null, null))

        // Held TUN allows RECONNECT with matching session id and rejects mismatched session id.
        val held = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            health = CHECKING,
            trafficHeld = true,
            socksPort = 0,
        )
        assertTrue(held.acceptsAlertAction(ConnectionAlerts.RECONNECT, "s1", "s1"))
        assertFalse(held.acceptsAlertAction(ConnectionAlerts.RECONNECT, "s1", "s2"))

        // Respects notification settings (no alerts when monitor or notify flags disabled).
        val baseSettings = AppSettings(
            monitorEnabled = true,
            notifyLoss = true,
            notifyRecovery = true,
        )
        assertTrue(shouldShowConnectionAlert(PATH_UNAVAILABLE, baseSettings))
        assertTrue(shouldShowConnectionAlert(RESTORED, baseSettings))
        assertFalse(shouldShowConnectionAlert(PATH_UNAVAILABLE, baseSettings.copy(notifyLoss = false)))
        assertFalse(shouldShowConnectionAlert(RESTORED, baseSettings.copy(notifyRecovery = false)))
        assertFalse(shouldShowConnectionAlert(PATH_UNAVAILABLE, baseSettings.copy(monitorEnabled = false)))
    }

    @Test
    fun n3_delayedQueueBetweenRestoredAndNextMonitorIterationCovers01_10_11_00SessionChangeAndStop() {
        val s01 = AppSettings(monitorEnabled = true, notifyLoss = false, notifyRecovery = true)
        val s10 = AppSettings(monitorEnabled = true, notifyLoss = true, notifyRecovery = false)
        val s11 = AppSettings(monitorEnabled = true, notifyLoss = true, notifyRecovery = true)
        val s00 = AppSettings(monitorEnabled = true, notifyLoss = false, notifyRecovery = false)
        val monitorOff = AppSettings(monitorEnabled = false, notifyLoss = true, notifyRecovery = true)

        // 1. Matrix 01 (notifyLoss=false, notifyRecovery=true):
        //    Delay queue between RESTORED and next monitor iteration (syncSettings(s01)).
        //    Allowed RESTORED must NOT be cancelled or cleared; old loss alert IS cleared when switching 11 -> 01.
        run {
            val h = QueueHarness()
            h.queue.show(PATH_UNAVAILABLE, "s1", s01) { h.activeSession == "s1" }
            h.executor.drain()
            assertEquals(emptyList<ConnectionHealth>(), h.posted)

            // Queue RESTORED, keep executor paused before next monitor iteration calls syncSettings(s01).
            h.queue.show(RESTORED, "s1", s01) { h.activeSession == "s1" }
            h.queue.syncSettings(s01)
            h.executor.drain()

            assertEquals("01: delayed RESTORED must survive next monitor iteration", listOf(RESTORED), h.posted)
            val clearsAfterRestored = h.clearCount
            // Another monitor iteration after RESTORED was already posted must NOT clear it.
            h.queue.syncSettings(s01)
            h.executor.drain()
            assertEquals(clearsAfterRestored, h.clearCount)

            // Switching from active loss (11) to 01 MUST still clear the stale loss notification.
            h.queue.show(PATH_UNAVAILABLE, "s1", s11) { h.activeSession == "s1" }
            h.executor.drain()
            assertEquals(listOf(RESTORED, PATH_UNAVAILABLE), h.posted)
            val clearsBeforeToggle = h.clearCount
            h.queue.syncSettings(s01)
            h.executor.drain()
            assertEquals("01 must clear stale loss notification", clearsBeforeToggle + 1, h.clearCount)

            // Also clears a queued-but-not-yet-posted loss notification when toggling 11 -> 01.
            h.queue.show(PATH_UNAVAILABLE, "s1", s11) { h.activeSession == "s1" }
            h.queue.syncSettings(s01)
            h.executor.drain()
            assertEquals(listOf(RESTORED, PATH_UNAVAILABLE), h.posted)
        }

        // 2. Matrix 10 (notifyLoss=true, notifyRecovery=false):
        //    Loss stays visible across syncSettings(s10); RESTORED clears old loss and is not shown;
        //    delayed RESTORED queued under 01 is cancelled/cleared if settings change to 10.
        run {
            val h = QueueHarness()
            h.queue.show(PATH_UNAVAILABLE, "s1", s10) { h.activeSession == "s1" }
            h.queue.syncSettings(s10)
            h.executor.drain()
            assertEquals(listOf(PATH_UNAVAILABLE), h.posted)
            val clearsAfterLoss = h.clearCount
            h.queue.syncSettings(s10)
            h.executor.drain()
            assertEquals(clearsAfterLoss, h.clearCount)

            h.queue.show(RESTORED, "s1", s10) { h.activeSession == "s1" }
            h.executor.drain()
            assertEquals(listOf(PATH_UNAVAILABLE), h.posted)
            assertEquals(clearsAfterLoss + 1, h.clearCount)

            // Delayed RESTORED queued under 01 then switched to 10 -> cancelled.
            h.queue.show(RESTORED, "s1", s01) { h.activeSession == "s1" }
            h.queue.syncSettings(s10)
            h.executor.drain()
            assertEquals(listOf(PATH_UNAVAILABLE), h.posted)
        }

        // 3. Matrix 11 (notifyLoss=true, notifyRecovery=true): both loss and RESTORED delivered across syncSettings.
        run {
            val h = QueueHarness()
            h.queue.show(PATH_UNAVAILABLE, "s1", s11) { h.activeSession == "s1" }
            h.queue.syncSettings(s11)
            h.executor.drain()
            h.queue.show(RESTORED, "s1", s11) { h.activeSession == "s1" }
            h.queue.syncSettings(s11)
            h.executor.drain()
            assertEquals(listOf(PATH_UNAVAILABLE, RESTORED), h.posted)
        }

        // 4. Matrix 00 and monitorEnabled=false: cancel queued RESTORED and clear any prior notification.
        for (disabled in listOf(s00, monitorOff)) {
            val h = QueueHarness()
            h.queue.show(RESTORED, "s1", s01) { h.activeSession == "s1" }
            h.queue.syncSettings(disabled)
            h.executor.drain()
            assertEquals(emptyList<ConnectionHealth>(), h.posted)
            assertTrue(h.clearCount >= 1)
        }

        // 5. Session change while RESTORED (01) is delayed in queue -> dropped without posting.
        run {
            val h = QueueHarness()
            h.queue.show(RESTORED, "s1", s01) { h.activeSession == "s1" }
            h.activeSession = "s2"
            h.queue.syncSettings(s01)
            h.executor.drain()
            assertEquals("Stale session RESTORED must be dropped", emptyList<ConnectionHealth>(), h.posted)
        }

        // 6. STOP (clear/close) while RESTORED (01) is delayed OR already posted -> cancelled and cleared.
        run {
            val h = QueueHarness()
            h.queue.show(RESTORED, "s1", s01) { h.activeSession == "s1" }
            h.queue.clear()
            h.executor.drain()
            assertEquals("STOP must cancel delayed RESTORED", emptyList<ConnectionHealth>(), h.posted)
            assertEquals(1, h.clearCount)

            h.queue.show(RESTORED, "s1", s01) { h.activeSession == "s1" }
            h.executor.drain()
            assertEquals(listOf(RESTORED), h.posted)
            val beforeStop = h.clearCount
            h.queue.clear()
            h.executor.drain()
            assertEquals("STOP must clear already-posted RESTORED", beforeStop + 1, h.clearCount)
        }
    }
}
