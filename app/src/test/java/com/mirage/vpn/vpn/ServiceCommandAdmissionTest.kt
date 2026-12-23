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
            ServiceStartVerificationOutcome.Valid()
        }
        var reverifyHandler: (suspend (profileId: String?, expectedDigest: String?, initial: VerifiedStartTarget?) -> ServiceStartVerificationOutcome)? = null
        var beforePostReadHook: (() -> Unit)? = null
        val reconciledRejections = mutableListOf<Pair<Long, Long?>>()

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
            reverifyBeforePromote = { profileId, digest, initial ->
                reverifyHandler?.invoke(profileId, digest, initial) ?: ServiceStartVerificationOutcome.Valid(initial)
            },
            reconcileRejectedStart = { rejectedId, activeId ->
                reconciledRejections += rejectedId to activeId
                val cur = diskCommand
                if (cur != null && !cur.isStop && cur.id == rejectedId) {
                    diskCommand = activeId?.takeIf { it > 0L }?.let { VpnCommandRecord(isStop = false, id = it) }
                }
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

            ioGate.complete(ServiceStartVerificationOutcome.Valid())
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
                if (profileId == "B") bGate.await() else ServiceStartVerificationOutcome.Valid()
            }
            h.diskCommand = VpnCommandRecord(isStop = false, id = 100L)
            h.admission.onStartIntent("B", null, startId = 1, commandId = 100L, receivedNs = 100L)
            h.drainAll()

            h.diskCommand = VpnCommandRecord(isStop = false, id = 200L)
            h.admission.onStartIntent("C", null, startId = 2, commandId = 200L, receivedNs = 200L)
            h.drainAll()

            bGate.complete(ServiceStartVerificationOutcome.Valid())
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
                if (profileId == "B") bGate.await() else ServiceStartVerificationOutcome.Valid()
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

            bGate.complete(ServiceStartVerificationOutcome.Valid())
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
                if (profileId == "B") bGate.await() else ServiceStartVerificationOutcome.Valid()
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
            gate.complete(ServiceStartVerificationOutcome.Valid())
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

    @Test
    fun coldAutoSelectFromStoppedWithDigestAndFreshRecoveryCoordinatorDoesNotRequireObservedNetwork() {
        val h = Harness()
        try {
            val freshRecovery = RecoveryCoordinator { 1_000L }
            assertFalse("Fresh RecoveryCoordinator has no observed link", freshRecovery.link.ready)

            val profile = com.mirage.vpn.data.VpnProfile(
                id = "fast-1",
                name = "Fast 1",
                protocol = com.mirage.vpn.data.ProfileProtocol.VLESS,
                address = "example.net",
                port = 443,
                rawUri = "vless://11111111-1111-1111-1111-111111111111@example.net:443#Fast1",
                configJson = """{"outbounds":[{"protocol":"vless","tag":"proxy","settings":{"vnext":[{"address":"example.net","port":443,"users":[{"id":"11111111-1111-1111-1111-111111111111","encryption":"none"}]}]}}]}""",
                subscriptionId = com.mirage.vpn.data.SubscriptionGroup.MANUAL_GROUP_ID,
                dedupKey = "fast-1",
                latencyMs = 24L,
                pingStatus = com.mirage.vpn.data.PingStatus.REACHABLE,
                pingMeasurement = com.mirage.vpn.data.PingMeasurement(
                    measuredAtMs = System.currentTimeMillis(),
                    networkType = com.mirage.vpn.data.PingNetworkType.WIFI,
                ),
            )
            val settings = com.mirage.vpn.data.AppSettings(selectedProfileId = profile.id, hy2ViaXray = false)
            val digest = profile.connectionConfigDigest(settings.hy2ViaXray)
            val dummyPolicy = TunPolicy(mtu = 1280, ipv6 = false, bypassLan = true, dns = listOf("1.1.1.1"), includeOnly = false, apps = emptyMap())

            h.verifyHandler = { reqId, reqDigest ->
                ServiceStartTargetCheck.verifyForAdmission(
                    profiles = listOf(profile),
                    settings = settings,
                    requestedProfileId = reqId,
                    expectedConfigDigest = reqDigest,
                    libraryStamp = "stamp-1",
                    resolveTunPolicy = { dummyPolicy },
                )
            }
            h.diskCommand = VpnCommandRecord(isStop = false, id = 100L)
            h.admission.onStartIntent(profile.id, digest, startId = 1, commandId = 100L, receivedNs = 100L)
            h.drainAll()

            assertEquals(1, h.startAcceptedCount)
            val req = h.startedRequests.single()
            assertEquals(StartOrigin.USER_AUTO_SELECT, req.origin)
            assertFalse("Cold USER_AUTO_SELECT must not require RecoveryCoordinator.link.ready", req.origin.requiresObservedNetworkReady)
            assertTrue("Internal recovery must still require RecoveryCoordinator.link.ready", StartOrigin.INTERNAL_RECOVERY.requiresObservedNetworkReady)
            assertEquals(profile.id, req.verifiedTarget?.profile?.id)
        } finally {
            h.close()
        }
    }

    @Test
    fun switchAToBRejectionsBeforePromotePreserveRunningAAndReconcileCommandFile() {
        val h = Harness()
        try {
            val opA = h.startRunningA(profileId = "A", startId = 1, commandId = 100L)
            val dummyPolicy = TunPolicy(mtu = 1280, ipv6 = false, bypassLan = true, dns = listOf("1.1.1.1"), includeOnly = false, apps = emptyMap())

            val validHy2 = com.mirage.vpn.data.VpnProfile(
                id = "B",
                name = "Hy2 B",
                protocol = com.mirage.vpn.data.ProfileProtocol.HYSTERIA2,
                address = "hy2.example.net",
                port = 443,
                rawUri = "hysteria2://pass@hy2.example.net:443?sni=hy2.example.net#B",
                configJson = """{"server":"hy2.example.net:443","auth":"pass","tls":{"sni":"hy2.example.net"}}""",
                subscriptionId = com.mirage.vpn.data.SubscriptionGroup.MANUAL_GROUP_ID,
                dedupKey = "hy2-b",
            )
            val brokenJson = validHy2.copy(protocol = com.mirage.vpn.data.ProfileProtocol.VLESS, configJson = "{broken-json")
            val brokenHy2 = validHy2.copy(configJson = """{"server":"","auth":""}""")
            val settings = com.mirage.vpn.data.AppSettings(selectedProfileId = "B", hy2ViaXray = true)

            // 1. B missing, 2. B digest changed with same ID, 3. B corrupted JSON, 4. B broken Hy2, 5. TunPolicy error, 6. 2nd read fails
            val scenarios: List<Pair<String, () -> Unit>> = listOf(
                "missing" to {
                    h.verifyHandler = { reqId, reqDigest ->
                        ServiceStartTargetCheck.verifyForAdmission(emptyList(), settings, reqId, reqDigest, resolveTunPolicy = { dummyPolicy })
                    }
                    h.reverifyHandler = null
                },
                "changed_digest" to {
                    h.verifyHandler = { reqId, _ ->
                        ServiceStartTargetCheck.verifyForAdmission(listOf(validHy2), settings, reqId, "old-digest", resolveTunPolicy = { dummyPolicy })
                    }
                    h.reverifyHandler = null
                },
                "corrupted_json" to {
                    h.verifyHandler = { reqId, reqDigest ->
                        ServiceStartTargetCheck.verifyForAdmission(listOf(brokenJson), settings, reqId, reqDigest, resolveTunPolicy = { dummyPolicy })
                    }
                    h.reverifyHandler = null
                },
                "broken_hy2" to {
                    h.verifyHandler = { reqId, reqDigest ->
                        ServiceStartTargetCheck.verifyForAdmission(listOf(brokenHy2), settings, reqId, reqDigest, resolveTunPolicy = { dummyPolicy })
                    }
                    h.reverifyHandler = null
                },
                "tun_policy_error" to {
                    h.verifyHandler = { reqId, reqDigest ->
                        ServiceStartTargetCheck.verifyForAdmission(listOf(validHy2), settings, reqId, reqDigest, resolveTunPolicy = { error("Список приложений пуст") })
                    }
                    h.reverifyHandler = null
                },
                "second_read_failure" to {
                    h.verifyHandler = { reqId, reqDigest ->
                        ServiceStartTargetCheck.verifyForAdmission(listOf(validHy2), settings, reqId, reqDigest, resolveTunPolicy = { dummyPolicy })
                    }
                    h.reverifyHandler = { _, _, _ ->
                        ServiceStartVerificationOutcome.ReadFailure(IOException("second read failed"))
                    }
                },
            )

            var startId = 2
            var cmdId = 200L
            for ((label, setup) in scenarios) {
                setup()
                h.diskCommand = VpnCommandRecord(isStop = false, id = cmdId)
                h.admission.onStartIntent("B", null, startId = startId++, commandId = cmdId, receivedNs = cmdId)
                h.drainAll()

                assertTrue("A must stay current on $label", h.commands.isCurrent(opA))
                assertEquals("A must have 0 cancellations on $label", 0, h.activeOwnerCancelledCount)
                assertEquals("A must remain RUNNING on $label", VpnConnectionState.RUNNING, h.snapshot.state)
                assertEquals("vpn.command must reconcile back to A commandId on $label", 100L, h.diskCommand?.id)
                cmdId += 100L
            }

            // A is still fully stoppable
            h.diskCommand = VpnCommandRecord(isStop = true, id = 9_999L)
            h.admission.onStopIntent(startId = 99, commandId = 9_999L)
            h.drainAll()
            assertEquals(1, h.stopAcceptedCount)
            assertEquals(VpnConnectionState.STOPPED, h.snapshot.state)
        } finally {
            h.close()
        }
    }

    @Test
    fun reconcileRejectedStartNeverOverwritesNewerCommandInFile() {
        val gate = com.mirage.vpn.data.VpnCommandGate { 1_000L }
        var fileText: String? = "stop:300"
        val changed = gate.reconcileRejectedStart(
            rejectedCommandId = 200L,
            activeCommandId = 100L,
            readCommand = { fileText },
            writeCommand = { fileText = it },
            deleteCommand = { fileText = null },
        )
        assertFalse(changed)
        assertEquals("stop:300", fileText)

        fileText = "start:200"
        assertTrue(
            gate.reconcileRejectedStart(
                rejectedCommandId = 200L,
                activeCommandId = 100L,
                readCommand = { fileText },
                writeCommand = { fileText = it },
                deleteCommand = { fileText = null },
            ),
        )
        assertEquals("start:100", fileText)

        // Cold start rejection clears start:200 so SubscriptionRoute does not see startPending forever
        fileText = "start:200"
        assertTrue(
            gate.reconcileRejectedStart(
                rejectedCommandId = 200L,
                activeCommandId = null,
                readCommand = { fileText },
                writeCommand = { fileText = it },
                deleteCommand = { fileText = null },
            ),
        )
        assertEquals(null, fileText)
    }

    @Test
    fun coldStartRejectionAlwaysPublishesTerminalStoppedStateAndRemovesForeground() {
        val h = Harness()
        try {
            val outcomes = listOf(
                ServiceStartVerificationOutcome.MissingTarget("Нет профиля"),
                ServiceStartVerificationOutcome.RejectedAutomatic(CandidateRejectionReason.CONFIG_CHANGED),
                ServiceStartVerificationOutcome.InvalidConfig("Битый конфиг", IllegalArgumentException("bad")),
                ServiceStartVerificationOutcome.InvalidTunPolicy("Пустой список", IllegalStateException("empty")),
                ServiceStartVerificationOutcome.ReadFailure(IOException("io")),
            )
            var sid = 1
            var cmd = 100L
            for (outcome in outcomes) {
                h.verifyHandler = { _, _ -> outcome }
                h.diskCommand = VpnCommandRecord(isStop = false, id = cmd)
                h.admission.onStartIntent("B", null, startId = sid++, commandId = cmd, receivedNs = cmd)
                h.drainAll()
                cmd += 100L
            }
            assertEquals(outcomes.size, h.idleErrors.size)
            assertEquals(outcomes.size, h.stopForegroundCount)
            assertEquals(outcomes.size, h.stoppedSelfIds.size)
            assertEquals(null, h.diskCommand)
        } finally {
            h.close()
        }
    }
}
