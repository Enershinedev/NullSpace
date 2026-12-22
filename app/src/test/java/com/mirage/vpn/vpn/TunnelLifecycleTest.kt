package com.mirage.vpn.vpn

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class TunnelLifecycleTest {
    @Test
    fun replacementInvalidatesOldStartAndDelayedStop() = runBlocking {
        val commands = TunnelCommands(this)
        val entered = CompletableDeferred<Long>()
        val cancelled = CompletableDeferred<Boolean>()
        val finished = CompletableDeferred<Int>()
        commands.submit(startId = 7) { id ->
            entered.complete(id)
            try {
                awaitCancellation()
            } finally {
                cancelled.complete(commands.commit(id) { fail("Stale stopSelf") })
            }
        }
        val old = entered.await()
        commands.submit(startId = 8) { id ->
            commands.commit(id) { finished.complete(it) }
        }
        assertFalse(cancelled.await())
        assertFalse(commands.submit(expected = old) { fail("Stale exit callback") })
        assertEquals(8, finished.await())
    }

    @Test
    fun internalCommandsKeepAndroidStartIdUntilClose() = runBlocking {
        val commands = TunnelCommands(this)
        val id = CompletableDeferred<Long>()
        val next = CompletableDeferred<Long>()
        commands.submit(startId = 17) { id.complete(it) }
        commands.submit(expected = id.await()) { next.complete(it) }
        val latest = next.await()
        assertTrue(commands.commit(latest) { assertEquals(17, it) })
        commands.close()
        assertFalse(commands.commit(latest) { fail() })
        assertFalse(commands.submit(startId = 18) { fail() })
    }

    @Test
    fun localTimeoutReturnsFailureButExternalCancellationPropagates() = runBlocking {
        val alarm = CountDownLatch(1)
        assertNull(withTunnelDeadline(40, alarm::countDown) { delay(5_000); true })
        val entered = CompletableDeferred<Unit>()
        val task = launch {
            withTunnelDeadline(5_000, alarm::countDown) {
                entered.complete(Unit)
                awaitCancellation()
            }
            fail("External cancellation was treated as a reload timeout")
        }
        entered.await()
        task.cancelAndJoin()
        assertEquals(1L, alarm.count)
    }

    @Test(timeout = 5000)
    fun hardDeadlineRunsEvenWhenCallerCannotSuspend() = runBlocking {
        val alarm = CountDownLatch(1)
        withTunnelDeadline(50, alarm::countDown, graceMs = 50) {
            nativeCall { assertTrue(alarm.await(3, TimeUnit.SECONDS)) }
        }
        assertEquals(0L, alarm.count)
    }

    @Test
    fun completedNativeCallDisarmsAlarmDuringUnrelatedWork() = runBlocking {
        val alarm = CountDownLatch(1)
        withTunnelDeadline(100, alarm::countDown, graceMs = 50) {
            nativeCall { Unit }
            assertFalse(alarm.await(250, TimeUnit.MILLISECONDS))
        }
        assertEquals(1L, alarm.count)
    }

    @Test
    fun adoptTransfersOwnershipAndRejectsLateCallbacksFromPreviousOperation() = runBlocking {
        val commands = TunnelCommands(this)
        val firstEntered = CompletableDeferred<Long>()
        val firstCancelled = CompletableDeferred<Boolean>()
        commands.submit(startId = 21) { id ->
            firstEntered.complete(id)
            try {
                awaitCancellation()
            } finally {
                firstCancelled.complete(commands.commit(id) { fail("Late callback after adopt") })
            }
        }
        val oldId = firstEntered.await()
        val adoptedJob = launch { awaitCancellation() }
        var accepted = false
        val newId = commands.adopt(oldId, adoptedJob) { accepted = true }
        assertNotNull(newId)
        assertTrue(accepted)
        assertFalse(firstCancelled.await())
        assertFalse(commands.isCurrent(oldId))
        assertTrue(commands.isCurrent(newId!!))
        assertTrue(commands.commit(newId) { assertEquals(21, it) })
        assertNull(commands.adopt(oldId, launch {}) { fail("Stale adopt must be rejected") })
        commands.close()
        assertTrue(adoptedJob.isCancelled)
    }
}
