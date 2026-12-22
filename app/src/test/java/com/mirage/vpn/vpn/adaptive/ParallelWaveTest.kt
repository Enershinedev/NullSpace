package com.mirage.vpn.vpn.adaptive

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
        val settings = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = true)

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
        assertEquals(SearchLedger.MAX_PROBES_2M, transition.state.ledger.probeStarts.size)
    }

    @Test
    fun hungBCancelsWhenCVerifiesAfter400msStaggerAndBDoesNotGetPenalized() {
        val pA = vlessProfile("pA", "a.example")
        val pB = vlessProfile("pB", "b.example")
        val pC = hy2Profile("pC", "c.example")
        val group = SubscriptionGroup("g1", "Main", "https://sub.example")
        val settings = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = true, hy2ViaXray = true)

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
        val settings = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = true)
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

            val elapsedMs = (kotlinx.coroutines.withTimeout(5_000L) { secondStartedAt.await() } - startWallMs.get()) / 1_000_000L
            assertTrue("Expected fast wake < 300ms instead of 400ms stagger, got ${elapsedMs}ms", elapsedMs < 300L)
            runtime.stopSession(15_600L)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun secondSlotDisabledOnConstrainedMemoryScreenOffAndDozeAndZeroOnCritical() {
        val pA = vlessProfile("pA", "a.example", uuidSuffix = "000000000001")
        val pB = vlessProfile("pB", "b.example", uuidSuffix = "000000000002")
        val pC = vlessProfile("pC", "c.example", uuidSuffix = "000000000003")
        val group = SubscriptionGroup("g1", "Main")
        val settings = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = true)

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

        assertEquals(2, waveSizeFor(MemoryPressure.NORMAL, screenOff = false, dozing = false))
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
        val settings = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = true)

        // Deterministic 30 paired trials (spec card 11): B hangs until 8_000 ms timeout;
        // C responds with VERIFIED in 110..150 ms; adopt + HEV + main 204 overhead = 900..1000 ms.
        val oneSlotLatenciesMs = LongArray(30)
        val twoSlotLatenciesMs = LongArray(30)

        for (pair in 0 until 30) {
            val cRttMs = 110L + (pair % 5) * 10L
            val adoptAndVerifyMs = 900L + (pair % 3) * 50L
            oneSlotLatenciesMs[pair] = simulatePairRecoveryMs(
                profiles = listOf(pA, pB, pC),
                group = group,
                settings = settings,
                maxSlots = 1,
                bTimeoutMs = ProbeProtocol.TOTAL_PROBE_TIMEOUT_MS,
                cRttMs = cRttMs,
                adoptAndVerifyMs = adoptAndVerifyMs,
            )
            twoSlotLatenciesMs[pair] = simulatePairRecoveryMs(
                profiles = listOf(pA, pB, pC),
                group = group,
                settings = settings,
                maxSlots = 2,
                bTimeoutMs = ProbeProtocol.TOTAL_PROBE_TIMEOUT_MS,
                cRttMs = cRttMs,
                adoptAndVerifyMs = adoptAndVerifyMs,
            )
        }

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
    ): Long {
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
}
