package com.mirage.vpn.vpn

import com.mirage.vpn.core.ProbeVerdict
import com.mirage.vpn.data.ConnectionHealth
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

/** Virtual links and a leased resource stand in for Android callbacks, HEV and the native core. */
class TunnelContinuityTest {
    @Test fun hundredStartsAndStopsWithFiftyProfileChangesReleaseEveryOwner() = runBlocking {
        withTimeout(10_000L) {
            val commands = TunnelCommands(this)
            val mutex = Mutex()
            val active = mutableSetOf<Int>()
            var releases = 0
            var stalePublications = 0
            suspend fun connect(profile: Int): Long {
                val started = CompletableDeferred<Long>()
                assertTrue(commands.submit { id ->
                    mutex.withLock {
                        check(active.isEmpty())
                        active.add(profile)
                        try {
                            started.complete(id)
                            awaitCancellation()
                        } finally {
                            if (commands.commit(id) { }) stalePublications++
                            check(active.remove(profile))
                            releases++
                        }
                    }
                })
                val id = started.await()
                assertEquals(setOf(profile), active)
                return id
            }
            try {
                repeat(100) { cycle ->
                    val first = connect(cycle)
                    val last = if (cycle % 2 == 0) connect(100 + cycle) else first
                    val stopped = CompletableDeferred<Unit>()
                    val pending = checkNotNull(commands.registerPendingStart(cycle, 0) { awaitCancellation() })
                    assertTrue(commands.submit(isStop = true) {
                        mutex.withLock {
                            check(active.isEmpty())
                            stopped.complete(Unit)
                        }
                    })
                    stopped.await()
                    assertFalse(commands.promotePending(pending) { fail("Late manual start") })
                    assertFalse(commands.submit(expected = last) { fail("Late retry") })
                    assertFalse(commands.commit(first) { fail("Stale status") })
                }
                assertEquals(150, releases)
                assertEquals(0, stalePublications)
                assertTrue(active.isEmpty())
            } finally {
                commands.close()
            }
        }
        Unit
    }

    @Test fun outagesAndDuplicateCallbacksRequireNewEvidenceAfterReturn() {
        for (seconds in listOf(5, 15, 30, 60)) {
            var time = 0L
            val recovery = RecoveryCoordinator { time }
            val monitor = ConnectionMonitor()
            val wifi = PhysicalLink("a", "WIFI", true, "route-a")
            recovery.update(wifi)
            time += recovery.delayMs()
            val before = recovery.take()
            assertEquals(ConnectionHealth.CHECKING, monitor.sample(
                before.revision, recovery.revision, true, ProbeVerdict.TRANSPORT,
            ))
            recovery.update(PhysicalLink())
            time += recovery.delayMs()
            val offline = recovery.take()
            assertFalse(offline.present)
            assertFalse(recovery.valid(before))
            assertEquals(Long.MAX_VALUE, recovery.delayMs())
            assertNull(RecoveryCoordinator.transportFault(offline, ProbeVerdict.TRANSPORT, true, true))
            time += seconds * 1_000L - 1_000L
            recovery.update(wifi)
            val delay = recovery.delayMs()
            repeat(50) { assertFalse(recovery.update(wifi)) }
            assertEquals(delay, recovery.delayMs())
            time += delay
            val returned = recovery.take()
            assertTrue(returned.roaming)
            assertEquals(ConnectionHealth.CHECKING, monitor.sample(
                returned.revision, recovery.revision, true, ProbeVerdict.TRANSPORT,
            ))
            assertNull(RecoveryCoordinator.transportFault(returned, ProbeVerdict.TRANSPORT, true, false))
            assertEquals(ConnectionHealth.HEALTHY, monitor.sample(
                returned.revision, recovery.revision, true, ProbeVerdict.SUCCESS,
            ))
            assertNull(RecoveryCoordinator.transportFault(returned, ProbeVerdict.SUCCESS, false, false))
            assertTrue(recovery.update(wifi.copy(signature = "route-b")))
            assertFalse(recovery.valid(returned))
        }
    }
}
