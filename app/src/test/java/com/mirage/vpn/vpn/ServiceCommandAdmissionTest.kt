package com.mirage.vpn.vpn

import com.mirage.vpn.data.VpnCommandRecord
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnStatusSnapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.ArrayDeque
import kotlin.coroutines.CoroutineContext

class ServiceCommandAdmissionTest {

    private class ManualDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.addLast(block)
        }

        fun runOne(): Boolean {
            val next = queue.pollFirst() ?: return false
            next.run()
            return true
        }

        fun drain() {
            while (queue.isNotEmpty()) {
                queue.removeFirst().run()
            }
        }
    }

    private class Harness(
        initialSnapshot: VpnStatusSnapshot = VpnStatusSnapshot(state = VpnConnectionState.STOPPED),
        var activeTunnel: Boolean = false,
        var pid: Int = 4242,
    ) {
        val mainDispatcher = ManualDispatcher()
        val ioDispatcher = ManualDispatcher()
        val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
        val commands = TunnelCommands(scope)

        var snapshot: VpnStatusSnapshot = initialSnapshot
        var diskCommand: VpnCommandRecord? = null
        var readCommandFailure: Throwable? = null

        var verifyHandler: suspend (profileId: String?, expectedDigest: String?) -> ServiceStartVerificationOutcome = { _, _ ->
            ServiceStartVerificationOutcome.Valid
        }
        var beforePostReadHook: (() -> Unit)? = null

        val foregroundPromotions = mutableListOf<String>()
        var stopForegroundCount = 0
        val stoppedSelfIds = mutableListOf<Int>()
        val idleErrors = mutableListOf<String>()
        val startedRequests = mutableListOf<ServiceStartRequest>()
        val startAcceptedCount get() = startedRequests.size
        val stopRuns = mutableListOf<Pair<Long, String>>()
        val stopAcceptedCount get() = stopRuns.size
        var activeOwnerCancelledCount = 0

        val admission = ServiceCommandAdmission(
            commands = commands,
            ioDispatcher = ioDispatcher,
            myPid = { pid },
            currentSnapshot = { snapshot },
            hasActiveTunnel = { activeTunnel },
            readLatestCommand = {
                readCommandFailure?.let { Result.failure(it) } ?: Result.success(diskCommand)
            },
            verifyTarget = { profileId, digest ->
                val out = verifyHandler(profileId, digest)
                beforePostReadHook?.invoke()
                out
            },
            promoteToForeground = { foregroundPromotions += it },
            stopForegroundRemove = { stopForegroundCount++ },
            stopSelfResult = { sid ->
                stoppedSelfIds += sid
                true
            },
            publishIdleError = { _, msg -> idleErrors += msg },
            onStartAccepted = { _, _ -> },
            runStart = { opId, req ->
                startedRequests += req
                activeTunnel = true
                snapshot = VpnStatusSnapshot(
                    state = VpnConnectionState.RUNNING,
                    profileId = req.profileId,
                    servicePid = pid,
                    operationId = opId,
                    commandId = req.acceptedCommandId ?: 0L,
                )
                try {
                    awaitCancellation()
                } finally {
                    activeOwnerCancelledCount++
                }
            },
            onStopAccepted = { },
            runStop = { opId, initiator, _ ->
                stopRuns += opId to initiator
                activeTunnel = false
                snapshot = VpnStatusSnapshot(
                    state = VpnConnectionState.STOPPED,
                    servicePid = pid,
                    operationId = opId,
                )
            },
        )

        fun startRunningA(profileId: String = "A", startId: Int = 1, commandId: Long = 100L): Long {
            diskCommand = VpnCommandRecord(isStop = false, id = commandId)
            admission.onStartIntent(profileId, null, startId, commandId, 1000L)
            drainAll()
            assertEquals(VpnConnectionState.RUNNING, snapshot.state)
            return snapshot.operationId
        }

        fun drainAll() {
            var guard = 0
            while (guard++ < 64) {
                mainDispatcher.drain()
                ioDispatcher.drain()
            }
        }

        fun close() {
            commands.close()
            scope.cancel()
        }
    }

    @Test
    fun bPausedBeforeIoSupersededByStopNeverStarts() {
        val h = Harness()
        try {
            h.diskCommand = VpnCommandRecord(isStop = false, id = 100L)
            h.admission.onStartIntent("B", null, startId = 1, commandId = 100L, receivedNs = 100L)
            // Pause before running pending coroutine / I/O
            h.diskCommand = VpnCommandRecord(isStop = true, id = 200L)
            h.admission.onStopIntent(startId = 2, commandId = 200L)
            h.drainAll()

            assertEquals(0, h.startAcceptedCount)
            assertEquals(1, h.stopAcceptedCount)
            assertEquals(VpnConnectionState.STOPPED, h.snapshot.state)
        } finally {
            h.close()
        }
    }

    @Test
    fun bPausedDuringIoSupersededByStopNeverStartsAndDoesNotOverrideStop() {
        val h = Harness()
        try {
            val ioGate = CompletableDeferred<ServiceStartVerificationOutcome>()
            h.verifyHandler = { _, _ -> ioGate.await() }
            h.diskCommand = VpnCommandRecord(isStop = false, id = 100L)
            h.admission.onStartIntent("B", null, startId = 1, commandId = 100L, receivedNs = 100L)
            h.drainAll() // B suspended inside verifyTarget I/O

            h.diskCommand = VpnCommandRecord(isStop = true, id = 200L)
            h.admission.onStopIntent(startId = 2, commandId = 200L)
            h.drainAll()

            ioGate.complete(ServiceStartVerificationOutcome.Valid)
            h.drainAll()

            assertEquals(0, h.startAcceptedCount)
            assertEquals(1, h.stopAcceptedCount)
            assertEquals(VpnConnectionState.STOPPED, h.snapshot.state)
        } finally {
            h.close()
        }
    }

    @Test
    fun bPausedAtIoExitSeesDiskStopAndDoesNotStart() {
        val h = Harness()
        try {
            h.beforePostReadHook = {
                // STOP written to vpn.command while B exits verifyTarget, before ACTION_STOP arrives
                h.diskCommand = VpnCommandRecord(isStop = true, id = 250L)
            }
            h.diskCommand = VpnCommandRecord(isStop = false, id = 100L)
            h.admission.onStartIntent("B", null, startId = 1, commandId = 100L, receivedNs = 100L)
            h.drainAll()

            assertEquals(0, h.startAcceptedCount)
            assertEquals(1, h.stopAcceptedCount)
            assertEquals("STOP_BEFORE_START", h.stopRuns.single().second)
        } finally {
            h.close()
        }
    }

    @Test
    fun bPausedBeforePromoteSupersededByCStartsCExactlyOnce() {
        val h = Harness()
        try {
            val bGate = CompletableDeferred<ServiceStartVerificationOutcome>()
            h.verifyHandler = { profileId, _ ->
                if (profileId == "B") bGate.await() else ServiceStartVerificationOutcome.Valid
            }
            h.diskCommand = VpnCommandRecord(isStop = false, id = 100L)
            h.admission.onStartIntent("B", null, startId = 1, commandId = 100L, receivedNs = 100L)
            h.drainAll()

            h.diskCommand = VpnCommandRecord(isStop = false, id = 200L)
            h.admission.onStartIntent("C", null, startId = 2, commandId = 200L, receivedNs = 200L)
            h.drainAll()

            bGate.complete(ServiceStartVerificationOutcome.Valid)
            h.drainAll()

            assertEquals(listOf("C"), h.startedRequests.map { it.profileId })
            assertEquals(0, h.stopAcceptedCount)
        } finally {
            h.close()
        }
    }

    @Test
    fun bThenStopThenCStartsCExactlyOnce() {
        val h = Harness()
        try {
            val bGate = CompletableDeferred<ServiceStartVerificationOutcome>()
            h.verifyHandler = { profileId, _ ->
                if (profileId == "B") bGate.await() else ServiceStartVerificationOutcome.Valid
            }
            h.diskCommand = VpnCommandRecord(isStop = false, id = 100L)
            h.admission.onStartIntent("B", null, startId = 1, commandId = 100L, receivedNs = 100L)
            h.drainAll()

            h.diskCommand = VpnCommandRecord(isStop = true, id = 200L)
            h.admission.onStopIntent(startId = 2, commandId = 200L)
            h.drainAll()

            h.diskCommand = VpnCommandRecord(isStop = false, id = 300L)
            h.admission.onStartIntent("C", null, startId = 3, commandId = 300L, receivedNs = 300L)
            h.drainAll()

            bGate.complete(ServiceStartVerificationOutcome.Valid)
            h.drainAll()

            assertEquals(listOf("C"), h.startedRequests.map { it.profileId })
            assertEquals(1, h.stopAcceptedCount)
            assertEquals(VpnConnectionState.RUNNING, h.snapshot.state)
        } finally {
            h.close()
        }
    }

    @Test
    fun lateFailureOfBAfterSuccessfulCDoesNotPublishErrorOrStopForeground() {
        val h = Harness()
        try {
            val bGate = CompletableDeferred<ServiceStartVerificationOutcome>()
            h.verifyHandler = { profileId, _ ->
                if (profileId == "B") bGate.await() else ServiceStartVerificationOutcome.Valid
            }
            h.diskCommand = VpnCommandRecord(isStop = false, id = 100L)
            h.admission.onStartIntent("B", null, startId = 1, commandId = 100L, receivedNs = 100L)
            h.drainAll()

            h.diskCommand = VpnCommandRecord(isStop = false, id = 200L)
            h.admission.onStartIntent("C", null, startId = 2, commandId = 200L, receivedNs = 200L)
            h.drainAll()

            bGate.complete(ServiceStartVerificationOutcome.MissingTarget("Профиль B удалён"))
            h.drainAll()

            assertEquals(listOf("C"), h.startedRequests.map { it.profileId })
            assertTrue("Late failure of B must not publish error over C", h.idleErrors.isEmpty())
            assertEquals(0, h.stopForegroundCount)
            assertTrue(h.stoppedSelfIds.isEmpty())
            assertEquals(VpnConnectionState.RUNNING, h.snapshot.state)
        } finally {
            h.close()
        }
    }

    @Test
    fun failedVerificationOfBPreservesRunningTunnelA() {
        val h = Harness()
        try {
            val opA = h.startRunningA(profileId = "A", startId = 1, commandId = 100L)
            val rejections = listOf(
                ServiceStartVerificationOutcome.MissingTarget("Профиль удалён"),
                ServiceStartVerificationOutcome.RejectedAutomatic(CandidateRejectionReason.CONFIG_CHANGED),
                ServiceStartVerificationOutcome.ReadFailure(IOException("disk error")),
            )
            var nextStartId = 2
            var nextCmdId = 200L
            for (rejection in rejections) {
                h.verifyHandler = { _, _ -> rejection }
                h.diskCommand = VpnCommandRecord(isStop = false, id = nextCmdId)
                h.admission.onStartIntent("B", null, startId = nextStartId++, commandId = nextCmdId, receivedNs = nextCmdId)
                nextCmdId += 100L
                h.drainAll()

                assertTrue("Running A must stay current after B rejection $rejection", h.commands.isCurrent(opA))
                assertEquals(0, h.activeOwnerCancelledCount)
                assertEquals(0, h.stopForegroundCount)
                assertTrue(h.idleErrors.isEmpty())
                assertEquals(VpnConnectionState.RUNNING, h.snapshot.state)
                assertEquals("A", h.snapshot.profileId)
            }
        } finally {
            h.close()
        }
    }

    @Test
    fun alwaysOnWithCommandIdZeroDoesNotBypassNewerStop() {
        val h = Harness()
        try {
            val gate = CompletableDeferred<ServiceStartVerificationOutcome>()
            h.verifyHandler = { _, _ -> gate.await() }
            // Old stop from previous manual disconnect before Always-on
            h.diskCommand = VpnCommandRecord(isStop = true, id = 50L)
            h.admission.onStartIntent(profileId = null, expectedConfigDigest = null, startId = 1, commandId = 0L, receivedNs = 100L)
            h.drainAll()

            // Newer STOP written to disk while Always-on is verifying
            h.diskCommand = VpnCommandRecord(isStop = true, id = 150L)
            gate.complete(ServiceStartVerificationOutcome.Valid)
            h.drainAll()

            assertEquals(0, h.startAcceptedCount)
            assertEquals(1, h.stopAcceptedCount)
            assertEquals(VpnConnectionState.STOPPED, h.snapshot.state)
        } finally {
            h.close()
        }
    }

    @Test
    fun staleActionStopDoesNotCancelNewerStartC() {
        val h = Harness()
        try {
            h.diskCommand = VpnCommandRecord(isStop = false, id = 200L)
            h.admission.onStartIntent("C", null, startId = 1, commandId = 200L, receivedNs = 200L)
            h.drainAll()

            // Delayed ACTION_STOP from earlier commandId = 100L arrives late
            h.admission.onStopIntent(startId = 2, commandId = 100L)
            h.drainAll()

            assertEquals(0, h.stopAcceptedCount)
            assertEquals(VpnConnectionState.RUNNING, h.snapshot.state)
            assertEquals("C", h.snapshot.profileId)
        } finally {
            h.close()
        }
    }

    @Test
    fun stopVpnSessionOnlyStopsExactOldSessionAndNeverCancelsNewerSessionWithSameProfileId() {
        val h = Harness()
        try {
            val opA = h.startRunningA(profileId = "same-id", startId = 1, commandId = 100L)
            // New session C with the same profileId replaces A
            h.diskCommand = VpnCommandRecord(isStop = false, id = 200L)
            h.admission.onStartIntent("same-id", null, startId = 2, commandId = 200L, receivedNs = 200L)
            h.drainAll()
            val opC = h.snapshot.operationId
            assertTrue(opC > opA)

            // Delayed STOP_SESSION targeting old A (old opId & commandId) must NOT stop C
            h.admission.onStopSession(profileId = "same-id", servicePid = h.pid, operationId = opA, commandId = 100L)
            h.drainAll()

            assertEquals(0, h.stopAcceptedCount)
            assertEquals(VpnConnectionState.RUNNING, h.snapshot.state)
            assertEquals(opC, h.snapshot.operationId)

            // Exact STOP_SESSION targeting C stops C
            h.admission.onStopSession(profileId = "same-id", servicePid = h.pid, operationId = opC, commandId = 200L)
            h.drainAll()

            assertEquals(1, h.stopAcceptedCount)
            assertEquals("PROFILE_REMOVED", h.stopRuns.single().second)
        } finally {
            h.close()
        }
    }
}
