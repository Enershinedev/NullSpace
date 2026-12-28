package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.BuildConfig
import com.mirage.vpn.core.ActiveProbe
import com.mirage.vpn.core.ProbeAdmission
import com.mirage.vpn.core.ProbeAttemptOutcome
import com.mirage.vpn.core.ProbeDestination
import com.mirage.vpn.core.ProbeStage
import com.mirage.vpn.core.ProbeVerdict
import com.mirage.vpn.data.AdaptiveHmac
import com.mirage.vpn.data.AdaptiveLibrarySnapshot
import com.mirage.vpn.data.AdaptiveOutcome
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AdaptiveReason
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.CandidateKey
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.OuterTransport
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.parser.SubscriptionParser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class SlotAndPauseAccountingTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun vlessProfile(id: String, host: String): VpnProfile {
        val suffix = id.lowercase().padEnd(12, '0').take(12).map { if (it in '0'..'9' || it in 'a'..'f') it else 'a' }.joinToString("")
        val parsed = SubscriptionParser.parse(
            "vless://11111111-1111-1111-1111-$suffix@$host:443?encryption=none&security=tls&sni=$host&type=tcp#$id",
        ).single()
        return parsed.copy(id = id, subscriptionId = "g1")
    }

    private fun plannedCandidate(profile: VpnProfile, key: CandidateKey, ordinal: Int = 0): PlannedCandidate =
        PlannedCandidate(
            key = key,
            profileId = profile.id,
            groupId = "g1",
            outer = OuterTransport.TCP,
            endpointKey = "${profile.address}:${profile.port}",
            credentialKey = profile.id,
            ordinal = ordinal,
        )

    private fun transportEvidence(roundId: Long, nowMs: Long): RoundEvidence = RoundEvidence(
        roundId = roundId,
        operationId = 1L,
        revision = 1L,
        primary = ProbeAttemptOutcome(ProbeDestination.PRIMARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, true, false, 1_500L),
        secondary = ProbeAttemptOutcome(ProbeDestination.SECONDARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, true, false, 1_500L),
        startedElapsedMs = nowMs - 200L,
        finishedElapsedMs = nowMs,
        probe = ActiveProbe.failure(ProbeStage.CONNECT, RuntimeException("transport")),
        cancelled = false,
    )

    @Test
    fun revokeBetweenReduceAndUpdateStatePreservesSlotDebitOnce() {
        val p0 = vlessProfile("p0", "a.example")
        val p1 = vlessProfile("p1", "b.example")
        val settings = AppSettings(autoFailoverEnabled = true, adaptiveRecovery = true)
        val activeKey = CandidateKey(AdaptiveHmac.profileFingerprint(p0), StrategyId.BASE, EngineKind.XRAY)
        val candKey = CandidateKey(AdaptiveHmac.profileFingerprint(p1), StrategyId.BASE, EngineKind.XRAY)
        val cand = plannedCandidate(p1, candKey, ordinal = 0)

        val controller = AdaptiveController(
            planWave = { _, _ -> PlannedWave(listOf(cand), 0, false, null, true) },
            jitter = { 0.0 },
        )
        val session = AdaptiveSession()
        val started = session.startManualSession(
            rootProfileId = p0.id,
            rootGroupId = "g1",
            activeProfileId = p0.id,
            activeKey = activeKey,
            settings = settings,
            linkUsable = true,
            linkValidated = true,
            linkEpoch = 1L,
            linkStableAtElapsedMs = 0L,
            screenOffOrPowerSave = false,
            controller = controller,
            nowElapsedMs = 1_000L,
        )

        // Trigger SEARCH wave with reserved trial launch (requestId = 2L: 1L is control probe).
        val t1 = controller.reduce(session.state, AdaptiveEvent.MainRoundCompleted(transportEvidence(1L, 10_000L), activeKey), 10_000L)
        assertTrue(session.updateState(started.sessionEpoch, started.ownerEpoch, t1.state))
        val t2 = controller.reduce(session.state, AdaptiveEvent.MainRoundCompleted(transportEvidence(2L, 13_500L), activeKey), 13_500L)
        assertTrue(session.updateState(started.sessionEpoch, started.ownerEpoch, t2.state))
        assertEquals(AdaptivePhase.SEARCH, session.state.phase)
        val trialReqId = session.state.inFlight.keys.single()
        assertTrue(trialReqId in session.state.ledger.reservedLaunches)
        assertTrue(session.state.ledger.probeStarts.isEmpty())

        // Snapshot prev and run revoke reduce() BEFORE slot acquisition arrives.
        val prevSnapshot = session.state
        val revokeTransition = controller.reduce(
            prevSnapshot,
            AdaptiveEvent.PolicyNarrowed(adaptiveAllowed = false),
            14_000L,
        )
        assertEquals(AdaptivePhase.OFF, revokeTransition.state.phase)
        assertTrue(revokeTransition.state.ledger.probeStarts.isEmpty())

        // Concurrent callback acquires physical slot between reduce() and updateState().
        assertTrue(
            session.recordSlotAcquired(
                expectedSessionEpoch = started.sessionEpoch,
                requestId = trialReqId,
                candidateKey = candKey,
                startedElapsedMs = 13_800L,
            ),
        )

        // Now updateState() commits the revoke transition -> must NOT wipe out the concurrent debit.
        assertTrue(session.updateState(started.sessionEpoch, started.ownerEpoch, revokeTransition.state))
        assertEquals(AdaptivePhase.OFF, session.state.phase)
        assertTrue(session.state.inFlight.isEmpty())
        assertTrue(session.state.ledger.reservedLaunches.isEmpty())
        assertEquals(listOf(13_800L), session.state.ledger.probeStarts)
        assertTrue(trialReqId in session.state.ledger.committedLaunchIds)

        // Duplicate callback must not double-debit.
        assertFalse(
            session.recordSlotAcquired(
                expectedSessionEpoch = started.sessionEpoch,
                requestId = trialReqId,
                candidateKey = candKey,
                startedElapsedMs = 13_800L,
            ),
        )
        assertEquals(listOf(13_800L), session.state.ledger.probeStarts)
    }

    @Test
    fun callbackBoundToOwnerAndRequestIdAndDuplicateIgnored() = runBlocking {
        val p0 = vlessProfile("p0", "a.example")
        val p1 = vlessProfile("p1", "b.example")
        val settings = AppSettings(autoFailoverEnabled = true, adaptiveRecovery = true)
        val lib = AdaptiveLibrarySnapshot(listOf(SubscriptionGroup("g1", "G1")), listOf(p0, p1), settings, "s1")
        val activeKey = CandidateKey(AdaptiveHmac.profileFingerprint(p0), StrategyId.BASE, EngineKind.XRAY)
        val now = AtomicLong(10_000L)
        val session = AdaptiveSession()
        val started = session.startManualSession(p0.id, "g1", p0.id, activeKey, settings, true, true, 1L, 0L, false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val trialEntered = CountDownLatch(1)
        val releaseTrial = CompletableDeferred<Unit>()
        val observedReqId = AtomicLong(-1L)

        try {
            lateinit var runtime: AdaptiveRuntime
            runtime = AdaptiveRuntime(
                session = session,
                sessionEpoch = started.sessionEpoch,
                ownerEpoch = started.ownerEpoch,
                scope = scope,
                onWake = {},
                readLibrary = { lib },
                runControlProbe = { reqId -> transportEvidence(reqId, now.get()) },
                runTrial = { _, _, _, reqId ->
                    observedReqId.set(reqId)
                    trialEntered.countDown()
                    releaseTrial.await()
                    TrialExecutionResult(AdaptiveOutcome.TRANSPORT, now.get(), slotAcquired = true, startedElapsedMs = 13_600L)
                },
                onPublish = {},
                nowElapsedMs = { now.get() },
                jitter = { 0.0 },
                dryRunSwitch = false,
            )

            runtime.onMainRoundCompleted(transportEvidence(1L, 10_000L), activeKey, 10_000L)
            now.set(13_500L)
            runtime.onMainRoundCompleted(transportEvidence(2L, 13_500L), activeKey, 13_500L)
            if (!BuildConfig.DEBUG) {
                runtime.assertSearchDenied()
                assertEquals(1L, trialEntered.count)
                runtime.closeOwner()
                return@runBlocking
            }
            assertTrue(trialEntered.await(5, TimeUnit.SECONDS))
            val reqId = observedReqId.get()
            assertTrue(reqId > 0L)

            // Foreign requestId and stale ownerEpoch must be rejected.
            assertFalse(runtime.onTrialSlotAcquired(requestId = reqId + 999L, startedElapsedMs = 13_600L))
            assertFalse(runtime.onTrialSlotAcquired(requestId = reqId, startedElapsedMs = 13_600L, expectedOwnerEpoch = started.ownerEpoch + 1L))
            assertTrue(session.state.ledger.probeStarts.isEmpty())

            // Valid owner + requestId debits exactly once; duplicate callback is ignored.
            assertTrue(runtime.onTrialSlotAcquired(requestId = reqId, startedElapsedMs = 13_600L, expectedOwnerEpoch = started.ownerEpoch))
            assertFalse(runtime.onTrialSlotAcquired(requestId = reqId, startedElapsedMs = 13_600L, expectedOwnerEpoch = started.ownerEpoch))
            assertEquals(listOf(13_600L), session.state.ledger.probeStarts)

            releaseTrial.complete(Unit)
            var waited = 0
            while (runtime.currentState.phase != AdaptivePhase.BACKOFF && waited < 100) {
                runtime.drainEvents(now.get())
                Thread.sleep(10)
                waited++
            }
            assertEquals(AdaptivePhase.BACKOFF, runtime.currentState.phase)
            assertEquals(listOf(13_600L), session.state.ledger.probeStarts)
            assertTrue(session.state.ledger.reservedLaunches.isEmpty())
            runtime.closeOwner()
        } finally {
            releaseTrial.complete(Unit)
            scope.cancel()
        }
    }

    @Test
    fun screenOffOneSecondAfterEmptyWaveRecomputesPauseAndEarlyTimerWakeDoesNotStartWave() {
        val p0 = vlessProfile("p0", "a.example")
        val p1 = vlessProfile("p1", "b.example")
        val activeKey = CandidateKey(AdaptiveHmac.profileFingerprint(p0), StrategyId.BASE, EngineKind.XRAY)
        val candKey = CandidateKey(AdaptiveHmac.profileFingerprint(p1), StrategyId.BASE, EngineKind.XRAY)
        val cand = plannedCandidate(p1, candKey, ordinal = 0)
        val controller = AdaptiveController(
            planWave = { _, _ -> PlannedWave(listOf(cand), 0, false, null, true) },
            jitter = { 0.0 },
        )

        // Start in HELD with screen ON.
        var state = AdaptiveState(
            phase = AdaptivePhase.HELD,
            reason = AdaptiveReason.LOCAL,
            sessionEpoch = 1L,
            ownerEpoch = 1L,
            rootProfileId = p0.id,
            rootGroupId = "g1",
            activeProfileId = p0.id,
            activeKey = activeKey,
            adaptiveAllowed = true,
            linkUsable = true,
            linkValidated = true,
            linkEpoch = 1L,
            linkStableAtElapsedMs = 0L,
            screenOffOrPowerSave = false,
            held = true,
            trafficHeld = true,
        )

        // Wave 1 starts at 9_000 and finishes empty at 10_000 -> 5_000 ms backoff -> 15_000.
        val startedWave = controller.reduce(state, AdaptiveEvent.TimerWake, 9_000L)
        assertEquals(AdaptivePhase.SEARCH, startedWave.state.phase)
        val reqId = startedWave.state.inFlight.keys.single()
        val endedWave = controller.reduce(
            startedWave.state,
            AdaptiveEvent.TrialCompleted(reqId, AdaptiveOutcome.TRANSPORT, finishedElapsedMs = 10_000L, slotAcquired = true, startedElapsedMs = 9_100L),
            10_000L,
        )
        state = endedWave.state
        assertEquals(AdaptivePhase.BACKOFF, state.phase)
        assertEquals(15_000L, state.nextRetryAtElapsedMs)

        // 1 second later (11_000), screen turns OFF -> pause recomputed from end of wave (10_000 + 60_000 = 70_000).
        val powerOff = controller.reduce(state, AdaptiveEvent.PowerStateChanged(screenOffOrPowerSave = true), 11_000L)
        state = powerOff.state
        assertEquals(AdaptivePhase.BACKOFF, state.phase)
        assertEquals(70_000L, state.nextRetryAtElapsedMs)
        assertTrue(powerOff.effects.any { it is AdaptiveEffect.WakeAt && it.atElapsedMs == 70_000L })

        // Early TimerWake at 15_000 (old screen-on deadline) and 69_999 must NOT start a wave.
        val early1 = controller.reduce(state, AdaptiveEvent.TimerWake, 15_000L)
        assertEquals(AdaptivePhase.BACKOFF, early1.state.phase)
        assertTrue(early1.effects.none { it is AdaptiveEffect.LaunchTrial })
        assertTrue(early1.effects.any { it is AdaptiveEffect.WakeAt && it.atElapsedMs == 70_000L })

        val early2 = controller.reduce(early1.state, AdaptiveEvent.TimerWake, 69_999L)
        assertEquals(AdaptivePhase.BACKOFF, early2.state.phase)
        assertTrue(early2.effects.none { it is AdaptiveEffect.LaunchTrial })

        // At 70_000, TimerWake may start the next wave.
        val onTime = controller.reduce(early2.state, AdaptiveEvent.TimerWake, 70_000L)
        assertEquals(AdaptivePhase.SEARCH, onTime.state.phase)
        assertTrue(onTime.effects.any { it is AdaptiveEffect.LaunchTrial })
    }

    @Test
    fun earlyTimerWakeInHeldRespectsNextRetryAt() {
        val p0 = vlessProfile("p0", "a.example")
        val p1 = vlessProfile("p1", "b.example")
        val activeKey = CandidateKey(AdaptiveHmac.profileFingerprint(p0), StrategyId.BASE, EngineKind.XRAY)
        val candKey = CandidateKey(AdaptiveHmac.profileFingerprint(p1), StrategyId.BASE, EngineKind.XRAY)
        val cand = plannedCandidate(p1, candKey, ordinal = 0)
        val controller = AdaptiveController(
            planWave = { _, _ -> PlannedWave(listOf(cand), 0, false, null, true) },
            jitter = { 0.0 },
        )

        val heldWaiting = AdaptiveState(
            phase = AdaptivePhase.HELD,
            reason = AdaptiveReason.CLEANUP,
            sessionEpoch = 1L,
            ownerEpoch = 1L,
            rootProfileId = p0.id,
            rootGroupId = "g1",
            activeProfileId = p0.id,
            activeKey = activeKey,
            adaptiveAllowed = true,
            linkUsable = true,
            linkValidated = true,
            linkEpoch = 1L,
            linkStableAtElapsedMs = 0L,
            held = true,
            trafficHeld = true,
            nextRetryAtElapsedMs = 21_000L,
        )

        val early = controller.reduce(heldWaiting, AdaptiveEvent.TimerWake, 20_500L)
        assertEquals(AdaptivePhase.HELD, early.state.phase)
        assertTrue(early.effects.none { it is AdaptiveEffect.LaunchTrial })
        assertTrue(early.effects.any { it is AdaptiveEffect.WakeAt && it.atElapsedMs == 21_000L })

        val due = controller.reduce(early.state, AdaptiveEvent.TimerWake, 21_000L)
        assertEquals(AdaptivePhase.SEARCH, due.state.phase)
        assertTrue(due.effects.any { it is AdaptiveEffect.LaunchTrial })
    }

    @Test
    fun powerStateReevaluatedAtSlotIssueMakesReservationFreeAndPoolHonorsDynamicLimit() = runBlocking {
        // 1. AdaptiveRuntime staggered second slot checks live power state before runTrial -> reservation is free.
        val p0 = vlessProfile("p0", "a.example")
        val p1 = vlessProfile("p1", "b.example")
        val p2 = vlessProfile("p2", "c.example")
        val settings = AppSettings(
            autoFailoverEnabled = true,
            adaptiveRecovery = true,
            adaptiveConsentVersion = com.mirage.vpn.data.ADAPTIVE_CONSENT_SCHEMA_VERSION,
            adaptiveDualSlotConsent = true,
        )
        val lib = AdaptiveLibrarySnapshot(listOf(SubscriptionGroup("g1", "G1")), listOf(p0, p1, p2), settings, "s1")
        val activeKey = CandidateKey(AdaptiveHmac.profileFingerprint(p0), StrategyId.BASE, EngineKind.XRAY)
        val now = AtomicLong(10_000L)
        val screenOff = AtomicBoolean(false)
        val slot0Entered = CountDownLatch(1)
        val releaseSlot0 = CompletableDeferred<Unit>()
        val trialCalls = AtomicInteger(0)

        val session = AdaptiveSession()
        val started = session.startManualSession(p0.id, "g1", p0.id, activeKey, settings, true, true, 1L, 0L, false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            lateinit var runtime: AdaptiveRuntime
            runtime = AdaptiveRuntime(
                session = session,
                sessionEpoch = started.sessionEpoch,
                ownerEpoch = started.ownerEpoch,
                scope = scope,
                onWake = {},
                readLibrary = { lib },
                runControlProbe = { reqId -> transportEvidence(reqId, now.get()) },
                runTrial = { candidate, _, _, reqId ->
                    trialCalls.incrementAndGet()
                    if (candidate.ordinal == 0) {
                        runtime.onTrialSlotAcquired(reqId, 13_500L)
                        // Turn screen OFF while slot 1 is still waiting on stagger.
                        screenOff.set(true)
                        slot0Entered.countDown()
                        releaseSlot0.await()
                    }
                    TrialExecutionResult(AdaptiveOutcome.TRANSPORT, now.get(), slotAcquired = true, startedElapsedMs = 13_500L)
                },
                onPublish = {},
                isScreenOffOrPowerSave = { screenOff.get() },
                maxProbeSlots = { 2 },
                nowElapsedMs = { now.get() },
                jitter = { 0.0 },
                dryRunSwitch = false,
            )

            runtime.onMainRoundCompleted(transportEvidence(1L, 10_000L), activeKey, 10_000L)
            now.set(13_500L)
            runtime.onMainRoundCompleted(transportEvidence(2L, 13_500L), activeKey, 13_500L)
            if (!BuildConfig.DEBUG) {
                runtime.assertSearchDenied()
                assertEquals(1L, slot0Entered.count)
                runtime.closeOwner()
                return@runBlocking
            }
            assertTrue(slot0Entered.await(5, TimeUnit.SECONDS))

            // Give staggered slot 1 time past 400ms stagger while slot 0 is still active.
            Thread.sleep(550)
            releaseSlot0.complete(Unit)

            var waited = 0
            while (runtime.currentState.phase != AdaptivePhase.BACKOFF && waited < 100) {
                runtime.drainEvents(now.get())
                Thread.sleep(10)
                waited++
            }
            assertEquals(AdaptivePhase.BACKOFF, runtime.currentState.phase)
            assertEquals("Second slot must not run when screen turned off before issue", 1, trialCalls.get())
            assertEquals("Only slot 0 must be debited; slot 1 reservation is free", listOf(13_500L), session.state.ledger.probeStarts)
            assertTrue(session.state.ledger.reservedLaunches.isEmpty())
            runtime.closeOwner()
        } finally {
            releaseSlot0.complete(Unit)
            scope.cancel()
        }

        // 2. CandidateProbePool.tryAcquireXraySlot enforces dynamic limit 0 and 1 at issue time.
        val dir = tempFolder.newFolder("pool-dynamic-limit")
        val admission = ProbeAdmission(File(dir, ProbeAdmission.LOCK_FILE_NAME), Mutex())
        val dynamicLimit = AtomicInteger(0)
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CompletableDeferred<Unit>()
        val backend0 = object : ProbeSlotBackend {
            override suspend fun executeXray(request: ProbeRunRequest): ProbeDoneResponse {
                firstEntered.countDown()
                releaseFirst.await()
                return ProbeDoneResponse(
                    requestId = request.requestId,
                    outcome = AdaptiveOutcome.TRANSPORT,
                    actualEngine = EngineKind.XRAY,
                    elapsedBucket = 1,
                    finishedElapsedMs = 20_000L,
                )
            }
            override fun hasUnconfirmedCleanup(): Boolean = false
            override fun close() {}
        }
        val backend1 = object : ProbeSlotBackend {
            override suspend fun executeXray(request: ProbeRunRequest): ProbeDoneResponse =
                ProbeDoneResponse(
                    requestId = request.requestId,
                    outcome = AdaptiveOutcome.TRANSPORT,
                    actualEngine = EngineKind.XRAY,
                    elapsedBucket = 1,
                    finishedElapsedMs = 20_000L,
                )
            override fun hasUnconfirmedCleanup(): Boolean = false
            override fun close() {}
        }
        val pool = CandidateProbePool(
            admission = admission,
            xrayBackends = listOf(backend0, backend1),
            maxConcurrentSlots = { dynamicLimit.get() },
            nowElapsedMs = { 20_000L },
        )
        try {
            val req0 = ProbeRunRequest(
                requestId = 1L,
                profileId = "p1",
                strategyId = StrategyId.BASE,
                expectedConfigDigest = "1".repeat(32),
                settingsDigest = "2".repeat(32),
                nonce = "3".repeat(32),
                networkHandle = 1L,
                expiresElapsedMs = 60_000L,
            )
            val req1 = ProbeRunRequest(
                requestId = 2L,
                profileId = "p2",
                strategyId = StrategyId.BASE,
                expectedConfigDigest = "1".repeat(32),
                settingsDigest = "2".repeat(32),
                nonce = "3".repeat(32),
                networkHandle = 1L,
                expiresElapsedMs = 60_000L,
            )

            // Limit = 0 -> even first slot returns BUSY with slotAcquired = false.
            val blockedZero = pool.runSingleXrayProbe(req0)
            assertEquals(AdaptiveOutcome.BUSY, blockedZero.outcome)
            assertFalse(blockedZero.slotAcquired)

            // Limit = 2 -> first slot enters, then limit drops to 1 -> second slot returns BUSY with slotAcquired = false.
            dynamicLimit.set(2)
            val job0 = async(Dispatchers.Default) { pool.runSingleXrayProbe(req0) }
            assertTrue(firstEntered.await(5, TimeUnit.SECONDS))
            dynamicLimit.set(1)
            val blockedSecond = pool.runSingleXrayProbe(req1)
            assertEquals(AdaptiveOutcome.BUSY, blockedSecond.outcome)
            assertFalse(blockedSecond.slotAcquired)
            releaseFirst.complete(Unit)
            val done0 = job0.await()
            assertTrue(done0.slotAcquired)
        } finally {
            releaseFirst.complete(Unit)
            pool.close()
        }
    }
}
