package com.mirage.vpn.vpn

import com.mirage.vpn.core.ActiveProbe
import com.mirage.vpn.core.CoreValidationResult
import com.mirage.vpn.core.DeepProfileProbe
import com.mirage.vpn.core.ProbeAttemptOutcome
import com.mirage.vpn.core.ProbeDestination
import com.mirage.vpn.core.ProbeRoundResult
import com.mirage.vpn.core.ProbeStage
import com.mirage.vpn.core.ProbeVerdict
import com.mirage.vpn.core.ProxyCoreEngine
import com.mirage.vpn.core.adaptive.AdaptivePlanResult
import com.mirage.vpn.core.awaitAuthenticatedSocks
import com.mirage.vpn.data.AdaptiveLibrarySnapshot
import com.mirage.vpn.data.AdaptiveOutcome
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AdaptiveReason
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.CandidateKey
import com.mirage.vpn.data.ConnectionHealth
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.OuterTransport
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.SocksCredentials
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.parser.SubscriptionParser
import com.mirage.vpn.vpn.adaptive.AdaptiveEnvironmentSnapshot
import com.mirage.vpn.vpn.adaptive.AdaptiveLinkEligibility
import com.mirage.vpn.vpn.adaptive.AdaptiveLinkSnapshot
import com.mirage.vpn.vpn.adaptive.AdaptiveProbeWorker
import com.mirage.vpn.vpn.adaptive.AdaptiveRuntime
import com.mirage.vpn.vpn.adaptive.AdaptiveSession
import com.mirage.vpn.vpn.adaptive.CoordinatorIdentity
import com.mirage.vpn.vpn.adaptive.NativeWatchdog
import com.mirage.vpn.vpn.adaptive.ProbeDigest
import com.mirage.vpn.vpn.adaptive.ProbeDoneResponse
import com.mirage.vpn.vpn.adaptive.ProbeProtocol
import com.mirage.vpn.vpn.adaptive.ProbeReplyTarget
import com.mirage.vpn.vpn.adaptive.ProbeRunRequest
import com.mirage.vpn.vpn.adaptive.RoundEvidence
import com.mirage.vpn.vpn.adaptive.TrialExecutionResult
import com.mirage.vpn.vpn.adaptive.runAdaptiveXrayProbe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class JniDeadlineAndVerifyGuardTest {

    private val auth = SocksCredentials.generate(18443)

    private fun readyXrayPlan(): AdaptivePlanResult.Ready = AdaptivePlanResult.Ready(
        engineKind = EngineKind.XRAY,
        config = "{}",
        primaryOutboundTag = "proxy",
        candidateKey = CandidateKey(
            fingerprint = "fp-test",
            strategyId = StrategyId.BASE,
            engineKind = EngineKind.XRAY,
        ),
        outerTransport = OuterTransport.TCP,
    )

    private fun vlessProfile(id: String, host: String): VpnProfile {
        val rawUri = "vless://11111111-1111-1111-1111-111111111111@$host:443" +
            "?encryption=none&security=tls&type=tcp&sni=$host#$id"
        return SubscriptionParser.parse(rawUri).single().copy(id = id, subscriptionId = "g1")
    }

    private fun sampleRunRequest(requestId: Long, expiresElapsedMs: Long): ProbeRunRequest {
        val nonce = ProbeDigest.generateNonce()
        val profile = vlessProfile("P2", "node-p2.example.org")
        val settings = AppSettings()
        return ProbeRunRequest(
            protocolVersion = ProbeProtocol.VERSION,
            requestId = requestId,
            profileId = profile.id,
            strategyId = StrategyId.BASE,
            expectedConfigDigest = ProbeDigest.profileConfigDigest(nonce, profile),
            settingsDigest = ProbeDigest.settingsDigest(nonce, settings),
            nonce = nonce,
            networkHandle = 42L,
            expiresElapsedMs = expiresElapsedMs,
            addressBytes = null,
        )
    }

    private fun successEvidence(roundId: Long, rev: Long, startMs: Long, endMs: Long) = RoundEvidence(
        roundId = roundId,
        operationId = 1L,
        revision = rev,
        primary = ProbeAttemptOutcome(ProbeDestination.PRIMARY, ProbeVerdict.SUCCESS, ProbeStage.HTTP, false, false, 35L),
        secondary = null,
        startedElapsedMs = startMs,
        finishedElapsedMs = endMs,
        probe = ActiveProbe.success(35L),
        cancelled = false,
    )

    private fun env(settings: AppSettings, linkEpoch: Long = 1L) = AdaptiveEnvironmentSnapshot(
        settings = settings,
        linkEligibility = AdaptiveLinkEligibility.Eligible(
            validated = true,
            reason = AdaptiveReason.NONE,
            networkHandle = 100L + linkEpoch,
            pingNetworkType = PingNetworkType.WIFI,
            weakNetworkHint = false,
        ),
        linkSnapshot = AdaptiveLinkSnapshot(
            registrationEpoch = 1L,
            linkEpoch = linkEpoch,
            networkHandle = 100L + linkEpoch,
            changedAtElapsedMs = 1_000L,
        ),
        dozing = false,
        screenOffOrPowerSave = false,
        libraryStamp = "s1",
    )

    @Test
    fun e02_12_delayedGetXrayStateDuringAwaitSocks_triggersSharedWatchdogAndBlocksReissue(): Unit = runBlocking {
        val monotonicMs = { System.nanoTime() / 1_000_000L }
        val deepProbe = DeepProfileProbe()
        val killed = CountDownLatch(1)
        val watchdog = NativeWatchdog(
            expectedProcessSuffix = ":adaptive0",
            processNameProvider = { "com.mirage.vpn:adaptive0" },
            nowElapsedMs = monotonicMs,
            onKillSelf = { killed.countDown() },
            onExpired = { deepProbe.markCleanupFailed() },
        )
        val isRunningCalls = AtomicInteger(0)
        val startCalls = AtomicInteger(0)
        val authCalls = AtomicInteger(0)
        val releaseHungGetState = CountDownLatch(1)

        val engine = object : ProxyCoreEngine {
            override val name = "StalledXray"
            @Volatile var running = false
            override suspend fun version() = "test"
            override suspend fun validateConfig(config: String) = CoreValidationResult(true, "ok")
            override suspend fun start(config: String, socksPort: Int): Result<Unit> {
                startCalls.incrementAndGet()
                running = true
                return Result.success(Unit)
            }
            override suspend fun stop(): Result<Unit> {
                running = false
                return Result.success(Unit)
            }
            override fun isRunning(): Boolean {
                val call = isRunningCalls.incrementAndGet()
                if (call == 2) {
                    // Simulate blocking JNI getXrayState during awaitSocks past the shared deadline.
                    releaseHungGetState.await(2_000L, TimeUnit.MILLISECONDS)
                }
                return running
            }
        }

        val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val runProbeCalls = AtomicInteger(0)
        val worker = AdaptiveProbeWorker(
            scope = workerScope,
            dispatcher = Dispatchers.IO,
            nowElapsedMs = monotonicMs,
            isCleanupFailed = { deepProbe.isCleanupFailed || watchdog.hasExpired },
            onDisarmWatchdog = { reqId -> watchdog.disarm(reqId) },
            runProbe = { req, startedMs ->
                runProbeCalls.incrementAndGet()
                runAdaptiveXrayProbe(
                    requestId = req.requestId,
                    expiresElapsedMs = req.expiresElapsedMs,
                    deepProbe = deepProbe,
                    engine = engine,
                    engineKindForXray = EngineKind.XRAY,
                    watchdog = watchdog,
                    preparePlan = { readyXrayPlan() },
                    authenticateSocks = { _, _ -> authCalls.incrementAndGet() },
                    probeRound = { _, _ -> ProbeRoundResult(ActiveProbe.success(10L), null, null, startedMs, startedMs + 10L) },
                    requireDirectRoute = {},
                    nowElapsedMs = monotonicMs,
                    totalProbeTimeoutMs = 400L,
                    socksTimeoutMs = 150L,
                    httpTimeoutMs = 200L,
                    cleanupTimeoutMs = 150L,
                    openPort = { it(auth) },
                    startedMs = startedMs,
                )
            },
        )

        try {
            val done1 = CompletableDeferred<ProbeDoneResponse>()
            val reply1 = object : ProbeReplyTarget {
                override fun sendDone(response: ProbeDoneResponse) {
                    done1.complete(response)
                }
                override fun linkToDeath(onDied: () -> Unit): AutoCloseable = AutoCloseable {}
            }

            val req1 = sampleRunRequest(requestId = 10L, expiresElapsedMs = monotonicMs() + 400L)
            worker.handleRun(req1, reply1)

            // Watchdog MUST fire once getXrayState exceeds the shared deadline during awaitSocks.
            assertTrue("Watchdog must fire on stalled getXrayState in awaitSocks", killed.await(1_000L, TimeUnit.MILLISECONDS))
            assertTrue("Watchdog expiration must latch cleanupFailed", deepProbe.isCleanupFailed)
            assertTrue(watchdog.hasExpired)

            // Unblock the simulated JNI thread so the coroutine finishes cleanly in the test JVM.
            releaseHungGetState.countDown()
            val res1 = done1.await()
            assertEquals(AdaptiveOutcome.CLEANUP_FAILED, res1.outcome)
            assertEquals("Expired getXrayState must not proceed to SOCKS auth", 0, authCalls.get())

            // Re-issuing a second request after unknown cleanup MUST fail immediately without running Xray.
            val done2 = CompletableDeferred<ProbeDoneResponse>()
            val reply2 = object : ProbeReplyTarget {
                override fun sendDone(response: ProbeDoneResponse) {
                    done2.complete(response)
                }
                override fun linkToDeath(onDied: () -> Unit): AutoCloseable = AutoCloseable {}
            }
            val startsBefore = startCalls.get()
            val runsBefore = runProbeCalls.get()
            worker.handleRun(sampleRunRequest(requestId = 11L, expiresElapsedMs = monotonicMs() + 5_000L), reply2)
            val res2 = done2.await()
            assertEquals(AdaptiveOutcome.CLEANUP_FAILED, res2.outcome)
            assertEquals("Worker must not re-issue probe after unknown cleanup", runsBefore, runProbeCalls.get())
            assertEquals("Engine must not restart after unknown cleanup", startsBefore, startCalls.get())
        } finally {
            releaseHungGetState.countDown()
            worker.destroy()
            workerScope.cancel()
            watchdog.shutdown()
        }
    }

    @Test
    fun e02_12_e02_19_delayedGetXrayStateInPreCheckAndCleanup_enforcesSharedDeadlineAndNoReissue(): Unit = runBlocking {
        // Case A: Pre-check getXrayState delayed beyond short shared deadline (< 1000ms) fires watchdog promptly.
        run {
            val monotonicMs = { System.nanoTime() / 1_000_000L }
            val deepProbe = DeepProfileProbe()
            val killed = CountDownLatch(1)
            val releasePreCheck = CountDownLatch(1)
            val watchdog = NativeWatchdog(
                expectedProcessSuffix = ":adaptive0",
                processNameProvider = { "com.mirage.vpn:adaptive0" },
                nowElapsedMs = monotonicMs,
                onKillSelf = { killed.countDown() },
                onExpired = { deepProbe.markCleanupFailed() },
            )
            val starts = AtomicInteger(0)
            val engine = object : ProxyCoreEngine {
                override val name = "PreCheckHang"
                override suspend fun version() = "test"
                override suspend fun validateConfig(config: String) = CoreValidationResult(true, "ok")
                override suspend fun start(config: String, socksPort: Int): Result<Unit> {
                    starts.incrementAndGet()
                    return Result.success(Unit)
                }
                override suspend fun stop(): Result<Unit> = Result.success(Unit)
                override fun isRunning(): Boolean {
                    releasePreCheck.await(2_000L, TimeUnit.MILLISECONDS)
                    return false
                }
            }
            try {
                val now = monotonicMs()
                val res = runAdaptiveXrayProbe(
                    requestId = 20L,
                    expiresElapsedMs = now + 150L,
                    deepProbe = deepProbe,
                    engine = engine,
                    engineKindForXray = EngineKind.XRAY,
                    watchdog = watchdog,
                    preparePlan = { readyXrayPlan() },
                    authenticateSocks = { _, _ -> },
                    probeRound = { _, _ -> error("must not probe") },
                    requireDirectRoute = {},
                    nowElapsedMs = monotonicMs,
                    totalProbeTimeoutMs = 150L,
                    socksTimeoutMs = 100L,
                    httpTimeoutMs = 100L,
                    cleanupTimeoutMs = 150L,
                    openPort = { it(auth) },
                    startedMs = now,
                )
                assertTrue("Watchdog must fire at 150ms shared deadline (not stretched to 1000ms)", killed.await(600L, TimeUnit.MILLISECONDS))
                assertEquals(AdaptiveOutcome.CLEANUP_FAILED, res.outcome)
                assertEquals(0, starts.get())
                assertTrue(deepProbe.isCleanupFailed)
            } finally {
                releasePreCheck.countDown()
                watchdog.shutdown()
            }
        }

        // Case B: Cleanup stopChecked -> getXrayState delayed beyond cleanupTimeoutMs latches cleanupFailed
        // even if getXrayState eventually returns false, blocking all subsequent runs.
        run {
            var now = 10_000L
            val starts = AtomicInteger(0)
            val engine = object : ProxyCoreEngine {
                override val name = "SlowCleanupXray"
                var running = false
                var inStop = false
                override suspend fun version() = "test"
                override suspend fun validateConfig(config: String) = CoreValidationResult(true, "ok")
                override suspend fun start(config: String, socksPort: Int): Result<Unit> {
                    starts.incrementAndGet()
                    running = true
                    return Result.success(Unit)
                }
                override suspend fun stop(): Result<Unit> {
                    inStop = true
                    running = false
                    return Result.success(Unit)
                }
                override fun isRunning(): Boolean {
                    if (inStop) {
                        // Simulate getXrayState exceeding cleanupTimeoutMs=200ms then returning false.
                        now += 350L
                    }
                    return running
                }
            }
            val deepProbe = DeepProfileProbe()
            val armedTimeouts = mutableListOf<Long>()
            val first = deepProbe.runTyped(
                engine = engine,
                engineKindForXray = EngineKind.XRAY,
                prepare = { com.mirage.vpn.core.EnginePlan("{}", false) },
                awaitSocks = { _, _ -> },
                probeRound = { _, _ -> ProbeRoundResult(ActiveProbe.success(25L), null, null, now, now + 25L) },
                requireDirectRoute = {},
                nowElapsedMs = { now },
                totalTimeoutMs = 500L,
                socksTimeoutMs = 200L,
                httpTimeoutMs = 300L,
                cleanupTimeoutMs = 200L,
                openPort = { it(auth) },
                armNativeWatchdog = { armedTimeouts.add(it) },
                disarmNativeWatchdog = {},
            )
            assertEquals(AdaptiveOutcome.CLEANUP_FAILED, first.outcome)
            assertTrue("Overdue getXrayState during stopChecked must latch cleanupFailed", deepProbe.isCleanupFailed)
            assertTrue("All watchdog arms must stay within shared/cleanup deadlines", armedTimeouts.all { it <= 500L })

            val second = deepProbe.runTyped(
                engine = engine,
                engineKindForXray = EngineKind.XRAY,
                prepare = { error("Must not prepare after unknown cleanup") },
                awaitSocks = { _, _ -> error("Must not await SOCKS") },
                probeRound = { _, _ -> error("Must not probe") },
                requireDirectRoute = {},
                nowElapsedMs = { now },
                openPort = { it(auth) },
            )
            assertEquals(AdaptiveOutcome.CLEANUP_FAILED, second.outcome)
            assertEquals(1, starts.get())
        }
    }

    @Test
    fun e02_12_awaitAuthenticatedSocks_stopsImmediatelyWhenCheckEngineExceedsTimeout(): Unit = runBlocking {
        var now = 1_000L
        var authAttempts = 0
        val failure = runCatching {
            awaitAuthenticatedSocks(
                timeoutMs = 200L,
                nowMs = { now },
                checkEngine = {
                    // Simulate blocking getXrayState exceeding timeoutMs.
                    now += 250L
                },
                authenticate = {
                    authAttempts++
                },
                pause = { now += it },
            )
        }.exceptionOrNull()
        assertNotNull(failure)
        assertEquals("Must not call authenticate after checkEngine exceeded deadline", 0, authAttempts)
    }

    @Test
    fun p07_hevStoppedBefore204_rechecksBridgeOutsideLock_preventsFalseRestoredAndVerify(): Unit = runBlocking {
        var now = 40_000L
        val networkLock = Any()
        val profileA = vlessProfile("A", "node-a.example.org")
        val profileB = vlessProfile("B", "node-b.example.org")
        val group = SubscriptionGroup(id = "g1", name = "Main")
        val settings = AppSettings(monitorEnabled = true, adaptiveRecovery = true, autoFailoverEnabled = true)
        val keyA = AdaptiveRuntime.buildActiveCandidateKey(profileA, settings)
        val keyB = AdaptiveRuntime.buildActiveCandidateKey(profileB, settings)

        val session = AdaptiveSession()
        session.startManualSession(
            rootProfileId = profileA.id,
            rootGroupId = group.id,
            activeProfileId = profileA.id,
            activeKey = keyA,
            settings = settings,
            linkUsable = true,
            linkValidated = true,
            linkEpoch = 1L,
            linkStableAtElapsedMs = 2_000L,
            nowElapsedMs = now,
        )
        assertNotNull(session.markSwitchAdopted(session.sessionEpoch, session.ownerEpoch, now))
        assertEquals(AdaptivePhase.VERIFY, session.markSwitchSucceeded(session.sessionEpoch, profileB.id, keyB, now + 50L)?.phase)
        val ownerEpoch = session.transferOwnership()

        val timingEvents = CopyOnWriteArrayList<String>()
        val runtime = AdaptiveRuntime(
            session = session,
            sessionEpoch = session.sessionEpoch,
            ownerEpoch = ownerEpoch,
            scope = this,
            onWake = {},
            readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, profileB), settings, "s1") },
            runControlProbe = { CompletableDeferred<RoundEvidence>().await() },
            runTrial = { _, _, _, _ -> CompletableDeferred<TrialExecutionResult>().await() },
            onPublish = {},
            onTimingEvent = { ev, _ -> timingEvents.add(ev) },
            nowElapsedMs = { now },
        )
        runtime.syncEnvironment(env(settings, linkEpoch = 1L), now + 100L)
        assertEquals(AdaptivePhase.VERIFY, runtime.currentState.phase)

        val coordinator = RecoveryCoordinator { now }
        coordinator.update(PhysicalLink("wifi1", "WIFI", validated = true, signature = "s1"))
        now += coordinator.delayMs()
        val ticket = coordinator.take()
        val monitor = ConnectionMonitor()
        val outage = Outage()
        outage.confirm(ConnectionHealth.PATH_UNAVAILABLE)
        val budget = RecoveryBudget({ now }, { 0L })
        val commands = TunnelCommands(this)
        val opReady = CompletableDeferred<Long>()
        val opHold = CompletableDeferred<Unit>()
        assertTrue(commands.submit { id -> opReady.complete(id); opHold.await() })
        val opId = opReady.await()

        var currentHealth = ConnectionHealth.PATH_UNAVAILABLE
        var restoredCalls = 0
        val hevRunning = AtomicBoolean(true)
        val bridgeLostNotified = AtomicBoolean(false)
        val bridgeCheckHeldNetworkLock = AtomicBoolean(true)

        val context = MonitorRoundContext(
            opId = opId,
            ticket = ticket,
            coordinatorIdentity = CoordinatorIdentity(coordinator),
            bridgeGeneration = 1L,
            sessionEpoch = session.sessionEpoch,
            ownerEpoch = ownerEpoch,
            linkEpoch = 1L,
            policyDigest = session.policy?.effectiveSettingsDigest,
            adaptiveActive = true,
        )

        // Simulate HEV dying BEFORE SOCKS5 HTTP 204 completes.
        val probeRound = executeTunnelProbeRound(
            startedElapsedMs = now,
            nowElapsedMs = { now },
            prepareAuth = { if (hevRunning.get()) auth else null },
            runProbe = {
                // HEV stops in-flight right before 204 arrives via SOCKS5.
                hevRunning.set(false)
                now += 40L
                ProbeRoundResult(ActiveProbe.success(40L), null, null, now - 40L, now)
            },
            checkBridgeAfterSuccess = {
                bridgeCheckHeldNetworkLock.set(Thread.holdsLock(networkLock))
                hevRunning.get()
            },
            onBridgeLostAfterSuccess = { bridgeLostNotified.set(true) },
        )

        assertFalse("Bridge re-check must execute outside networkLock", bridgeCheckHeldNetworkLock.get())
        assertTrue("Bridge loss after 204 must be detected", bridgeLostNotified.get())
        assertEquals("Dead HEV must downgrade 204 to LOCAL", ProbeVerdict.LOCAL, probeRound.probe.verdict)

        val applyResult = synchronized(networkLock) {
            MonitorRoundAdmission.applyLocked(
                context = context,
                recovery = coordinator,
                currentBridgeGeneration = 1L,
                currentLinkEpoch = 1L,
                adaptiveSession = session,
                monitor = monitor,
                outage = outage,
                budget = budget,
                commands = commands,
                verdict = probeRound.probe.verdict,
                revision = ticket.revision,
                regular = true,
                initialAutoFailoverEnabled = true,
                initialSelectedProfileId = profileA.id,
                profileId = profileB.id,
                startedAsAdaptive = true,
                stall = false,
                attempted = false,
                isRunning = { true },
                currentHealth = { currentHealth },
                bridgeAlive = !bridgeLostNotified.get(),
                onPublishHealth = { currentHealth = it },
                onRestored = { restoredCalls++ },
            )
        }
        assertTrue(applyResult is MonitorRoundApplyResult.Rejected)
        assertEquals(MonitorRoundRejection.BRIDGE_LOST, (applyResult as MonitorRoundApplyResult.Rejected).reason)
        assertEquals("Dead HEV must never emit RESTORED", 0, restoredCalls)
        assertEquals(ConnectionHealth.PATH_UNAVAILABLE, currentHealth)
        assertEquals(ConnectionHealth.PATH_UNAVAILABLE, outage.failure)
        assertEquals(AdaptivePhase.VERIFY, runtime.currentState.phase)
        assertEquals(0, timingEvents.count { it == "ACTIVE_VERIFIED" })

        // Positive control: HEV remains alive through 204 -> single RESTORED + VERIFY -> WATCH.
        hevRunning.set(true)
        bridgeLostNotified.set(false)
        val okRound = executeTunnelProbeRound(
            startedElapsedMs = now,
            nowElapsedMs = { now },
            prepareAuth = { if (hevRunning.get()) auth else null },
            runProbe = {
                now += 30L
                ProbeRoundResult(ActiveProbe.success(30L), null, null, now - 30L, now)
            },
            checkBridgeAfterSuccess = { hevRunning.get() },
            onBridgeLostAfterSuccess = { bridgeLostNotified.set(true) },
        )
        assertFalse(bridgeLostNotified.get())
        assertEquals(ProbeVerdict.SUCCESS, okRound.probe.verdict)

        val okApply = synchronized(networkLock) {
            MonitorRoundAdmission.applyLocked(
                context = context,
                recovery = coordinator,
                currentBridgeGeneration = 1L,
                currentLinkEpoch = 1L,
                adaptiveSession = session,
                monitor = monitor,
                outage = outage,
                budget = budget,
                commands = commands,
                verdict = okRound.probe.verdict,
                revision = ticket.revision,
                regular = true,
                initialAutoFailoverEnabled = true,
                initialSelectedProfileId = profileA.id,
                profileId = profileB.id,
                startedAsAdaptive = true,
                stall = false,
                attempted = false,
                isRunning = { true },
                currentHealth = { currentHealth },
                bridgeAlive = true,
                onPublishHealth = { currentHealth = it },
                onRestored = { restoredCalls++ },
            )
        } as MonitorRoundApplyResult.Applied
        assertTrue(okApply.adaptiveFollowUpAllowed)
        runtime.onMainRoundCompleted(successEvidence(2L, ticket.revision, now - 30L, now), keyB, now)
        assertEquals(1, restoredCalls)
        assertEquals(ConnectionHealth.RESTORED, currentHealth)
        assertEquals(AdaptivePhase.WATCH, runtime.currentState.phase)
        assertEquals(1, timingEvents.count { it == "ACTIVE_VERIFIED" })

        opHold.complete(Unit)
        runtime.stopSession(now + 100L)
    }

    @Test
    fun p07_commitTimeContextRevalidation_rejectsBridgeOrEpochChangeBeforeSampleOrRestored(): Unit = runBlocking {
        var now = 50_000L
        val profileA = vlessProfile("A", "node-a.example.org")
        val settings = AppSettings(monitorEnabled = true, adaptiveRecovery = true, autoFailoverEnabled = true)
        val keyA = AdaptiveRuntime.buildActiveCandidateKey(profileA, settings)

        val session = AdaptiveSession()
        session.startManualSession(
            rootProfileId = profileA.id,
            rootGroupId = "g1",
            activeProfileId = profileA.id,
            activeKey = keyA,
            settings = settings,
            linkUsable = true,
            linkValidated = true,
            linkEpoch = 3L,
            linkStableAtElapsedMs = 1_000L,
            nowElapsedMs = now,
        )
        val coordinator = RecoveryCoordinator { now }
        coordinator.update(PhysicalLink("wifi1", "WIFI", validated = true, signature = "s1"))
        now += coordinator.delayMs()
        val ticket = coordinator.take()
        val monitor = ConnectionMonitor()
        val outage = Outage()
        outage.confirm(ConnectionHealth.PATH_UNAVAILABLE)
        val budget = RecoveryBudget({ now }, { 0L })
        val commands = TunnelCommands(this)
        val opReady = CompletableDeferred<Long>()
        val opHold = CompletableDeferred<Unit>()
        assertTrue(commands.submit { id -> opReady.complete(id); opHold.await() })
        val opId = opReady.await()

        val context = MonitorRoundContext(
            opId = opId,
            ticket = ticket,
            coordinatorIdentity = CoordinatorIdentity(coordinator),
            bridgeGeneration = 7L,
            sessionEpoch = session.sessionEpoch,
            ownerEpoch = session.ownerEpoch,
            linkEpoch = 3L,
            policyDigest = session.policy?.effectiveSettingsDigest,
            adaptiveActive = true,
        )

        // Simulate bridgeGeneration changing AFTER initial pre-check and BEFORE commit body runs.
        var bridgeReadCount = 0
        var beforeSampleCalls = 0
        var admittedSampleCalls = 0
        var restoredCalls = 0
        var publishedHealth: ConnectionHealth? = null

        val result = MonitorRoundAdmission.applyLocked(
            context = context,
            recovery = coordinator,
            currentBridgeGeneration = 7L,
            currentLinkEpoch = 3L,
            adaptiveSession = session,
            monitor = monitor,
            outage = outage,
            budget = budget,
            commands = commands,
            verdict = ProbeVerdict.SUCCESS,
            revision = ticket.revision,
            regular = true,
            initialAutoFailoverEnabled = true,
            initialSelectedProfileId = profileA.id,
            profileId = profileA.id,
            startedAsAdaptive = true,
            stall = false,
            attempted = false,
            isRunning = { true },
            currentHealth = { ConnectionHealth.PATH_UNAVAILABLE },
            currentBridgeGenerationProvider = {
                bridgeReadCount++
                if (bridgeReadCount == 1) 7L else 8L
            },
            onBeforeSample = { beforeSampleCalls++ },
            onAdmittedSample = { admittedSampleCalls++ },
            onPublishHealth = { publishedHealth = it },
            onRestored = { restoredCalls++ },
        )

        assertTrue(result is MonitorRoundApplyResult.Rejected)
        assertEquals(MonitorRoundRejection.BRIDGE_CHANGED, (result as MonitorRoundApplyResult.Rejected).reason)
        assertEquals(0, beforeSampleCalls)
        assertEquals(0, admittedSampleCalls)
        assertEquals(0, restoredCalls)
        assertNull(publishedHealth)
        assertEquals(ConnectionHealth.PATH_UNAVAILABLE, outage.failure)

        opHold.complete(Unit)
    }

    @Test
    fun a03_monitorWakeBefore1500ms_blocksEarlyVerify_allowsLocalFault_andReleasesAt1500ms(): Unit = runBlocking {
        var now = 60_000L
        val coordinator = RecoveryCoordinator { now }
        coordinator.update(PhysicalLink("wifi1", "WIFI", validated = true, signature = "s1"))
        // Link is already settled before reload/adopt (recovery.delayMs() == 0L).
        now += coordinator.delayMs()
        coordinator.take()
        assertEquals(0L, coordinator.delayMs())

        val gate = MonitorInitialDelayGate(initialNotBeforeElapsedMs = now + 1_500L)
        assertEquals(1_500L, gate.remainingMs(now))

        // Early monitorWake at +100ms, +500ms, +1499ms MUST NOT issue a ticket for VERIFY.
        for ((deltaMs, expectedRemaining) in listOf(100L to 1_400L, 400L to 1_000L, 999L to 1L)) {
            now += deltaMs
            val (ticket, nextWait) = gate.resolveWakeLocked(coordinator, now)
            assertNull("Early wake before 1500ms must not take ticket", ticket)
            assertEquals(expectedRemaining, nextWait)
        }

        // At exact 1500ms boundary -> ticket is issued and VERIFY may proceed.
        now += 1L
        val (readyTicket, readyWait) = gate.resolveWakeLocked(coordinator, now)
        assertNotNull("Ticket must be issued once full 1500ms elapsed", readyTicket)
        assertEquals(0L, readyWait)
        assertTrue(readyTicket!!.present && readyTicket.ready && !readyTicket.local)

        // After repair re-arms 1500ms delay, an early wake is held back again,
        // while a genuine local fault bypasses the delay immediately.
        gate.arm(now + 1_500L)
        now += 200L
        val (heldAfterRepair, remAfterRepair) = gate.resolveWakeLocked(coordinator, now)
        assertNull(heldAfterRepair)
        assertEquals(1_300L, remAfterRepair)

        assertTrue(coordinator.localSignal())
        val (localTicket, localWait) = gate.resolveWakeLocked(coordinator, now)
        assertNotNull("Local fault must bypass initial 1500ms delay", localTicket)
        assertTrue(localTicket!!.local)
        assertEquals(0L, localWait)
    }
}
