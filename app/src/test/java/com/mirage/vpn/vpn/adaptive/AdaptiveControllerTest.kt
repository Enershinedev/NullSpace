package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.core.ActiveProbe
import com.mirage.vpn.core.ProbeAttemptOutcome
import com.mirage.vpn.core.ProbeDestination
import com.mirage.vpn.core.ProbeStage
import com.mirage.vpn.core.ProbeVerdict
import com.mirage.vpn.data.AdaptiveOutcome
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AdaptiveReason
import com.mirage.vpn.data.CandidateKey
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.OuterTransport
import com.mirage.vpn.data.StrategyId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveControllerTest {

    private fun key(id: String) = CandidateKey("fp_$id", StrategyId.BASE, EngineKind.XRAY)

    private fun candidate(id: String, ordinal: Int = 0) = PlannedCandidate(
        key = key(id),
        profileId = id,
        groupId = "sub_a",
        outer = OuterTransport.TCP,
        endpointKey = "ep_$id",
        credentialKey = "cred_$id",
        ordinal = ordinal,
    )

    private fun bothTransport(startedMs: Long, finishedMs: Long) = RoundEvidence(
        roundId = 1L,
        operationId = 1L,
        revision = 1L,
        primary = ProbeAttemptOutcome(ProbeDestination.PRIMARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, false, false, 100L),
        secondary = ProbeAttemptOutcome(ProbeDestination.SECONDARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, false, false, 100L),
        startedElapsedMs = startedMs,
        finishedElapsedMs = finishedMs,
        probe = ActiveProbe(ProbeStage.CONNECT, Result.failure(java.io.IOException("connect failed"))),
        cancelled = false,
    )

    private fun successRound(startedMs: Long, finishedMs: Long) = RoundEvidence(
        roundId = 2L,
        operationId = 1L,
        revision = 1L,
        primary = ProbeAttemptOutcome(ProbeDestination.PRIMARY, ProbeVerdict.SUCCESS, ProbeStage.HTTP, false, false, 50L),
        secondary = null,
        startedElapsedMs = startedMs,
        finishedElapsedMs = finishedMs,
        probe = ActiveProbe(ProbeStage.HTTP, Result.success(50L)),
        cancelled = false,
    )

    private fun startSession(controller: AdaptiveController, now: Long = 10_000L): AdaptiveState =
        controller.reduce(
            AdaptiveState(),
            AdaptiveEvent.StartSession(
                sessionEpoch = 1L,
                ownerEpoch = 1L,
                rootProfileId = "A",
                rootGroupId = "sub_a",
                activeProfileId = "A",
                activeKey = key("A"),
                adaptiveAllowed = true,
                linkUsable = true,
                linkValidated = true,
                linkEpoch = 1L,
                linkStableAtElapsedMs = now,
            ),
            now,
        ).state

    @Test
    fun confirmationRespectsExact2999Ms3000MsAnd30sBoundaries() {
        val candB = candidate("B")
        val controller = AdaptiveController(
            planWave = { _, _ -> PlannedWave(listOf(candB), 0, false, null, true) },
        )
        var state = startSession(controller, now = 10_000L)
        assertEquals(AdaptivePhase.WATCH, state.phase)

        // First double transport failure at t=10_000 -> CONFIRM with confirmAt=13_000.
        var tr = controller.reduce(state, AdaptiveEvent.MainRoundCompleted(bothTransport(9_500L, 10_000L), key("A")), 10_000L)
        state = tr.state
        assertEquals(AdaptivePhase.CONFIRM, state.phase)
        assertEquals(13_000L, state.nextRetryAtElapsedMs)

        // Second failure started at 12_999 ms (< 13_000) -> MUST NOT enter SEARCH.
        tr = controller.reduce(state, AdaptiveEvent.MainRoundCompleted(bothTransport(12_999L, 13_050L), key("A")), 13_050L)
        state = tr.state
        assertEquals(AdaptivePhase.CONFIRM, state.phase)

        // Too late (> 30_000 ms after 10_000 = 40_001) -> restarts pair, stays CONFIRM.
        tr = controller.reduce(state, AdaptiveEvent.MainRoundCompleted(bothTransport(40_000L, 40_001L), key("A")), 40_001L)
        state = tr.state
        assertEquals(AdaptivePhase.CONFIRM, state.phase)
        assertEquals(43_001L, state.nextRetryAtElapsedMs)

        // Exact 3000 ms boundary (started at 43_001, finished at 43_100) -> enters SEARCH!
        tr = controller.reduce(state, AdaptiveEvent.MainRoundCompleted(bothTransport(43_001L, 43_100L), key("A")), 43_100L)
        state = tr.state
        assertEquals(AdaptivePhase.SEARCH, state.phase)
        assertTrue(tr.effects.any { it is AdaptiveEffect.ProbeCurrent && it.isControlProbe })
        assertTrue(tr.effects.any { it is AdaptiveEffect.LaunchTrial && it.candidate.profileId == "B" })
    }

    @Test
    fun scenarioABFailureCAndActiveRecoveryPrioritizesControlProbe() {
        val candB = candidate("B", ordinal = 0)
        val candC = candidate("C", ordinal = 1)
        val controller = AdaptiveController(
            planWave = { st, now ->
                val list = listOf(candB, candC).filter { !st.ledger.isBlocked(it.key, now) && !st.ledger.isAttemptedThisPass(it.key) }
                PlannedWave(list.take(2), 0, list.isEmpty(), null, true)
            },
        )
        var state = startSession(controller, now = 10_000L)
        state = controller.reduce(state, AdaptiveEvent.MainRoundCompleted(bothTransport(9_800L, 10_000L), key("A")), 10_000L).state
        var tr = controller.reduce(state, AdaptiveEvent.MainRoundCompleted(bothTransport(13_000L, 13_100L), key("A")), 13_100L)
        state = tr.state
        assertEquals(AdaptivePhase.SEARCH, state.phase)
        val controlReq = checkNotNull(state.controlProbeRequestId)
        val trials = tr.effects.filterIsInstance<AdaptiveEffect.LaunchTrial>()
        assertEquals(2, trials.size)
        assertEquals(0L, trials[0].delayMs)
        assertEquals(AdaptiveController.SECOND_SLOT_STAGGER_MS, trials[1].delayMs)

        // Branch 1: Active A recovers (204) before B admitted -> stays on A, cancels B & C without penalty.
        val recovered = controller.reduce(state, AdaptiveEvent.ControlProbeCompleted(controlReq, successRound(13_100L, 13_200L)), 13_200L)
        assertEquals(AdaptivePhase.WATCH, recovered.state.phase)
        assertEquals(2, recovered.effects.filterIsInstance<AdaptiveEffect.CancelTrial>().size)
        assertFalse(recovered.state.ledger.isBlocked(candB.key, 13_200L))
        assertFalse(recovered.state.ledger.isAttemptedThisPass(candB.key))

        // Branch 2: C finishes VERIFIED first (ordinal 1), then B finishes VERIFIED (ordinal 0), then control probe fails -> picks B (smaller ordinal)!
        var s2 = controller.reduce(state, AdaptiveEvent.TrialCompleted(trials[1].requestId, AdaptiveOutcome.VERIFIED, 13_300L), 13_300L).state
        s2 = controller.reduce(s2, AdaptiveEvent.TrialCompleted(trials[0].requestId, AdaptiveOutcome.VERIFIED, 13_400L), 13_400L).state
        val admitTr = controller.reduce(s2, AdaptiveEvent.ControlProbeCompleted(controlReq, bothTransport(13_100L, 13_500L)), 13_500L)
        assertEquals(AdaptivePhase.SWITCH, admitTr.state.phase)
        val admit = admitTr.effects.filterIsInstance<AdaptiveEffect.Admit>().single()
        assertEquals("B", admit.candidate.profileId)

        // Branch 3: Switch to B fails with live TUN & clean stop -> HELD, B penalized 120s.
        // Switch spacing (15s after 13_500 = 28_500) prevents wasting probes until 28_500, then launches C (no control probe in HELD).
        val failSwitch = controller.reduce(
            admitTr.state,
            AdaptiveEvent.SwitchResult(succeeded = false, tunAlive = true, cleanupConfirmed = true, newActiveKey = candB.key),
            14_000L,
        )
        assertEquals(AdaptivePhase.BACKOFF, failSwitch.state.phase)
        assertEquals(AdaptiveReason.BUDGET, failSwitch.state.reason)
        assertEquals(13_500L + SearchLedger.MIN_SWITCH_SPACING_MS, failSwitch.state.nextRetryAtElapsedMs)
        assertTrue(failSwitch.state.held)
        assertTrue(failSwitch.state.ledger.isBlocked(candB.key, 14_000L + 119_999L))
        assertTrue(failSwitch.effects.any { it is AdaptiveEffect.Hold })

        val wakeForC = controller.reduce(failSwitch.state, AdaptiveEvent.TimerWake, 13_500L + SearchLedger.MIN_SWITCH_SPACING_MS)
        assertEquals(AdaptivePhase.SEARCH, wakeForC.state.phase)
        assertTrue(wakeForC.effects.none { it is AdaptiveEffect.ProbeCurrent })
        val launchedC = wakeForC.effects.filterIsInstance<AdaptiveEffect.LaunchTrial>().single()
        assertEquals("C", launchedC.candidate.profileId)
    }

    @Test
    fun stopAlwaysBeatsVerifiedCandidateInBothOrders() {
        val candB = candidate("B")
        val controller = AdaptiveController(
            planWave = { _, _ -> PlannedWave(listOf(candB), 0, false, null, true) },
        )
        var state = startSession(controller, now = 1_000L)
        state = controller.reduce(state, AdaptiveEvent.MainRoundCompleted(bothTransport(900L, 1_000L), key("A")), 1_000L).state
        val searchTr = controller.reduce(state, AdaptiveEvent.MainRoundCompleted(bothTransport(4_000L, 4_100L), key("A")), 4_100L)
        state = searchTr.state
        val trialReq = searchTr.effects.filterIsInstance<AdaptiveEffect.LaunchTrial>().single().requestId

        // Order 1: STOP before VERIFIED.
        val afterStop = controller.reduce(state, AdaptiveEvent.StopOrManualStart, 4_200L)
        assertEquals(AdaptivePhase.OFF, afterStop.state.phase)
        assertTrue(afterStop.effects.any { it is AdaptiveEffect.CancelTrial && it.requestId == trialReq })
        val lateVerified = controller.reduce(afterStop.state, AdaptiveEvent.TrialCompleted(trialReq, AdaptiveOutcome.VERIFIED, 4_250L), 4_250L)
        assertEquals(AdaptivePhase.OFF, lateVerified.state.phase)
        assertTrue(lateVerified.effects.none { it is AdaptiveEffect.Admit })

        // Order 2: VERIFIED held pending control probe, then STOP arrives.
        val withWinner = controller.reduce(state, AdaptiveEvent.TrialCompleted(trialReq, AdaptiveOutcome.VERIFIED, 4_200L), 4_200L).state
        val stopAfterWinner = controller.reduce(withWinner, AdaptiveEvent.StopOrManualStart, 4_250L)
        assertEquals(AdaptivePhase.OFF, stopAfterWinner.state.phase)
        assertTrue(stopAfterWinner.effects.none { it is AdaptiveEffect.Admit })
    }

    @Test
    fun twoHourOutageNeverExceedsSlidingProbeOrSwitchQuotas() {
        val candidates = (1..10).map { candidate("C$it") }
        val controller = AdaptiveController(
            planWave = { st, now ->
                val available = candidates.filter { !st.ledger.isBlocked(it.key, now) && !st.ledger.isAttemptedThisPass(it.key) }
                PlannedWave(
                    candidates = available.take(1),
                    nextGroupIndex = 0,
                    passExhausted = available.isEmpty() && candidates.any { st.ledger.isAttemptedThisPass(it.key) },
                    earliestUnblockAtMs = st.ledger.earliestPenaltyUnblockAt(candidates.map { it.key }, now),
                    anyEligibleInScope = true,
                )
            },
            jitter = { 0.5 },
        )
        var now = 1_000L
        var state = startSession(controller, now)
        // Enter HELD via failed local repair with clean stop so controller runs backoff/search loop continuously.
        state = controller.reduce(state, AdaptiveEvent.LocalFault(cleanupConfirmed = true), now).state
        var tr = controller.reduce(state, AdaptiveEvent.RepairFinished(repaired = false, heldWithCleanStop = true), now)
        state = tr.state

        val allLaunches = mutableListOf<Long>()
        val endTime = now + 2L * 3_600_000L // 2 hours
        var guard = 0
        while (now <= endTime && guard++ < 5_000) {
            val launches = tr.effects.filterIsInstance<AdaptiveEffect.LaunchTrial>()
            if (launches.isNotEmpty()) {
                for (l in launches) {
                    allLaunches.add(now)
                    // Check sliding 2m and 30m quotas on every single launch.
                    assertTrue(
                        "Exceeded 6 probes in 2m at t=$now",
                        allLaunches.count { now - it < SearchLedger.PROBE_WINDOW_SHORT_MS } <= SearchLedger.MAX_PROBES_2M,
                    )
                    assertTrue(
                        "Exceeded 18 probes in 30m at t=$now",
                        allLaunches.count { now - it < SearchLedger.PROBE_WINDOW_LONG_MS } <= SearchLedger.MAX_PROBES_30M,
                    )
                }
                now += 500L
                for (l in launches) {
                    tr = controller.reduce(state, AdaptiveEvent.TrialCompleted(l.requestId, AdaptiveOutcome.TRANSPORT, now), now)
                    state = tr.state
                }
            } else {
                val wake = tr.effects.filterIsInstance<AdaptiveEffect.WakeAt>().maxOfOrNull { it.atElapsedMs }
                if (wake == null || wake > endTime) break
                now = maxOf(now + 1L, wake)
                tr = controller.reduce(state, AdaptiveEvent.TimerWake, now)
                state = tr.state
            }
        }
        assertTrue("Expected multiple search probes over 2h outage", allLaunches.size >= 10)
        assertTrue("Expected bounded probes over 2h outage (<= 72)", allLaunches.size <= 72)
    }

    @Test
    fun cooldownBoundaryAfterDoubleFailureBlocksAt14999MsAndAllowsExactlyOneAt15000Ms() {
        val candB = candidate("B")
        val controller = AdaptiveController(
            planWave = { _, _ -> PlannedWave(listOf(candB), 0, false, null, true) },
        )
        val base = 10_000L
        var state = startSession(controller, now = base)

        // Simulate double failure backoff with zero jitter: WAVE_BACKOFF_SCHEDULE_MS[1] = 15_000 ms.
        val ledger = state.ledger
            .recordEmptyWave(nowElapsedMs = 0L, screenOffOrPowerSave = false, jitterFraction = 0.0)
            .recordEmptyWave(nowElapsedMs = base, screenOffOrPowerSave = false, jitterFraction = 0.0)
        assertEquals(base + 15_000L, ledger.nextWaveAllowedAt(screenOffOrPowerSave = false))
        state = state.copy(
            phase = AdaptivePhase.BACKOFF,
            reason = AdaptiveReason.BUDGET,
            held = true,
            nextRetryAtElapsedMs = base + 15_000L,
            ledger = ledger,
        )

        // At 14999 ms elapsed since backoff start: launch is forbidden.
        val earlyTr = controller.reduce(state, AdaptiveEvent.TimerWake, base + 14_999L)
        assertEquals(AdaptivePhase.BACKOFF, earlyTr.state.phase)
        assertTrue(earlyTr.effects.filterIsInstance<AdaptiveEffect.LaunchTrial>().isEmpty())
        val wake = earlyTr.effects.filterIsInstance<AdaptiveEffect.WakeAt>().single()
        assertEquals(base + 15_000L, wake.atElapsedMs)

        // At 15000 ms elapsed with available budget: exactly one launch is allowed.
        val exactTr = controller.reduce(state, AdaptiveEvent.TimerWake, base + 15_000L)
        assertEquals(AdaptivePhase.SEARCH, exactTr.state.phase)
        assertEquals(1, exactTr.effects.filterIsInstance<AdaptiveEffect.LaunchTrial>().size)
    }
}
