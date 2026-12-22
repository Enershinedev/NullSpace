package com.mirage.vpn.vpn.adaptive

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
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.CandidateKey
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.parser.SubscriptionParser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicLong

class SearchLedgerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun key(id: String) = CandidateKey("fp_$id", StrategyId.BASE, EngineKind.XRAY)

    @Test
    fun probeBudgetsEnforce2m30mAndScreenOff15mSlidingWindows() {
        var ledger = SearchLedger()
        var now = 1_000L
        repeat(6) { i ->
            assertTrue(ledger.canLaunchProbe(now, screenOffOrPowerSave = false))
            ledger = ledger.recordProbeLaunch(key("p$i"), now)
            now += 1_000L
        }
        // 6 probes launched at 1000..6000 -> 7th blocked until 1000 + 120_000 = 121_000.
        assertFalse(ledger.canLaunchProbe(120_999L, screenOffOrPowerSave = false))
        assertEquals(121_000L, ledger.nextProbeAllowedAt(120_999L, screenOffOrPowerSave = false))
        assertTrue(ledger.canLaunchProbe(121_000L, screenOffOrPowerSave = false))

        // Screen off / power save enforces 4 per 15m (900_000 ms).
        var screenOffLedger = SearchLedger()
        repeat(4) { i ->
            screenOffLedger = screenOffLedger.recordProbeLaunch(key("s$i"), 10_000L + i * 1_000L)
        }
        assertFalse(screenOffLedger.canLaunchProbe(909_999L, screenOffOrPowerSave = true))
        assertEquals(910_000L, screenOffLedger.nextProbeAllowedAt(909_999L, screenOffOrPowerSave = true))
        assertTrue(screenOffLedger.canLaunchProbe(910_000L, screenOffOrPowerSave = true))

        // 18 per 30m (1_800_000 ms).
        var longLedger = SearchLedger()
        for (i in 0 until 18) {
            longLedger = longLedger.recordProbeLaunch(key("l$i"), 5_000L + i * 60_000L)
        }
        assertFalse(longLedger.canLaunchProbe(1_804_999L, screenOffOrPowerSave = false))
        assertEquals(1_805_000L, longLedger.nextProbeAllowedAt(1_804_999L, screenOffOrPowerSave = false))
        assertTrue(longLedger.canLaunchProbe(1_805_000L, screenOffOrPowerSave = false))
    }

    @Test
    fun switchBudgetsBlockProbesUntilSwitchSlotRecovers() {
        var ledger = SearchLedger()
        ledger = ledger.recordSwitchAdmitted(10_000L)
        // Minimum 15s spacing.
        assertFalse(ledger.canSwitch(24_999L))
        assertFalse(ledger.canLaunchProbe(24_999L, screenOffOrPowerSave = false))
        assertTrue(ledger.canSwitch(25_000L))

        ledger = ledger.recordSwitchAdmitted(25_000L)
        // 2 switches in 120s -> blocked until 10_000 + 120_000 = 130_000.
        assertFalse(ledger.canSwitch(129_999L))
        assertFalse(ledger.canLaunchProbe(129_999L, screenOffOrPowerSave = false))
        assertEquals(130_000L, ledger.nextSwitchAllowedAt(129_999L))
        assertTrue(ledger.canSwitch(130_000L))

        // 4 switches in 30m -> blocked until 10_000 + 1_800_000 = 1_810_000.
        ledger = ledger.recordSwitchAdmitted(130_000L)
        ledger = ledger.recordSwitchAdmitted(145_000L)
        assertFalse(ledger.canSwitch(1_809_999L))
        assertEquals(1_810_000L, ledger.nextSwitchAllowedAt(1_809_999L))
        assertTrue(ledger.canSwitch(1_810_000L))
    }

    @Test
    fun keyCooldownsNonPenalizedOutcomesAndNetworkResetWorkAsSpecified() {
        val k1 = key("1")
        val k2 = key("2")
        var ledger = SearchLedger()

        // TRANSPORT: 60s -> 300s -> 900s.
        ledger = ledger.recordProbeLaunch(k1, 1_000L).recordOutcome(k1, AdaptiveOutcome.TRANSPORT, 1_000L)
        assertTrue(ledger.isBlocked(k1, 60_999L))
        assertFalse(ledger.isBlocked(k1, 61_000L))

        ledger = ledger.recordOutcome(k1, AdaptiveOutcome.TRANSPORT, 61_000L)
        assertTrue(ledger.isBlocked(k1, 360_999L))
        assertFalse(ledger.isBlocked(k1, 361_000L))

        ledger = ledger.recordOutcome(k1, AdaptiveOutcome.TRANSPORT, 361_000L)
        assertTrue(ledger.isBlocked(k1, 1_260_999L))
        assertFalse(ledger.isBlocked(k1, 1_261_000L))

        // STALE / BUSY / cancelledByWinner clear attemptedThisPass without penalty.
        ledger = ledger.recordProbeLaunch(k2, 2_000L).recordOutcome(k2, AdaptiveOutcome.BUSY, 2_000L)
        assertFalse(ledger.isAttemptedThisPass(k2))
        assertFalse(ledger.isBlocked(k2, 2_000L))

        // REJECTED survives network change; network-scoped penalties and budgets behave per 7.3.8.
        ledger = ledger.recordOutcome(k2, AdaptiveOutcome.REJECTED, 3_000L)
        val afterNetChange = ledger.onNetworkChanged()
        assertFalse(afterNetChange.isBlocked(k1, 362_000L))
        assertTrue(afterNetChange.isBlocked(k2, 9_999_999L))
        assertEquals(ledger.probeStarts, afterNetChange.probeStarts)

        // Library change invalidates rejected fingerprint.
        val afterLibChange = afterNetChange.onLibraryChanged(setOf(k2.fingerprint))
        assertFalse(afterLibChange.isBlocked(k2, 9_999_999L))
    }

    @Test
    fun waveBackoffScheduleRespectsJitterAndScreenOffFloor() {
        var ledger = SearchLedger()
        val expected = listOf(5_000L, 15_000L, 30_000L, 60_000L, 120_000L, 300_000L, 300_000L)
        for (base in expected) {
            ledger = ledger.recordEmptyWave(nowElapsedMs = 1_000L, screenOffOrPowerSave = false, jitterFraction = 0.0)
            assertEquals(1_000L + base, ledger.nextWaveAtElapsedMs)
        }
        val withJitter = SearchLedger().recordEmptyWave(1_000L, screenOffOrPowerSave = false, jitterFraction = 1.0)
        assertEquals(1_000L + 5_500L, withJitter.nextWaveAtElapsedMs)

        val screenOff = SearchLedger().recordEmptyWave(1_000L, screenOffOrPowerSave = true, jitterFraction = 0.0)
        assertEquals(1_000L + 60_000L, screenOff.nextWaveAtElapsedMs)
    }

    private fun vlessProfile(id: String, host: String): VpnProfile {
        val suffix = id.lowercase().padEnd(12, '0').take(12).map { if (it in '0'..'9' || it in 'a'..'f') it else 'a' }.joinToString("")
        val parsed = SubscriptionParser.parse(
            "vless://11111111-1111-1111-1111-$suffix@$host:443?encryption=none&security=tls&sni=$host&type=tcp#$id",
        ).single()
        return parsed.copy(id = id, subscriptionId = "g1")
    }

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
    fun busyBeforeSlotDoesNotConsumeProbeBudgetInRuntimeWithPool() = runBlocking {
        val dir = tempFolder.newFolder("busy-no-debit")
        val admission = ProbeAdmission(File(dir, ProbeAdmission.LOCK_FILE_NAME), Mutex())
        val externalLease = admission.tryAcquire()
        assertNotNull(externalLease)
        val backend = object : ProbeSlotBackend {
            override suspend fun executeXray(request: ProbeRunRequest): ProbeDoneResponse = error("must not run on BUSY")
            override fun hasUnconfirmedCleanup(): Boolean = false
            override fun close() {}
        }
        val pool = CandidateProbePool(admission, backend, nowElapsedMs = { 14_000L })
        val p0 = vlessProfile("p0", "a.example")
        val p1 = vlessProfile("p1", "b.example")
        val settings = AppSettings(autoFailoverEnabled = true, adaptiveRecovery = true)
        val lib = AdaptiveLibrarySnapshot(listOf(SubscriptionGroup("g1", "G1")), listOf(p0, p1), settings, "s1")
        val activeKey = CandidateKey(AdaptiveHmac.profileFingerprint(p0), StrategyId.BASE, EngineKind.XRAY)
        val session = AdaptiveSession()
        val started = session.startManualSession(p0.id, "g1", p0.id, activeKey, settings, true, true, 1L, 0L, false)
        val now = AtomicLong(10_000L)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val runtime = AdaptiveRuntime(
                session = session,
                sessionEpoch = started.sessionEpoch,
                ownerEpoch = started.ownerEpoch,
                scope = scope,
                onWake = {},
                readLibrary = { lib },
                runControlProbe = { reqId -> transportEvidence(reqId, now.get()) },
                runTrial = { _, profile, _, reqId ->
                    val req = ProbeRunRequest(
                        requestId = reqId,
                        profileId = profile.id,
                        strategyId = StrategyId.BASE,
                        expectedConfigDigest = "11111111111111111111111111111111",
                        settingsDigest = "22222222222222222222222222222222",
                        nonce = "33333333333333333333333333333333",
                        networkHandle = 1L,
                        expiresElapsedMs = 60_000L,
                    )
                    val done = pool.runSingleXrayProbe(req)
                    TrialExecutionResult(done.outcome, done.finishedElapsedMs)
                },
                onPublish = {},
                nowElapsedMs = { now.get() },
                jitter = { 0.0 },
                dryRunSwitch = false,
            )
            runtime.onMainRoundCompleted(transportEvidence(1L, 10_000L), activeKey, 10_000L)
            now.set(13_500L)
            runtime.onMainRoundCompleted(transportEvidence(2L, 13_500L), activeKey, 13_500L)

            var waited = 0
            while (runtime.currentState.phase != AdaptivePhase.BACKOFF && waited < 100) {
                runtime.drainEvents(now.get())
                Thread.sleep(10)
                waited++
            }
            assertEquals(AdaptivePhase.BACKOFF, runtime.currentState.phase)
            assertTrue(
                "BUSY before acquiring slot must not consume probeStarts budget",
                runtime.currentState.ledger.probeStarts.isEmpty(),
            )
            runtime.closeOwner()
        } finally {
            scope.cancel()
            pool.close()
            externalLease?.close()
        }
    }

    @Test
    fun runtimeDefaultJitterIsActiveWithinZeroToTenPercent() = runBlocking {
        val p0 = vlessProfile("p0", "a.example")
        val p1 = vlessProfile("p1", "b.example")
        val settings = AppSettings(autoFailoverEnabled = true, adaptiveRecovery = true)
        val lib = AdaptiveLibrarySnapshot(listOf(SubscriptionGroup("g1", "G1")), listOf(p0, p1), settings, "s1")
        val activeKey = CandidateKey(AdaptiveHmac.profileFingerprint(p0), StrategyId.BASE, EngineKind.XRAY)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val deltas = mutableListOf<Long>()
            repeat(12) {
                val session = AdaptiveSession()
                val started = session.startManualSession(p0.id, "g1", p0.id, activeKey, settings, true, true, 1L, 0L, false)
                val now = AtomicLong(10_000L)
                val runtime = AdaptiveRuntime(
                    session = session,
                    sessionEpoch = started.sessionEpoch,
                    ownerEpoch = started.ownerEpoch,
                    scope = scope,
                    onWake = {},
                    readLibrary = { lib },
                    runControlProbe = { reqId -> transportEvidence(reqId, now.get()) },
                    runTrial = { _, _, _, _ -> TrialExecutionResult(AdaptiveOutcome.TRANSPORT, now.get()) },
                    onPublish = {},
                    nowElapsedMs = { now.get() },
                    dryRunSwitch = false,
                )
                runtime.onMainRoundCompleted(transportEvidence(1L, 10_000L), activeKey, 10_000L)
                now.set(13_500L)
                runtime.onMainRoundCompleted(transportEvidence(2L, 13_500L), activeKey, 13_500L)
                var waited = 0
                while (runtime.currentState.phase != AdaptivePhase.BACKOFF && waited < 100) {
                    runtime.drainEvents(now.get())
                    Thread.sleep(10)
                    waited++
                }
                val retryAt = runtime.currentState.nextRetryAtElapsedMs
                val delta = retryAt - 13_500L
                assertTrue("Backoff delta $delta must be in [5000, 5500]", delta in 5_000L..5_500L)
                deltas.add(delta)
                runtime.closeOwner()
            }
            assertTrue("Default runtime jitter must produce non-zero spread across runs", deltas.any { it > 5_000L })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun reservationPreventsOverdraftAndRecordsActualStartElapsedForEarlyFailureAndStagger() {
        var ledger = SearchLedger()
        // 5 probes already launched -> 1 remaining in 2m window.
        repeat(5) { i ->
            ledger = ledger.recordProbeLaunch(key("p$i"), 1_000L + i * 1_000L)
        }
        assertEquals(1, ledger.remainingProbeBudget(10_000L, screenOffOrPowerSave = false))
        assertTrue(ledger.canLaunchProbe(10_000L, screenOffOrPowerSave = false))

        // Reserving the last permit blocks concurrent overdraft without debiting probeStarts yet.
        val reserved = ledger.reserveProbeLaunch(requestId = 100L, key = key("p5"))
        assertEquals(0, reserved.remainingProbeBudget(10_000L, screenOffOrPowerSave = false))
        assertFalse(reserved.canLaunchProbe(10_000L, screenOffOrPowerSave = false))
        assertEquals(5, reserved.probeStarts.size)

        // Release on BUSY/cancel before slot restores the permit with 0 debit.
        val released = reserved.releaseProbeReservation(100L)
        assertEquals(1, released.remainingProbeBudget(10_000L, screenOffOrPowerSave = false))
        assertEquals(5, released.probeStarts.size)

        // Commit on actual slot acquisition records actual startedElapsedMs (e.g. staggered +400ms),
        // even if the probe fails early right after acquiring the slot.
        val committed = reserved.commitProbeLaunch(requestId = 100L, key = key("p5"), startedElapsedMs = 10_400L)
            .recordOutcome(key("p5"), AdaptiveOutcome.LOCAL, nowElapsedMs = 10_450L)
        assertEquals(6, committed.probeStarts.size)
        assertEquals(10_400L, committed.probeStarts.last())
        assertTrue(committed.reservedLaunches.isEmpty())
        assertEquals(0, committed.remainingProbeBudget(10_500L, screenOffOrPowerSave = false))

        // Network flap keeps probeStarts and switchTimes intact.
        val withSwitch = committed.recordSwitchAdmitted(11_000L)
        val afterFlap = withSwitch.onNetworkChanged()
        assertEquals(withSwitch.probeStarts, afterFlap.probeStarts)
        assertEquals(withSwitch.switchTimes, afterFlap.switchTimes)

        // Extreme jitter values are clamped to [0%, 10%].
        val lowJitter = SearchLedger().recordEmptyWave(1_000L, screenOffOrPowerSave = false, jitterFraction = -5.0)
        val highJitter = SearchLedger().recordEmptyWave(1_000L, screenOffOrPowerSave = false, jitterFraction = 5.0)
        assertEquals(6_000L, lowJitter.nextWaveAtElapsedMs)
        assertEquals(6_500L, highJitter.nextWaveAtElapsedMs)
    }

    @Test
    fun cancelledStaggeredLaunchAndStopBeforeStartDoNotConsumeProbeBudget() {
        val k1 = key("c1")
        val k2 = key("c2")
        val activeKey = key("active")
        val c1 = PlannedCandidate(
            key = k1,
            profileId = "p1",
            groupId = "g1",
            outer = com.mirage.vpn.data.OuterTransport.TCP,
            endpointKey = "b.example",
            credentialKey = "cred1",
            ordinal = 0,
        )
        val c2 = PlannedCandidate(
            key = k2,
            profileId = "p2",
            groupId = "g1",
            outer = com.mirage.vpn.data.OuterTransport.TCP,
            endpointKey = "c.example",
            credentialKey = "cred2",
            ordinal = 1,
        )
        val controller = AdaptiveController(
            planWave = { _, _ -> PlannedWave(listOf(c1, c2), 0, false, null, true) },
            jitter = { 0.0 },
            dryRunSwitch = false,
        )

        var state = controller.reduce(
            AdaptiveState(),
            AdaptiveEvent.StartSession(1L, 1L, "p0", "g1", "p0", activeKey, true, true, true, 1L, 0L),
            0L,
        ).state
        state = controller.reduce(state, AdaptiveEvent.MainRoundCompleted(transportEvidence(1L, 10_000L), activeKey), 10_000L).state
        val startTr = controller.reduce(state, AdaptiveEvent.MainRoundCompleted(transportEvidence(2L, 13_500L), activeKey), 13_500L)
        state = startTr.state
        assertEquals(AdaptivePhase.SEARCH, state.phase)
        // Both slots reserved, 0 committed yet.
        assertEquals(2, state.ledger.reservedLaunches.size)
        assertTrue(state.ledger.probeStarts.isEmpty())

        val launches = startTr.effects.filterIsInstance<AdaptiveEffect.LaunchTrial>()
        assertEquals(2, launches.size)
        val req0 = launches[0].requestId
        val req1 = launches[1].requestId

        // Slot 0 acquires at 13_510 and wins fast; slot 1 is cancelled before starting.
        state = controller.reduce(state, AdaptiveEvent.TrialSlotAcquired(req0, 13_510L), 13_510L).state
        state = controller.reduce(
            state,
            AdaptiveEvent.TrialCompleted(req0, AdaptiveOutcome.VERIFIED, 13_600L, slotAcquired = true, startedElapsedMs = 13_510L),
            13_600L,
        ).state
        val ctrlId = state.controlProbeRequestId!!
        state = controller.reduce(state, AdaptiveEvent.ControlProbeCompleted(ctrlId, transportEvidence(ctrlId, 13_650L)), 13_650L).state
        state = controller.reduce(state, AdaptiveEvent.AllTrialsCleaned(state.waveIndex), 13_660L).state

        // Only slot 0's actual start timestamp was recorded; staggered slot 1 was never launched -> not debited!
        assertEquals(listOf(13_510L), state.ledger.probeStarts)
        assertTrue(state.ledger.reservedLaunches.isEmpty())

        // STOP before any slot acquires leaves 0 probeStarts and clears reservations.
        var stopState = controller.reduce(
            AdaptiveState(),
            AdaptiveEvent.StartSession(2L, 1L, "p0", "g1", "p0", activeKey, true, true, true, 1L, 0L),
            0L,
        ).state
        stopState = controller.reduce(stopState, AdaptiveEvent.MainRoundCompleted(transportEvidence(1L, 10_000L), activeKey), 10_000L).state
        stopState = controller.reduce(stopState, AdaptiveEvent.MainRoundCompleted(transportEvidence(2L, 13_500L), activeKey), 13_500L).state
        assertEquals(2, stopState.ledger.reservedLaunches.size)
        stopState = controller.reduce(stopState, AdaptiveEvent.StopOrManualStart, 13_505L).state
        assertEquals(AdaptivePhase.OFF, stopState.phase)
        assertTrue(stopState.ledger.probeStarts.isEmpty())
        assertTrue(stopState.ledger.reservedLaunches.isEmpty())

        // Doze prevents any additional probe launches.
        var dozeState = controller.reduce(
            AdaptiveState(),
            AdaptiveEvent.StartSession(3L, 1L, "p0", "g1", "p0", activeKey, true, true, true, 1L, 0L),
            0L,
        ).state
        dozeState = controller.reduce(dozeState, AdaptiveEvent.DozeChanged(true), 1_000L).state
        val dozeTr = controller.reduce(dozeState, AdaptiveEvent.TimerWake, 5_000L)
        assertTrue(dozeTr.effects.none { it is AdaptiveEffect.LaunchTrial })
        assertTrue(dozeTr.state.ledger.probeStarts.isEmpty())
    }
}
