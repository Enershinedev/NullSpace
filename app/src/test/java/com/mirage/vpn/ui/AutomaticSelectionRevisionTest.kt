package com.mirage.vpn.ui

import com.mirage.vpn.core.PingRouteMonitor
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.LibraryFileStore
import com.mirage.vpn.data.PingMeasurement
import com.mirage.vpn.data.PingMethod
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.PingStatus
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.VpnCommandGate
import com.mirage.vpn.data.VpnCommandRecord
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnIpc
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.data.VpnStartDispatchResult
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.vpn.AutomaticCandidate
import com.mirage.vpn.vpn.AutomaticSelectOutcome
import com.mirage.vpn.vpn.AutomaticStartExpectation
import com.mirage.vpn.vpn.AutomaticStartVerification
import com.mirage.vpn.vpn.CandidateRejectionReason
import com.mirage.vpn.vpn.CandidateVerificationResult
import com.mirage.vpn.vpn.NetworkMeasurementBoundary
import com.mirage.vpn.vpn.ServiceCommandAdmission
import com.mirage.vpn.vpn.ServiceStartRequest
import com.mirage.vpn.vpn.ServiceStartTargetCheck
import com.mirage.vpn.vpn.ServiceStartVerificationOutcome
import com.mirage.vpn.vpn.StartTargetCheckResult
import com.mirage.vpn.vpn.TunPolicy
import com.mirage.vpn.vpn.TunnelCommands
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext

class AutomaticSelectionRevisionTest {

    private class ManualDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.addLast(block)
        }

        fun drain() {
            while (queue.isNotEmpty()) queue.removeFirst().run()
        }
    }

    private fun vlessProfile(
        id: String,
        latencyMs: Long = 25L,
        measuredAtMs: Long = System.currentTimeMillis() - 1_000L,
        network: PingNetworkType? = PingNetworkType.WIFI,
    ) = VpnProfile(
        id = id,
        name = "Server $id",
        protocol = ProfileProtocol.VLESS,
        address = "$id.example.net",
        port = 443,
        rawUri = "vless://11111111-1111-1111-1111-111111111111@$id.example.net:443#Server$id",
        configJson = """{"outbounds":[{"tag":"proxy","protocol":"vless","settings":{"vnext":[{"address":"$id.example.net","port":443,"users":[{"id":"11111111-1111-1111-1111-111111111111"}]}]}}]}""",
        latencyMs = latencyMs,
        pingStatus = PingStatus.REACHABLE,
        pingMeasurement = PingMeasurement(measuredAtMs, network, hy2ViaXray = false, method = PingMethod.URL_TEST),
    )

    @Test
    fun wifiAToBWhileWaitingForSettingsFileLockRejectsAndLeavesSelectionUnchanged() {
        val dir = Files.createTempDirectory("a07-lock-wait").toFile()
        try {
            val store = LibraryFileStore()
            val nowMs = System.currentTimeMillis()
            val profileA = vlessProfile("A", latencyMs = 80L, measuredAtMs = nowMs - 1_000L)
            val profileB = vlessProfile("B", latencyMs = 20L, measuredAtMs = nowMs - 1_000L)
            store.saveSettingsUnlocked(dir, dir, AppSettings(selectedProfileId = "A", hy2ViaXray = false))
            store.saveProfilesUnlocked(dir, dir, listOf(profileA, profileB))

            val active = AtomicReference(
                PingRouteMonitor.RawRouteState("wifi-a", PingNetworkType.WIFI, validated = true, networkHandle = 1001L),
            )
            val monitor = PingRouteMonitor(readActive = { active.get() })
            val initialBoundary = NetworkMeasurementBoundary.fromSnapshot(monitor.observe(), hy2ViaXray = false, nowMs = nowMs)
            val candidate = AutomaticCandidate(profileB, fromCurrentRun = true, boundary = initialBoundary)

            val lockHeld = CountDownLatch(1)
            val releaseLock = CountDownLatch(1)
            val holder = Thread {
                store.withFileLock(dir, dir, "settings") {
                    lockHeld.countDown()
                    releaseLock.await(5, TimeUnit.SECONDS)
                }
            }
            holder.start()
            assertTrue(lockHeld.await(5, TimeUnit.SECONDS))

            val outcomeRef = AtomicReference<AutomaticSelectOutcome?>(null)
            val writer = Thread {
                outcomeRef.set(
                    store.selectAutomaticProfile(
                        filesDir = dir,
                        noBackupDir = dir,
                        candidate = candidate,
                        readCurrentBoundary = {
                            NetworkMeasurementBoundary.fromSnapshot(monitor.observe(), hy2ViaXray = false, nowMs = nowMs)
                        },
                        canCommit = { true },
                    ),
                )
            }
            writer.start()
            Thread.sleep(60L)

            // Wi-Fi A -> Wi-Fi B while writer is blocked on the settings file lock
            monitor.onNetworkLost("wifi-a")
            active.set(PingRouteMonitor.RawRouteState("wifi-b", PingNetworkType.WIFI, validated = true, networkHandle = 2002L))
            monitor.onNetworkAvailable("wifi-b", networkHandle = 2002L)
            monitor.onCapabilitiesChanged("wifi-b", PingNetworkType.WIFI, validated = true, networkHandle = 2002L)

            releaseLock.countDown()
            holder.join(5_000L)
            writer.join(5_000L)

            assertEquals(
                AutomaticSelectOutcome.Rejected(CandidateRejectionReason.NETWORK_CHANGED),
                outcomeRef.get(),
            )
            assertEquals("A", store.readSettingsUnlocked(dir, dir, strict = true).selectedProfileId)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun wifiAToBAfterVerifyBeforeReplaceAbortsMoveAndLeavesSelectionUnchanged() {
        val dir = Files.createTempDirectory("a07-after-verify").toFile()
        try {
            val store = LibraryFileStore()
            val nowMs = System.currentTimeMillis()
            val profileA = vlessProfile("A", latencyMs = 80L, measuredAtMs = nowMs - 1_000L)
            val profileB = vlessProfile("B", latencyMs = 20L, measuredAtMs = nowMs - 1_000L)
            store.saveSettingsUnlocked(dir, dir, AppSettings(selectedProfileId = "A", hy2ViaXray = false))
            store.saveProfilesUnlocked(dir, dir, listOf(profileA, profileB))

            var active = PingRouteMonitor.RawRouteState("wifi-a", PingNetworkType.WIFI, validated = true, networkHandle = 1001L)
            val monitor = PingRouteMonitor(readActive = { active })
            val initialBoundary = NetworkMeasurementBoundary.fromSnapshot(monitor.observe(), hy2ViaXray = false, nowMs = nowMs)
            val candidate = AutomaticCandidate(profileB, fromCurrentRun = true, boundary = initialBoundary)

            val outcome = store.selectAutomaticProfile(
                filesDir = dir,
                noBackupDir = dir,
                candidate = candidate,
                readCurrentBoundary = {
                    NetworkMeasurementBoundary.fromSnapshot(monitor.observe(), hy2ViaXray = false, nowMs = nowMs)
                },
                canCommit = { true },
                beforeReplaceHook = {
                    // Network switches Wi-Fi A -> Wi-Fi B AFTER verifyForSelection, right before moveAtomic
                    monitor.onNetworkLost("wifi-a")
                    active = PingRouteMonitor.RawRouteState("wifi-b", PingNetworkType.WIFI, validated = true, networkHandle = 2002L)
                    monitor.onNetworkAvailable("wifi-b", networkHandle = 2002L)
                    monitor.onCapabilitiesChanged("wifi-b", PingNetworkType.WIFI, validated = true, networkHandle = 2002L)
                },
            )

            assertEquals(AutomaticSelectOutcome.Rejected(CandidateRejectionReason.NETWORK_CHANGED), outcome)
            assertEquals("A", store.readSettingsUnlocked(dir, dir, strict = true).selectedProfileId)
            assertFalse("Temporary file must be deleted on abort", File(dir, "settings.json.tmp").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun cancellationOnIoBeforeReplaceLeavesDiskAndUiUnchanged() = runBlocking {
        val dir = Files.createTempDirectory("a07-cancel-io").toFile()
        val main = ManualDispatcher()
        val io = ManualDispatcher()
        val scope = CoroutineScope(SupervisorJob() + main)
        try {
            val store = LibraryFileStore()
            val nowMs = System.currentTimeMillis()
            val profileA = vlessProfile("A", latencyMs = 80L, measuredAtMs = nowMs - 1_000L)
            val profileB = vlessProfile("B", latencyMs = 20L, measuredAtMs = nowMs - 1_000L)
            store.saveSettingsUnlocked(dir, dir, AppSettings(selectedProfileId = "A", hy2ViaXray = false))
            store.saveProfilesUnlocked(dir, dir, listOf(profileA, profileB))

            val active = PingRouteMonitor.RawRouteState("wifi-a", PingNetworkType.WIFI, validated = true, networkHandle = 1001L)
            val monitor = PingRouteMonitor(readActive = { active })
            val boundary = NetworkMeasurementBoundary.fromSnapshot(monitor.observe(), hy2ViaXray = false, nowMs = nowMs)
            val candidate = AutomaticCandidate(profileB, fromCurrentRun = true, boundary = boundary)

            val writes = Mutex()
            val settingsEdits = SettingsEdits().apply { confirm(AppSettings(selectedProfileId = "A", hy2ViaXray = false)) }
            val automatic = AutomaticConnection()
            val gen = automatic.begin(VpnConnectionState.RUNNING, stopId = 0L)
            var commitJob: Job? = null

            val persister = AutomaticSelectionPersister(
                writes = writes,
                settingsEdits = settingsEdits,
                automaticConnection = automatic,
                ioDispatcher = io,
                isStillCurrentOnMain = { automatic.isCurrent(it) },
                isStillCurrentOnIo = { automatic.isCurrentThreadSafe(it, 0L) },
                readCurrentBoundaryOnMain = { boundary },
                persistOnIo = { _, _, _ -> AutomaticSelectOutcome.Cancelled },
                persistOnIoWithLiveBoundary = { cand, readBoundary, canCommit, onCommitted ->
                    store.selectAutomaticProfile(
                        filesDir = dir,
                        noBackupDir = dir,
                        candidate = cand,
                        readCurrentBoundary = readBoundary,
                        canCommit = canCommit,
                        onCommittedOnDisk = onCommitted,
                        beforeReplaceHook = {
                            // Coroutine cancelled on IO right before file replace
                            commitJob?.cancel()
                        },
                    )
                },
                onMessage = {},
                onFailure = {},
            )

            commitJob = scope.launch {
                persister.commitAndPublish(gen, candidate) {
                    NetworkMeasurementBoundary.fromSnapshot(monitor.observe(), hy2ViaXray = false, nowMs = nowMs)
                }
            }
            var guard = 0
            while (guard++ < 32) {
                main.drain()
                io.drain()
            }

            assertEquals("A", store.readSettingsUnlocked(dir, dir, strict = true).selectedProfileId)
            assertEquals("A", settingsEdits.confirmed.selectedProfileId)
            assertEquals("A", settingsEdits.value.selectedProfileId)
            assertNull(automatic.pending)
            assertTrue(writes.tryLock())
            writes.unlock()
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun wifiAToBAfterCommitDispatchBeforeIoDispatchRejectsStaleStartAndNeverDegradesToManual() {
        val tempDir = Files.createTempDirectory("a07-dispatch-race").toFile()
        val commandFile = File(tempDir, "vpn.command")
        val main = ManualDispatcher()
        val io = ManualDispatcher()
        val scope = CoroutineScope(SupervisorJob() + main)
        try {
            var clockNs = 1_000L
            val gate = VpnCommandGate { clockNs.also { clockNs += 10L } }
            val nowMs = System.currentTimeMillis()
            val profileB = vlessProfile("B", latencyMs = 20L, measuredAtMs = nowMs - 1_000L)
            val digest = profileB.connectionConfigDigest(hy2ViaXray = false)
            val settings = AppSettings(selectedProfileId = "B", hy2ViaXray = false)

            var active = PingRouteMonitor.RawRouteState("wifi-a", PingNetworkType.WIFI, validated = true, networkHandle = 1001L)
            val monitor = PingRouteMonitor(readActive = { active })
            val automatic = AutomaticConnection()
            val gen = automatic.begin(VpnConnectionState.RUNNING, stopId = 0L)
            assertTrue(automatic.attachRouteTracker(gen, monitor, AutoCloseable {}))
            val initialBoundary = NetworkMeasurementBoundary.fromSnapshot(monitor.observe(), hy2ViaXray = false, nowMs = nowMs)
            val candidate = AutomaticCandidate(profileB, fromCurrentRun = true, boundary = initialBoundary)
            val expectation = AutomaticStartExpectation.fromCandidate(candidate, digest, selectionGeneration = gen)
            assertTrue(automatic.publish(gen, "B", digest, candidate, expectation))
            val request = checkNotNull(automatic.pending)
            assertTrue(automatic.claim(request))

            val dispatchedExpectations = mutableListOf<AutomaticStartExpectation?>()
            var receivedImmutableAuto: AutomaticConnection.Request? = null

            val coordinator = VpnStartCoordinator(
                scope = scope,
                ioDispatcher = io,
                captureStopStamp = gate::captureStartStamp,
                isStopStampCurrent = gate::isStampCurrentInMemory,
                subscribeStop = gate::addStopListener,
                currentVpnState = { VpnConnectionState.RUNNING },
                cancelAutoSelection = { automatic.cancel() },
                currentAutomaticStart = { automatic.claimed },
                finishAutomaticStart = { automatic.finishStart(it) },
                awaitSaved = { true },
                validateTunPolicy = { Result.success(Unit) },
                hasNotificationPermission = { true },
                needsVpnPrepare = { false },
                launchNotificationPermission = {},
                launchVpnPermission = {},
                dispatchStart = { _, _, _, _ -> error("dispatchStartWithAutomatic must be used") },
                dispatchStartWithAutomatic = { _, stamp, autoReq, canCommit ->
                    receivedImmutableAuto = autoReq
                    gate.dispatchStart(
                        stamp = stamp,
                        canCommit = canCommit,
                        readCommand = { commandFile.takeIf { it.exists() }?.readText() },
                        writeCommand = { commandFile.writeText(it) },
                        deleteCommand = { commandFile.delete() },
                        sendStart = {
                            dispatchedExpectations += autoReq?.expectation
                        },
                    )
                },
                verifyAutomaticCandidate = { req ->
                    val obs = automatic.currentRouteObserver(req.generation)
                        ?: return@VpnStartCoordinator CandidateVerificationResult.Rejected(CandidateRejectionReason.NETWORK_CHANGED)
                    val cur = NetworkMeasurementBoundary.fromSnapshot(obs.observe(), hy2ViaXray = false, nowMs = nowMs)
                    AutomaticStartVerification.verifyForSelection(listOf(profileB), settings, req.candidate!!, cur)
                },
                isAutomaticCurrentForCommit = { req ->
                    if (!automatic.isClaimedCurrentThreadSafe(req, 0L)) return@VpnStartCoordinator false
                    val obs = automatic.currentRouteObserverThreadSafe(req.generation, 0L)
                        ?: return@VpnStartCoordinator false
                    val cur = NetworkMeasurementBoundary.fromSnapshot(obs.observe(), hy2ViaXray = false, nowMs = nowMs)
                    cur.isSameRouteAs(req.candidate!!.boundary)
                },
            )

            // Main runs prepare -> commitDispatch and queues IO dispatch
            coordinator.start("B", automatic = request)
            main.drain()

            // Before IO runs, network switches Wi-Fi A -> Wi-Fi B
            monitor.onNetworkLost("wifi-a")
            active = PingRouteMonitor.RawRouteState("wifi-b", PingNetworkType.WIFI, validated = true, networkHandle = 2002L)
            monitor.onNetworkAvailable("wifi-b", networkHandle = 2002L)
            monitor.onCapabilitiesChanged("wifi-b", PingNetworkType.WIFI, validated = true, networkHandle = 2002L)

            io.drain()
            main.drain()

            assertNotNull("Immutable automatic claim must be passed to IO", receivedImmutableAuto)
            assertEquals(gen, receivedImmutableAuto?.expectation?.selectionGeneration)
            assertEquals(1001L, receivedImmutableAuto?.expectation?.expectedNetworkHandle)
            assertTrue("Stale START after network change before dispatch must be rejected", dispatchedExpectations.isEmpty())
            assertFalse("vpn.command must not be written for rejected START", commandFile.exists())

            coordinator.close()
        } finally {
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun ipcPreservesGenerationAndNetworkRevisionAndNeverTurnsRevokedAutoIntoManual() {
        val nowMs = System.currentTimeMillis()
        val profileB = vlessProfile("B", latencyMs = 20L, measuredAtMs = nowMs - 1_000L)
        val digest = profileB.connectionConfigDigest(hy2ViaXray = false)
        val settings = AppSettings(selectedProfileId = "B", hy2ViaXray = false)

        val expectation = AutomaticStartExpectation(
            expectedConfigDigest = digest,
            expectedNetworkType = PingNetworkType.WIFI,
            fromCurrentRun = true,
            expectedMeasuredAtMs = profileB.pingMeasurement?.measuredAtMs,
            expectedMethod = PingMethod.URL_TEST,
            hasNetworkExpectation = true,
            selectionGeneration = 7L,
            expectedNetworkRevision = 0L,
            expectedNetworkHandle = 1001L,
        )

        // 1. Round-trip preserves selectionGeneration, revision=0L, and networkHandle
        val encoded = checkNotNull(
            VpnIpc.toAutomaticStartFields(
                expectedConfigDigest = digest,
                automaticExpectation = expectation,
                isAutomaticStart = true,
            ),
        )
        val decoded = checkNotNull(VpnIpc.parseAutomaticExpectationFields(encoded))
        assertEquals(expectation, decoded)

        // 2. Revoked/incomplete auto marker (isAutoStart=true, missing digest) NEVER becomes manual
        val brokenAuto = checkNotNull(
            VpnIpc.toAutomaticStartFields(
                expectedConfigDigest = null,
                automaticExpectation = null,
                isAutomaticStart = true,
            ),
        )
        val parsedBroken = checkNotNull(VpnIpc.parseAutomaticExpectationFields(brokenAuto))
        val targetCheck = ServiceStartTargetCheck.verifyTarget(
            profiles = listOf(profileB),
            settings = settings,
            requestedProfileId = "B",
            expectedConfigDigest = null,
            automaticExpectation = parsedBroken,
            currentNetworkType = PingNetworkType.WIFI,
            currentNetworkHandle = 1001L,
            checkCurrentNetwork = true,
            nowMs = nowMs,
        )
        assertTrue(
            "Revoked auto intent must be rejected as automatic, never accepted as manual",
            targetCheck is StartTargetCheckResult.RejectedAutomatic,
        )
    }

    @Test
    fun serviceRejectsStaleAutoStartOnWifiAToBHandleMismatchEvenWithSameWifiType() = runBlocking {
        val main = ManualDispatcher()
        val io = ManualDispatcher()
        val scope = CoroutineScope(SupervisorJob() + main)
        try {
            val nowMs = System.currentTimeMillis()
            val profileA = vlessProfile("A", latencyMs = 80L, measuredAtMs = nowMs - 1_000L)
            val profileB = vlessProfile("B", latencyMs = 20L, measuredAtMs = nowMs - 1_000L)
            val digestB = profileB.connectionConfigDigest(hy2ViaXray = false)
            val settings = AppSettings(selectedProfileId = "B", hy2ViaXray = false)
            val dummyPolicy = TunPolicy(mtu = 1280, ipv6 = false, bypassLan = true, dns = listOf("1.1.1.1"), includeOnly = false, apps = emptyMap())

            val expectation = AutomaticStartExpectation(
                expectedConfigDigest = digestB,
                expectedNetworkType = PingNetworkType.WIFI,
                fromCurrentRun = true,
                expectedMeasuredAtMs = profileB.pingMeasurement?.measuredAtMs,
                hasNetworkExpectation = true,
                selectionGeneration = 3L,
                expectedNetworkRevision = 1L,
                expectedNetworkHandle = 1001L,
            )

            var liveNetworkHandle = 1001L
            var diskCmd: VpnCommandRecord? = VpnCommandRecord(isStop = false, id = 100L)
            val started = mutableListOf<ServiceStartRequest>()
            val rejectedOutcomes = mutableListOf<ServiceStartVerificationOutcome>()
            val stateMutex = Mutex()
            val commands = TunnelCommands(scope)
            var snapshot = VpnStatusSnapshot(
                state = VpnConnectionState.RUNNING,
                profileId = "A",
                operationId = 1L,
                commandId = 100L,
            )

            val verifyBlock: suspend (String?, String?, AutomaticStartExpectation?) -> ServiceStartVerificationOutcome = { reqId, reqDigest, exp ->
                ServiceStartTargetCheck.verifyForAdmission(
                    profiles = listOf(profileA, profileB),
                    settings = settings,
                    requestedProfileId = reqId,
                    expectedConfigDigest = reqDigest,
                    libraryStamp = "stamp-1",
                    automaticExpectation = exp,
                    currentNetworkType = PingNetworkType.WIFI,
                    currentNetworkHandle = liveNetworkHandle,
                    checkCurrentNetwork = exp?.hasNetworkExpectation == true,
                    nowMs = nowMs,
                    resolveTunPolicy = { dummyPolicy },
                )
            }

            val admission = ServiceCommandAdmission(
                commands = commands,
                ioDispatcher = io,
                myPid = { 42 },
                currentSnapshot = { snapshot },
                hasActiveTunnel = { snapshot.state != VpnConnectionState.STOPPED },
                readLatestCommand = { Result.success(diskCmd) },
                verifyTarget = { _, _ -> error("Expected expectation verifier") },
                verifyTargetWithExpectation = verifyBlock,
                reverifyBeforePromoteWithExpectation = { reqId, reqDigest, exp, _ -> verifyBlock(reqId, reqDigest, exp) },
                reconcileRejectedStart = { rejectedId, activeId ->
                    if (diskCmd?.isStop == false && diskCmd?.id == rejectedId) {
                        diskCmd = activeId?.let { VpnCommandRecord(isStop = false, id = it) }
                    }
                },
                promoteToForeground = {},
                stopForegroundRemove = {},
                stopSelfResult = { true },
                publishIdleError = { _, _ -> },
                onStartAccepted = { _, _ -> },
                runStart = { opId, req ->
                    started += req
                    snapshot = snapshot.copy(profileId = req.profileId, operationId = opId, commandId = req.acceptedCommandId ?: 0L)
                },
                onStopAccepted = {},
                runStop = { _, _, _ -> },
                onVerificationRejected = { outcome, _ -> rejectedOutcomes += outcome },
                withTunnelLock = { block -> stateMutex.withLock { block() } },
            )

            // Hold stateMutex while B passes initial verify on Wi-Fi A (handle 1001)
            val holdLock = CompletableDeferred<Unit>()
            scope.launch { stateMutex.withLock { holdLock.await() } }
            main.drain()

            diskCmd = VpnCommandRecord(isStop = false, id = 200L)
            admission.onStartIntent("B", digestB, startId = 2, commandId = 200L, receivedNs = 200L, automaticExpectation = expectation)
            var guard = 0
            while (guard++ < 16) {
                main.drain()
                io.drain()
            }

            // Network switches Wi-Fi A (1001) -> Wi-Fi B (2002) while waiting for stateMutex
            liveNetworkHandle = 2002L
            holdLock.complete(Unit)
            guard = 0
            while (guard++ < 32) {
                main.drain()
                io.drain()
            }

            assertTrue("Stale automatic START on Wi-Fi B must NOT start", started.isEmpty())
            assertEquals(
                listOf(ServiceStartVerificationOutcome.RejectedAutomatic(CandidateRejectionReason.NETWORK_CHANGED)),
                rejectedOutcomes,
            )
            assertEquals(100L, diskCmd?.id)
            commands.close()
        } finally {
            scope.cancel()
        }
    }
}
