package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.BuildConfig
import com.mirage.vpn.core.ActiveProbe
import com.mirage.vpn.core.NativeCandidateProbe
import com.mirage.vpn.core.NativeProbeTypedResult
import com.mirage.vpn.core.ProbeAdmission
import com.mirage.vpn.core.ProbeAttemptOutcome
import com.mirage.vpn.core.ProbeDestination
import com.mirage.vpn.core.ProbeStage
import com.mirage.vpn.core.ProbeVerdict
import com.mirage.vpn.data.AdaptiveFeatures
import com.mirage.vpn.data.AdaptiveLibrarySnapshot
import com.mirage.vpn.data.AdaptiveOutcome
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AdaptiveReason
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.parser.SubscriptionParser
import com.mirage.vpn.vpn.FailoverPingContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class ParallelWaveTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeSlotBackend(
        private val onExecute: suspend (ProbeRunRequest) -> ProbeDoneResponse,
        private val cleanupFailed: AtomicBoolean = AtomicBoolean(false),
    ) : ProbeSlotBackend {
        val executions = AtomicInteger(0)
        val closed = AtomicBoolean(false)

        override suspend fun executeXray(request: ProbeRunRequest): ProbeDoneResponse {
            executions.incrementAndGet()
            return onExecute(request)
        }

        override fun hasUnconfirmedCleanup(): Boolean = cleanupFailed.get()

        override fun close() {
            closed.set(true)
        }
    }

    private fun doneResponse(
        requestId: Long,
        outcome: AdaptiveOutcome,
        engine: EngineKind? = EngineKind.XRAY,
        finishedMs: Long = 1_000L,
    ) = ProbeDoneResponse(
        requestId = requestId,
        outcome = outcome,
        actualEngine = engine,
        elapsedBucket = 1,
        finishedElapsedMs = finishedMs,
    )

    private fun sampleRequest(id: Long) = ProbeRunRequest(
        requestId = id,
        profileId = "p$id",
        strategyId = StrategyId.BASE,
        expectedConfigDigest = "11111111111111111111111111111111",
        settingsDigest = "22222222222222222222222222222222",
        nonce = "33333333333333333333333333333333",
        networkHandle = 1L,
        expiresElapsedMs = 60_000L,
    )

    private fun vlessProfile(id: String, host: String, groupId: String = "g1", uuidSuffix: String = id.lowercase().padEnd(12, '0').take(12).map { if (it in '0'..'9' || it in 'a'..'f') it else 'a' }.joinToString("")): VpnProfile {
        val uuid = "11111111-1111-1111-1111-$uuidSuffix"
        val parsed = SubscriptionParser.parse(
            "vless://$uuid@$host:443?encryption=none&security=tls&sni=$host&type=tcp#$id",
        ).single()
        return parsed.copy(id = id, subscriptionId = groupId)
    }

    private fun hy2Profile(id: String, host: String, groupId: String = "g1"): VpnProfile {
        val parsed = SubscriptionParser.parse(
            "hysteria2://secret-$id@$host:443?sni=$host#$id",
        ).single()
        return parsed.copy(id = id, subscriptionId = groupId)
    }

    private fun transportEvidence(roundId: Long, nowMs: Long): RoundEvidence = RoundEvidence(
        roundId = roundId,
        operationId = 1L,
        revision = 1L,
        primary = ProbeAttemptOutcome(
            ProbeDestination.PRIMARY,
            ProbeVerdict.TRANSPORT,
            ProbeStage.CONNECT,
            true,
            false,
            1_500L,
        ),
        secondary = ProbeAttemptOutcome(
            ProbeDestination.SECONDARY,
            ProbeVerdict.TRANSPORT,
            ProbeStage.CONNECT,
            true,
            false,
            1_500L,
        ),
        startedElapsedMs = nowMs - 200L,
        finishedElapsedMs = nowMs,
        probe = ActiveProbe.failure(ProbeStage.CONNECT, RuntimeException("transport")),
        cancelled = false,
    )

    @Test
    fun defaultMaxProbeSlotsRemainsOneUntilStandVerified() {
        assertEquals(1, AdaptiveFeatures.maxProbeSlots)
        assertEquals(1, AdaptiveRuntimeFeatures.MAX_PROBE_SLOTS)
    }

    @Test
    fun poolEnforcesSingleSharedLimitAcrossXXAndXH() = runBlocking {
        val dir = tempFolder.newFolder("pool-shared-limit")
        val admission = ProbeAdmission(File(dir, ProbeAdmission.LOCK_FILE_NAME), kotlinx.coroutines.sync.Mutex())
        val slot0Entered = CompletableDeferred<Unit>()
        val slot1Entered = CompletableDeferred<Unit>()
        val releaseAll = CompletableDeferred<Unit>()

        val backend0 = FakeSlotBackend(onExecute = { req ->
            slot0Entered.complete(Unit)
            releaseAll.await()
            doneResponse(req.requestId, AdaptiveOutcome.VERIFIED)
        })
        val backend1 = FakeSlotBackend(onExecute = { req ->
            slot1Entered.complete(Unit)
            releaseAll.await()
            doneResponse(req.requestId, AdaptiveOutcome.VERIFIED)
        })
        val nativeProbe = NativeCandidateProbe(ownerPrefix = "adaptive-test")

        var allowedSlots = 2
        val pool = CandidateProbePool(
            admission = admission,
            xrayBackends = listOf(backend0, backend1),
            nativeProbe = nativeProbe,
            nativeHy2Allowed = { true },
            maxConcurrentSlots = { allowedSlots },
            nowElapsedMs = { 1_000L },
        )

        // 1. X + X allowed under shared limit 2; 3rd (H) must be BUSY (not separate limit).
        val j0 = async(Dispatchers.Default) { pool.runSingleXrayProbe(sampleRequest(1L)) }
        slot0Entered.await()
        val j1 = async(Dispatchers.Default) { pool.runSingleXrayProbe(sampleRequest(2L)) }
        slot1Entered.await()
        assertEquals(2, pool.activeSlotCount())

        // External ProbeAdmission must observe busy while shared wave lease is held.
        assertEquals(null, admission.tryAcquire())

        val thirdNative = pool.runSingleNativeHy2Probe(
            requestId = 3L,
            binaryFile = File(dir, "hy2"),
            cacheDir = dir,
            rawConfigJson = "{}",
            expiresElapsedMs = 60_000L,
            runner = { _, _ -> NativeProbeTypedResult(AdaptiveOutcome.VERIFIED, elapsedMs = 100L, finishedElapsedMs = 1_100L) },
        )
        assertEquals(AdaptiveOutcome.BUSY, thirdNative.outcome)

        releaseAll.complete(Unit)
        assertEquals(AdaptiveOutcome.VERIFIED, j0.await().outcome)
        assertEquals(AdaptiveOutcome.VERIFIED, j1.await().outcome)
        assertEquals(0, pool.activeSlotCount())

        // Lease released once both slots finish.
        val leaseCheck = admission.tryAcquire()
        assertNotNull(leaseCheck)
        leaseCheck?.close()

        // 2. X + H shares the same limit 2: while 1 Xray + 1 Native run, 2nd Xray AND 2nd Native get BUSY.
        val xEntered = CompletableDeferred<Unit>()
        val hEntered = CompletableDeferred<Unit>()
        val releaseXH = CompletableDeferred<Unit>()
        val b0 = FakeSlotBackend(onExecute = { req ->
            xEntered.complete(Unit)
            releaseXH.await()
            doneResponse(req.requestId, AdaptiveOutcome.VERIFIED, finishedMs = 2_000L)
        })
        val b1 = FakeSlotBackend(onExecute = { req ->
            doneResponse(req.requestId, AdaptiveOutcome.VERIFIED, finishedMs = 2_000L)
        })
        val poolXH = CandidateProbePool(
            admission = admission,
            xrayBackends = listOf(b0, b1),
            nativeProbe = nativeProbe,
            nativeHy2Allowed = { true },
            maxConcurrentSlots = { 2 },
            nowElapsedMs = { 2_000L },
        )
        val xJob = async(Dispatchers.Default) { poolXH.runSingleXrayProbe(sampleRequest(10L)) }
        xEntered.await()
        val hJob = async(Dispatchers.Default) {
            poolXH.runSingleNativeHy2Probe(
                requestId = 11L,
                binaryFile = File(dir, "hy2"),
                cacheDir = dir,
                rawConfigJson = "{}",
                expiresElapsedMs = 60_000L,
                runner = { _, _ ->
                    hEntered.complete(Unit)
                    releaseXH.await()
                    NativeProbeTypedResult(AdaptiveOutcome.VERIFIED, elapsedMs = 100L, finishedElapsedMs = 2_100L)
                },
            )
        }
        hEntered.await()
        assertEquals(2, poolXH.activeSlotCount())
        // 3rd Xray is BUSY even though b1 is idle -> proves single shared limit!
        assertEquals(AdaptiveOutcome.BUSY, poolXH.runSingleXrayProbe(sampleRequest(12L)).outcome)
        // 2nd Native is BUSY as well.
        assertEquals(
            AdaptiveOutcome.BUSY,
            poolXH.runSingleNativeHy2Probe(
                requestId = 13L,
                binaryFile = File(dir, "hy2"),
                cacheDir = dir,
                rawConfigJson = "{}",
                expiresElapsedMs = 60_000L,
                runner = { _, _ -> NativeProbeTypedResult(AdaptiveOutcome.VERIFIED, elapsedMs = 50L, finishedElapsedMs = 2_100L) },
            ).outcome,
        )
        assertEquals(0, b1.executions.get())

        releaseXH.complete(Unit)
        assertEquals(AdaptiveOutcome.VERIFIED, xJob.await().outcome)
        assertEquals(AdaptiveOutcome.VERIFIED, hJob.await().outcome)

        // 3. With maxConcurrentSlots = 1, 2nd slot always gets BUSY.
        allowedSlots = 1
        val s0 = CompletableDeferred<Unit>()
        val s0Release = CompletableDeferred<Unit>()
        val pool1 = CandidateProbePool(
            admission = admission,
            xrayBackends = listOf(
                FakeSlotBackend(onExecute = { req ->
                    s0.complete(Unit)
                    s0Release.await()
                    doneResponse(req.requestId, AdaptiveOutcome.VERIFIED, finishedMs = 3_000L)
                }),
                b1,
            ),
            maxConcurrentSlots = { 1 },
            nowElapsedMs = { 3_000L },
        )
        val first = async(Dispatchers.Default) { pool1.runSingleXrayProbe(sampleRequest(20L)) }
        s0.await()
        assertEquals(AdaptiveOutcome.BUSY, pool1.runSingleXrayProbe(sampleRequest(21L)).outcome)
        s0Release.complete(Unit)
        assertEquals(AdaptiveOutcome.VERIFIED, first.await().outcome)

        pool.close()
        poolXH.close()
        pool1.close()
    }

    @Test
    fun cleanupFailureInSecondSlotBlocksPoolAndAdmission() = runBlocking {
        val dir = tempFolder.newFolder("pool-cleanup-fail")
        val slot1Failed = AtomicBoolean(true)
        val pool = CandidateProbePool(
            admission = ProbeAdmission(File(dir, ProbeAdmission.LOCK_FILE_NAME), kotlinx.coroutines.sync.Mutex()),
            xrayBackends = listOf(
                FakeSlotBackend({ req -> doneResponse(req.requestId, AdaptiveOutcome.VERIFIED) }),
                FakeSlotBackend({ req -> doneResponse(req.requestId, AdaptiveOutcome.CLEANUP_FAILED, null) }, slot1Failed),
            ),
            maxConcurrentSlots = { 2 },
            nowElapsedMs = { 1_000L },
        )
        assertFalse(pool.isAllSlotsClean())
        assertEquals(AdaptiveOutcome.CLEANUP_FAILED, pool.runSingleXrayProbe(sampleRequest(1L)).outcome)
        pool.close()
    }

    @Test
    fun secondSlotIsCappedByRemainingSharedProbeBudget() {
        val pA = vlessProfile("pA", "a.example", uuidSuffix = "000000000001")
        val pB = vlessProfile("pB", "b.example", uuidSuffix = "000000000002")
        val pC = vlessProfile("pC", "c.example", uuidSuffix = "000000000003")
        val group = SubscriptionGroup("g1", "Main", "https://sub.example")
        val settings = AppSettings(
            adaptiveRecovery = true,
            autoFailoverEnabled = true,
            adaptiveConsentVersion = com.mirage.vpn.data.ADAPTIVE_CONSENT_SCHEMA_VERSION,
            adaptiveDualSlotConsent = true,
        )

        // 5 probes already launched in last 2m -> only 1 slot left in shared budget (6/2m).
        val now = 100_000L
        val ledger = SearchLedger(
            probeStarts = listOf(50_000L, 60_000L, 70_000L, 80_000L, 90_000L),
        )
        assertEquals(1, ledger.remainingProbeBudget(now, screenOffOrPowerSave = false))

        val controller = AdaptiveController(
            planWave = { state, ts ->
                CandidatePlanner.nextWave(
                    PlannerInput(
                        profiles = listOf(pA, pB, pC),
                        groups = listOf(group),
                        settings = settings,
                        rootProfileId = pA.id,
                        rootGroupId = group.id,
                        activeProfileId = pA.id,
                        pingContext = FailoverPingContext(PingNetworkType.CELLULAR, settings.hy2ViaXray),
                        nowEpochSec = 1000L,
                        nowElapsedMs = ts,
                        maxWaveSize = 2,
                    ),
                    state.ledger,
                )
            },
        )
        val initial = AdaptiveState(
            phase = AdaptivePhase.HELD,
            rootProfileId = pA.id,
            rootGroupId = group.id,
            activeProfileId = pA.id,
            activeKey = AdaptiveRuntime.buildActiveCandidateKey(pA, settings),
            adaptiveAllowed = true,
            linkUsable = true,
            linkValidated = true,
            held = true,
            trafficHeld = true,
            ledger = ledger,
        )

        val transition = controller.reduce(initial, AdaptiveEvent.TimerWake, now)
        val launches = transition.effects.filterIsInstance<AdaptiveEffect.LaunchTrial>()
        assertEquals(1, launches.size)
        assertEquals(0, transition.state.ledger.remainingProbeBudget(now, screenOffOrPowerSave = false))
        assertEquals(SearchLedger.MAX_PROBES_2M - 1, transition.state.ledger.probeStarts.size)
        val afterAcquire = controller.reduce(
            transition.state,
            AdaptiveEvent.TrialSlotAcquired(launches[0].requestId, now + 50L),
            now + 50L,
        )
        assertEquals(SearchLedger.MAX_PROBES_2M, afterAcquire.state.ledger.probeStarts.size)
        assertTrue(afterAcquire.state.ledger.reservedLaunches.isEmpty())
    }

    @Test
    fun hungBCancelsWhenCVerifiesAfter400msStaggerAndBDoesNotGetPenalized() {
        val pA = vlessProfile("pA", "a.example")
        val pB = vlessProfile("pB", "b.example")
        val pC = hy2Profile("pC", "c.example")
        val group = SubscriptionGroup("g1", "Main", "https://sub.example")
        val settings = AppSettings(
            adaptiveRecovery = true,
            autoFailoverEnabled = true,
            hy2ViaXray = true,
            adaptiveConsentVersion = com.mirage.vpn.data.ADAPTIVE_CONSENT_SCHEMA_VERSION,
            adaptiveDualSlotConsent = true,
        )

        val controller = AdaptiveController(
            planWave = { state, ts ->
                CandidatePlanner.nextWave(
                    PlannerInput(
                        profiles = listOf(pA, pB, pC),
                        groups = listOf(group),
                        settings = settings,
                        rootProfileId = pA.id,
                        rootGroupId = group.id,
                        activeProfileId = pA.id,
                        pingContext = FailoverPingContext(PingNetworkType.CELLULAR, settings.hy2ViaXray),
                        nowEpochSec = 1000L,
                        nowElapsedMs = ts,
                        maxWaveSize = 2,
                    ),
                    state.ledger,
                )
            },
        )

        val start = controller.reduce(
            AdaptiveState(),
            AdaptiveEvent.StartSession(
                sessionEpoch = 1L,
                ownerEpoch = 1L,
                rootProfileId = pA.id,
                rootGroupId = group.id,
                activeProfileId = pA.id,
                activeKey = AdaptiveRuntime.buildActiveCandidateKey(pA, settings),
                adaptiveAllowed = true,
                linkUsable = true,
                linkValidated = true,
                linkEpoch = 1L,
                linkStableAtElapsedMs = 0L,
            ),
            10_000L,
        ).state

        val afterFirst = controller.reduce(
            start,
            AdaptiveEvent.MainRoundCompleted(transportEvidence(1L, 12_000L), start.activeKey!!),
            12_000L,
        ).state
        val searchTransition = controller.reduce(
            afterFirst,
            AdaptiveEvent.MainRoundCompleted(transportEvidence(2L, 15_500L), start.activeKey),
            15_500L,
        )

        val launches = searchTransition.effects.filterIsInstance<AdaptiveEffect.LaunchTrial>()
        if (!BuildConfig.DEBUG) {
            assertEquals(1, AdaptiveRuntimeFeatures.maxProbeSlots)
            assertEquals(1, launches.size)
            return
        }
        assertEquals(2, launches.size)
        assertEquals(0L, launches[0].delayMs)
        assertEquals(AdaptiveController.SECOND_SLOT_STAGGER_MS, launches[1].delayMs)

        val controlReqId = searchTransition.state.controlProbeRequestId!!
        val slot0Req = launches[0].requestId
        val slot1Req = launches[1].requestId

        // Slot 1 (second candidate) succeeds at +550 ms while slot 0 is still hung and control probe is still running.
        val afterCVerified = controller.reduce(
            searchTransition.state,
            AdaptiveEvent.TrialCompleted(slot1Req, AdaptiveOutcome.VERIFIED, 16_050L),
            16_050L,
        )
        // Slot 0 must be cancelled immediately upon ready winner.
        assertTrue(afterCVerified.effects.any { it is AdaptiveEffect.CancelTrial && it.requestId == slot0Req })

        // Control probe confirms failure at +600 ms.
        val afterControl = controller.reduce(
            afterCVerified.state,
            AdaptiveEvent.ControlProbeCompleted(controlReqId, transportEvidence(controlReqId, 16_100L)),
            16_100L,
        )
        assertTrue(afterControl.state.awaitingCleanupForAdmit)

        // Slot 0 finishes cancellation -> no penalty on slot 0, winner admitted.
        val afterSlot0Cancelled = controller.reduce(
            afterControl.state,
            AdaptiveEvent.TrialCompleted(slot0Req, AdaptiveOutcome.CANCELLED, 16_150L),
            16_150L,
        )
        assertFalse(afterSlot0Cancelled.state.ledger.isBlocked(launches[0].candidate.key, 16_150L))
        assertFalse(afterSlot0Cancelled.state.ledger.isAttemptedThisPass(launches[0].candidate.key))
        val admitted = afterSlot0Cancelled.effects.filterIsInstance<AdaptiveEffect.Admit>()
        assertEquals(1, admitted.size)
        assertEquals(launches[1].candidate.profileId, admitted.single().candidate.profileId)
    }

    @Test
    fun secondSlotStartsImmediatelyOnFastFailureOfFirstSlot() = runBlocking {
        val pA = vlessProfile("pA", "a.example", uuidSuffix = "000000000001")
        val pB = vlessProfile("pB", "b.example", uuidSuffix = "000000000002")
        val pC = vlessProfile("pC", "c.example", uuidSuffix = "000000000003")
        val group = SubscriptionGroup("g1", "Main")
        val settings = AppSettings(
            adaptiveRecovery = true,
            autoFailoverEnabled = true,
            adaptiveConsentVersion = com.mirage.vpn.data.ADAPTIVE_CONSENT_SCHEMA_VERSION,
            adaptiveDualSlotConsent = true,
        )
        val activeKey = AdaptiveRuntime.buildActiveCandidateKey(pA, settings)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val session = AdaptiveSession()
            session.startManualSession(
                rootProfileId = pA.id,
                rootGroupId = group.id,
                activeProfileId = pA.id,
                activeKey = activeKey,
                settings = settings,
                linkUsable = true,
                linkValidated = true,
                linkEpoch = 1L,
                linkStableAtElapsedMs = 0L,
                nowElapsedMs = 10_000L,
            )
            val secondStartedAt = CompletableDeferred<Long>()
            val startWallMs = AtomicLong(0L)
            val runtime = AdaptiveRuntime(
                session = session,
                sessionEpoch = session.sessionEpoch,
                ownerEpoch = session.ownerEpoch,
                scope = scope,
                onWake = {},
                readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(pA, pB, pC), settings, "s1") },
                runControlProbe = { CompletableDeferred<RoundEvidence>().await() },
                runTrial = { candidate, _, _, _ ->
                    if (candidate.ordinal == 0) {
                        TrialExecutionResult(AdaptiveOutcome.TRANSPORT, 15_510L)
                    } else {
                        secondStartedAt.complete(System.nanoTime())
                        CompletableDeferred<TrialExecutionResult>().await()
                    }
                },
                onPublish = {},
                maxProbeSlots = { 2 },
                nowElapsedMs = { 15_500L },
                dryRunSwitch = true,
            )

            runtime.onMainRoundCompleted(transportEvidence(1L, 12_000L), activeKey, 12_000L)
            startWallMs.set(System.nanoTime())
            runtime.onMainRoundCompleted(transportEvidence(2L, 15_500L), activeKey, 15_500L)

            if (!BuildConfig.DEBUG) {
                assertEquals(1, AdaptiveRuntimeFeatures.maxProbeSlots)
                assertEquals(1, runtime.currentState.inFlight.size)
                runtime.closeOwner()
                return@runBlocking
            }
            val elapsedMs = (kotlinx.coroutines.withTimeout(5_000L) { secondStartedAt.await() } - startWallMs.get()) / 1_000_000L
            assertTrue("Expected fast wake < 300ms instead of 400ms stagger, got ${elapsedMs}ms", elapsedMs < 300L)
            runtime.stopSession(15_600L)
        } finally {
            scope.finishTestJobs()
        }
    }

    @Test
    fun secondSlotDisabledOnConstrainedMemoryScreenOffAndDozeAndZeroOnCritical() {
        val pA = vlessProfile("pA", "a.example", uuidSuffix = "000000000001")
        val pB = vlessProfile("pB", "b.example", uuidSuffix = "000000000002")
        val pC = vlessProfile("pC", "c.example", uuidSuffix = "000000000003")
        val group = SubscriptionGroup("g1", "Main")
        val settings = AppSettings(
            adaptiveRecovery = true,
            autoFailoverEnabled = true,
            adaptiveConsentVersion = com.mirage.vpn.data.ADAPTIVE_CONSENT_SCHEMA_VERSION,
            adaptiveDualSlotConsent = true,
        )

        fun waveSizeFor(pressure: MemoryPressure, screenOff: Boolean, dozing: Boolean): Int {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val now = AtomicLong(10_000L)
                val launched = CopyOnWriteArrayList<Long>()
                val activeKey = AdaptiveRuntime.buildActiveCandidateKey(pA, settings)
                val session = AdaptiveSession()
                session.startManualSession(
                    rootProfileId = pA.id,
                    rootGroupId = group.id,
                    activeProfileId = pA.id,
                    activeKey = activeKey,
                    settings = settings,
                    linkUsable = true,
                    linkValidated = true,
                    linkEpoch = 1L,
                    linkStableAtElapsedMs = 0L,
                    screenOffOrPowerSave = screenOff,
                    nowElapsedMs = now.get(),
                )
                val runtime = AdaptiveRuntime(
                    session = session,
                    sessionEpoch = session.sessionEpoch,
                    ownerEpoch = session.ownerEpoch,
                    scope = scope,
                    onWake = {},
                    readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(pA, pB, pC), settings, "s1") },
                    runControlProbe = { CompletableDeferred<RoundEvidence>().await() },
                    runTrial = { _, _, _, reqId ->
                        launched.add(reqId)
                        CompletableDeferred<TrialExecutionResult>().await()
                    },
                    onPublish = {},
                    memoryPressure = { pressure },
                    maxProbeSlots = { 2 },
                    nowElapsedMs = now::get,
                    dryRunSwitch = true,
                )
                val env = AdaptiveEnvironmentSnapshot(
                    settings = settings,
                    linkEligibility = AdaptiveLinkEligibility.Eligible(
                        networkHandle = 1L,
                        validated = true,
                        pingNetworkType = PingNetworkType.CELLULAR,
                        reason = AdaptiveReason.NONE,
                        weakNetworkHint = false,
                    ),
                    linkSnapshot = AdaptiveLinkSnapshot(
                        registrationEpoch = 1L,
                        linkEpoch = 1L,
                        networkHandle = 1L,
                        changedAtElapsedMs = 0L,
                    ),
                    dozing = dozing,
                    screenOffOrPowerSave = screenOff,
                    libraryStamp = "s1",
                )
                runtime.syncEnvironment(env, now.get())
                now.set(12_000L)
                runtime.onMainRoundCompleted(transportEvidence(1L, 12_000L), activeKey, 12_000L)
                now.set(15_500L)
                runtime.onMainRoundCompleted(transportEvidence(2L, 15_500L), activeKey, 15_500L)
                val inFlightCount = runtime.currentState.inFlight.size
                runtime.stopSession(15_600L)
                return inFlightCount
            } finally {
                scope.cancel()
            }
        }

        assertEquals(if (BuildConfig.DEBUG) 2 else 1, waveSizeFor(MemoryPressure.NORMAL, screenOff = false, dozing = false))
        assertEquals(1, waveSizeFor(MemoryPressure.CONSTRAINED, screenOff = false, dozing = false))
        assertEquals(1, waveSizeFor(MemoryPressure.NORMAL, screenOff = true, dozing = false))
        assertEquals(0, waveSizeFor(MemoryPressure.NORMAL, screenOff = false, dozing = true))
        assertEquals(0, waveSizeFor(MemoryPressure.CRITICAL, screenOff = false, dozing = false))
    }

    @Test
    fun thirtyPairedTrialsOneVsTwoSlotsWithHungFirstCandidateShowAtLeast20PercentP95Reduction() {
        val pA = vlessProfile("pA", "a.example", uuidSuffix = "000000000001")
        val pB = vlessProfile("pB", "b.example", uuidSuffix = "000000000002")
        val pC = vlessProfile("pC", "c.example", uuidSuffix = "000000000003")
        val group = SubscriptionGroup("g1", "Main")
        val settings = AppSettings(
            adaptiveRecovery = true,
            autoFailoverEnabled = true,
            adaptiveConsentVersion = com.mirage.vpn.data.ADAPTIVE_CONSENT_SCHEMA_VERSION,
            adaptiveDualSlotConsent = true,
        )

        // Deterministic 30 paired trials (spec card 11): B hangs until 8_000 ms timeout;
        // C responds with VERIFIED in 110..150 ms; adopt + HEV + main 204 overhead = 900..1000 ms.
        val oneSlotLatenciesMs = LongArray(30)
        val twoSlotLatenciesMs = LongArray(30)

        for (pair in 0 until 30) {
            val cRttMs = 110L + (pair % 5) * 10L
            val adoptAndVerifyMs = 900L + (pair % 3) * 50L
            val one = simulatePairRecoveryMs(
                profiles = listOf(pA, pB, pC),
                group = group,
                settings = settings,
                maxSlots = 1,
                bTimeoutMs = ProbeProtocol.TOTAL_PROBE_TIMEOUT_MS,
                cRttMs = cRttMs,
                adoptAndVerifyMs = adoptAndVerifyMs,
            )
            val two = simulatePairRecoveryMs(
                profiles = listOf(pA, pB, pC),
                group = group,
                settings = settings,
                maxSlots = 2,
                bTimeoutMs = ProbeProtocol.TOTAL_PROBE_TIMEOUT_MS,
                cRttMs = cRttMs,
                adoptAndVerifyMs = adoptAndVerifyMs,
            )
            if (!BuildConfig.DEBUG) {
                // In Release, maxProbeSlots stays 1 so two-slot reduction does not apply, while 1-slot BASE runs normally.
                assertNotNull(one)
                assertEquals(1, AdaptiveRuntimeFeatures.maxProbeSlots)
                continue
            }
            oneSlotLatenciesMs[pair] = checkNotNull(one)
            twoSlotLatenciesMs[pair] = checkNotNull(two)
        }

        if (!BuildConfig.DEBUG) return // Dual-slot (:adaptive1) stays disabled in Release.
        val p95One = percentile95(oneSlotLatenciesMs)
        val p95Two = percentile95(twoSlotLatenciesMs)
        val reductionRatio = (p95One - p95Two).toDouble() / p95One.toDouble()

        assertTrue(
            "Expected >= 20% p95 reduction, got 1-slot=${p95One}ms vs 2-slot=${p95Two}ms (${reductionRatio * 100}%)",
            reductionRatio >= 0.20,
        )
        assertTrue("Expected 2-slot p95 <= 15s target, got ${p95Two}ms", p95Two <= 15_000L)
    }

    private fun simulatePairRecoveryMs(
        profiles: List<VpnProfile>,
        group: SubscriptionGroup,
        settings: AppSettings,
        maxSlots: Int,
        bTimeoutMs: Long,
        cRttMs: Long,
        adoptAndVerifyMs: Long,
    ): Long? {
        val controller = AdaptiveController(
            planWave = { state, ts ->
                CandidatePlanner.nextWave(
                    PlannerInput(
                        profiles = profiles,
                        groups = listOf(group),
                        settings = settings,
                        rootProfileId = profiles[0].id,
                        rootGroupId = group.id,
                        activeProfileId = profiles[0].id,
                        pingContext = FailoverPingContext(PingNetworkType.CELLULAR, settings.hy2ViaXray),
                        nowEpochSec = 1000L,
                        nowElapsedMs = ts,
                        maxWaveSize = maxSlots,
                    ),
                    state.ledger,
                )
            },
            jitter = { 0.0 },
        )
        val tConfirm = 20_000L
        val activeKey = AdaptiveRuntime.buildActiveCandidateKey(profiles[0], settings)
        var state = controller.reduce(
            AdaptiveState(),
            AdaptiveEvent.StartSession(
                sessionEpoch = 1L,
                ownerEpoch = 1L,
                rootProfileId = profiles[0].id,
                rootGroupId = group.id,
                activeProfileId = profiles[0].id,
                activeKey = activeKey,
                adaptiveAllowed = true,
                linkUsable = true,
                linkValidated = true,
                linkEpoch = 1L,
                linkStableAtElapsedMs = 0L,
            ),
            10_000L,
        ).state

        // First & second confirmed failures on A.
        state = controller.reduce(
            state,
            AdaptiveEvent.MainRoundCompleted(transportEvidence(1L, tConfirm - 3_500L), activeKey),
            tConfirm - 3_500L,
        ).state
        var tr = controller.reduce(
            state,
            AdaptiveEvent.MainRoundCompleted(transportEvidence(2L, tConfirm), activeKey),
            tConfirm,
        )
        state = tr.state

        if (!BuildConfig.DEBUG && maxSlots == 2) {
            val launches = tr.effects.filterIsInstance<AdaptiveEffect.LaunchTrial>()
            assertEquals(1, launches.size)
            return null
        }
        if (maxSlots == 2) {
            val launches = tr.effects.filterIsInstance<AdaptiveEffect.LaunchTrial>()
            assertEquals(2, launches.size)
            val ctrlId = state.controlProbeRequestId!!
            val bReq = launches[0].requestId
            val cReq = launches[1].requestId
            val tCVerified = tConfirm + AdaptiveController.SECOND_SLOT_STAGGER_MS + cRttMs

            state = controller.reduce(
                state,
                AdaptiveEvent.ControlProbeCompleted(ctrlId, transportEvidence(ctrlId, tConfirm + 300L)),
                tConfirm + 300L,
            ).state
            state = controller.reduce(
                state,
                AdaptiveEvent.TrialCompleted(cReq, AdaptiveOutcome.VERIFIED, tCVerified),
                tCVerified,
            ).state
            val tAdmit = tCVerified + 50L
            tr = controller.reduce(
                state,
                AdaptiveEvent.TrialCompleted(bReq, AdaptiveOutcome.CANCELLED, tAdmit),
                tAdmit,
            )
            assertTrue(tr.effects.any { it is AdaptiveEffect.Admit })
            return (tAdmit + adoptAndVerifyMs) - tConfirm
        } else {
            val launches1 = tr.effects.filterIsInstance<AdaptiveEffect.LaunchTrial>()
            assertEquals(1, launches1.size)
            val ctrlId1 = state.controlProbeRequestId!!
            val bReq = launches1[0].requestId

            state = controller.reduce(
                state,
                AdaptiveEvent.ControlProbeCompleted(ctrlId1, transportEvidence(ctrlId1, tConfirm + 300L)),
                tConfirm + 300L,
            ).state
            val tBTimeout = tConfirm + bTimeoutMs
            tr = controller.reduce(
                state,
                AdaptiveEvent.TrialCompleted(bReq, AdaptiveOutcome.TIMEOUT, tBTimeout),
                tBTimeout,
            )
            state = tr.state
            assertEquals(AdaptivePhase.BACKOFF, state.phase)

            val tBackoffDone = state.nextRetryAtElapsedMs
            state = controller.reduce(state, AdaptiveEvent.TimerWake, tBackoffDone).state
            state = controller.reduce(
                state,
                AdaptiveEvent.MainRoundCompleted(transportEvidence(3L, tBackoffDone), activeKey),
                tBackoffDone,
            ).state
            val tWave2 = tBackoffDone + AdaptiveController.CONFIRM_MIN_DELAY_MS + 500L
            tr = controller.reduce(
                state,
                AdaptiveEvent.MainRoundCompleted(transportEvidence(4L, tWave2), activeKey),
                tWave2,
            )
            state = tr.state
            val launches2 = tr.effects.filterIsInstance<AdaptiveEffect.LaunchTrial>()
            assertEquals(1, launches2.size)
            val ctrlId2 = state.controlProbeRequestId!!
            val cReq = launches2[0].requestId

            val tCtrl2 = tWave2 + 300L
            state = controller.reduce(
                state,
                AdaptiveEvent.ControlProbeCompleted(ctrlId2, transportEvidence(ctrlId2, tCtrl2)),
                tCtrl2,
            ).state
            val tAdmit = maxOf(tCtrl2, tWave2 + cRttMs)
            tr = controller.reduce(
                state,
                AdaptiveEvent.TrialCompleted(cReq, AdaptiveOutcome.VERIFIED, tAdmit),
                tAdmit,
            )
            assertTrue(tr.effects.any { it is AdaptiveEffect.Admit })
            return (tAdmit + adoptAndVerifyMs) - tConfirm
        }
    }

    private fun percentile95(values: LongArray): Long {
        val sorted = values.sortedArray()
        val idx = ((sorted.size * 0.95).toInt() - 1).coerceIn(0, sorted.lastIndex)
        return sorted[idx]
    }

    @Test
    fun isAllSlotsCleanIsFalseWhileSlotIsActiveAndTrueOnlyAfterPhysicalRelease() = runBlocking {
        val dir = tempFolder.newFolder("pool-clean-active")
        val admission = ProbeAdmission(File(dir, ProbeAdmission.LOCK_FILE_NAME), kotlinx.coroutines.sync.Mutex())
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val backend = FakeSlotBackend(onExecute = { req ->
            entered.complete(Unit)
            release.await()
            doneResponse(req.requestId, AdaptiveOutcome.VERIFIED)
        })
        val pool = CandidateProbePool(
            admission = admission,
            xrayBackends = listOf(backend),
            maxConcurrentSlots = { 1 },
            nowElapsedMs = { 1_000L },
        )
        assertTrue(pool.isAllSlotsClean())
        val job = async(Dispatchers.Default) { pool.runSingleXrayProbe(sampleRequest(1L)) }
        entered.await()
        assertEquals(1, pool.activeSlotCount())
        assertFalse("Active slot must make isAllSlotsClean() false", pool.isAllSlotsClean())
        release.complete(Unit)
        assertEquals(AdaptiveOutcome.VERIFIED, job.await().outcome)
        assertEquals(0, pool.activeSlotCount())
        assertTrue(pool.isAllSlotsClean())
        pool.close()
    }

    @Test
    fun delayedFinallyAndPhysicalSlotBusyBlockAdmitUntilCleanAndEmitSingleEvent() = runBlocking {
        val dir = tempFolder.newFolder("delayed-finally-admit")
        val admission = ProbeAdmission(File(dir, ProbeAdmission.LOCK_FILE_NAME), kotlinx.coroutines.sync.Mutex())
        val slot1Started = CompletableDeferred<Unit>()
        val slot1ReleaseFinally = CompletableDeferred<Unit>()
        val controlGate = CompletableDeferred<Unit>()
        val backend0 = FakeSlotBackend(onExecute = { req ->
            slot1Started.await()
            doneResponse(req.requestId, AdaptiveOutcome.VERIFIED, finishedMs = 10_500L)
        })
        val backend1 = FakeSlotBackend(onExecute = { req ->
            slot1Started.complete(Unit)
            try {
                kotlinx.coroutines.awaitCancellation()
            } finally {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    slot1ReleaseFinally.await()
                }
            }
        })
        val pool = CandidateProbePool(
            admission = admission,
            xrayBackends = listOf(backend0, backend1),
            maxConcurrentSlots = { 2 },
            nowElapsedMs = { 10_500L },
        )

        val pActive = vlessProfile("p0", "a.example")
        val p1 = vlessProfile("p1", "b.example")
        val p2 = vlessProfile("p2", "c.example")
        val settings = AppSettings(
            autoFailoverEnabled = true,
            adaptiveRecovery = true,
            adaptiveOtherGroups = false,
            adaptiveExperiments = false,
            adaptiveConsentVersion = com.mirage.vpn.data.ADAPTIVE_CONSENT_SCHEMA_VERSION,
            adaptiveDualSlotConsent = true,
            adaptiveRemember = false,
        )
        val group = SubscriptionGroup(id = "g1", name = "G1")
        val lib = AdaptiveLibrarySnapshot(listOf(group), listOf(pActive, p1, p2), settings, stamp = "s1")
        val session = AdaptiveSession()
        val now = AtomicLong(10_000L)
        val admitted = CopyOnWriteArrayList<Long>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        try {
            val activeKey = com.mirage.vpn.data.CandidateKey(
                fingerprint = com.mirage.vpn.data.AdaptiveHmac.profileFingerprint(pActive),
                engineKind = EngineKind.XRAY,
                strategyId = StrategyId.BASE,
            )
            val started = session.startManualSession(
                rootProfileId = pActive.id,
                rootGroupId = group.id,
                activeProfileId = pActive.id,
                activeKey = activeKey,
                settings = settings,
                linkUsable = true,
                linkValidated = true,
                linkEpoch = 1L,
                linkStableAtElapsedMs = 0L,
                screenOffOrPowerSave = false,
            )
            val runtime = AdaptiveRuntime(
                session = session,
                sessionEpoch = started.sessionEpoch,
                ownerEpoch = started.ownerEpoch,
                scope = scope,
                onWake = {},
                readLibrary = { lib },
                runControlProbe = { reqId ->
                    controlGate.await()
                    transportEvidence(reqId, now.get())
                },
                runTrial = { _, profile, _, reqId ->
                    val done = pool.runSingleXrayProbe(sampleRequest(reqId).copy(profileId = profile.id))
                    TrialExecutionResult(done.outcome, done.finishedElapsedMs)
                },
                onPublish = {},
                onAdmitSwitch = { _, reqId, _ -> admitted.add(reqId) },
                maxProbeSlots = { 2 },
                probeCleanupState = { pool.cleanupState() },
                nowElapsedMs = { now.get() },
                dryRunSwitch = false,
            )
            pool.addOnSlotReleasedListener { runtime.onProbePoolStateChanged() }

            // Trigger 2 consecutive transport failures to enter SEARCH with 2 slots
            runtime.onMainRoundCompleted(transportEvidence(1L, 10_000L), activeKey, 10_000L)
            now.set(13_500L)
            runtime.onMainRoundCompleted(transportEvidence(2L, 13_500L), activeKey, 13_500L)
            if (!BuildConfig.DEBUG) {
                assertEquals(1, AdaptiveRuntimeFeatures.maxProbeSlots)
                assertEquals(1, runtime.currentState.inFlight.size)
                runtime.closeOwner()
                return@runBlocking
            }
            assertEquals(AdaptivePhase.SEARCH, runtime.currentState.phase)

            // Wait until slot 1 enters backend1 (slot 0 already returns VERIFIED fast)
            runtime.awaitSignal(slot1Started, "slot1Started")
            // Complete control probe -> winner ready, CancelTrial(slot1), awaitingCleanupForAdmit = true
            controlGate.complete(Unit)
            var waited = 0
            while (!runtime.currentState.awaitingCleanupForAdmit && waited < 100) {
                runtime.drainEvents(now.get())
                Thread.sleep(10)
                waited++
            }
            assertTrue("Should await cleanup of slot 1", runtime.currentState.awaitingCleanupForAdmit)
            assertTrue("Admit must be forbidden while slot 1 finally is pending", admitted.isEmpty())
            assertFalse("Pool must report not clean while slot 1 is busy", pool.isAllSlotsClean())

            // Repeated drainEvents / pool notifications while still busy must not admit
            runtime.onProbePoolStateChanged()
            runtime.drainEvents(now.get())
            assertTrue(admitted.isEmpty())

            // Release slot 1 finally -> physical slot released -> exactly one AllTrialsCleaned -> Admit
            slot1ReleaseFinally.complete(Unit)
            waited = 0
            while (admitted.isEmpty() && waited < 100) {
                runtime.drainEvents(now.get())
                Thread.sleep(10)
                waited++
            }
            // Extra notifications must not duplicate Admit
            runtime.onProbePoolStateChanged()
            runtime.drainEvents(now.get())
            assertEquals("Exactly one Admit must fire after confirmed cleanup", 1, admitted.size)
            assertTrue(pool.isAllSlotsClean())
            runtime.closeOwner()
        } finally {
            slot1ReleaseFinally.complete(Unit)
            scope.finishTestJobs()
            pool.close()
        }
    }

    @Test
    fun unconfirmedCleanupAfterCancelBlocksAdmitAndEntersBlockedLocal() = runBlocking {
        val dir = tempFolder.newFolder("unconfirmed-cleanup-cancel")
        val admission = ProbeAdmission(File(dir, ProbeAdmission.LOCK_FILE_NAME), kotlinx.coroutines.sync.Mutex())
        val slot1Failed = AtomicBoolean(false)
        val slot1Started = CompletableDeferred<Unit>()
        val controlGate = CompletableDeferred<Unit>()
        val backend0 = FakeSlotBackend(onExecute = { req ->
            slot1Started.await()
            doneResponse(req.requestId, AdaptiveOutcome.VERIFIED, finishedMs = 13_600L)
        })
        val backend1 = FakeSlotBackend(
            onExecute = {
                slot1Started.complete(Unit)
                try {
                    kotlinx.coroutines.awaitCancellation()
                } finally {
                    // Simulate backend losing cleanup confirmation during cancellation
                    slot1Failed.set(true)
                }
            },
            cleanupFailed = slot1Failed,
        )
        val pool = CandidateProbePool(
            admission = admission,
            xrayBackends = listOf(backend0, backend1),
            maxConcurrentSlots = { 2 },
            nowElapsedMs = { 13_600L },
        )
        val pActive = vlessProfile("p0", "a.example")
        val p1 = vlessProfile("p1", "b.example")
        val p2 = vlessProfile("p2", "c.example")
        val settings = AppSettings(
            autoFailoverEnabled = true,
            adaptiveRecovery = true,
            adaptiveConsentVersion = com.mirage.vpn.data.ADAPTIVE_CONSENT_SCHEMA_VERSION,
            adaptiveDualSlotConsent = true,
        )
        val group = SubscriptionGroup(id = "g1", name = "G1")
        val lib = AdaptiveLibrarySnapshot(listOf(group), listOf(pActive, p1, p2), settings, stamp = "s1")
        val session = AdaptiveSession()
        val now = AtomicLong(10_000L)
        val admitted = CopyOnWriteArrayList<Long>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        try {
            val activeKey = com.mirage.vpn.data.CandidateKey(
                fingerprint = com.mirage.vpn.data.AdaptiveHmac.profileFingerprint(pActive),
                engineKind = EngineKind.XRAY,
                strategyId = StrategyId.BASE,
            )
            val started = session.startManualSession(
                rootProfileId = pActive.id,
                rootGroupId = group.id,
                activeProfileId = pActive.id,
                activeKey = activeKey,
                settings = settings,
                linkUsable = true,
                linkValidated = true,
                linkEpoch = 1L,
                linkStableAtElapsedMs = 0L,
                screenOffOrPowerSave = false,
            )
            val runtime = AdaptiveRuntime(
                session = session,
                sessionEpoch = started.sessionEpoch,
                ownerEpoch = started.ownerEpoch,
                scope = scope,
                onWake = {},
                readLibrary = { lib },
                runControlProbe = { reqId ->
                    controlGate.await()
                    transportEvidence(reqId, now.get())
                },
                runTrial = { _, profile, _, reqId ->
                    val done = pool.runSingleXrayProbe(sampleRequest(reqId).copy(profileId = profile.id))
                    TrialExecutionResult(done.outcome, done.finishedElapsedMs)
                },
                onPublish = {},
                onAdmitSwitch = { _, reqId, _ -> admitted.add(reqId) },
                maxProbeSlots = { 2 },
                probeCleanupState = { pool.cleanupState() },
                nowElapsedMs = { now.get() },
                dryRunSwitch = false,
            )
            pool.addOnSlotReleasedListener { runtime.onProbePoolStateChanged() }

            runtime.onMainRoundCompleted(transportEvidence(1L, 10_000L), activeKey, 10_000L)
            now.set(13_500L)
            runtime.onMainRoundCompleted(transportEvidence(2L, 13_500L), activeKey, 13_500L)
            if (!BuildConfig.DEBUG) {
                assertEquals(1, AdaptiveRuntimeFeatures.maxProbeSlots)
                assertEquals(1, runtime.currentState.inFlight.size)
                runtime.closeOwner()
                return@runBlocking
            }
            runtime.awaitSignal(slot1Started, "slot1Started")
            controlGate.complete(Unit)

            var waited = 0
            while (runtime.currentState.phase != AdaptivePhase.BLOCKED_LOCAL && waited < 100) {
                runtime.drainEvents(now.get())
                Thread.sleep(10)
                waited++
            }
            assertEquals(AdaptivePhase.BLOCKED_LOCAL, runtime.currentState.phase)
            assertEquals(AdaptiveReason.CLEANUP, runtime.currentState.reason)
            assertTrue("Admit must be forbidden on unconfirmed cleanup", admitted.isEmpty())
            runtime.closeOwner()
        } finally {
            scope.finishTestJobs()
            pool.close()
        }
    }

    @Test
    fun stopAndOwnerChangeDuringDelayedCleanupPreventAdmit() = runBlocking {
        val pActive = vlessProfile("p0", "a.example")
        val p1 = vlessProfile("p1", "b.example")
        val p2 = vlessProfile("p2", "c.example")
        val settings = AppSettings(
            autoFailoverEnabled = true,
            adaptiveRecovery = true,
            adaptiveConsentVersion = com.mirage.vpn.data.ADAPTIVE_CONSENT_SCHEMA_VERSION,
            adaptiveDualSlotConsent = true,
        )
        val group = SubscriptionGroup(id = "g1", name = "G1")
        val lib = AdaptiveLibrarySnapshot(listOf(group), listOf(pActive, p1, p2), settings, stamp = "s1")
        val activeKey = com.mirage.vpn.data.CandidateKey(
            fingerprint = com.mirage.vpn.data.AdaptiveHmac.profileFingerprint(pActive),
            engineKind = EngineKind.XRAY,
            strategyId = StrategyId.BASE,
        )

        // 1. STOP during delayed cleanup must keep OFF and never admit
        val sessionStop = AdaptiveSession()
        val startedStop = sessionStop.startManualSession(
            pActive.id, group.id, pActive.id, activeKey, settings, true, true, 1L, 0L, false,
        )
        val releaseStop = CompletableDeferred<Unit>()
        val releaseOwner = CompletableDeferred<Unit>()
        val slot1EnteredStop = CompletableDeferred<Unit>()
        val admittedStop = CopyOnWriteArrayList<Long>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val rt = AdaptiveRuntime(
                session = sessionStop,
                sessionEpoch = startedStop.sessionEpoch,
                ownerEpoch = startedStop.ownerEpoch,
                scope = scope,
                onWake = {},
                readLibrary = { lib },
                runControlProbe = { reqId -> transportEvidence(reqId, 13_600L) },
                runTrial = { cand, _, _, _ ->
                    if (cand.ordinal == 0) {
                        slot1EnteredStop.await()
                        TrialExecutionResult(AdaptiveOutcome.VERIFIED, 13_600L)
                    } else {
                        slot1EnteredStop.complete(Unit)
                        try {
                            kotlinx.coroutines.awaitCancellation()
                        } finally {
                            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                                releaseStop.await()
                            }
                        }
                    }
                },
                onPublish = {},
                onAdmitSwitch = { _, reqId, _ -> admittedStop.add(reqId) },
                maxProbeSlots = { 2 },
                nowElapsedMs = { 13_600L },
                dryRunSwitch = false,
            )
            rt.onMainRoundCompleted(transportEvidence(1L, 10_000L), activeKey, 10_000L)
            rt.onMainRoundCompleted(transportEvidence(2L, 13_500L), activeKey, 13_500L)
            if (!BuildConfig.DEBUG) {
                assertEquals(1, AdaptiveRuntimeFeatures.maxProbeSlots)
                assertEquals(1, rt.currentState.inFlight.size)
                rt.stopSession(13_700L)
                assertTrue(admittedStop.isEmpty())
                assertEquals(AdaptivePhase.OFF, sessionStop.state.phase)
                rt.closeOwner()
                return@runBlocking
            }
            rt.awaitSignal(slot1EnteredStop, "slot1EnteredStop")
            rt.stopSession(13_700L)
            releaseStop.complete(Unit)
            rt.drainEvents(13_800L)
            assertEquals(AdaptivePhase.OFF, sessionStop.state.phase)
            assertTrue(admittedStop.isEmpty())

            // 2. Owner change during delayed cleanup ignores stale AllTrialsCleaned
            val sessionOwner = AdaptiveSession()
            val startedOwner = sessionOwner.startManualSession(
                pActive.id, group.id, pActive.id, activeKey, settings, true, true, 1L, 0L, false,
            )
            val slot1EnteredOwner = CompletableDeferred<Unit>()
            val admittedOwner = CopyOnWriteArrayList<Long>()
            val rtOwner = AdaptiveRuntime(
                session = sessionOwner,
                sessionEpoch = startedOwner.sessionEpoch,
                ownerEpoch = startedOwner.ownerEpoch,
                scope = scope,
                onWake = {},
                readLibrary = { lib },
                runControlProbe = { reqId -> transportEvidence(reqId, 13_600L) },
                runTrial = { cand, _, _, _ ->
                    if (cand.ordinal == 0) {
                        slot1EnteredOwner.await()
                        TrialExecutionResult(AdaptiveOutcome.VERIFIED, 13_600L)
                    } else {
                        slot1EnteredOwner.complete(Unit)
                        try {
                            kotlinx.coroutines.awaitCancellation()
                        } finally {
                            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                                releaseOwner.await()
                            }
                        }
                    }
                },
                onPublish = {},
                onAdmitSwitch = { _, reqId, _ -> admittedOwner.add(reqId) },
                maxProbeSlots = { 2 },
                nowElapsedMs = { 13_600L },
                dryRunSwitch = false,
            )
            rtOwner.onMainRoundCompleted(transportEvidence(1L, 10_000L), activeKey, 10_000L)
            rtOwner.onMainRoundCompleted(transportEvidence(2L, 13_500L), activeKey, 13_500L)
            rtOwner.awaitSignal(slot1EnteredOwner, "slot1EnteredOwner")
            // Transfer ownership before slot 1 finishes cleanup
            sessionOwner.transferOwnership()
            releaseOwner.complete(Unit)
            rtOwner.drainEvents(13_800L)
            assertTrue(admittedOwner.isEmpty())
            rtOwner.closeOwner()
        } finally {
            releaseStop.complete(Unit)
            releaseOwner.complete(Unit)
            scope.finishTestJobs()
        }
    }

    @Test
    fun k05_disconnectAfterRunWithoutBinderDeathBlocksWinnerAdmitEvenWhenSlot0Verified() = runBlocking {
        val dir = tempFolder.newFolder("k05-disconnect-blocks-admit")
        val admission = ProbeAdmission(File(dir, ProbeAdmission.LOCK_FILE_NAME), kotlinx.coroutines.sync.Mutex())
        val slot1RunDispatched = CompletableDeferred<Unit>()
        val controlGate = CompletableDeferred<Unit>()
        val backend0 = FakeSlotBackend(onExecute = { req ->
            slot1RunDispatched.await()
            doneResponse(req.requestId, AdaptiveOutcome.VERIFIED, finishedMs = 13_600L)
        })
        val disconnectingTransport = object : ProbeBinderTransport {
            override fun bind(callbacks: ProbeBinderCallbacks): AutoCloseable {
                callbacks.onConnected(
                    object : ProbeBoundEndpoint {
                        override fun linkToDeath(onDied: () -> Unit): AutoCloseable = AutoCloseable {}
                        override fun sendRun(request: ProbeRunRequest) {
                            slot1RunDispatched.complete(Unit)
                            // Connection drops after RUN without DeathRecipient
                            callbacks.onServiceDisconnected()
                        }
                        override fun sendCancel(requestId: Long) {
                            throw RuntimeException("IPC disconnected")
                        }
                    },
                )
                return AutoCloseable {}
            }
        }
        val backend1 = BoundProbeSlotBackend(
            transport = disconnectingTransport,
            nowElapsedMs = { 13_600L },
            bindTimeoutMs = 500L,
            cleanupTimeoutMs = 80L,
        )
        val pool = CandidateProbePool(
            admission = admission,
            xrayBackends = listOf(backend0, backend1),
            maxConcurrentSlots = { 2 },
            nowElapsedMs = { 13_600L },
        )

        val pActive = vlessProfile("p0", "a.example")
        val p1 = vlessProfile("p1", "b.example")
        val p2 = vlessProfile("p2", "c.example")
        val settings = AppSettings(
            autoFailoverEnabled = true,
            adaptiveRecovery = true,
            adaptiveConsentVersion = com.mirage.vpn.data.ADAPTIVE_CONSENT_SCHEMA_VERSION,
            adaptiveDualSlotConsent = true,
        )
        val group = SubscriptionGroup(id = "g1", name = "G1")
        val lib = AdaptiveLibrarySnapshot(listOf(group), listOf(pActive, p1, p2), settings, stamp = "s1")
        val session = AdaptiveSession()
        val now = AtomicLong(10_000L)
        val admitted = CopyOnWriteArrayList<Long>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        try {
            val activeKey = com.mirage.vpn.data.CandidateKey(
                fingerprint = com.mirage.vpn.data.AdaptiveHmac.profileFingerprint(pActive),
                engineKind = EngineKind.XRAY,
                strategyId = StrategyId.BASE,
            )
            val started = session.startManualSession(
                pActive.id, group.id, pActive.id, activeKey, settings, true, true, 1L, 0L, false,
            )
            val runtime = AdaptiveRuntime(
                session = session,
                sessionEpoch = started.sessionEpoch,
                ownerEpoch = started.ownerEpoch,
                scope = scope,
                onWake = {},
                readLibrary = { lib },
                runControlProbe = { reqId ->
                    controlGate.await()
                    transportEvidence(reqId, now.get())
                },
                runTrial = { _, profile, _, reqId ->
                    val done = pool.runSingleXrayProbe(sampleRequest(reqId).copy(profileId = profile.id))
                    TrialExecutionResult(done.outcome, done.finishedElapsedMs, done.slotAcquired, done.startedElapsedMs)
                },
                onPublish = {},
                onAdmitSwitch = { _, reqId, _ -> admitted.add(reqId) },
                maxProbeSlots = { 2 },
                probeCleanupState = { pool.cleanupState() },
                nowElapsedMs = { now.get() },
                dryRunSwitch = false,
            )
            pool.addOnSlotReleasedListener { runtime.onProbePoolStateChanged() }

            runtime.onMainRoundCompleted(transportEvidence(1L, 10_000L), activeKey, 10_000L)
            now.set(13_500L)
            runtime.onMainRoundCompleted(transportEvidence(2L, 13_500L), activeKey, 13_500L)
            if (!BuildConfig.DEBUG) {
                assertEquals(1, AdaptiveRuntimeFeatures.maxProbeSlots)
                assertEquals(1, runtime.currentState.inFlight.size)
                runtime.closeOwner()
                return@runBlocking
            }
            runtime.awaitSignal(slot1RunDispatched, "slot1RunDispatched")
            controlGate.complete(Unit)

            var waited = 0
            while (runtime.currentState.phase != AdaptivePhase.BLOCKED_LOCAL && waited < 100) {
                runtime.drainEvents(now.get())
                Thread.sleep(10)
                waited++
            }
            assertEquals(AdaptivePhase.BLOCKED_LOCAL, runtime.currentState.phase)
            assertEquals(AdaptiveReason.CLEANUP, runtime.currentState.reason)
            assertTrue("Admit must be forbidden when disconnect leaves cleanup unconfirmed", admitted.isEmpty())
            assertTrue(pool.hasUnconfirmedCleanup())
            runtime.closeOwner()
        } finally {
            scope.finishTestJobs()
            pool.close()
        }
    }

    @Test
    fun poolCloseDefersLeaseAndBackendCloseUntilActiveSlotFinishes() = runBlocking {
        val dir = tempFolder.newFolder("pool-deferred-close")
        val admission = ProbeAdmission(File(dir, ProbeAdmission.LOCK_FILE_NAME), kotlinx.coroutines.sync.Mutex())
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val backend = FakeSlotBackend(onExecute = { req ->
            entered.complete(Unit)
            release.await()
            doneResponse(req.requestId, AdaptiveOutcome.VERIFIED)
        })
        val pool = CandidateProbePool(
            admission = admission,
            xrayBackends = listOf(backend),
            maxConcurrentSlots = { 1 },
            nowElapsedMs = { 1_000L },
        )
        val job = async(Dispatchers.Default) { pool.runSingleXrayProbe(sampleRequest(1L)) }
        entered.await()

        // Closing pool while slot is active must NOT release admission lease or close backend yet.
        pool.close()
        assertFalse("Backend must remain open until active slot releases", backend.closed.get())
        assertEquals("Admission lease must remain held until active slot releases", null, admission.tryAcquire())
        // New requests are rejected immediately after close.
        assertEquals(AdaptiveOutcome.BUSY, pool.runSingleXrayProbe(sampleRequest(2L)).outcome)

        release.complete(Unit)
        assertEquals(AdaptiveOutcome.VERIFIED, job.await().outcome)
        assertTrue("Backend must close once last active slot releases", backend.closed.get())
        val lease = admission.tryAcquire()
        assertNotNull("Admission lease must be released once last active slot finishes", lease)
        lease?.close()
        Unit
    }
}
