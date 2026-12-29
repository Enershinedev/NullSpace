package com.mirage.vpn.vpn

import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.PingMeasurement
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.PingStatus
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.SplitTunnelMode
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnCommandRecord
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.parser.SubscriptionRoute
import com.mirage.vpn.ui.ToggleClickGate
import com.mirage.vpn.ui.isToggleStopState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

        // 4-field command preserves bootCount and elapsedNs so subsequent STOP is never superseded.
        var fourFieldDisk: String? = "start:500501:2:500000"
        val vpnGate = com.mirage.vpn.data.VpnCommandGate { 500_000L }
        assertTrue(
            vpnGate.reconcileRejectedStart(
                rejectedCommandId = 500_501L,
                activeCommandId = 500_500L,
                readCommand = { fourFieldDisk },
                writeCommand = { fourFieldDisk = it },
                deleteCommand = { fourFieldDisk = null },
                bootCount = 2,
            ),
        )
        assertEquals("start:500500:2:500000", fourFieldDisk)
        val appGate = com.mirage.vpn.data.VpnCommandGate { 500_100L }
        val stopTick = appGate.registerStopInMemory()
        val outcome = appGate.persistStopIfLatest(
            id = stopTick,
            readCommand = { fourFieldDisk },
            writeCommand = { fourFieldDisk = it },
            bootCount = 2,
        )
        assertEquals(com.mirage.vpn.data.VpnCommandGate.StopPersistOutcome.WRITTEN, outcome)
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

    private class LockedHarness(
        var pid: Int = 4242,
    ) {
        val mainDispatcher = ManualDispatcher()
        val ioDispatcher = ManualDispatcher()
        val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
        val commands = TunnelCommands(scope)
        val stateMutex = Mutex()
        val networkLock = Any()

        var snapshot: VpnStatusSnapshot = VpnStatusSnapshot(state = VpnConnectionState.STOPPED)
        var activeTunnel: Boolean = false
        var diskCommand: VpnCommandRecord? = null
        var readCommandFailure: Throwable? = null

        var verifyHandler: suspend (String?, String?, AutomaticStartExpectation?) -> ServiceStartVerificationOutcome = { _, _, _ ->
            ServiceStartVerificationOutcome.Valid()
        }
        var reverifyHandler: suspend (String?, String?, AutomaticStartExpectation?, VerifiedStartTarget?) -> ServiceStartVerificationOutcome = { _, _, _, initial ->
            ServiceStartVerificationOutcome.Valid(initial)
        }

        val startedRequests = mutableListOf<ServiceStartRequest>()
        val stopRuns = mutableListOf<Pair<Long, String>>()
        val startAcceptedCalls = mutableListOf<Long?>()
        val idleErrors = mutableListOf<String>()
        val publishedSnapshots = mutableListOf<VpnStatusSnapshot>()
        var onStartApplied: ((ServiceStartRequest) -> Unit)? = null
        var activeTeardownCount = 0
        var ioSawNetworkLockHeld = false
        var ioSawCommandsLockHeld = false
        var primaryVerifySawStateMutexLocked = false
        var reverifySawStateMutexUnlocked = false

        private fun assertIoLocksFree() {
            if (Thread.holdsLock(networkLock)) ioSawNetworkLockHeld = true
            if (Thread.holdsLock(commands)) ioSawCommandsLockHeld = true
        }

        val admission = ServiceCommandAdmission(
            commands = commands,
            ioDispatcher = ioDispatcher,
            myPid = { pid },
            currentSnapshot = { snapshot },
            hasActiveTunnel = { activeTunnel },
            readLatestCommand = {
                assertIoLocksFree()
                readCommandFailure?.let { Result.failure(it) } ?: Result.success(diskCommand)
            },
            verifyTarget = { profileId, digest ->
                assertIoLocksFree()
                if (stateMutex.isLocked) primaryVerifySawStateMutexLocked = true
                verifyHandler(profileId, digest, null)
            },
            verifyTargetWithExpectation = { profileId, digest, expectation ->
                assertIoLocksFree()
                if (stateMutex.isLocked) primaryVerifySawStateMutexLocked = true
                verifyHandler(profileId, digest, expectation)
            },
            reverifyBeforePromoteWithExpectation = { profileId, digest, expectation, initial ->
                assertIoLocksFree()
                if (!stateMutex.isLocked) reverifySawStateMutexUnlocked = true
                reverifyHandler(profileId, digest, expectation, initial)
            },
            reconcileRejectedStart = { rejectedId, activeId ->
                assertIoLocksFree()
                val cur = diskCommand
                if (cur != null && !cur.isStop && cur.id == rejectedId) {
                    diskCommand = activeId?.takeIf { it > 0L }?.let { VpnCommandRecord(isStop = false, id = it) }
                }
            },
            promoteToForeground = {},
            stopForegroundRemove = {},
            stopSelfResult = { true },
            publishIdleError = { _, msg -> idleErrors += msg },
            onStartAccepted = { cmdId, _ -> startAcceptedCalls += cmdId },
            runStart = { opId, req ->
                if (activeTunnel) activeTeardownCount++
                startedRequests += req
                onStartApplied?.invoke(req)
                activeTunnel = true
                val appliedDigest = req.verifiedTarget?.let { target ->
                    target.tunPolicy.appliedTunnelConfigDigest(target.settings.hy2ViaXray)
                }
                snapshot = VpnStatusSnapshot(
                    state = VpnConnectionState.RUNNING,
                    profileId = req.profileId,
                    servicePid = pid,
                    operationId = opId,
                    commandId = req.acceptedCommandId ?: 0L,
                    socksPort = 10808,
                    appliedConfigDigest = appliedDigest,
                )
                publishedSnapshots += snapshot
            },
            onStopAccepted = {},
            runStop = { opId, initiator, _ ->
                stateMutex.withLock {
                    if (!commands.isCurrent(opId)) return@withLock
                    stopRuns += opId to initiator
                    activeTunnel = false
                    snapshot = VpnStatusSnapshot(
                        state = VpnConnectionState.STOPPED,
                        servicePid = pid,
                        operationId = opId,
                    )
                }
            },
            withTunnelLock = { block -> stateMutex.withLock { block() } },
        )

        fun startRunningA(profileId: String = "A", startId: Int = 1, commandId: Long = 100L): Long {
            diskCommand = VpnCommandRecord(isStop = false, id = commandId)
            admission.onStartIntent(profileId, null, startId, commandId, 1_000L)
            drainAll()
            assertEquals(VpnConnectionState.RUNNING, snapshot.state)
            assertEquals(profileId, snapshot.profileId)
            return snapshot.operationId
        }

        fun holdStateMutex(): CompletableDeferred<Unit> {
            val release = CompletableDeferred<Unit>()
            scope.launch {
                stateMutex.withLock {
                    release.await()
                }
            }
            drainAll()
            assertTrue("stateMutex must be held", stateMutex.isLocked)
            return release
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

    private fun sampleVlessProfile(
        id: String,
        host: String = "$id.example.net",
        measuredAtMs: Long = System.currentTimeMillis(),
        networkType: PingNetworkType = PingNetworkType.WIFI,
    ): VpnProfile = VpnProfile(
        id = id,
        name = "Profile $id",
        protocol = ProfileProtocol.VLESS,
        address = host,
        port = 443,
        rawUri = "vless://11111111-1111-1111-1111-111111111111@$host:443#$id",
        configJson = """{"outbounds":[{"protocol":"vless","tag":"proxy","settings":{"vnext":[{"address":"$host","port":443,"users":[{"id":"11111111-1111-1111-1111-111111111111","encryption":"none"}]}]}}]}""",
        subscriptionId = SubscriptionGroup.MANUAL_GROUP_ID,
        dedupKey = id,
        latencyMs = 25L,
        pingStatus = PingStatus.REACHABLE,
        pingMeasurement = PingMeasurement(measuredAtMs = measuredAtMs, networkType = networkType),
    )

    @Test
    fun stopToggleBypasses350msDebounceWhileStartRemainsDebounced() {
        val gate = ToggleClickGate()
        assertTrue(isToggleStopState(VpnConnectionState.STARTING))
        assertTrue(isToggleStopState(VpnConnectionState.RUNNING))
        assertFalse(isToggleStopState(VpnConnectionState.STOPPED))
        assertFalse(isToggleStopState(VpnConnectionState.STOPPING))

        // START at t = 1_000 ms
        assertTrue(gate.accept(1_000L, isStop = isToggleStopState(VpnConnectionState.STOPPED)))
        // Duplicate START at +100 ms is debounced
        assertFalse(gate.accept(1_100L, isStop = isToggleStopState(VpnConnectionState.STOPPED)))
        // STOP while STARTING at +120 ms (< 350 ms) is NOT debounced
        assertTrue(gate.accept(1_120L, isStop = isToggleStopState(VpnConnectionState.STARTING)))
        // Repeated STOP while RUNNING at +150 ms (< 350 ms) is NOT debounced
        assertTrue(gate.accept(1_150L, isStop = isToggleStopState(VpnConnectionState.RUNNING)))
        // START immediately after STOP (+50 ms) is still debounced
        assertFalse(gate.accept(1_200L, isStop = isToggleStopState(VpnConnectionState.STOPPED)))
        // START after >= 350 ms passes
        assertTrue(gate.accept(1_500L, isStop = isToggleStopState(VpnConnectionState.STOPPED)))
    }

    @Test
    fun delayedStopIntentAfterDiskWriteWhileBWaitsOnStateMutexPreventsBFromStarting() {
        val h = LockedHarness()
        try {
            h.startRunningA(profileId = "A", startId = 1, commandId = 100L)
            val releaseMutex = h.holdStateMutex()

            h.diskCommand = VpnCommandRecord(isStop = false, id = 200L)
            h.admission.onStartIntent("B", null, startId = 2, commandId = 200L, receivedNs = 200L)
            h.drainAll() // B verified target, now waiting on stateMutex

            // STOP is written to disk while ACTION_STOP intent is still delayed
            h.diskCommand = VpnCommandRecord(isStop = true, id = 250L)
            releaseMutex.complete(Unit)
            h.drainAll()

            assertEquals(listOf("A"), h.startedRequests.map { it.profileId })
            assertEquals(0, h.activeTeardownCount)
            assertEquals(1, h.stopRuns.size)
            assertEquals("STOP_BEFORE_START", h.stopRuns.single().second)
            assertEquals(VpnConnectionState.STOPPED, h.snapshot.state)

            // Delayed ACTION_STOP(250) arrives later and is deduplicated
            h.admission.onStopIntent(startId = 3, commandId = 250L)
            h.drainAll()
            assertEquals(1, h.stopRuns.size)
            assertFalse(h.ioSawNetworkLockHeld)
            assertFalse(h.ioSawCommandsLockHeld)
        } finally {
            h.close()
        }
    }

    @Test
    fun delayedStopIntentAfterDiskWriteDuringReverifyUnderStateMutexPreventsBFromStarting() {
        val h = LockedHarness()
        try {
            h.startRunningA(profileId = "A", startId = 1, commandId = 100L)
            val reverifyGate = CompletableDeferred<ServiceStartVerificationOutcome>()
            h.reverifyHandler = { _, _, _, initial ->
                reverifyGate.await()
                ServiceStartVerificationOutcome.Valid(initial)
            }

            h.diskCommand = VpnCommandRecord(isStop = false, id = 200L)
            h.admission.onStartIntent("B", null, startId = 2, commandId = 200L, receivedNs = 200L)
            h.drainAll() // B holds stateMutex and is suspended in reverify

            // STOP written to disk while B is in reverify, ACTION_STOP intent delayed
            h.diskCommand = VpnCommandRecord(isStop = true, id = 250L)
            reverifyGate.complete(ServiceStartVerificationOutcome.Valid())
            h.drainAll()

            assertEquals(listOf("A"), h.startedRequests.map { it.profileId })
            assertEquals(0, h.activeTeardownCount)
            assertEquals(1, h.stopRuns.size)
            assertEquals("STOP_BEFORE_START", h.stopRuns.single().second)
            assertEquals(VpnConnectionState.STOPPED, h.snapshot.state)
            assertFalse(h.ioSawNetworkLockHeld)
            assertFalse(h.ioSawCommandsLockHeld)
            assertFalse(h.reverifySawStateMutexUnlocked)
        } finally {
            h.close()
        }
    }

    @Test
    fun manualTargetDeletedOrReplacedInvalidWhileWaitingOnStateMutexPreservesLiveTunnelA() {
        val h = LockedHarness()
        try {
            val opA = h.startRunningA(profileId = "A", startId = 1, commandId = 100L)
            val dummyPolicy = TunPolicy(mtu = 1280, ipv6 = false, bypassLan = true, dns = listOf("1.1.1.1"), includeOnly = false, apps = emptyMap())
            val settings = AppSettings(selectedProfileId = "B", hy2ViaXray = false)
            val validB = sampleVlessProfile("B", host = "b1.example.net")
            val brokenB = validB.copy(configJson = "{broken-json")

            var liveProfiles = listOf(validB)
            var liveStamp = "stamp-1"

            h.verifyHandler = { reqId, reqDigest, exp ->
                ServiceStartTargetCheck.verifyForAdmission(
                    profiles = liveProfiles,
                    settings = settings,
                    requestedProfileId = reqId,
                    expectedConfigDigest = reqDigest,
                    libraryStamp = liveStamp,
                    automaticExpectation = exp,
                    resolveTunPolicy = { dummyPolicy },
                )
            }
            h.reverifyHandler = { reqId, reqDigest, exp, initial ->
                if (initial != null && initial.libraryStamp == liveStamp) {
                    ServiceStartVerificationOutcome.Valid(initial)
                } else {
                    ServiceStartTargetCheck.verifyForAdmission(
                        profiles = liveProfiles,
                        settings = settings,
                        requestedProfileId = reqId,
                        expectedConfigDigest = reqDigest,
                        libraryStamp = liveStamp,
                        automaticExpectation = exp,
                        resolveTunPolicy = { dummyPolicy },
                    )
                }
            }

            // Case 1: B deleted while waiting on stateMutex
            val hold1 = h.holdStateMutex()
            h.diskCommand = VpnCommandRecord(isStop = false, id = 200L)
            h.admission.onStartIntent("B", null, startId = 2, commandId = 200L, receivedNs = 200L)
            h.drainAll()

            liveProfiles = emptyList()
            liveStamp = "stamp-2"
            hold1.complete(Unit)
            h.drainAll()

            assertTrue("A must stay current when B is deleted on stateMutex", h.commands.isCurrent(opA))
            assertEquals(listOf("A"), h.startedRequests.map { it.profileId })
            assertEquals(0, h.activeTeardownCount)
            assertEquals(VpnConnectionState.RUNNING, h.snapshot.state)
            assertEquals("A", h.snapshot.profileId)
            assertEquals(100L, h.diskCommand?.id)

            // Case 2: B replaced with invalid config while waiting on stateMutex
            liveProfiles = listOf(validB)
            liveStamp = "stamp-3"
            val hold2 = h.holdStateMutex()
            h.diskCommand = VpnCommandRecord(isStop = false, id = 300L)
            h.admission.onStartIntent("B", null, startId = 3, commandId = 300L, receivedNs = 300L)
            h.drainAll()

            liveProfiles = listOf(brokenB)
            liveStamp = "stamp-4"
            hold2.complete(Unit)
            h.drainAll()

            assertTrue("A must stay current when B becomes invalid on stateMutex", h.commands.isCurrent(opA))
            assertEquals(listOf("A"), h.startedRequests.map { it.profileId })
            assertEquals(0, h.activeTeardownCount)
            assertEquals(VpnConnectionState.RUNNING, h.snapshot.state)
            assertEquals("A", h.snapshot.profileId)
            assertEquals(100L, h.diskCommand?.id)

            // Case 3: B replaced with valid updated B' while waiting on stateMutex -> uses fresh B'
            liveProfiles = listOf(validB)
            liveStamp = "stamp-5"
            val hold3 = h.holdStateMutex()
            h.diskCommand = VpnCommandRecord(isStop = false, id = 400L)
            h.admission.onStartIntent("B", null, startId = 4, commandId = 400L, receivedNs = 400L)
            h.drainAll()

            val updatedB = sampleVlessProfile("B", host = "b2.example.net")
            liveProfiles = listOf(updatedB)
            liveStamp = "stamp-6"
            hold3.complete(Unit)
            h.drainAll()

            assertEquals(listOf("A", "B"), h.startedRequests.map { it.profileId })
            assertEquals("b2.example.net", h.startedRequests.last().verifiedTarget?.profile?.address)
            assertEquals("stamp-6", h.startedRequests.last().verifiedTarget?.libraryStamp)
            assertFalse(h.ioSawNetworkLockHeld)
            assertFalse(h.ioSawCommandsLockHeld)
            assertFalse(h.reverifySawStateMutexUnlocked)
        } finally {
            h.close()
        }
    }

    @Test
    fun automaticTargetChangedOrNetworkChangedWhileWaitingOnStateMutexPreservesLiveTunnelA() {
        val h = LockedHarness()
        try {
            val opA = h.startRunningA(profileId = "A", startId = 1, commandId = 100L)
            val dummyPolicy = TunPolicy(mtu = 1280, ipv6 = false, bypassLan = true, dns = listOf("1.1.1.1"), includeOnly = false, apps = emptyMap())
            val settings = AppSettings(selectedProfileId = "B", hy2ViaXray = false)
            val originalB = sampleVlessProfile("B", host = "b1.example.net", networkType = PingNetworkType.WIFI)
            val replacedB = sampleVlessProfile("B", host = "b2.example.net", networkType = PingNetworkType.WIFI)
            val digest = originalB.connectionConfigDigest(settings.hy2ViaXray)
            val expectation = AutomaticStartExpectation(
                expectedConfigDigest = digest,
                expectedNetworkType = PingNetworkType.WIFI,
                fromCurrentRun = true,
                expectedMeasuredAtMs = originalB.pingMeasurement?.measuredAtMs,
                hasNetworkExpectation = true,
            )

            var liveProfiles = listOf(originalB)
            var liveStamp = "stamp-1"
            var liveNetwork = PingNetworkType.WIFI

            val verifyBlock: suspend (String?, String?, AutomaticStartExpectation?) -> ServiceStartVerificationOutcome = { reqId, reqDigest, exp ->
                ServiceStartTargetCheck.verifyForAdmission(
                    profiles = liveProfiles,
                    settings = settings,
                    requestedProfileId = reqId,
                    expectedConfigDigest = reqDigest,
                    libraryStamp = liveStamp,
                    automaticExpectation = exp,
                    currentNetworkType = liveNetwork,
                    checkCurrentNetwork = exp?.hasNetworkExpectation == true,
                    resolveTunPolicy = { dummyPolicy },
                )
            }
            h.verifyHandler = verifyBlock
            h.reverifyHandler = { reqId, reqDigest, exp, _ -> verifyBlock(reqId, reqDigest, exp) }

            // Subcase 1: B replaced with different config (digest mismatch) while waiting on stateMutex
            val hold1 = h.holdStateMutex()
            h.diskCommand = VpnCommandRecord(isStop = false, id = 200L)
            h.admission.onStartIntent("B", digest, startId = 2, commandId = 200L, receivedNs = 200L, automaticExpectation = expectation)
            h.drainAll()

            liveProfiles = listOf(replacedB)
            liveStamp = "stamp-2"
            hold1.complete(Unit)
            h.drainAll()

            assertTrue("A must stay current when automatic B config changes on stateMutex", h.commands.isCurrent(opA))
            assertEquals(listOf("A"), h.startedRequests.map { it.profileId })
            assertEquals(0, h.activeTeardownCount)
            assertEquals(100L, h.diskCommand?.id)

            // Subcase 2: Stamp unchanged, but physical network changed WIFI -> CELLULAR on stateMutex
            liveProfiles = listOf(originalB)
            liveStamp = "stamp-1"
            liveNetwork = PingNetworkType.WIFI
            val hold2 = h.holdStateMutex()
            h.diskCommand = VpnCommandRecord(isStop = false, id = 300L)
            h.admission.onStartIntent("B", digest, startId = 3, commandId = 300L, receivedNs = 300L, automaticExpectation = expectation)
            h.drainAll()

            liveNetwork = PingNetworkType.CELLULAR
            hold2.complete(Unit)
            h.drainAll()

            assertTrue("A must stay current when automatic B network changes on stateMutex", h.commands.isCurrent(opA))
            assertEquals(listOf("A"), h.startedRequests.map { it.profileId })
            assertEquals(0, h.activeTeardownCount)
            assertEquals(100L, h.diskCommand?.id)
        } finally {
            h.close()
        }
    }

    @Test
    fun newStartCSupersedingBOnStateMutexStartsCExactlyOnceAndNeverStartsB() {
        val h = LockedHarness()
        try {
            h.startRunningA(profileId = "A", startId = 1, commandId = 100L)
            val hold = h.holdStateMutex()

            h.diskCommand = VpnCommandRecord(isStop = false, id = 200L)
            h.admission.onStartIntent("B", null, startId = 2, commandId = 200L, receivedNs = 200L)
            h.drainAll() // B waiting on stateMutex

            h.diskCommand = VpnCommandRecord(isStop = false, id = 300L)
            h.admission.onStartIntent("C", null, startId = 3, commandId = 300L, receivedNs = 300L)
            h.drainAll() // C cancels pending B and waits on stateMutex

            hold.complete(Unit)
            h.drainAll()

            assertEquals(listOf("A", "C"), h.startedRequests.map { it.profileId })
            assertEquals(1, h.activeTeardownCount)
            assertEquals("C", h.snapshot.profileId)
            assertEquals(VpnConnectionState.RUNNING, h.snapshot.state)
            assertFalse(h.ioSawNetworkLockHeld)
            assertFalse(h.ioSawCommandsLockHeld)
        } finally {
            h.close()
        }
    }

    @Test
    fun delayedStartCWrittenToDiskWhileBWaitsOnStateMutexDoesNotTearDownAAndStartsCExactlyOnce() {
        val h = LockedHarness()
        try {
            val opA = h.startRunningA(profileId = "A", startId = 1, commandId = 100L)
            val hold = h.holdStateMutex()

            h.diskCommand = VpnCommandRecord(isStop = false, id = 200L)
            h.admission.onStartIntent("B", null, startId = 2, commandId = 200L, receivedNs = 200L)
            h.drainAll() // B waiting on stateMutex

            // C written to vpn.command while ACTION_START(C) intent is delayed
            h.diskCommand = VpnCommandRecord(isStop = false, id = 300L)
            hold.complete(Unit)
            h.drainAll()

            assertTrue("A must stay intact until C intent arrives", h.commands.isCurrent(opA))
            assertEquals(listOf("A"), h.startedRequests.map { it.profileId })
            assertEquals(0, h.activeTeardownCount)

            // Delayed ACTION_START(C) arrives -> starts C exactly once
            h.admission.onStartIntent("C", null, startId = 3, commandId = 300L, receivedNs = 300L)
            h.drainAll()

            assertEquals(listOf("A", "C"), h.startedRequests.map { it.profileId })
            assertEquals(1, h.activeTeardownCount)
            assertEquals("C", h.snapshot.profileId)
        } finally {
            h.close()
        }
    }

    @Test
    fun fastPathReverifyRefreshesExcludeRejectsInvalidIncludeOrReadFailureAndSkipsDormantOff() {
        val h = LockedHarness()
        try {
            val opA = h.startRunningA(profileId = "A", startId = 1, commandId = 100L)
            val validB = sampleVlessProfile("B", host = "b1.example.net")

            // 1. Active INCLUDE: package removed while waiting on stateMutex (stamp unchanged) ->
            // B rejected before promote, A stays RUNNING and vpn.command reconciles back to A.
            val includeSettings = AppSettings(
                selectedProfileId = "B",
                hy2ViaXray = false,
                splitTunnelEnabled = true,
                splitTunnelMode = SplitTunnelMode.INCLUDE,
                allowedApps = setOf("com.browser.app"),
            )
            var uids = mapOf("com.browser.app" to 501)
            val stamp = "stamp-const"

            h.verifyHandler = { reqId, reqDigest, exp ->
                ServiceStartTargetCheck.verifyForAdmission(
                    profiles = listOf(validB),
                    settings = includeSettings,
                    requestedProfileId = reqId,
                    expectedConfigDigest = reqDigest,
                    libraryStamp = stamp,
                    automaticExpectation = exp,
                    resolveTunPolicy = { s -> TunPolicy.resolve(s, ownUid = 42) { uids[it] } },
                )
            }
            h.reverifyHandler = { _, _, _, initial ->
                ServiceStartTargetCheck.reverifyTunPolicy(checkNotNull(initial)) { s ->
                    TunPolicy.resolve(s, ownUid = 42) { uids[it] }
                }
            }

            val holdInclude = h.holdStateMutex()
            h.diskCommand = VpnCommandRecord(isStop = false, id = 200L)
            h.admission.onStartIntent("B", null, startId = 2, commandId = 200L, receivedNs = 200L)
            h.drainAll()

            // Remove the only allowed app without changing libraryStamp.
            uids = emptyMap()
            holdInclude.complete(Unit)
            h.drainAll()

            assertTrue("A must stay current when INCLUDE becomes empty during reverify", h.commands.isCurrent(opA))
            assertEquals(listOf("A"), h.startedRequests.map { it.profileId })
            assertEquals(0, h.activeTeardownCount)
            assertEquals(VpnConnectionState.RUNNING, h.snapshot.state)
            assertEquals(100L, h.diskCommand?.id)

            // 2. Active EXCLUDE: package installed while waiting on stateMutex (stamp unchanged) ->
            // fast-path reverify MUST refresh TunPolicy.apps so excluded UID is not routed into VPN.
            val excludeSettings = AppSettings(
                selectedProfileId = "B",
                hy2ViaXray = false,
                splitTunnelEnabled = true,
                splitTunnelMode = SplitTunnelMode.EXCLUDE,
                excludedApps = setOf("com.bank.app"),
            )
            var excludeUids = emptyMap<String, Int>()
            var failExcludeRead = false
            h.verifyHandler = { reqId, reqDigest, exp ->
                ServiceStartTargetCheck.verifyForAdmission(
                    profiles = listOf(validB),
                    settings = excludeSettings,
                    requestedProfileId = reqId,
                    expectedConfigDigest = reqDigest,
                    libraryStamp = stamp,
                    automaticExpectation = exp,
                    resolveTunPolicy = { s -> TunPolicy.resolve(s, ownUid = 42) { excludeUids[it] } },
                )
            }
            h.reverifyHandler = { _, _, _, initial ->
                ServiceStartTargetCheck.reverifyTunPolicy(checkNotNull(initial)) { s ->
                    if (failExcludeRead) throw SecurityException("pm unavailable")
                    TunPolicy.resolve(s, ownUid = 42) { excludeUids[it] }
                }
            }

            // 2a. PM read failure on EXCLUDE reverify preserves A and reconciles command file.
            val holdExcludeErr = h.holdStateMutex()
            h.diskCommand = VpnCommandRecord(isStop = false, id = 300L)
            h.admission.onStartIntent("B", null, startId = 3, commandId = 300L, receivedNs = 300L)
            h.drainAll()

            failExcludeRead = true
            holdExcludeErr.complete(Unit)
            h.drainAll()

            assertTrue("A must stay current when EXCLUDE reverify fails to read PM", h.commands.isCurrent(opA))
            assertEquals(listOf("A"), h.startedRequests.map { it.profileId })
            assertEquals(0, h.activeTeardownCount)
            assertEquals(100L, h.diskCommand?.id)

            // 2b. Package installed between checks -> B starts with refreshed excluded UID.
            failExcludeRead = false
            val holdExcludeInstall = h.holdStateMutex()
            h.diskCommand = VpnCommandRecord(isStop = false, id = 400L)
            h.admission.onStartIntent("B", null, startId = 4, commandId = 400L, receivedNs = 400L)
            h.drainAll()

            excludeUids = mapOf("com.bank.app" to 777)
            holdExcludeInstall.complete(Unit)
            h.drainAll()

            assertEquals(listOf("A", "B"), h.startedRequests.map { it.profileId })
            assertEquals(mapOf("com.bank.app" to 777), h.startedRequests.last().verifiedTarget?.tunPolicy?.apps)

            // 3. OFF with dormant empty INCLUDE -> never validates dormant INCLUDE and starts B cleanly.
            val offSettings = AppSettings(
                selectedProfileId = "B",
                hy2ViaXray = false,
                splitTunnelEnabled = false,
                splitTunnelMode = SplitTunnelMode.INCLUDE,
                allowedApps = emptySet(),
            )
            var offReverifyLookups = 0
            h.verifyHandler = { reqId, reqDigest, exp ->
                ServiceStartTargetCheck.verifyForAdmission(
                    profiles = listOf(validB),
                    settings = offSettings,
                    requestedProfileId = reqId,
                    expectedConfigDigest = reqDigest,
                    libraryStamp = stamp,
                    automaticExpectation = exp,
                    resolveTunPolicy = { s -> TunPolicy.resolve(s, ownUid = 42) { error("OFF must not query UID") } },
                )
            }
            h.reverifyHandler = { _, _, _, initial ->
                ServiceStartTargetCheck.reverifyTunPolicy(checkNotNull(initial)) {
                    offReverifyLookups++
                    error("OFF must not reverify dormant INCLUDE")
                }
            }
            h.diskCommand = VpnCommandRecord(isStop = false, id = 500L)
            h.admission.onStartIntent("B", null, startId = 5, commandId = 500L, receivedNs = 500L)
            h.drainAll()

            assertEquals(0, offReverifyLookups)
            assertEquals(listOf("A", "B", "B"), h.startedRequests.map { it.profileId })
            assertFalse(h.startedRequests.last().verifiedTarget!!.tunPolicy.includeOnly)
            assertTrue(h.startedRequests.last().verifiedTarget!!.tunPolicy.apps.isEmpty())
        } finally {
            h.close()
        }
    }

    @Test
    fun delayedStopDuringExcludeReverifyPreservesStopPriorityAndBlocksDirectRefreshWhileTrafficHeld() {
        val h = LockedHarness()
        try {
            val validA = sampleVlessProfile("A", host = "a.example.net")
            val validB = sampleVlessProfile("B", host = "b.example.net")
            val excludeSettings = AppSettings(
                selectedProfileId = "B",
                hy2ViaXray = false,
                splitTunnelEnabled = true,
                splitTunnelMode = SplitTunnelMode.EXCLUDE,
                excludedApps = setOf("com.bank.app"),
            )
            val uids = mapOf("com.bank.app" to 7001)
            val tunOwner = TunOwner<java.io.Closeable>()
            var establishCount = 0
            h.onStartApplied = { req ->
                val policy = req.verifiedTarget?.tunPolicy
                    ?: TunPolicy.resolve(AppSettings(), ownUid = 42) { null }
                tunOwner.acquire(policy, { true }) {
                    establishCount++
                    java.io.Closeable { }
                }
            }

            h.verifyHandler = { reqId, reqDigest, exp ->
                ServiceStartTargetCheck.verifyForAdmission(
                    profiles = listOf(validA, validB),
                    settings = AppSettings(selectedProfileId = "A"),
                    requestedProfileId = reqId,
                    expectedConfigDigest = reqDigest,
                    libraryStamp = "s0",
                    automaticExpectation = exp,
                    resolveTunPolicy = { s -> TunPolicy.resolve(s, ownUid = 42) { uids[it] } },
                )
            }
            h.startRunningA(profileId = "A", startId = 1, commandId = 100L)
            assertEquals(1, establishCount)
            val initialDigest = h.snapshot.appliedConfigDigest

            // Simulate active tunnel in trafficHeld state (socksPort=0, trafficHeld=true).
            h.snapshot = h.snapshot.copy(socksPort = 0, trafficHeld = true)
            val heldError = runCatching {
                SubscriptionRoute().fetch(
                    snapshot = h.snapshot,
                    livePid = h.pid,
                    auth = null,
                    startPending = false,
                    direct = { error("direct refresh must be blocked while trafficHeld") },
                    viaTunnel = { error("no socks while trafficHeld") },
                )
            }.exceptionOrNull()
            assertTrue(heldError is IllegalStateException)

            val reverifyEntered = CompletableDeferred<Unit>()
            val releaseReverify = CompletableDeferred<Unit>()
            h.verifyHandler = { reqId, reqDigest, exp ->
                ServiceStartTargetCheck.verifyForAdmission(
                    profiles = listOf(validA, validB),
                    settings = excludeSettings,
                    requestedProfileId = reqId,
                    expectedConfigDigest = reqDigest,
                    libraryStamp = "s1",
                    automaticExpectation = exp,
                    resolveTunPolicy = { s -> TunPolicy.resolve(s, ownUid = 42) { uids[it] } },
                )
            }
            h.reverifyHandler = { _, _, _, initial ->
                reverifyEntered.complete(Unit)
                releaseReverify.await()
                ServiceStartTargetCheck.reverifyTunPolicy(checkNotNull(initial)) { s ->
                    TunPolicy.resolve(s, ownUid = 42) { uids[it] }
                }
            }

            h.diskCommand = VpnCommandRecord(isStop = false, id = 200L)
            h.admission.onStartIntent("B", null, startId = 2, commandId = 200L, receivedNs = 200L)
            h.drainAll()
            assertTrue(reverifyEntered.isCompleted)

            // STOP is written to disk while B is blocked inside EXCLUDE UID reverify under stateMutex.
            h.diskCommand = VpnCommandRecord(isStop = true, id = 250L)
            releaseReverify.complete(Unit)
            h.drainAll()

            assertEquals(listOf("A"), h.startedRequests.map { it.profileId })
            assertEquals("No second establish may occur after STOP", 1, establishCount)
            assertEquals(initialDigest, h.publishedSnapshots.single().appliedConfigDigest)
            assertEquals(1, h.stopRuns.size)
            assertEquals("STOP_BEFORE_START", h.stopRuns.single().second)
            assertEquals(VpnConnectionState.STOPPED, h.snapshot.state)

            // Late ACTION_STOP(250) deduplicates cleanly.
            h.admission.onStopIntent(startId = 3, commandId = 250L)
            h.drainAll()
            assertEquals(1, h.stopRuns.size)
            assertFalse(h.ioSawNetworkLockHeld)
            assertFalse(h.ioSawCommandsLockHeld)
            assertFalse(h.reverifySawStateMutexUnlocked)
        } finally {
            h.close()
        }
    }

    @Test
    fun lastAllowedUidDisappearingDuringReverifyUnderTrafficHeldPreservesHeldBlockYieldsToStopAndNewStart() {
        val h = LockedHarness()
        try {
            val validA = sampleVlessProfile("A", host = "a.example.net")
            val validB = sampleVlessProfile("B", host = "b.example.net")
            val validC = sampleVlessProfile("C", host = "c.example.net")
            val includeSettings = AppSettings(
                selectedProfileId = "B",
                hy2ViaXray = false,
                splitTunnelEnabled = true,
                splitTunnelMode = SplitTunnelMode.INCLUDE,
                allowedApps = setOf("com.only.app"),
            )
            val excludeSettingsC = AppSettings(
                selectedProfileId = "C",
                hy2ViaXray = false,
                splitTunnelEnabled = true,
                splitTunnelMode = SplitTunnelMode.EXCLUDE,
                excludedApps = setOf("com.bank.app"),
            )
            val tunOwner = TunOwner<java.io.Closeable>()
            var establishCount = 0
            h.onStartApplied = { req ->
                val policy = req.verifiedTarget?.tunPolicy
                    ?: TunPolicy.resolve(AppSettings(), ownUid = 42) { null }
                tunOwner.acquire(policy, { true }) {
                    establishCount++
                    java.io.Closeable { }
                }
            }

            // 1. Start A, then place A in trafficHeld state.
            val opA = h.startRunningA(profileId = "A", startId = 1, commandId = 100L)
            assertEquals(1, establishCount)
            val digestA = h.snapshot.appliedConfigDigest
            h.snapshot = h.snapshot.copy(socksPort = 0, trafficHeld = true)

            var includeUids = mapOf("com.only.app" to 8100)
            var reverifyGate = CompletableDeferred<Unit>()
            var reverifyEntered = CompletableDeferred<Unit>()
            h.verifyHandler = { reqId, reqDigest, exp ->
                val s = if (reqId == "C") excludeSettingsC else includeSettings
                val map = if (reqId == "C") mapOf("com.bank.app" to 8200) else includeUids
                ServiceStartTargetCheck.verifyForAdmission(
                    profiles = listOf(validA, validB, validC),
                    settings = s,
                    requestedProfileId = reqId,
                    expectedConfigDigest = reqDigest,
                    libraryStamp = if (reqId == "C") "stamp-c" else "stamp-b",
                    automaticExpectation = exp,
                    resolveTunPolicy = { target -> TunPolicy.resolve(target, ownUid = 42) { map[it] } },
                )
            }
            h.reverifyHandler = { reqId, _, _, initial ->
                if (reqId == "B") {
                    reverifyEntered.complete(Unit)
                    reverifyGate.await()
                    ServiceStartTargetCheck.reverifyTunPolicy(checkNotNull(initial)) { target ->
                        TunPolicy.resolve(target, ownUid = 42) { includeUids[it] }
                    }
                } else {
                    ServiceStartTargetCheck.reverifyTunPolicy(checkNotNull(initial)) { target ->
                        TunPolicy.resolve(target, ownUid = 42) { mapOf("com.bank.app" to 8200)[it] }
                    }
                }
            }

            // Case A: last allowed UID disappears during reverify under trafficHeld -> B rejected,
            // A stays trafficHeld with direct refresh still blocked and no second establish.
            h.diskCommand = VpnCommandRecord(isStop = false, id = 200L)
            h.admission.onStartIntent("B", null, startId = 2, commandId = 200L, receivedNs = 200L)
            h.drainAll()
            assertTrue(reverifyEntered.isCompleted)

            includeUids = emptyMap()
            reverifyGate.complete(Unit)
            h.drainAll()

            assertTrue(h.commands.isCurrent(opA))
            assertEquals(listOf("A"), h.startedRequests.map { it.profileId })
            assertEquals(1, establishCount)
            assertEquals(digestA, h.snapshot.appliedConfigDigest)
            assertTrue(h.snapshot.trafficHeld)
            assertEquals(100L, h.diskCommand?.id)
            assertTrue(
                runCatching {
                    SubscriptionRoute().fetch(h.snapshot, h.pid, null, false, { error("direct") }, { error("tunnel") })
                }.exceptionOrNull() is IllegalStateException,
            )

            // Case B: New START(C) with valid EXCLUDE supersedes B blocked in INCLUDE reverify ->
            // C starts exactly once with fresh EXCLUDE digest, no double establish for B.
            includeUids = mapOf("com.only.app" to 8100)
            reverifyEntered = CompletableDeferred()
            reverifyGate = CompletableDeferred()
            h.diskCommand = VpnCommandRecord(isStop = false, id = 300L)
            h.admission.onStartIntent("B", null, startId = 3, commandId = 300L, receivedNs = 300L)
            h.drainAll()
            assertTrue(reverifyEntered.isCompleted)

            h.diskCommand = VpnCommandRecord(isStop = false, id = 350L)
            h.admission.onStartIntent("C", null, startId = 4, commandId = 350L, receivedNs = 350L)
            h.drainAll()

            includeUids = emptyMap()
            reverifyGate.complete(Unit)
            h.drainAll()

            val expectedDigestC = TunPolicy.resolve(excludeSettingsC, ownUid = 42) { mapOf("com.bank.app" to 8200)[it] }
                .appliedTunnelConfigDigest(excludeSettingsC.hy2ViaXray)
            assertEquals(listOf("A", "C"), h.startedRequests.map { it.profileId })
            assertEquals(2, establishCount)
            assertEquals("C", h.snapshot.profileId)
            assertEquals(expectedDigestC, h.snapshot.appliedConfigDigest)

            // Case C: STOP written during INCLUDE reverify where last UID also disappears ->
            // STOP priority wins over InvalidTunPolicy and tears down C.
            includeUids = mapOf("com.only.app" to 8100)
            reverifyEntered = CompletableDeferred()
            reverifyGate = CompletableDeferred()
            h.diskCommand = VpnCommandRecord(isStop = false, id = 400L)
            h.admission.onStartIntent("B", null, startId = 5, commandId = 400L, receivedNs = 400L)
            h.drainAll()
            assertTrue(reverifyEntered.isCompleted)

            includeUids = emptyMap()
            h.diskCommand = VpnCommandRecord(isStop = true, id = 450L)
            reverifyGate.complete(Unit)
            h.drainAll()

            assertEquals(listOf("A", "C"), h.startedRequests.map { it.profileId })
            assertEquals(2, establishCount)
            assertEquals(1, h.stopRuns.size)
            assertEquals("STOP_BEFORE_START", h.stopRuns.single().second)
            assertEquals(VpnConnectionState.STOPPED, h.snapshot.state)
        } finally {
            h.close()
        }
    }
}
