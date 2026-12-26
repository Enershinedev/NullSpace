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

    @Test
    fun pendingStartDoesNotCancelActiveTunnelAAndStopRevokesPendingImmediately() = runBlocking {
        val commands = TunnelCommands(this)
        val aStarted = CompletableDeferred<Long>()
        val aCancelled = CompletableDeferred<Boolean>()
        commands.submit(startId = 1, commandId = 100L) { opId ->
            aStarted.complete(opId)
            try {
                awaitCancellation()
            } finally {
                aCancelled.complete(true)
            }
        }
        val opA = aStarted.await()

        val pendingEntered = CompletableDeferred<PendingStartToken>()
        val pendingGate = CompletableDeferred<Unit>()
        val pendingToken = commands.registerPendingStart(startId = 2, dispatchedCommandId = 200L) { token ->
            pendingEntered.complete(token)
            pendingGate.await()
        }
        assertNotNull(pendingToken)
        pendingEntered.await()
        assertTrue("Active tunnel A must remain current while B is verifying", commands.isCurrent(opA))
        assertFalse("Active tunnel A must not be cancelled during B verification", aCancelled.isCompleted)
        assertTrue(commands.hasPendingStart())

        val stopOp = CompletableDeferred<Long>()
        assertTrue(
            commands.submit(startId = 3, commandId = 300L, isStop = true) { opId ->
                stopOp.complete(opId)
            },
        )
        assertFalse("Pending B must be invalidated immediately on STOP", commands.isPendingCurrent(pendingToken!!))
        assertFalse(commands.hasPendingStart())
        assertTrue("Active tunnel A must be cancelled by STOP", aCancelled.await())
        assertFalse(
            "Late promotePending for B must fail after STOP",
            commands.promotePending(pendingToken, commandId = 200L) { fail("B must not start after STOP") },
        )
        assertTrue(commands.isCurrent(stopOp.await()))
        commands.close()
    }

    @Test
    fun conditionalStopWithRejectIfPendingStartDoesNotCancelNewPendingC() = runBlocking {
        val commands = TunnelCommands(this)
        val aStarted = CompletableDeferred<Long>()
        commands.submit(startId = 1, commandId = 100L) { opId ->
            aStarted.complete(opId)
            awaitCancellation()
        }
        val opA = aStarted.await()

        val cGate = CompletableDeferred<Unit>()
        val cToken = commands.registerPendingStart(startId = 2, dispatchedCommandId = 200L) {
            cGate.await()
        }
        assertNotNull(cToken)

        val stoppedOldA = commands.submit(
            expected = opA,
            isStop = true,
            cancelPendingStarts = false,
            rejectIfPendingStart = true,
        ) { fail("STOP_SESSION for A must not override pending C") }
        assertFalse(stoppedOldA)
        assertTrue(commands.isPendingCurrent(cToken!!))

        val cStarted = CompletableDeferred<Long>()
        assertTrue(commands.promotePending(cToken, commandId = 200L) { cStarted.complete(it) })
        cGate.complete(Unit)
        assertTrue(commands.isCurrent(cStarted.await()))
        commands.close()
    }

    @Test
    fun adoptPendingTransfersOwnershipToCurrentJobAndRejectsSupersededToken() = runBlocking {
        val commands = TunnelCommands(this)
        val aStarted = CompletableDeferred<Long>()
        val aCancelled = CompletableDeferred<Boolean>()
        commands.submit(startId = 1, commandId = 100L) { opId ->
            aStarted.complete(opId)
            try {
                awaitCancellation()
            } finally {
                aCancelled.complete(true)
            }
        }
        val opA = aStarted.await()

        val bTokenDeferred = CompletableDeferred<PendingStartToken>()
        val bGate = CompletableDeferred<Unit>()
        commands.registerPendingStart(startId = 2, dispatchedCommandId = 200L) { token ->
            bTokenDeferred.complete(token)
            bGate.await()
        }
        val bToken = bTokenDeferred.await()

        // Newer pending C invalidates B's token before B can adopt
        val cAdopted = CompletableDeferred<Long>()
        val cCancelled = CompletableDeferred<Boolean>()
        commands.registerPendingStart(startId = 3, dispatchedCommandId = 300L) { cToken ->
            val currentJob = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]!!
            val opC = commands.adoptPending(cToken, currentJob, commandId = 300L)
            assertNotNull(opC)
            cAdopted.complete(opC!!)
            try {
                awaitCancellation()
            } finally {
                cCancelled.complete(true)
            }
        }

        val opC = cAdopted.await()
        assertTrue(opC > opA)
        assertTrue(aCancelled.await())
        assertTrue(commands.isCurrent(opC))
        assertNull(
            "Superseded B token must be rejected by adoptPending",
            commands.adoptPending(bToken, launch {}, commandId = 200L),
        )
        assertTrue("STOP must cancel adopted job C", commands.submit(startId = 4, commandId = 400L, isStop = true) {})
        assertTrue(cCancelled.await())
        bGate.complete(Unit)
        commands.close()
    }
}
