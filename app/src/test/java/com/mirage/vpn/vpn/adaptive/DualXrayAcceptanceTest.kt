package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.BuildConfig
import com.mirage.vpn.core.ActiveProbe
import com.mirage.vpn.core.ProbeAdmission
import com.mirage.vpn.core.ProbeAttemptOutcome
import com.mirage.vpn.core.ProbeDestination
import com.mirage.vpn.core.ProbeStage
import com.mirage.vpn.core.ProbeVerdict
import com.mirage.vpn.data.ADAPTIVE_CONSENT_SCHEMA_VERSION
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class DualXrayAcceptanceTest {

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

    private fun dualSlotSettings(): AppSettings = AppSettings(
        adaptiveRecovery = true,
        autoFailoverEnabled = true,
        adaptiveConsentVersion = ADAPTIVE_CONSENT_SCHEMA_VERSION,
        adaptiveDualSlotConsent = true,
    )

    private fun vlessProfile(
        id: String,
        host: String,
        port: Int = 443,
        groupId: String = "g1",
        uuid: String = "11111111-1111-1111-1111-" + id.lowercase().padEnd(12, '0').take(12).map {
            if (it in '0'..'9' || it in 'a'..'f') it else 'a'
        }.joinToString(""),
        sni: String = host,
    ): VpnProfile {
        val formattedHost = if (':' in host && !host.startsWith("[")) "[$host]" else host
        val parsed = SubscriptionParser.parse(
            "vless://$uuid@$formattedHost:$port?encryption=none&security=tls&sni=$sni&type=tcp#$id",
        ).single()
        return parsed.copy(id = id, subscriptionId = groupId)
    }

    private fun transportEvidence(roundId: Long, nowMs: Long): RoundEvidence = RoundEvidence(
        roundId = roundId,
        operationId = 1L,
        revision = 1L,
        primary = ProbeAttemptOutcome(ProbeDestination.PRIMARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, false, false, 150L),
        secondary = ProbeAttemptOutcome(ProbeDestination.SECONDARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, false, false, 150L),
        startedElapsedMs = nowMs - 200L,
        finishedElapsedMs = nowMs,
        probe = ActiveProbe.failure(ProbeStage.CONNECT, RuntimeException("transport")),
        cancelled = false,
    )

    private fun cancelledEvidence(roundId: Long, nowMs: Long): RoundEvidence = RoundEvidence(
        roundId = roundId,
        operationId = 1L,
        revision = 1L,
        primary = null,
        secondary = null,
        startedElapsedMs = nowMs - 100L,
        finishedElapsedMs = nowMs,
        probe = null,
        cancelled = true,
    )

    private fun sampleRequest(id: Long, expiresAtMs: Long = 120_000L): ProbeRunRequest = ProbeRunRequest(
        requestId = id,
        profileId = "p$id",
        strategyId = StrategyId.BASE,
        expectedConfigDigest = "11111111111111111111111111111111",
        settingsDigest = "22222222222222222222222222222222",
        nonce = "33333333333333333333333333333333",
        networkHandle = 1L,
        expiresElapsedMs = expiresAtMs,
    )

    private fun doneResponse(
        requestId: Long,
        outcome: AdaptiveOutcome,
        finishedMs: Long,
    ): ProbeDoneResponse = ProbeDoneResponse(
        requestId = requestId,
        outcome = outcome,
        actualEngine = if (outcome == AdaptiveOutcome.VERIFIED) EngineKind.XRAY else null,
        elapsedBucket = 1,
        finishedElapsedMs = finishedMs,
    )

    private fun startDoubleFailureSearch(
        runtime: AdaptiveRuntime,
        activeKey: com.mirage.vpn.data.CandidateKey,
        now: AtomicLong,
    ) {
        now.set(10_000L)
        runtime.onMainRoundCompleted(transportEvidence(1L, 10_000L), activeKey, 10_000L)
        now.set(13_500L)
        runtime.onMainRoundCompleted(transportEvidence(2L, 13_500L), activeKey, 13_500L)
    }

    private fun waitUntil(timeoutMs: Long = 3_000L, step: () -> Unit = {}, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            step()
            Thread.sleep(10L)
        }
        step()
        assertTrue("Condition not reached within ${timeoutMs}ms", condition())
    }

    @Test
    fun gateRemainsClosedToSingleSlotUntilD6() {
        assertEquals(1, AdaptiveFeatures.maxProbeSlots)
        assertEquals(1, AdaptiveRuntimeFeatures.MAX_PROBE_SLOTS)
    }

    @Test
    fun controlProbeCancelledAt100msCancelsBothTrialsAndExitsSearchWithoutHanging() = runBlocking {
        val pA = vlessProfile("pA", "a.example")
        val pB = vlessProfile("pB", "b.example")
        val pC = vlessProfile("pC", "c.example")
        val group = SubscriptionGroup("g1", "Main")
        val settings = dualSlotSettings()
        val activeKey = AdaptiveRuntime.buildActiveCandidateKey(pA, settings)

        for (throwCancel in listOf(false, true)) {
            val now = AtomicLong(10_000L)
            val session = AdaptiveSession()
            val started = session.startManualSession(
                pA.id, group.id, pA.id, activeKey, settings, true, true, 1L, 0L, false, nowElapsedMs = 10_000L,
            )
            val controlGate = CompletableDeferred<Unit>()
            val slot0Cancelled = CompletableDeferred<Unit>()
            val slot0Entered = CompletableDeferred<Unit>()
            val admits = CopyOnWriteArrayList<Long>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val runtime = AdaptiveRuntime(
                    session = session,
                    sessionEpoch = started.sessionEpoch,
                    ownerEpoch = started.ownerEpoch,
                    scope = scope,
                    onWake = {},
                    readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(pA, pB, pC), settings, "s1") },
                    runControlProbe = { reqId ->
                        controlGate.await()
                        if (throwCancel) {
                            throw CancellationException("control cancelled at 100ms")
                        } else {
                            cancelledEvidence(reqId, now.get())
                        }
                    },
                    runTrial = { cand, _, _, _ ->
                        if (cand.ordinal == 0) {
                            slot0Entered.complete(Unit)
                            try {
                                awaitCancellation()
                            } finally {
                                slot0Cancelled.complete(Unit)
                            }
                        } else {
                            awaitCancellation()
                        }
                    },
                    onPublish = {},
                    onAdmitSwitch = { _, reqId, _ -> admits.add(reqId) },
                    maxProbeSlots = { 2 },
                    nowElapsedMs = { now.get() },
                    dryRunSwitch = false,
                )

                startDoubleFailureSearch(runtime, activeKey, now)
                if (!BuildConfig.DEBUG) {
                    // Dual-slot (:adaptive1) stays disabled in Release; single BASE slot runs instead.
                    assertEquals(1, AdaptiveRuntimeFeatures.maxProbeSlots)
                    assertEquals(AdaptivePhase.SEARCH, runtime.currentState.phase)
                    assertEquals(1, runtime.currentState.inFlight.size)
                    runtime.closeOwner()
                    return@runBlocking
                }
                assertEquals(AdaptivePhase.SEARCH, runtime.currentState.phase)
                assertEquals(2, runtime.currentState.inFlight.size)
                withTimeout(2_000L) { slot0Entered.await() }

                // Cancel control probe at +100ms.
                now.set(13_600L)
                controlGate.complete(Unit)

                waitUntil(step = { runtime.drainEvents(now.get()) }) {
                    runtime.currentState.phase == AdaptivePhase.WATCH
                }
                withTimeout(2_000L) { slot0Cancelled.await() }

                assertEquals(AdaptivePhase.WATCH, runtime.currentState.phase)
                assertNull(runtime.currentState.controlProbeRequestId)
                assertNull(runtime.currentState.pendingWinner)
                assertTrue("No hanging inFlight after control cancel", runtime.currentState.inFlight.isEmpty())
                assertFalse(runtime.isSearchInFlight())
                assertTrue("Must never admit on cancelled control", admits.isEmpty())
                assertTrue(runtime.currentState.ledger.reservedLaunches.isEmpty())
                runtime.closeOwner()
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun winnerExpiredAt8001msDropsCancelledInFlightRegardlessOfWinnerAndEntersBackoff() = runBlocking {
        val pA = vlessProfile("pA", "a.example")
        val pB = vlessProfile("pB", "b.example")
        val pC = vlessProfile("pC", "c.example")
        val group = SubscriptionGroup("g1", "Main")
        val settings = dualSlotSettings()
        val activeKey = AdaptiveRuntime.buildActiveCandidateKey(pA, settings)

        val now = AtomicLong(10_000L)
        val session = AdaptiveSession()
        val started = session.startManualSession(
            pA.id, group.id, pA.id, activeKey, settings, true, true, 1L, 0L, false, nowElapsedMs = 10_000L,
        )
        val controlGate = CompletableDeferred<Unit>()
        val slot0Done = CompletableDeferred<Unit>()
        val admits = CopyOnWriteArrayList<Long>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val runtime = AdaptiveRuntime(
                session = session,
                sessionEpoch = started.sessionEpoch,
                ownerEpoch = started.ownerEpoch,
                scope = scope,
                onWake = {},
                readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(pA, pB, pC), settings, "s1") },
                runControlProbe = { reqId ->
                    controlGate.await()
                    transportEvidence(reqId, now.get())
                },
                runTrial = { cand, _, _, _ ->
                    if (cand.ordinal == 0) {
                        slot0Done.complete(Unit)
                        TrialExecutionResult(AdaptiveOutcome.VERIFIED, finishedElapsedMs = 13_600L)
                    } else {
                        awaitCancellation()
                    }
                },
                onPublish = {},
                onAdmitSwitch = { _, reqId, _ -> admits.add(reqId) },
                maxProbeSlots = { 2 },
                nowElapsedMs = { now.get() },
                jitter = { 0.0 },
                dryRunSwitch = false,
            )

            startDoubleFailureSearch(runtime, activeKey, now)
            if (!BuildConfig.DEBUG) {
                assertEquals(1, AdaptiveRuntimeFeatures.maxProbeSlots)
                assertEquals(AdaptivePhase.SEARCH, runtime.currentState.phase)
                assertEquals(1, runtime.currentState.inFlight.size)
                runtime.closeOwner()
                return@runBlocking
            }
            withTimeout(2_000L) { slot0Done.await() }

            // Slot 0 verifies at 13_600ms while control is still running -> slot 1 is cancelled in stagger
            // and MUST be removed from inFlight even though awaitingCleanupForAdmit is still false!
            now.set(13_600L)
            waitUntil(step = { runtime.drainEvents(now.get()) }) {
                runtime.currentState.pendingWinner != null && runtime.currentState.inFlight.isEmpty()
            }
            assertEquals(AdaptivePhase.SEARCH, runtime.currentState.phase)
            assertFalse(runtime.currentState.awaitingCleanupForAdmit)
            assertTrue("Cancelled inFlight must be removed before control finishes", runtime.currentState.inFlight.isEmpty())

            // Control finishes at +8001ms after slot 0 verification (13_600 + 8_001 = 21_601) -> expired!
            now.set(13_600L + AdaptiveController.WINNER_FRESHNESS_MS + 1L)
            controlGate.complete(Unit)

            waitUntil(step = { runtime.drainEvents(now.get()) }) {
                runtime.currentState.phase == AdaptivePhase.BACKOFF
            }
            assertEquals(AdaptivePhase.BACKOFF, runtime.currentState.phase)
            assertNull(runtime.currentState.pendingWinner)
            assertFalse(runtime.currentState.awaitingCleanupForAdmit)
            assertTrue(runtime.currentState.inFlight.isEmpty())
            assertTrue("Expired winner at 8001ms must not be admitted", admits.isEmpty())
            runtime.closeOwner()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun freshnessBoundary8000msAdmitsAndFreshSlot1OverridesExpiredSlot0() {
        val pA = vlessProfile("pA", "a.example")
        val pB = vlessProfile("pB", "b.example")
        val pC = vlessProfile("pC", "c.example")
        val group = SubscriptionGroup("g1", "Main")
        val settings = dualSlotSettings()
        val activeKey = AdaptiveRuntime.buildActiveCandidateKey(pA, settings)

        fun buildController() = AdaptiveController(
            planWave = { st, ts ->
                CandidatePlanner.nextWave(
                    PlannerInput(
                        profiles = listOf(pA, pB, pC),
                        groups = listOf(group),
                        settings = settings,
                        rootProfileId = pA.id,
                        rootGroupId = group.id,
                        activeProfileId = pA.id,
                        pingContext = FailoverPingContext(PingNetworkType.WIFI, true),
                        nowEpochSec = 1_000L,
                        nowElapsedMs = ts,
                        maxWaveSize = 2,
                    ),
                    st.ledger,
                )
            },
            jitter = { 0.0 },
        )

        val controller = buildController()
        var st = controller.reduce(
            AdaptiveState(),
            AdaptiveEvent.StartSession(1L, 1L, pA.id, group.id, pA.id, activeKey, true, true, true, 1L, 0L),
            10_000L,
        ).state
        st = controller.reduce(st, AdaptiveEvent.MainRoundCompleted(transportEvidence(1L, 10_000L), activeKey), 10_000L).state
        val searchTr = controller.reduce(st, AdaptiveEvent.MainRoundCompleted(transportEvidence(2L, 13_500L), activeKey), 13_500L)
        val launches = searchTr.effects.filterIsInstance<AdaptiveEffect.LaunchTrial>()
        if (!BuildConfig.DEBUG) {
            assertEquals(1, AdaptiveRuntimeFeatures.maxProbeSlots)
            assertEquals(1, launches.size)
            return
        }
        assertEquals(2, launches.size)
        val ctrlId = searchTr.state.controlProbeRequestId!!
        val req0 = launches[0].requestId
        val req1 = launches[1].requestId

        // 1. Exact 8000ms boundary -> admitted.
        val s0Done = controller.reduce(searchTr.state, AdaptiveEvent.TrialCompleted(req0, AdaptiveOutcome.VERIFIED, 14_000L), 14_000L).state
        val s1Cancelled = controller.reduce(s0Done, AdaptiveEvent.TrialCompleted(req1, AdaptiveOutcome.CANCELLED, 14_050L), 14_050L).state
        val at8000 = controller.reduce(s1Cancelled, AdaptiveEvent.ControlProbeCompleted(ctrlId, transportEvidence(ctrlId, 22_000L)), 22_000L)
        assertEquals(1, at8000.effects.filterIsInstance<AdaptiveEffect.Admit>().size)
        assertEquals(launches[0].candidate.profileId, at8000.effects.filterIsInstance<AdaptiveEffect.Admit>().single().candidate.profileId)

        // 2. Expired slot 0 (8001ms) must NOT block fresh slot 1 VERIFIED.
        val s0ExpiredThenS1 = controller.reduce(
            s0Done,
            AdaptiveEvent.TrialCompleted(req1, AdaptiveOutcome.VERIFIED, 22_001L),
            22_001L,
        ).state
        assertEquals(launches[1].candidate.profileId, s0ExpiredThenS1.pendingWinner?.candidate?.profileId)
        val admitSlot1 = controller.reduce(
            s0ExpiredThenS1,
            AdaptiveEvent.ControlProbeCompleted(ctrlId, transportEvidence(ctrlId, 22_100L)),
            22_100L,
        )
        val admitted = admitSlot1.effects.filterIsInstance<AdaptiveEffect.Admit>()
        assertEquals(1, admitted.size)
        assertEquals(launches[1].candidate.profileId, admitted.single().candidate.profileId)
    }

    @Test
    fun simultaneousVerifiedSuccessesPickLowerOrdinalAndAdmitAtMostOneWinner() = runBlocking {
        val dir = tempFolder.newFolder("simultaneous-success")
        val admission = ProbeAdmission(File(dir, ProbeAdmission.LOCK_FILE_NAME), Mutex())
        val bothEntered = CompletableDeferred<Unit>()
        val enteredCount = AtomicInteger(0)
        val releaseSlot0 = CompletableDeferred<Unit>()
        val releaseSlot1 = CompletableDeferred<Unit>()
        val controlGate = CompletableDeferred<Unit>()

        val backend0 = FakeSlotBackend(onExecute = { req ->
            if (enteredCount.incrementAndGet() == 2) bothEntered.complete(Unit)
            releaseSlot0.await()
            doneResponse(req.requestId, AdaptiveOutcome.VERIFIED, finishedMs = 14_000L)
        })
        val backend1 = FakeSlotBackend(onExecute = { req ->
            if (enteredCount.incrementAndGet() == 2) bothEntered.complete(Unit)
            releaseSlot1.await()
            doneResponse(req.requestId, AdaptiveOutcome.VERIFIED, finishedMs = 13_999L)
        })
        val pool = CandidateProbePool(
            admission = admission,
            xrayBackends = listOf(backend0, backend1),
            maxConcurrentSlots = { 2 },
            nowElapsedMs = { 14_000L },
        )

        val pA = vlessProfile("pA", "a.example")
        val pB = vlessProfile("pB", "b.example")
        val pC = vlessProfile("pC", "c.example")
        val group = SubscriptionGroup("g1", "Main")
        val settings = dualSlotSettings()
        val activeKey = AdaptiveRuntime.buildActiveCandidateKey(pA, settings)
        val now = AtomicLong(10_000L)
        val session = AdaptiveSession()
        val started = session.startManualSession(
            pA.id, group.id, pA.id, activeKey, settings, true, true, 1L, 0L, false, nowElapsedMs = 10_000L,
        )
        val admittedProfiles = CopyOnWriteArrayList<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        try {
            val runtime = AdaptiveRuntime(
                session = session,
                sessionEpoch = started.sessionEpoch,
                ownerEpoch = started.ownerEpoch,
                scope = scope,
                onWake = {},
                readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(pA, pB, pC), settings, "s1") },
                runControlProbe = { reqId ->
                    controlGate.await()
                    transportEvidence(reqId, now.get())
                },
                runTrial = { _, profile, _, reqId ->
                    val done = pool.runSingleXrayProbe(sampleRequest(reqId).copy(profileId = profile.id))
                    TrialExecutionResult(done.outcome, done.finishedElapsedMs, done.slotAcquired, done.startedElapsedMs)
                },
                onPublish = {},
                onAdmitSwitch = { cand, _, _ -> admittedProfiles.add(cand.profileId) },
                maxProbeSlots = { 2 },
                probeCleanupState = { pool.cleanupState() },
                nowElapsedMs = { now.get() },
                dryRunSwitch = false,
            )
            pool.addOnSlotReleasedListener { runtime.onProbePoolStateChanged() }

            startDoubleFailureSearch(runtime, activeKey, now)
            if (!BuildConfig.DEBUG) {
                assertEquals(1, AdaptiveRuntimeFeatures.maxProbeSlots)
                assertEquals(AdaptivePhase.SEARCH, runtime.currentState.phase)
                assertEquals(1, runtime.currentState.inFlight.size)
                runtime.closeOwner()
                return@runBlocking
            }
            withTimeout(3_000L) { bothEntered.await() }

            val slot0ProfileId = runtime.currentState.inFlight.values.first { it.candidate.ordinal == 0 }.candidate.profileId
            // Control confirms failure, then BOTH slots complete VERIFIED before consumer drains (slot1 first!).
            now.set(14_000L)
            controlGate.complete(Unit)
            releaseSlot1.complete(Unit)
            releaseSlot0.complete(Unit)

            // Give both worker coroutines time to enqueue their TrialCompleted events before draining once.
            waitUntil { pool.isAllSlotsClean() }
            Thread.sleep(30L)
            runtime.drainEvents(now.get())
            runtime.drainEvents(now.get())

            assertEquals("At most one winner must be admitted", 1, admittedProfiles.size)
            assertEquals("Lower ordinal (0) must win simultaneous VERIFIED tie-break", slot0ProfileId, admittedProfiles.single())
            assertTrue(runtime.currentState.inFlight.isEmpty())
            assertTrue(pool.isAllSlotsClean())
            runtime.closeOwner()
        } finally {
            scope.cancel()
            pool.close()
        }
    }

    @Test
    fun sameCredentialsOrSameEndpointAreNeverCoScheduledInOneWave() {
        val group = SubscriptionGroup("g1", "Main")
        val settings = dualSlotSettings()
        val pA = vlessProfile("pA", "a.example", uuid = "11111111-1111-1111-1111-000000000001")

        // 1. Same UUID (different case) on different hosts -> only 1 candidate in wave 1, second in wave 2.
        val sharedUuidLower = "22222222-2222-2222-2222-abcdefabcdef"
        val sharedUuidUpper = "22222222-2222-2222-2222-ABCDEFABCDEF"
        val pB = vlessProfile("pB", "b.example", uuid = sharedUuidLower)
        val pC = vlessProfile("pC", "c.example", uuid = sharedUuidUpper)

        val wave1 = CandidatePlanner.nextWave(
            PlannerInput(
                profiles = listOf(pA, pB, pC),
                groups = listOf(group),
                settings = settings,
                rootProfileId = pA.id,
                rootGroupId = group.id,
                activeProfileId = pA.id,
                pingContext = FailoverPingContext(PingNetworkType.WIFI, true),
                nowEpochSec = 1_000L,
                nowElapsedMs = 10_000L,
                maxWaveSize = 2,
            ),
            SearchLedger(),
        )
        assertEquals("Same credential (case-insensitive UUID) must cap wave to 1", 1, wave1.candidates.size)

        val ledgerAfterWave1 = SearchLedger().recordProbeLaunch(wave1.candidates.single().key, 10_000L)
        val wave2 = CandidatePlanner.nextWave(
            PlannerInput(
                profiles = listOf(pA, pB, pC),
                groups = listOf(group),
                settings = settings,
                rootProfileId = pA.id,
                rootGroupId = group.id,
                activeProfileId = pA.id,
                pingContext = FailoverPingContext(PingNetworkType.WIFI, true),
                nowEpochSec = 1_000L,
                nowElapsedMs = 15_000L,
                maxWaveSize = 2,
            ),
            ledgerAfterWave1,
        )
        assertEquals("Second node with same UUID remains eligible sequentially", 1, wave2.candidates.size)
        assertFalse(wave1.candidates.single().profileId == wave2.candidates.single().profileId)

        // 2. Same endpoint in different IPv6 textual notations -> only 1 candidate in wave.
        val pIpv6Short = vlessProfile("pV6a", "2001:4860:4860::8888", uuid = "33333333-3333-3333-3333-000000000001", sni = "v6a.example")
        val pIpv6Full = vlessProfile("pV6b", "2001:4860:4860:0:0:0:0:8888", uuid = "33333333-3333-3333-3333-000000000002", sni = "v6b.example")
        val ipv6Wave = CandidatePlanner.nextWave(
            PlannerInput(
                profiles = listOf(pA, pIpv6Short, pIpv6Full),
                groups = listOf(group),
                settings = settings,
                rootProfileId = pA.id,
                rootGroupId = group.id,
                activeProfileId = pA.id,
                pingContext = FailoverPingContext(PingNetworkType.WIFI, true),
                nowEpochSec = 1_000L,
                nowElapsedMs = 10_000L,
                maxWaveSize = 2,
            ),
            SearchLedger(),
        )
        assertEquals("Same normalized IPv6 endpoint must cap wave to 1", 1, ipv6Wave.candidates.size)

        // 3. Same endpoint AND same credential as live active profile -> excluded from live BASE wave.
        val pADupCredAndEp = vlessProfile(
            "pADup",
            "a.example",
            uuid = "11111111-1111-1111-1111-000000000001",
            sni = "alt-sni.example",
        )
        val liveDupWave = CandidatePlanner.nextWave(
            PlannerInput(
                profiles = listOf(pA, pADupCredAndEp),
                groups = listOf(group),
                settings = settings,
                rootProfileId = pA.id,
                rootGroupId = group.id,
                activeProfileId = pA.id,
                pingContext = FailoverPingContext(PingNetworkType.WIFI, true),
                nowEpochSec = 1_000L,
                nowElapsedMs = 10_000L,
                maxWaveSize = 2,
                isHeld = false,
            ),
            SearchLedger(),
        )
        assertTrue("Duplicate endpoint+credential of live active core must not run BASE", liveDupWave.candidates.isEmpty())
    }

    @Test
    fun manualPingBlocksDualWaveWithoutBudgetDebitAndDualWaveHoldsAdmissionUntilBothFinish() = runBlocking {
        val dir = tempFolder.newFolder("manual-ping-arbitration")
        val admission = ProbeAdmission(File(dir, ProbeAdmission.LOCK_FILE_NAME), Mutex())
        val b0 = FakeSlotBackend({ req -> doneResponse(req.requestId, AdaptiveOutcome.VERIFIED, 14_000L) })
        val b1 = FakeSlotBackend({ req -> doneResponse(req.requestId, AdaptiveOutcome.VERIFIED, 14_000L) })
        val pool = CandidateProbePool(
            admission = admission,
            xrayBackends = listOf(b0, b1),
            maxConcurrentSlots = { 2 },
            nowElapsedMs = { 14_000L },
        )

        val pA = vlessProfile("pA", "a.example")
        val pB = vlessProfile("pB", "b.example")
        val pC = vlessProfile("pC", "c.example")
        val group = SubscriptionGroup("g1", "Main")
        val settings = dualSlotSettings()
        val activeKey = AdaptiveRuntime.buildActiveCandidateKey(pA, settings)
        val now = AtomicLong(10_000L)
        val session = AdaptiveSession()
        val started = session.startManualSession(
            pA.id, group.id, pA.id, activeKey, settings, true, true, 1L, 0L, false, nowElapsedMs = 10_000L,
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        // Hold ProbeAdmission as a manual ping would.
        val manualPingLease = admission.tryAcquire()
        assertNotNull(manualPingLease)
        try {
            val runtime = AdaptiveRuntime(
                session = session,
                sessionEpoch = started.sessionEpoch,
                ownerEpoch = started.ownerEpoch,
                scope = scope,
                onWake = {},
                readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(pA, pB, pC), settings, "s1") },
                runControlProbe = { reqId -> transportEvidence(reqId, now.get()) },
                runTrial = { _, profile, _, reqId ->
                    val done = pool.runSingleXrayProbe(sampleRequest(reqId).copy(profileId = profile.id))
                    TrialExecutionResult(done.outcome, done.finishedElapsedMs, done.slotAcquired, done.startedElapsedMs)
                },
                onPublish = {},
                maxProbeSlots = { 2 },
                probeCleanupState = { pool.cleanupState() },
                nowElapsedMs = { now.get() },
                jitter = { 0.0 },
                dryRunSwitch = false,
            )

            startDoubleFailureSearch(runtime, activeKey, now)
            waitUntil(step = { runtime.drainEvents(now.get()) }) {
                runtime.currentState.phase == AdaptivePhase.BACKOFF
            }

            assertEquals(0, b0.executions.get())
            assertEquals(0, b1.executions.get())
            assertTrue("Manual ping BUSY must not debit probe budget", runtime.currentState.ledger.probeStarts.isEmpty())
            assertTrue("Manual ping BUSY must not consume attemptedThisPass", runtime.currentState.ledger.attemptedThisPass.isEmpty())
            assertTrue(runtime.currentState.inFlight.isEmpty())
            runtime.closeOwner()
        } finally {
            manualPingLease?.close()
            scope.cancel()
            pool.close()
        }
    }

    @Test
    fun binderDeathConfirmsCleanupAndAllowsSlot0WinnerWhileDisconnectWithoutDeathBlocksAdmitEvenBeforeControl() = runBlocking {
        val pA = vlessProfile("pA", "a.example")
        val pB = vlessProfile("pB", "b.example")
        val pC = vlessProfile("pC", "c.example")
        val group = SubscriptionGroup("g1", "Main")
        val settings = dualSlotSettings()
        val activeKey = AdaptiveRuntime.buildActiveCandidateKey(pA, settings)

        // Part 1: Confirmed Binder DeathRecipient on slot 1 -> clean LOCAL, slot 0 winner admitted.
        run {
            val dir = tempFolder.newFolder("binder-death-clean")
            val admission = ProbeAdmission(File(dir, ProbeAdmission.LOCK_FILE_NAME), Mutex())
            val slot1Dispatched = CompletableDeferred<Unit>()
            val controlGate = CompletableDeferred<Unit>()
            val b0 = FakeSlotBackend(onExecute = { req ->
                slot1Dispatched.await()
                doneResponse(req.requestId, AdaptiveOutcome.VERIFIED, finishedMs = 14_000L)
            })
            val dyingTransport = object : ProbeBinderTransport {
                override fun bind(callbacks: ProbeBinderCallbacks): AutoCloseable {
                    callbacks.onConnected(
                        object : ProbeBoundEndpoint {
                            @Volatile
                            private var onDiedCb: (() -> Unit)? = null
                            override fun linkToDeath(onDied: () -> Unit): AutoCloseable {
                                onDiedCb = onDied
                                return AutoCloseable { onDiedCb = null }
                            }
                            override fun sendRun(request: ProbeRunRequest) {
                                slot1Dispatched.complete(Unit)
                                onDiedCb?.invoke()
                            }
                            override fun sendCancel(requestId: Long) {}
                        },
                    )
                    return AutoCloseable {}
                }
            }
            val b1 = BoundProbeSlotBackend(dyingTransport, nowElapsedMs = { 14_000L }, bindTimeoutMs = 500L, cleanupTimeoutMs = 80L)
            val pool = CandidateProbePool(admission, listOf(b0, b1), maxConcurrentSlots = { 2 }, nowElapsedMs = { 14_000L })

            val now = AtomicLong(10_000L)
            val session = AdaptiveSession()
            val started = session.startManualSession(pA.id, group.id, pA.id, activeKey, settings, true, true, 1L, 0L, false)
            val admits = CopyOnWriteArrayList<Long>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val runtime = AdaptiveRuntime(
                    session = session,
                    sessionEpoch = started.sessionEpoch,
                    ownerEpoch = started.ownerEpoch,
                    scope = scope,
                    onWake = {},
                    readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(pA, pB, pC), settings, "s1") },
                    runControlProbe = { reqId ->
                        controlGate.await()
                        transportEvidence(reqId, now.get())
                    },
                    runTrial = { _, profile, _, reqId ->
                        val done = pool.runSingleXrayProbe(sampleRequest(reqId).copy(profileId = profile.id))
                        TrialExecutionResult(done.outcome, done.finishedElapsedMs, done.slotAcquired, done.startedElapsedMs)
                    },
                    onPublish = {},
                    onAdmitSwitch = { _, reqId, _ -> admits.add(reqId) },
                    maxProbeSlots = { 2 },
                    probeCleanupState = { pool.cleanupState() },
                    nowElapsedMs = { now.get() },
                    dryRunSwitch = false,
                )
                pool.addOnSlotReleasedListener { runtime.onProbePoolStateChanged() }

                startDoubleFailureSearch(runtime, activeKey, now)
                if (!BuildConfig.DEBUG) {
                    // Dual-slot (:adaptive1) stays disabled in Release; single BASE slot runs instead.
                    assertEquals(1, AdaptiveRuntimeFeatures.maxProbeSlots)
                    assertEquals(AdaptivePhase.SEARCH, runtime.currentState.phase)
                    assertEquals(1, runtime.currentState.inFlight.size)
                    runtime.closeOwner()
                    return@runBlocking
                }
                withTimeout(3_000L) { slot1Dispatched.await() }
                now.set(14_000L)
                controlGate.complete(Unit)

                waitUntil(step = { runtime.drainEvents(now.get()) }) { admits.size == 1 }
                assertEquals(1, admits.size)
                assertFalse(pool.hasUnconfirmedCleanup())
                assertTrue(pool.isAllSlotsClean())
                runtime.closeOwner()
            } finally {
                scope.cancel()
                pool.close()
            }
        }

        // Part 2: Disconnect without DeathRecipient on slot 1 WHILE control is still pending (awaitingCleanupForAdmit=false)
        // must immediately transition to BLOCKED_LOCAL(CLEANUP) and block Admit.
        run {
            val dir = tempFolder.newFolder("binder-disconnect-before-control")
            val admission = ProbeAdmission(File(dir, ProbeAdmission.LOCK_FILE_NAME), Mutex())
            val slot1Dispatched = CompletableDeferred<Unit>()
            val b0 = FakeSlotBackend(onExecute = { req ->
                slot1Dispatched.await()
                doneResponse(req.requestId, AdaptiveOutcome.VERIFIED, finishedMs = 14_000L)
            })
            val disconnectingTransport = object : ProbeBinderTransport {
                override fun bind(callbacks: ProbeBinderCallbacks): AutoCloseable {
                    callbacks.onConnected(
                        object : ProbeBoundEndpoint {
                            override fun linkToDeath(onDied: () -> Unit): AutoCloseable = AutoCloseable {}
                            override fun sendRun(request: ProbeRunRequest) {
                                slot1Dispatched.complete(Unit)
                                callbacks.onServiceDisconnected()
                            }
                            override fun sendCancel(requestId: Long) {
                                throw RuntimeException("binder disconnected")
                            }
                        },
                    )
                    return AutoCloseable {}
                }
            }
            val b1 = BoundProbeSlotBackend(disconnectingTransport, nowElapsedMs = { 14_000L }, bindTimeoutMs = 500L, cleanupTimeoutMs = 60L)
            val pool = CandidateProbePool(admission, listOf(b0, b1), maxConcurrentSlots = { 2 }, nowElapsedMs = { 14_000L })

            val now = AtomicLong(10_000L)
            val session = AdaptiveSession()
            val started = session.startManualSession(pA.id, group.id, pA.id, activeKey, settings, true, true, 1L, 0L, false)
            val admits = CopyOnWriteArrayList<Long>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val runtime = AdaptiveRuntime(
                    session = session,
                    sessionEpoch = started.sessionEpoch,
                    ownerEpoch = started.ownerEpoch,
                    scope = scope,
                    onWake = {},
                    readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(pA, pB, pC), settings, "s1") },
                    runControlProbe = { awaitCancellation() }, // Control NEVER finishes -> awaitingCleanupForAdmit stays false!
                    runTrial = { _, profile, _, reqId ->
                        val done = pool.runSingleXrayProbe(sampleRequest(reqId).copy(profileId = profile.id))
                        TrialExecutionResult(done.outcome, done.finishedElapsedMs, done.slotAcquired, done.startedElapsedMs)
                    },
                    onPublish = {},
                    onAdmitSwitch = { _, reqId, _ -> admits.add(reqId) },
                    maxProbeSlots = { 2 },
                    probeCleanupState = { pool.cleanupState() },
                    nowElapsedMs = { now.get() },
                    dryRunSwitch = false,
                )
                pool.addOnSlotReleasedListener { runtime.onProbePoolStateChanged() }

                startDoubleFailureSearch(runtime, activeKey, now)
                withTimeout(3_000L) { slot1Dispatched.await() }
                now.set(14_000L)

                waitUntil(step = { runtime.drainEvents(now.get()) }) {
                    runtime.currentState.phase == AdaptivePhase.BLOCKED_LOCAL
                }
                assertEquals(AdaptivePhase.BLOCKED_LOCAL, runtime.currentState.phase)
                assertEquals(AdaptiveReason.CLEANUP, runtime.currentState.reason)
                assertTrue(admits.isEmpty())
                assertTrue(runtime.currentState.inFlight.isEmpty())
                runtime.closeOwner()
            } finally {
                scope.cancel()
                pool.close()
            }
        }
    }

    @Test
    fun quotasAreSharedAcrossTwoSlotsAndNeverDoubledAt6Per120sAnd18Per1800s() {
        val pA = vlessProfile("pA", "a.example")
        val pB = vlessProfile("pB", "b.example")
        val pC = vlessProfile("pC", "c.example")
        val group = SubscriptionGroup("g1", "Main")
        val settings = dualSlotSettings()
        val activeKey = AdaptiveRuntime.buildActiveCandidateKey(pA, settings)

        fun runWaveWithLedger(ledger: SearchLedger, nowMs: Long): AdaptiveTransition {
            val controller = AdaptiveController(
                planWave = { st, ts ->
                    val rem = st.ledger.remainingProbeBudget(ts, st.screenOffOrPowerSave)
                    CandidatePlanner.nextWave(
                        PlannerInput(
                            profiles = listOf(pA, pB, pC),
                            groups = listOf(group),
                            settings = settings,
                            rootProfileId = pA.id,
                            rootGroupId = group.id,
                            activeProfileId = pA.id,
                            pingContext = FailoverPingContext(PingNetworkType.WIFI, true),
                            nowEpochSec = 1_000L,
                            nowElapsedMs = ts,
                            maxWaveSize = minOf(2, rem),
                        ),
                        st.ledger,
                    )
                },
                jitter = { 0.0 },
            )
            val heldState = AdaptiveState(
                phase = AdaptivePhase.HELD,
                rootProfileId = pA.id,
                rootGroupId = group.id,
                activeProfileId = pA.id,
                activeKey = activeKey,
                adaptiveAllowed = true,
                linkUsable = true,
                linkValidated = true,
                held = true,
                trafficHeld = true,
                ledger = ledger,
            )
            return controller.reduce(heldState, AdaptiveEvent.TimerWake, nowMs)
        }

        // 1. 6/120s window: 5 starts -> only 1 slot allowed; 6 starts -> 0 slots (BACKOFF/BUDGET).
        val now2m = 200_000L
        val fiveIn2m = SearchLedger(probeStarts = List(5) { now2m - 60_000L + it * 1_000L })
        val tr5 = runWaveWithLedger(fiveIn2m, now2m)
        assertEquals(1, tr5.effects.filterIsInstance<AdaptiveEffect.LaunchTrial>().size)

        val sixIn2m = SearchLedger(probeStarts = List(6) { now2m - 60_000L + it * 1_000L })
        val tr6 = runWaveWithLedger(sixIn2m, now2m)
        assertEquals(0, tr6.effects.filterIsInstance<AdaptiveEffect.LaunchTrial>().size)
        assertEquals(AdaptivePhase.BACKOFF, tr6.state.phase)
        assertEquals(AdaptiveReason.BUDGET, tr6.state.reason)

        // 2. 18/1800s window (spread outside 120s): 17 starts -> 1 slot; 18 starts -> 0 slots (BACKOFF/BUDGET).
        val now30m = 2_000_000L
        val seventeenIn30m = SearchLedger(probeStarts = List(17) { now30m - 1_700_000L + it * 90_000L })
        assertEquals(1, seventeenIn30m.remainingProbeBudget(now30m, screenOffOrPowerSave = false))
        val tr17 = runWaveWithLedger(seventeenIn30m, now30m)
        assertEquals(1, tr17.effects.filterIsInstance<AdaptiveEffect.LaunchTrial>().size)

        val eighteenIn30m = SearchLedger(probeStarts = List(18) { now30m - 1_700_000L + it * 85_000L })
        assertEquals(0, eighteenIn30m.remainingProbeBudget(now30m, screenOffOrPowerSave = false))
        val tr18 = runWaveWithLedger(eighteenIn30m, now30m)
        assertEquals(0, tr18.effects.filterIsInstance<AdaptiveEffect.LaunchTrial>().size)
        assertEquals(AdaptivePhase.BACKOFF, tr18.state.phase)
        assertEquals(AdaptiveReason.BUDGET, tr18.state.reason)
    }

    @Test
    fun maxWaveSizeAndMaxConcurrentSlotsAgreeOnLiveScreenOffZeroLimitAndFastSlot0SuccessSkipsSlot1() = runBlocking {
        val pA = vlessProfile("pA", "a.example")
        val pB = vlessProfile("pB", "b.example")
        val pC = vlessProfile("pC", "c.example")
        val group = SubscriptionGroup("g1", "Main")
        val settings = dualSlotSettings()
        val activeKey = AdaptiveRuntime.buildActiveCandidateKey(pA, settings)

        // 1. Live screen-off callback caps wave to 1 even before syncEnvironment updates state.
        run {
            val now = AtomicLong(10_000L)
            val session = AdaptiveSession()
            val started = session.startManualSession(pA.id, group.id, pA.id, activeKey, settings, true, true, 1L, 0L, screenOffOrPowerSave = false)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val runtime = AdaptiveRuntime(
                    session = session,
                    sessionEpoch = started.sessionEpoch,
                    ownerEpoch = started.ownerEpoch,
                    scope = scope,
                    onWake = {},
                    readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(pA, pB, pC), settings, "s1") },
                    runControlProbe = { awaitCancellation() },
                    runTrial = { _, _, _, _ -> awaitCancellation() },
                    onPublish = {},
                    isScreenOffOrPowerSave = { true },
                    maxProbeSlots = { 2 },
                    nowElapsedMs = { now.get() },
                    dryRunSwitch = false,
                )
                startDoubleFailureSearch(runtime, activeKey, now)
                if (!BuildConfig.DEBUG) {
                    // Dual-slot (:adaptive1) stays disabled in Release; single BASE slot runs instead.
                    assertEquals(1, AdaptiveRuntimeFeatures.maxProbeSlots)
                    assertEquals(AdaptivePhase.SEARCH, runtime.currentState.phase)
                    assertEquals(1, runtime.currentState.inFlight.size)
                    runtime.closeOwner()
                    return@runBlocking
                }
                assertEquals(AdaptivePhase.SEARCH, runtime.currentState.phase)
                assertEquals("Live screen-off must cap wave size to 1", 1, runtime.currentState.inFlight.size)
                runtime.stopSession(now.get())
            } finally {
                scope.cancel()
            }
        }

        // 2. Dynamic maxProbeSlots == 0 must produce empty wave (BACKOFF), not coerce to 1.
        run {
            val now = AtomicLong(10_000L)
            val session = AdaptiveSession()
            val started = session.startManualSession(pA.id, group.id, pA.id, activeKey, settings, true, true, 1L, 0L, screenOffOrPowerSave = false)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val runtime = AdaptiveRuntime(
                    session = session,
                    sessionEpoch = started.sessionEpoch,
                    ownerEpoch = started.ownerEpoch,
                    scope = scope,
                    onWake = {},
                    readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(pA, pB, pC), settings, "s1") },
                    runControlProbe = { awaitCancellation() },
                    runTrial = { _, _, _, _ -> awaitCancellation() },
                    onPublish = {},
                    maxProbeSlots = { 0 },
                    nowElapsedMs = { now.get() },
                    dryRunSwitch = false,
                )
                startDoubleFailureSearch(runtime, activeKey, now)
                assertEquals(AdaptivePhase.BACKOFF, runtime.currentState.phase)
                assertTrue(runtime.currentState.inFlight.isEmpty())
                runtime.stopSession(now.get())
            } finally {
                scope.cancel()
            }
        }

        // 3. Fast VERIFIED on slot 0 cancels staggered slot 1 before slot 1 ever acquires Xray backend 1.
        run {
            val dir = tempFolder.newFolder("fast-slot0-skips-slot1")
            val admission = ProbeAdmission(File(dir, ProbeAdmission.LOCK_FILE_NAME), Mutex())
            val b0 = FakeSlotBackend({ req -> doneResponse(req.requestId, AdaptiveOutcome.VERIFIED, 13_550L) })
            val b1 = FakeSlotBackend({ req -> doneResponse(req.requestId, AdaptiveOutcome.VERIFIED, 14_000L) })
            val pool = CandidateProbePool(admission, listOf(b0, b1), maxConcurrentSlots = { 2 }, nowElapsedMs = { 13_550L })

            val now = AtomicLong(10_000L)
            val session = AdaptiveSession()
            val started = session.startManualSession(pA.id, group.id, pA.id, activeKey, settings, true, true, 1L, 0L, false)
            val admits = CopyOnWriteArrayList<Long>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val runtime = AdaptiveRuntime(
                    session = session,
                    sessionEpoch = started.sessionEpoch,
                    ownerEpoch = started.ownerEpoch,
                    scope = scope,
                    onWake = {},
                    readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(pA, pB, pC), settings, "s1") },
                    runControlProbe = { reqId -> transportEvidence(reqId, 13_560L) },
                    runTrial = { _, profile, _, reqId ->
                        val done = pool.runSingleXrayProbe(sampleRequest(reqId).copy(profileId = profile.id))
                        TrialExecutionResult(done.outcome, done.finishedElapsedMs, done.slotAcquired, done.startedElapsedMs)
                    },
                    onPublish = {},
                    onAdmitSwitch = { _, reqId, _ -> admits.add(reqId) },
                    maxProbeSlots = { 2 },
                    probeCleanupState = { pool.cleanupState() },
                    nowElapsedMs = { now.get() },
                    dryRunSwitch = false,
                )
                pool.addOnSlotReleasedListener { runtime.onProbePoolStateChanged() }

                startDoubleFailureSearch(runtime, activeKey, now)
                now.set(13_560L)
                waitUntil(step = { runtime.drainEvents(now.get()) }) { admits.size == 1 }

                assertEquals(1, admits.size)
                assertEquals(1, b0.executions.get())
                assertEquals("Second Xray backend must not start when slot 0 succeeds during 400ms stagger", 0, b1.executions.get())
                assertTrue(runtime.currentState.inFlight.isEmpty())
                assertEquals(1, runtime.currentState.ledger.probeStarts.size)
                assertTrue(pool.isAllSlotsClean())
                runtime.closeOwner()
            } finally {
                scope.cancel()
                pool.close()
            }
        }
    }

    @Test
    fun stopDuringActiveDualXrayWaveCancelsBothSlotsReleasesAdmissionAndNeverAdmits() = runBlocking {
        val dir = tempFolder.newFolder("stop-dual-wave")
        val admission = ProbeAdmission(File(dir, ProbeAdmission.LOCK_FILE_NAME), Mutex())
        val bothEntered = CompletableDeferred<Unit>()
        val entered = AtomicInteger(0)
        val b0 = FakeSlotBackend(onExecute = {
            if (entered.incrementAndGet() == 2) bothEntered.complete(Unit)
            awaitCancellation()
        })
        val b1 = FakeSlotBackend(onExecute = {
            if (entered.incrementAndGet() == 2) bothEntered.complete(Unit)
            awaitCancellation()
        })
        val pool = CandidateProbePool(admission, listOf(b0, b1), maxConcurrentSlots = { 2 }, nowElapsedMs = { 14_000L })

        val pA = vlessProfile("pA", "a.example")
        val pB = vlessProfile("pB", "b.example")
        val pC = vlessProfile("pC", "c.example")
        val group = SubscriptionGroup("g1", "Main")
        val settings = dualSlotSettings()
        val activeKey = AdaptiveRuntime.buildActiveCandidateKey(pA, settings)
        val now = AtomicLong(10_000L)
        val session = AdaptiveSession()
        val started = session.startManualSession(pA.id, group.id, pA.id, activeKey, settings, true, true, 1L, 0L, false)
        val admits = CopyOnWriteArrayList<Long>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val runtime = AdaptiveRuntime(
                session = session,
                sessionEpoch = started.sessionEpoch,
                ownerEpoch = started.ownerEpoch,
                scope = scope,
                onWake = {},
                readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(pA, pB, pC), settings, "s1") },
                runControlProbe = { awaitCancellation() },
                runTrial = { _, profile, _, reqId ->
                    val done = pool.runSingleXrayProbe(sampleRequest(reqId).copy(profileId = profile.id))
                    TrialExecutionResult(done.outcome, done.finishedElapsedMs, done.slotAcquired, done.startedElapsedMs)
                },
                onPublish = {},
                onAdmitSwitch = { _, reqId, _ -> admits.add(reqId) },
                maxProbeSlots = { 2 },
                probeCleanupState = { pool.cleanupState() },
                nowElapsedMs = { now.get() },
                dryRunSwitch = false,
            )

            startDoubleFailureSearch(runtime, activeKey, now)
            if (!BuildConfig.DEBUG) {
                assertEquals(1, AdaptiveRuntimeFeatures.maxProbeSlots)
                assertEquals(AdaptivePhase.SEARCH, runtime.currentState.phase)
                assertEquals(1, runtime.currentState.inFlight.size)
                runtime.closeOwner()
                return@runBlocking
            }
            withTimeout(3_000L) { bothEntered.await() }
            assertEquals(2, pool.activeSlotCount())
            assertNull("Admission must be held while both Xray slots run", admission.tryAcquire())

            // STOP while both Xray slots are active.
            runtime.stopSession(14_200L)
            pool.close()

            waitUntil { pool.isClosedAndDrained() }
            assertEquals(AdaptivePhase.OFF, session.state.phase)
            assertTrue(session.state.inFlight.isEmpty())
            assertTrue(admits.isEmpty())
            assertTrue(b0.closed.get())
            assertTrue(b1.closed.get())
            val lease = admission.tryAcquire()
            assertNotNull("Admission lease must be released after STOP drains both slots", lease)
            lease?.close()
            Unit
        } finally {
            scope.cancel()
        }
    }
}
