package com.mirage.vpn.vpn

import com.mirage.vpn.data.AdaptiveLibrarySnapshot
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.ConnectionHealth
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.SplitTunnelMode
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnCommandRecord
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.parser.SubscriptionParser
import com.mirage.vpn.vpn.adaptive.AdaptiveRuntime
import com.mirage.vpn.vpn.adaptive.AdaptiveSession
import com.mirage.vpn.vpn.adaptive.HeldReason
import com.mirage.vpn.vpn.adaptive.RecoveryOwnerGate
import com.mirage.vpn.vpn.adaptive.RecoveryOwnerKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class AlertReconnectAdmissionTest {

    private val testPid = 4242

    private fun validProfile(id: String, host: String, groupId: String = "g1"): VpnProfile {
        val uri = "vless://11111111-1111-1111-1111-111111111111@$host:443?encryption=none&security=tls&type=tcp&sni=$host#$id"
        return SubscriptionParser.parse(uri).single().copy(
            id = id,
            subscriptionId = groupId,
        )
    }

    private fun brokenProfile(id: String): VpnProfile = validProfile(id, "broken.example.org").copy(
        rawUri = "vless://not-a-valid-uri",
        configJson = "{not-valid-json",
        address = "",
        port = 0,
    )

    private fun defaultTunPolicy(settings: AppSettings): TunPolicy = TunPolicy(
        mtu = settings.mtu,
        ipv6 = settings.ipv6Enabled,
        bypassLan = settings.bypassLan,
        dns = listOf("1.1.1.1"),
        includeOnly = TunPolicy.effectiveMode(settings) == EffectiveSplitTunnelMode.INCLUDE,
        apps = emptyMap(),
    )

    private class Harness(
        val scope: CoroutineScope,
        initialProfiles: List<VpnProfile>,
        initialSettings: AppSettings,
        initialStamp: String = "stamp-1",
        initialCommandId: Long = 100L,
        initialDiskCommand: VpnCommandRecord? = VpnCommandRecord(isStop = false, id = 100L),
    ) {
        val commands = TunnelCommands(scope)
        val stateMutex = Mutex()
        val adaptiveSession = AdaptiveSession()
        val recoveryOwner = RecoveryOwnerGate(adaptiveSession)

        @Volatile var activeSessionId: String? = "sid-a"
        @Volatile var currentSnapshot: VpnStatusSnapshot = VpnStatusSnapshot(
            state = VpnConnectionState.STOPPED,
            servicePid = 4242,
        )
        @Volatile var profiles: List<VpnProfile> = initialProfiles
        @Volatile var settings: AppSettings = initialSettings
        @Volatile var libraryStamp: String? = initialStamp
        @Volatile var diskCommandResult: Result<VpnCommandRecord?> = Result.success(initialDiskCommand)
        @Volatile var libraryReadOverride: (suspend () -> Result<AdaptiveLibrarySnapshot>)? = null
        @Volatile var stampReadOverride: (suspend () -> Result<String?>)? = null
        @Volatile var tunPolicyResolver: (AppSettings) -> TunPolicy = { s ->
            TunPolicy(
                mtu = s.mtu,
                ipv6 = s.ipv6Enabled,
                bypassLan = s.bypassLan,
                dns = listOf("1.1.1.1"),
                includeOnly = TunPolicy.effectiveMode(s) == EffectiveSplitTunnelMode.INCLUDE,
                apps = emptyMap(),
            )
        }
        @Volatile var connectHook: (suspend (Long, VerifiedStartTarget) -> Unit)? = null
        @Volatile var outageTriedIds: Set<String> = emptySet()
        @Volatile var qualityScorerOverride: ServerQualityScorer? = null
        val startedPolicies = mutableListOf<TunPolicy>()

        val acceptedCount = AtomicInteger(0)
        val startedTargets = mutableListOf<Triple<Long, String, Set<String>>>()
        val emptyLibraryCount = AtomicInteger(0)
        val rejectedTargets = mutableListOf<Pair<String, ServiceStartVerificationOutcome>>()
        val exhaustedCount = AtomicInteger(0)
        val libraryReadErrors = AtomicInteger(0)
        val commandReadErrors = AtomicInteger(0)
        val heldJobCancelled = CompletableDeferred<Unit>()
        var heldJob: Job? = null
        var monitorJob: Job? = null

        var opIdInHeld: Long = 0L
        var initialSessionEpoch: Long = 0L

        fun enterHeldOnProfile(profile: VpnProfile, commandId: Long = 100L, sessionId: String = "sid-a") {
            val key = AdaptiveRuntime.buildActiveCandidateKey(profile, settings)
            adaptiveSession.startManualSession(
                rootProfileId = profile.id,
                rootGroupId = profile.subscriptionId,
                activeProfileId = profile.id,
                activeKey = key,
                settings = settings,
                linkUsable = true,
                linkValidated = false,
                linkEpoch = 1L,
                linkStableAtElapsedMs = 0L,
                nowElapsedMs = 1_000L,
            )
            initialSessionEpoch = adaptiveSession.sessionEpoch
            val heldState = adaptiveSession.markSwitchFailed(
                expectedSessionEpoch = initialSessionEpoch,
                tunAlive = true,
                cleanupConfirmed = true,
                failedKey = key,
                nowElapsedMs = 2_000L,
            )
            assertNotNull(heldState)
            assertTrue(heldState!!.held)
            assertTrue(heldState.trafficHeld)
            assertEquals(AdaptivePhase.HELD, heldState.phase)

            var capturedOp = 0L
            val ready = CompletableDeferred<Unit>()
            assertTrue(
                commands.submit(commandId = commandId) { op ->
                    capturedOp = op
                    activeSessionId = sessionId
                    currentSnapshot = VpnStatusSnapshot(
                        state = VpnConnectionState.RUNNING,
                        profileId = profile.id,
                        profileName = profile.name,
                        health = ConnectionHealth.LOCAL_ERROR,
                        adaptiveActive = true,
                        adaptivePhase = AdaptivePhase.HELD,
                        trafficHeld = true,
                        socksPort = 0,
                        operationId = op,
                        commandId = commandId,
                        servicePid = 4242,
                    )
                    recoveryOwner.claim(
                        kind = RecoveryOwnerKind.HELD_SEARCH,
                        operationId = op,
                        transferAdaptiveEpoch = true,
                        expectedSessionEpoch = initialSessionEpoch,
                    ) {
                        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                            try {
                                awaitCancellation()
                            } finally {
                                heldJobCancelled.complete(Unit)
                            }
                        }.also { heldJob = it }
                    }
                    ready.complete(Unit)
                    awaitCancellation()
                },
            )
            runBlocking { ready.await() }
            opIdInHeld = capturedOp
        }

        fun createAdmission(onConnectFinished: CompletableDeferred<VpnStatusSnapshot>? = null): AlertCommandAdmission =
            AlertCommandAdmission(
                commands = commands,
                scope = scope,
                ioDispatcher = Dispatchers.Default,
                myPid = { 4242 },
                currentSnapshot = { currentSnapshot },
                activeSessionId = { activeSessionId },
                readLatestCommand = { diskCommandResult },
                readLibraryWithStamp = {
                    libraryReadOverride?.invoke() ?: Result.success(
                        AdaptiveLibrarySnapshot(
                            subscriptions = listOf(SubscriptionGroup("g1", "Main")),
                            profiles = profiles,
                            settings = settings,
                            stamp = libraryStamp,
                        ),
                    )
                },
                readLibraryStamp = {
                    stampReadOverride?.invoke() ?: Result.success(libraryStamp)
                },
                resolveTunPolicy = { s -> tunPolicyResolver(s) },
                currentPingNetworkType = { PingNetworkType.WIFI },
                withTunnelLock = { block -> stateMutex.withLock { block() } },
                onAlertStartAccepted = {
                    acceptedCount.incrementAndGet()
                    // Mirrors CoreVpnService.onStartCommandAccepted(commandId = null, resetExternalSession = true)
                    adaptiveSession.terminate()
                    activeSessionId = null
                    recoveryOwner.release()
                    heldJob?.cancel()
                    heldJob = null
                    monitorJob?.cancel()
                    monitorJob = null
                },
                runAlertStart = { opId, _, target, failoverTriedIds ->
                    synchronized(startedTargets) {
                        startedTargets += Triple(opId, target.profile.id, failoverTriedIds)
                        startedPolicies += target.tunPolicy
                    }
                    connectHook?.invoke(opId, target)
                    if (!commands.isCurrent(opId)) return@AlertCommandAdmission
                    // Mirrors connectLocked for USER_MANUAL after session reset
                    val newSid = "sid-new-$opId"
                    commands.commit(opId) {
                        activeSessionId = newSid
                    }
                    if (target.settings.adaptiveRecovery) {
                        adaptiveSession.startManualSession(
                            rootProfileId = target.profile.id,
                            rootGroupId = target.profile.subscriptionId,
                            activeProfileId = target.profile.id,
                            activeKey = AdaptiveRuntime.buildActiveCandidateKey(target.profile, target.settings),
                            settings = target.settings,
                            linkUsable = true,
                            linkValidated = true,
                            linkEpoch = 2L,
                            linkStableAtElapsedMs = 0L,
                            nowElapsedMs = 5_000L,
                        )
                    } else if (adaptiveSession.isSessionAdaptive) {
                        adaptiveSession.terminate()
                    }
                    val workingPort = 10808
                    val st = adaptiveSession.state
                    val adaptiveActive = adaptiveSession.isSessionAdaptive
                    val effectiveTrafficHeld = adaptiveActive && st.trafficHeld && workingPort == 0
                    val effectivePhase = if (workingPort > 0 && st.phase == AdaptivePhase.HELD) {
                        AdaptivePhase.WATCH
                    } else {
                        st.phase
                    }
                    val published = VpnStatusSnapshot(
                        state = VpnConnectionState.RUNNING,
                        profileId = target.profile.id,
                        profileName = target.profile.name,
                        health = ConnectionHealth.CHECKING,
                        adaptiveActive = adaptiveActive,
                        adaptivePhase = effectivePhase,
                        trafficHeld = effectiveTrafficHeld,
                        socksPort = workingPort,
                        operationId = opId,
                        commandId = currentSnapshot.commandId,
                        servicePid = 4242,
                    )
                    commands.commit(opId) {
                        currentSnapshot = published
                        val expectedEpoch = if (adaptiveActive) adaptiveSession.sessionEpoch else null
                        recoveryOwner.claim(
                            kind = RecoveryOwnerKind.MONITOR,
                            operationId = opId,
                            transferAdaptiveEpoch = adaptiveActive,
                            expectedSessionEpoch = expectedEpoch,
                        ) {
                            scope.launch { awaitCancellation() }.also { monitorJob = it }
                        }
                    }
                    onConnectFinished?.complete(published)
                },
                onSwitchExhausted = { exhaustedCount.incrementAndGet() },
                onLibraryReadError = { _, _ -> libraryReadErrors.incrementAndGet() },
                onCommandReadError = { _, _ -> commandReadErrors.incrementAndGet() },
                onEmptyLibrary = { emptyLibraryCount.incrementAndGet() },
                onTargetRejected = { action, outcome ->
                    synchronized(rejectedTargets) { rejectedTargets += action to outcome }
                },
                currentOutageTriedIds = { outageTriedIds },
                loadQualityScorer = { qualityScorerOverride },
            )
    }

    @Test
    fun deleteAInHeld_reconnectClosesOldSessionWithoutStartId_resetsRootAndHeld_andRejectsStaleNotification() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val pA = validProfile("A", "node-a.example.org")
                val pB = validProfile("B", "node-b.example.org")
                val settings = AppSettings(selectedProfileId = "A", adaptiveRecovery = true, autoFailoverEnabled = true)
                val harness = Harness(scope, listOf(pA, pB), settings)
                harness.enterHeldOnProfile(pA)

                // Delete profile A while VPN is in HELD on A; B remains.
                harness.profiles = listOf(pB)
                harness.settings = settings.copy(selectedProfileId = "B")
                harness.libraryStamp = "stamp-after-delete-a"

                val connected = CompletableDeferred<VpnStatusSnapshot>()
                val admission = harness.createAdmission(connected)

                // Tap RECONNECT from notification (no startId, carries sid-a).
                assertTrue(admission.onAlertReconnect("sid-a"))
                val finalSnapshot = withTimeout(5_000L) { connected.await() }
                withTimeout(5_000L) { harness.heldJobCancelled.await() }

                // Old session closed, new manual epoch started on B, zero stale held with working port.
                assertEquals(1, harness.acceptedCount.get())
                assertEquals("B", finalSnapshot.profileId)
                assertTrue(finalSnapshot.socksPort > 0)
                assertFalse("Working port must never report trafficHeld=true", finalSnapshot.trafficHeld)
                assertEquals(AdaptivePhase.WATCH, finalSnapshot.adaptivePhase)

                assertTrue(harness.adaptiveSession.sessionEpoch > harness.initialSessionEpoch)
                assertEquals("B", harness.adaptiveSession.state.rootProfileId)
                assertEquals("B", harness.adaptiveSession.state.activeProfileId)
                assertFalse(harness.adaptiveSession.state.held)
                assertFalse(harness.adaptiveSession.state.trafficHeld)
                assertEquals(RecoveryOwnerKind.MONITOR, harness.recoveryOwner.kind)
                assertEquals(finalSnapshot.operationId, harness.recoveryOwner.operationId)
                assertNotEquals("sid-a", harness.activeSessionId)

                // Repeat old notification with stale sid-a -> MUST be rejected immediately, epoch unchanged.
                val epochAfterB = harness.adaptiveSession.sessionEpoch
                assertFalse(admission.onAlertReconnect("sid-a"))
                assertEquals(1, harness.acceptedCount.get())
                assertEquals(epochAfterB, harness.adaptiveSession.sessionEpoch)
                assertEquals("B", harness.adaptiveSession.state.rootProfileId)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun concurrentDuplicateOldNotifications_onlyOneRequestCreatesNewEpoch() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val pA = validProfile("A", "node-a.example.org")
            val pB = validProfile("B", "node-b.example.org")
            val settings = AppSettings(selectedProfileId = "B", adaptiveRecovery = true, autoFailoverEnabled = true)
            val harness = Harness(scope, listOf(pA, pB), settings)
            harness.enterHeldOnProfile(pA)
            harness.profiles = listOf(pB)

            // Hold both requests in library read so both pass onReceive with the same sid-a and opIdInHeld.
            val bothEnteredRead = CompletableDeferred<Unit>()
            val releaseReads = CompletableDeferred<Unit>()
            val readers = AtomicInteger(0)
            harness.libraryReadOverride = {
                if (readers.incrementAndGet() == 2) bothEnteredRead.complete(Unit)
                releaseReads.await()
                Result.success(
                    AdaptiveLibrarySnapshot(
                        subscriptions = listOf(SubscriptionGroup("g1", "Main")),
                        profiles = listOf(pB),
                        settings = settings,
                        stamp = "stamp-dup",
                    ),
                )
            }

            val connected = CompletableDeferred<VpnStatusSnapshot>()
            val admission = harness.createAdmission(connected)
            assertTrue(admission.onAlertReconnect("sid-a"))
            assertTrue(admission.onAlertReconnect("sid-a"))

            withTimeout(5_000L) { bothEnteredRead.await() }
            releaseReads.complete(Unit)
            val finalSnapshot = withTimeout(5_000L) { connected.await() }

            // Wait briefly under stateMutex so the losing coroutine has finished exiting.
            harness.stateMutex.withLock { }

            assertEquals(1, harness.acceptedCount.get())
            assertEquals(1, harness.startedTargets.size)
            assertEquals("B", finalSnapshot.profileId)
            assertFalse(finalSnapshot.trafficHeld)
            assertTrue(finalSnapshot.socksPort > 0)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun stopDuringAlertReconnectVerification_preventsNewEpochAndLeavesSessionStopped() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val pA = validProfile("A", "node-a.example.org")
            val pB = validProfile("B", "node-b.example.org")
            val settings = AppSettings(selectedProfileId = "B", adaptiveRecovery = true, autoFailoverEnabled = true)
            val harness = Harness(scope, listOf(pA, pB), settings)
            harness.enterHeldOnProfile(pA)
            harness.profiles = listOf(pB)

            val enteredRead = CompletableDeferred<Unit>()
            val allowReadFinish = CompletableDeferred<Unit>()
            harness.libraryReadOverride = {
                enteredRead.complete(Unit)
                allowReadFinish.await()
                Result.success(
                    AdaptiveLibrarySnapshot(
                        subscriptions = listOf(SubscriptionGroup("g1", "Main")),
                        profiles = listOf(pB),
                        settings = settings,
                        stamp = "stamp-stop",
                    ),
                )
            }

            val admission = harness.createAdmission()
            assertTrue(admission.onAlertReconnect("sid-a"))
            withTimeout(5_000L) { enteredRead.await() }

            // Submit STOP while RECONNECT is still verifying library.
            val stopFinished = CompletableDeferred<Unit>()
            assertTrue(
                harness.commands.submit(
                    commandId = 101L,
                    isStop = true,
                    onAccepted = {
                        harness.adaptiveSession.terminate()
                        harness.activeSessionId = null
                        harness.recoveryOwner.release()
                    },
                ) { stopOp ->
                    harness.stateMutex.withLock {
                        harness.currentSnapshot = VpnStatusSnapshot(
                            state = VpnConnectionState.STOPPED,
                            operationId = stopOp,
                            commandId = 101L,
                            servicePid = testPid,
                        )
                    }
                    stopFinished.complete(Unit)
                },
            )
            withTimeout(5_000L) { stopFinished.await() }
            val epochAfterStop = harness.adaptiveSession.sessionEpoch

            // Let stale RECONNECT finish I/O and attempt admission.
            allowReadFinish.complete(Unit)
            harness.stateMutex.withLock { }

            assertEquals(0, harness.acceptedCount.get())
            assertTrue(harness.startedTargets.isEmpty())
            assertEquals(VpnConnectionState.STOPPED, harness.currentSnapshot.state)
            assertFalse(harness.adaptiveSession.isSessionAdaptive)
            assertEquals(epochAfterStop, harness.adaptiveSession.sessionEpoch)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun stopOnDiskWithoutDeliveredIntentYet_rejectsAlertReconnectBeforeClosingOldSession() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val pA = validProfile("A", "node-a.example.org")
            val pB = validProfile("B", "node-b.example.org")
            val settings = AppSettings(selectedProfileId = "B", adaptiveRecovery = true)
            val harness = Harness(
                scope = scope,
                initialProfiles = listOf(pA, pB),
                initialSettings = settings,
                initialCommandId = 100L,
                initialDiskCommand = VpnCommandRecord(isStop = true, id = 105L),
            )
            harness.enterHeldOnProfile(pA, commandId = 100L)
            harness.profiles = listOf(pB)

            val done = CompletableDeferred<Unit>()
            val admission = harness.createAdmission()
            assertTrue(admission.onAlertReconnect("sid-a"))
            // Drain coroutine execution by acquiring stateMutex after a small yield on Default.
            scope.launch {
                harness.stateMutex.withLock { }
                done.complete(Unit)
            }
            withTimeout(5_000L) { done.await() }

            assertEquals(0, harness.acceptedCount.get())
            assertTrue(harness.startedTargets.isEmpty())
            assertEquals(harness.initialSessionEpoch, harness.adaptiveSession.sessionEpoch)
            assertTrue(harness.adaptiveSession.state.held)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun stopAfterAlertReconnectAdopted_cancelsRunningReconnectOperation() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val pA = validProfile("A", "node-a.example.org")
            val pB = validProfile("B", "node-b.example.org")
            val settings = AppSettings(selectedProfileId = "B", adaptiveRecovery = true)
            val harness = Harness(scope, listOf(pA, pB), settings)
            harness.enterHeldOnProfile(pA)
            harness.profiles = listOf(pB)

            val connectEntered = CompletableDeferred<Unit>()
            val connectCancelled = CompletableDeferred<Unit>()
            harness.connectHook = { _, _ ->
                connectEntered.complete(Unit)
                try {
                    awaitCancellation()
                } catch (e: CancellationException) {
                    connectCancelled.complete(Unit)
                    throw e
                }
            }

            val admission = harness.createAdmission()
            assertTrue(admission.onAlertReconnect("sid-a"))
            withTimeout(5_000L) { connectEntered.await() }

            // STOP arrives after RECONNECT adopted -> must cancel the RECONNECT job registered in commands.
            val stopDone = CompletableDeferred<Unit>()
            assertTrue(
                harness.commands.submit(
                    commandId = 102L,
                    isStop = true,
                    onAccepted = {
                        harness.adaptiveSession.terminate()
                        harness.activeSessionId = null
                        harness.recoveryOwner.release()
                    },
                ) { stopOp ->
                    harness.stateMutex.withLock {
                        harness.currentSnapshot = VpnStatusSnapshot(
                            state = VpnConnectionState.STOPPED,
                            operationId = stopOp,
                            commandId = 102L,
                            servicePid = testPid,
                        )
                    }
                    stopDone.complete(Unit)
                },
            )
            withTimeout(5_000L) { connectCancelled.await() }
            withTimeout(5_000L) { stopDone.await() }

            assertEquals(VpnConnectionState.STOPPED, harness.currentSnapshot.state)
            assertFalse(harness.adaptiveSession.isSessionAdaptive)
            assertEquals(RecoveryOwnerKind.NONE, harness.recoveryOwner.kind)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun invalidTargetOrEmptyLibraryOrReadFailure_preservesExistingHeldSession() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val pA = validProfile("A", "node-a.example.org")
            val pBroken = brokenProfile("B")
            val settings = AppSettings(selectedProfileId = "B", adaptiveRecovery = true)
            val harness = Harness(scope, listOf(pA), settings)
            harness.enterHeldOnProfile(pA)

            val admission = harness.createAdmission()

            // 1. Empty library -> old HELD session untouched.
            harness.profiles = emptyList()
            val emptyWait = CompletableDeferred<Unit>()
            harness.libraryReadOverride = {
                Result.success(
                    AdaptiveLibrarySnapshot(emptyList(), emptyList(), settings, "stamp-empty"),
                ).also { emptyWait.complete(Unit) }
            }
            assertTrue(admission.onAlertReconnect("sid-a"))
            withTimeout(5_000L) { emptyWait.await() }
            // Wait for coroutine to finish post-read check.
            var attempts = 0
            while (harness.emptyLibraryCount.get() == 0 && attempts++ < 200) {
                kotlinx.coroutines.delay(5L)
            }
            assertEquals(1, harness.emptyLibraryCount.get())
            assertEquals(0, harness.acceptedCount.get())
            assertEquals(harness.initialSessionEpoch, harness.adaptiveSession.sessionEpoch)
            assertTrue(harness.adaptiveSession.state.held)
            assertEquals("A", harness.adaptiveSession.state.rootProfileId)
            assertEquals("sid-a", harness.activeSessionId)
            assertFalse(harness.heldJobCancelled.isCompleted)

            // 2. Broken config on B -> rejected before closing old session.
            harness.libraryReadOverride = null
            harness.profiles = listOf(pBroken)
            harness.libraryStamp = "stamp-broken"
            assertTrue(admission.onAlertReconnect("sid-a"))
            attempts = 0
            while (harness.rejectedTargets.isEmpty() && attempts++ < 200) {
                kotlinx.coroutines.delay(5L)
            }
            assertEquals(1, harness.rejectedTargets.size)
            assertTrue(harness.rejectedTargets[0].second is ServiceStartVerificationOutcome.InvalidConfig)
            assertEquals(0, harness.acceptedCount.get())
            assertEquals(harness.initialSessionEpoch, harness.adaptiveSession.sessionEpoch)
            assertTrue(harness.adaptiveSession.state.held)
            assertFalse(harness.heldJobCancelled.isCompleted)

            // 3. Command read failure -> fail closed, old session untouched.
            harness.profiles = listOf(validProfile("C", "node-c.example.org"))
            harness.diskCommandResult = Result.failure(IOException("disk error"))
            assertTrue(admission.onAlertReconnect("sid-a"))
            attempts = 0
            while (harness.commandReadErrors.get() == 0 && attempts++ < 200) {
                kotlinx.coroutines.delay(5L)
            }
            assertEquals(1, harness.commandReadErrors.get())
            assertEquals(0, harness.acceptedCount.get())
            assertEquals(harness.initialSessionEpoch, harness.adaptiveSession.sessionEpoch)
            assertTrue(harness.adaptiveSession.state.held)
            assertFalse(harness.heldJobCancelled.isCompleted)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun pendingExternalStart_preventsAlertReconnectFromClobberingPendingAdmission() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val pA = validProfile("A", "node-a.example.org")
            val pB = validProfile("B", "node-b.example.org")
            val settings = AppSettings(selectedProfileId = "B", adaptiveRecovery = true)
            val harness = Harness(scope, listOf(pA, pB), settings)
            harness.enterHeldOnProfile(pA)
            harness.profiles = listOf(pB)

            // Register a pending external START (A-06).
            val pendingToken = harness.commands.registerPendingStart(
                startId = 1,
                dispatchedCommandId = 105L,
            ) {
                awaitCancellation()
            }
            assertNotNull(pendingToken)

            val admission = harness.createAdmission()
            assertFalse(admission.onAlertReconnect("sid-a"))
            assertEquals(0, harness.acceptedCount.get())
            assertTrue(harness.commands.isPendingCurrent(pendingToken!!))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun alertSwitchStaysInFailedSubscriptionBeforeAdoptingCommand() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val active = validProfile("A", "a.example.org")
            val local = validProfile("B", "b.example.org")
            val other = validProfile("C", "c.example.org", "other").copy(isFavorite = true)
            val h = Harness(scope, listOf(active, other, local),
                AppSettings(selectedProfileId = active.id, adaptiveRecovery = true, autoFailoverEnabled = true))
            h.enterHeldOnProfile(active)
            h.currentSnapshot = h.currentSnapshot.copy(health = ConnectionHealth.PATH_UNAVAILABLE)
            val started = CompletableDeferred<VpnStatusSnapshot>()
            assertTrue(h.createAdmission(started).onAlertSwitch("sid-a"))
            assertEquals(local.id, withTimeout(5_000) { started.await() }.profileId)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun alertSwitch_admitsValidCandidateAndResetsOldSession_orConfirmsExhausted() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val pA = validProfile("A", "node-a.example.org")
            val pB = validProfile("B", "node-b.example.org")
            val settings = AppSettings(selectedProfileId = "A", adaptiveRecovery = true, autoFailoverEnabled = true)
            val harness = Harness(scope, listOf(pA, pB), settings)
            harness.enterHeldOnProfile(pA)
            // Switch requires PATH_UNAVAILABLE / SERVER_DOWN / EXHAUSTED health.
            harness.currentSnapshot = harness.currentSnapshot.copy(health = ConnectionHealth.PATH_UNAVAILABLE)

            val connected = CompletableDeferred<VpnStatusSnapshot>()
            val admission = harness.createAdmission(connected)
            assertTrue(admission.onAlertSwitch("sid-a"))
            val snap = withTimeout(5_000L) { connected.await() }

            assertEquals(1, harness.acceptedCount.get())
            assertEquals("B", snap.profileId)
            assertEquals(setOf("A"), harness.startedTargets.single().third)
            assertTrue(snap.socksPort > 0)
            assertFalse(snap.trafficHeld)
            assertEquals("B", harness.adaptiveSession.state.rootProfileId)
            assertTrue(harness.adaptiveSession.sessionEpoch > harness.initialSessionEpoch)

            // When no alternative candidates remain, SWITCH confirms EXHAUSTED without closing session.
            val exhaustedHarness = Harness(scope, listOf(pA), settings)
            exhaustedHarness.enterHeldOnProfile(pA)
            exhaustedHarness.currentSnapshot = exhaustedHarness.currentSnapshot.copy(health = ConnectionHealth.PATH_UNAVAILABLE)
            val exhaustedAdmission = exhaustedHarness.createAdmission()
            assertTrue(exhaustedAdmission.onAlertSwitch("sid-a"))
            var waitAttempts = 0
            while (exhaustedHarness.exhaustedCount.get() == 0 && waitAttempts++ < 200) {
                kotlinx.coroutines.delay(5L)
            }
            assertEquals(1, exhaustedHarness.exhaustedCount.get())
            assertEquals(0, exhaustedHarness.acceptedCount.get())
            assertEquals(exhaustedHarness.initialSessionEpoch, exhaustedHarness.adaptiveSession.sessionEpoch)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun libraryMutatedWhileWaitingForStateMutex_reVerifiesAndSwitchesToFreshTarget() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val pA = validProfile("A", "node-a.example.org")
            val pB = validProfile("B", "node-b.example.org")
            val pC = validProfile("C", "node-c.example.org")
            val settings = AppSettings(selectedProfileId = "B", adaptiveRecovery = true)
            val harness = Harness(scope, listOf(pA, pB), settings, initialStamp = "stamp-b")
            harness.enterHeldOnProfile(pA)
            harness.profiles = listOf(pB)

            // Hold stateMutex while RECONNECT does initial verification for B.
            val readDone = CompletableDeferred<Unit>()
            var readCalls = 0
            harness.libraryReadOverride = {
                readCalls++
                if (readCalls == 1) {
                    Result.success(
                        AdaptiveLibrarySnapshot(
                            subscriptions = listOf(SubscriptionGroup("g1", "Main")),
                            profiles = listOf(pB),
                            settings = settings,
                            stamp = "stamp-b",
                        ),
                    ).also { readDone.complete(Unit) }
                } else {
                    Result.success(
                        AdaptiveLibrarySnapshot(
                            subscriptions = listOf(SubscriptionGroup("g1", "Main")),
                            profiles = listOf(pC),
                            settings = settings.copy(selectedProfileId = "C"),
                            stamp = "stamp-c",
                        ),
                    )
                }
            }

            val connected = CompletableDeferred<VpnStatusSnapshot>()
            val admission = harness.createAdmission(connected)
            harness.stateMutex.withLock {
                assertTrue(admission.onAlertReconnect("sid-a"))
                withTimeout(5_000L) { readDone.await() }
                // Mutate library stamp before releasing stateMutex so B is replaced by C.
                harness.libraryStamp = "stamp-c"
            }

            val snap = withTimeout(5_000L) { connected.await() }
            assertEquals(1, harness.acceptedCount.get())
            assertEquals("C", snap.profileId)
            assertEquals("C", harness.adaptiveSession.state.rootProfileId)
            assertFalse(snap.trafficHeld)
            assertTrue(snap.socksPort > 0)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun reconnectWithAdaptiveDisabled_terminatesOldHeldSessionToOff() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val pA = validProfile("A", "node-a.example.org")
            val pB = validProfile("B", "node-b.example.org")
            val settingsOn = AppSettings(selectedProfileId = "A", adaptiveRecovery = true)
            val harness = Harness(scope, listOf(pA, pB), settingsOn)
            harness.enterHeldOnProfile(pA)

            // Disable adaptive recovery and delete A while in HELD.
            harness.profiles = listOf(pB)
            harness.settings = AppSettings(selectedProfileId = "B", adaptiveRecovery = false)
            harness.libraryStamp = "stamp-off"

            val connected = CompletableDeferred<VpnStatusSnapshot>()
            val admission = harness.createAdmission(connected)
            assertTrue(admission.onAlertReconnect("sid-a"))
            val snap = withTimeout(5_000L) { connected.await() }

            assertEquals("B", snap.profileId)
            assertTrue(snap.socksPort > 0)
            assertFalse(snap.adaptiveActive)
            assertEquals(AdaptivePhase.OFF, snap.adaptivePhase)
            assertFalse(snap.trafficHeld)
            assertFalse(harness.adaptiveSession.isSessionAdaptive)
            assertFalse(harness.adaptiveSession.state.held)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun adaptiveSessionTerminateBumpsSessionEpoch_andRecoveryOwnerGateRejectsStaleOrSupersededClaim() = runBlocking {
        val session = AdaptiveSession()
        val pA = validProfile("A", "node-a.example.org")
        val settings = AppSettings(selectedProfileId = "A", adaptiveRecovery = true)
        val keyA = AdaptiveRuntime.buildActiveCandidateKey(pA, settings)

        session.startManualSession(
            rootProfileId = "A",
            rootGroupId = "g1",
            activeProfileId = "A",
            activeKey = keyA,
            settings = settings,
            linkUsable = true,
            linkValidated = true,
            linkEpoch = 1L,
            linkStableAtElapsedMs = 0L,
        )
        val epoch1 = session.sessionEpoch
        val gate = RecoveryOwnerGate(session)

        // Terminate bumps sessionEpoch so late callbacks from epoch1 cannot mutate the terminated session.
        session.terminate()
        assertTrue(session.sessionEpoch > epoch1)
        assertFalse(session.recordSlotAcquired(epoch1, requestId = 1L, candidateKey = keyA, startedElapsedMs = 1_000L))
        assertNull(session.markSwitchFailed(epoch1, tunAlive = true, cleanupConfirmed = true, failedKey = keyA, nowElapsedMs = 2_000L))
        assertNull(session.markRepairHeld(epoch1, HeldReason.REPAIR_WAIT, tunAlive = true, cleanupConfirmed = true))

        // Claim with stale expectedSessionEpoch is rejected without calling launchJob or mutating gate.
        var launchedStale = false
        val staleResult = gate.claim(
            kind = RecoveryOwnerKind.HELD_SEARCH,
            operationId = 10L,
            transferAdaptiveEpoch = true,
            expectedSessionEpoch = epoch1,
        ) {
            launchedStale = true
            launch { awaitCancellation() }
        }
        assertEquals(RecoveryOwnerGate.INVALID_OWNER_EPOCH, staleResult)
        assertFalse(launchedStale)
        assertEquals(RecoveryOwnerKind.NONE, gate.kind)

        // Concurrent release() while launchJob is running cancels the newly created job (no orphaned HeldSearch).
        session.startManualSession(
            rootProfileId = "A",
            rootGroupId = "g1",
            activeProfileId = "A",
            activeKey = keyA,
            settings = settings,
            linkUsable = true,
            linkValidated = true,
            linkEpoch = 2L,
            linkStableAtElapsedMs = 0L,
        )
        val epoch2 = session.sessionEpoch
        var launchedJob: Job? = null
        val supersededResult = gate.claim(
            kind = RecoveryOwnerKind.HELD_SEARCH,
            operationId = 20L,
            transferAdaptiveEpoch = true,
            expectedSessionEpoch = epoch2,
        ) {
            // Simulate concurrent STOP/RECONNECT releasing owner gate during launchJob.
            gate.release()
            launch { awaitCancellation() }.also { launchedJob = it }
        }
        assertEquals(RecoveryOwnerGate.INVALID_OWNER_EPOCH, supersededResult)
        assertNotNull(launchedJob)
        assertTrue("Job launched across concurrent release must be cancelled", launchedJob!!.isCancelled)
        assertEquals(RecoveryOwnerKind.NONE, gate.kind)
    }

    @Test
    fun startOriginResetsExternalSessionMatrix() {
        assertTrue(StartOrigin.USER_MANUAL.resetsExternalSession)
        assertTrue(StartOrigin.USER_AUTO_SELECT.resetsExternalSession)
        assertFalse(StartOrigin.INTERNAL_RECOVERY.resetsExternalSession)
        assertFalse(StartOrigin.ADAPTIVE_SWITCH.resetsExternalSession)
    }

    @Test
    fun alertFastPathReverifiesExcludeAndIncludeWithSameStamp_andPreservesRunningAOnRejection() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val pA = validProfile("A", "node-a.example.org")
            val pB = validProfile("B", "node-b.example.org")

            // 1. Running A (non-HELD, socksPort > 0, PATH_UNAVAILABLE): SWITCH to B with active INCLUDE
            // whose last allowed app disappears while waiting for stateMutex (stamp unchanged) -> A stays intact.
            val includeSettings = AppSettings(
                selectedProfileId = "A",
                splitTunnelEnabled = true,
                splitTunnelMode = SplitTunnelMode.INCLUDE,
                allowedApps = setOf("com.browser.app"),
            )
            val includeHarness = Harness(scope, listOf(pA, pB), includeSettings, initialStamp = "same-stamp")
            val readyA = CompletableDeferred<Unit>()
            assertTrue(
                includeHarness.commands.submit(commandId = 100L) { op ->
                    includeHarness.activeSessionId = "sid-running-a"
                    includeHarness.currentSnapshot = VpnStatusSnapshot(
                        state = VpnConnectionState.RUNNING,
                        profileId = pA.id,
                        profileName = pA.name,
                        health = ConnectionHealth.PATH_UNAVAILABLE,
                        socksPort = 10808,
                        trafficHeld = false,
                        operationId = op,
                        commandId = 100L,
                        servicePid = testPid,
                    )
                    readyA.complete(Unit)
                    awaitCancellation()
                },
            )
            readyA.await()

            var includeUids = mapOf("com.browser.app" to 601)
            val initialResolveDone = CompletableDeferred<Unit>()
            includeHarness.tunPolicyResolver = { s ->
                TunPolicy.resolve(s, ownUid = 42) { includeUids[it] }.also {
                    initialResolveDone.complete(Unit)
                }
            }
            val includeAdmission = includeHarness.createAdmission()
            includeHarness.stateMutex.withLock {
                assertTrue(includeAdmission.onAlertSwitch("sid-running-a"))
                withTimeout(5_000L) { initialResolveDone.await() }
                // Package removed while waiting for stateMutex; libraryStamp did NOT change.
                includeUids = emptyMap()
            }
            var waitCount = 0
            while (includeHarness.rejectedTargets.isEmpty() && waitCount++ < 200) {
                kotlinx.coroutines.delay(5L)
            }
            assertEquals(1, includeHarness.rejectedTargets.size)
            assertTrue(includeHarness.rejectedTargets.single().second is ServiceStartVerificationOutcome.InvalidTunPolicy)
            assertEquals(0, includeHarness.acceptedCount.get())
            assertEquals("sid-running-a", includeHarness.activeSessionId)
            assertEquals(10808, includeHarness.currentSnapshot.socksPort)
            assertEquals("A", includeHarness.currentSnapshot.profileId)

            // 2. Active EXCLUDE with unchanged stamp: package installed while waiting for stateMutex ->
            // alert RECONNECT re-resolves EXCLUDE and passes refreshed TunPolicy with the new UID.
            val excludeSettings = AppSettings(
                selectedProfileId = "B",
                splitTunnelEnabled = true,
                splitTunnelMode = SplitTunnelMode.EXCLUDE,
                excludedApps = setOf("com.bank.app"),
                adaptiveRecovery = true,
            )
            val excludeHarness = Harness(scope, listOf(pA, pB), excludeSettings, initialStamp = "same-stamp")
            excludeHarness.enterHeldOnProfile(pA)
            var excludeUids = emptyMap<String, Int>()
            val excludeInitialDone = CompletableDeferred<Unit>()
            excludeHarness.tunPolicyResolver = { s ->
                TunPolicy.resolve(s, ownUid = 42) { excludeUids[it] }.also {
                    excludeInitialDone.complete(Unit)
                }
            }
            val connectedExclude = CompletableDeferred<VpnStatusSnapshot>()
            val excludeAdmission = excludeHarness.createAdmission(connectedExclude)
            excludeHarness.stateMutex.withLock {
                assertTrue(excludeAdmission.onAlertReconnect("sid-a"))
                withTimeout(5_000L) { excludeInitialDone.await() }
                // Excluded package installed while waiting for stateMutex; stamp unchanged.
                excludeUids = mapOf("com.bank.app" to 702)
            }
            withTimeout(5_000L) { connectedExclude.await() }
            assertEquals(1, excludeHarness.acceptedCount.get())
            assertEquals(mapOf("com.bank.app" to 702), excludeHarness.startedPolicies.single().apps)

            // 3. Active EXCLUDE with PM read failure on post-lock reverify -> rejects without tearing down A.
            val failExcludeHarness = Harness(scope, listOf(pA, pB), excludeSettings, initialStamp = "same-stamp")
            failExcludeHarness.enterHeldOnProfile(pA)
            val failInitialDone = CompletableDeferred<Unit>()
            var throwOnResolve = false
            failExcludeHarness.tunPolicyResolver = { s ->
                if (throwOnResolve) throw SecurityException("pm failure")
                TunPolicy.resolve(s, ownUid = 42) { null }.also { failInitialDone.complete(Unit) }
            }
            val failAdmission = failExcludeHarness.createAdmission()
            failExcludeHarness.stateMutex.withLock {
                assertTrue(failAdmission.onAlertReconnect("sid-a"))
                withTimeout(5_000L) { failInitialDone.await() }
                throwOnResolve = true
            }
            waitCount = 0
            while (failExcludeHarness.rejectedTargets.isEmpty() && waitCount++ < 200) {
                kotlinx.coroutines.delay(5L)
            }
            assertEquals(1, failExcludeHarness.rejectedTargets.size)
            assertTrue(failExcludeHarness.rejectedTargets.single().second is ServiceStartVerificationOutcome.InvalidTunPolicy)
            assertEquals(0, failExcludeHarness.acceptedCount.get())
            assertTrue(failExcludeHarness.adaptiveSession.state.held)
            assertFalse(failExcludeHarness.heldJobCancelled.isCompleted)

            // 4. OFF with dormant empty INCLUDE and unchanged stamp -> does NOT call resolver post-lock and connects.
            val offSettings = AppSettings(
                selectedProfileId = "B",
                splitTunnelEnabled = false,
                splitTunnelMode = SplitTunnelMode.INCLUDE,
                allowedApps = emptySet(),
                adaptiveRecovery = true,
            )
            val offHarness = Harness(scope, listOf(pA, pB), offSettings, initialStamp = "same-stamp")
            offHarness.enterHeldOnProfile(pA)
            val offResolveCalls = AtomicInteger(0)
            offHarness.tunPolicyResolver = { s ->
                offResolveCalls.incrementAndGet()
                TunPolicy.resolve(s, ownUid = 42) { error("OFF must not query UIDs") }
            }
            val connectedOff = CompletableDeferred<VpnStatusSnapshot>()
            val offAdmission = offHarness.createAdmission(connectedOff)
            assertTrue(offAdmission.onAlertReconnect("sid-a"))
            withTimeout(5_000L) { connectedOff.await() }
            assertEquals("OFF fast-path must resolve only once (initial) and skip post-lock reverify", 1, offResolveCalls.get())
            assertFalse(offHarness.startedPolicies.single().includeOnly)
            assertTrue(offHarness.startedPolicies.single().apps.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun alertSwitchSkipsDuplicateEndpointRespectsQualityAndNeverBouncesBackToTriedNodes() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val now = System.currentTimeMillis()
            val pA = validProfile("A", "dead.example.org").copy(
                latencyMs = 10L,
                pingStatus = com.mirage.vpn.data.PingStatus.REACHABLE,
                pingMeasurement = com.mirage.vpn.data.PingMeasurement(now, PingNetworkType.WIFI),
            )
            val pADup = validProfile("A_dup", "DEAD.example.org").copy(
                latencyMs = 12L,
                pingStatus = com.mirage.vpn.data.PingStatus.REACHABLE,
                pingMeasurement = com.mirage.vpn.data.PingMeasurement(now, PingNetworkType.WIFI),
            )
            val pFlaky = validProfile("B_flaky", "flaky.example.org").copy(
                latencyMs = 15L,
                pingStatus = com.mirage.vpn.data.PingStatus.REACHABLE,
                pingMeasurement = com.mirage.vpn.data.PingMeasurement(now, PingNetworkType.WIFI),
            )
            val pHealthy = validProfile("C_ok", "alive.example.org").copy(
                latencyMs = 30L,
                pingStatus = com.mirage.vpn.data.PingStatus.REACHABLE,
                pingMeasurement = com.mirage.vpn.data.PingMeasurement(now, PingNetworkType.WIFI),
            )
            val scorer = ServerQualityScorer().apply {
                recordDrop(pFlaky, true, PingNetworkType.WIFI, com.mirage.vpn.data.PingEngine.XRAY, now)
            }
            val settings = AppSettings(
                selectedProfileId = "A",
                adaptiveRecovery = true,
                autoFailoverEnabled = true,
                qualityDiagnosticsEnabled = true,
            )
            val harness = Harness(scope, listOf(pA, pADup, pFlaky, pHealthy), settings)
            harness.qualityScorerOverride = scorer
            harness.enterHeldOnProfile(pA)
            harness.currentSnapshot = harness.currentSnapshot.copy(health = ConnectionHealth.PATH_UNAVAILABLE)

            val first = CompletableDeferred<VpnStatusSnapshot>()
            val admission = harness.createAdmission(first)
            assertTrue(admission.onAlertSwitch("sid-a"))
            val snap1 = withTimeout(5_000L) { first.await() }
            // Skips A_dup (same host:port) and B_flaky (recent drop cooldown) -> picks C_ok.
            assertEquals("C_ok", snap1.profileId)

            // Carry outageTriedIds forward (mirrors CoreVpnService.connectLocked outage.switched):
            harness.outageTriedIds = harness.startedTargets.last().third
            harness.currentSnapshot = snap1.copy(health = ConnectionHealth.PATH_UNAVAILABLE)
            val second = CompletableDeferred<VpnStatusSnapshot>()
            val admission2 = harness.createAdmission(second)
            assertTrue(admission2.onAlertSwitch(harness.activeSessionId))
            val snap2 = withTimeout(5_000L) { second.await() }
            // Never bounces back to A or A_dup -> moves to remaining B_flaky.
            assertEquals("B_flaky", snap2.profileId)
            assertEquals(setOf("A", "C_ok"), harness.startedTargets.last().third)
        } finally {
            scope.cancel()
        }
    }
}
