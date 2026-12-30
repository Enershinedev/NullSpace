package com.mirage.vpn.vpn

import com.mirage.vpn.core.ActiveProbe
import com.mirage.vpn.core.ProbeAttemptOutcome
import com.mirage.vpn.core.ProbeDestination
import com.mirage.vpn.core.ProbeStage
import com.mirage.vpn.core.ProbeVerdict
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.AdaptiveOutcome
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AdaptiveReason
import com.mirage.vpn.data.CandidateKey
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.LibraryJsonCodec
import com.mirage.vpn.data.PingEngine
import com.mirage.vpn.data.PingMeasurement
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.PingStatus
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.parser.ProfileConfigValidator
import com.mirage.vpn.parser.SubscriptionParser
import com.mirage.vpn.ui.protocolLabel
import com.mirage.vpn.vpn.adaptive.AdaptiveController
import com.mirage.vpn.vpn.adaptive.AdaptiveEffect
import com.mirage.vpn.vpn.adaptive.AdaptiveEvent
import com.mirage.vpn.vpn.adaptive.AdaptiveState
import com.mirage.vpn.vpn.adaptive.CandidatePlanner
import com.mirage.vpn.vpn.adaptive.PlannedWave
import com.mirage.vpn.vpn.adaptive.PlannerInput
import com.mirage.vpn.vpn.adaptive.RoundEvidence
import java.io.IOException
import java.util.Locale
import java.util.Random
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Воспроизводимый базовый набор бенчмарков и проверок NullSpace Android 1.2.0 (Этап 01).
 *
 * Правила:
 * - только синтетические профили без реальных URL, IP, ключей и секретов;
 * - фиксированные seed и виртуальные часы (без Thread.sleep);
 * - совместим с Debug и Release unit-тестами.
 */
class BaselineV120BenchmarkTest {

    private companion object {
        const val SEED = 1202026L
        const val EIGHT_HOURS_MS = 8L * 60L * 60L * 1_000L
        const val THIRTY_MINUTES_MS = 30L * 60L * 1_000L
        const val BASE_PROBE_MS = 15_000L
        const val BENCH_NOW_MS = 1_750_000_000_000L
        const val BENCH_NOW_EPOCH_SEC = BENCH_NOW_MS / 1_000L
        const val TAG = "[BASELINE_1_2_0]"
    }

    // ------------------------------------------------------------------------
    // Block A: Adaptive scenarios with real CandidatePlanner + AdaptiveController
    // ------------------------------------------------------------------------

    private data class AdaptiveRunSummary(
        val trace: List<String>,
        val admitCount: Int,
        val activeVerifiedCount: Int,
        val finalPhase: AdaptivePhase,
        val finalActiveProfileId: String,
    )

    @Test
    fun blockA_adaptiveScenariosWithRealCandidates() {
        val group = SubscriptionGroup(id = "sub_a", name = "Group A", url = "https://example.invalid/sub_a")
        val settings = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = true)
        val pingCtx = FailoverPingContext(PingNetworkType.WIFI, hy2ViaXray = true, nowMs = BENCH_NOW_MS)

        val profileA = parsedVless("A", "node-a.example.com", group.id, order = 0, latencyMs = 40L, uuid = "00000000-0000-0000-0000-00000000000a").withFreshWifiPing()
        val profileB = parsedVless("B", "node-b.example.com", group.id, order = 1, latencyMs = 55L, uuid = "00000000-0000-0000-0000-00000000000b").withFreshWifiPing()
        val profileC = parsedVless("C", "node-c.example.com", group.id, order = 2, latencyMs = 70L, uuid = "00000000-0000-0000-0000-00000000000c").withFreshWifiPing()
        val profiles = listOf(profileA, profileB, profileC)

        // 1) A -> B -> C determinism with identical seed
        val run1 = runAdaptiveTransitionScenario(
            seed = SEED,
            profiles = profiles,
            groups = listOf(group),
            settings = settings,
            pingCtx = pingCtx,
            candidateOutcomes = mapOf(
                "B" to AdaptiveOutcome.TRANSPORT,
                "C" to AdaptiveOutcome.VERIFIED,
            ),
            cancelMidProbe = false,
            linkChangeMidProbe = false,
        )
        val run2 = runAdaptiveTransitionScenario(
            seed = SEED,
            profiles = profiles,
            groups = listOf(group),
            settings = settings,
            pingCtx = pingCtx,
            candidateOutcomes = mapOf(
                "B" to AdaptiveOutcome.TRANSPORT,
                "C" to AdaptiveOutcome.VERIFIED,
            ),
            cancelMidProbe = false,
            linkChangeMidProbe = false,
        )
        assertEquals("Deterministic trace mismatch", run1.trace, run2.trace)
        assertEquals("Expected adoption of C, trace=${run1.trace}", "C", run1.finalActiveProfileId)
        assertEquals("trace=${run1.trace}", AdaptivePhase.WATCH, run1.finalPhase)
        assertEquals("trace=${run1.trace}", 1, run1.admitCount)
        assertEquals("trace=${run1.trace}", 1, run1.activeVerifiedCount)
        log("BLOCK_A scenario=A_to_B_to_C deterministic=true final=${run1.finalActiveProfileId} phase=${run1.finalPhase} admits=${run1.admitCount} activeVerified=${run1.activeVerifiedCount} steps=${run1.trace.size} trace=${run1.trace.joinToString("->")}")

        // 2a) A and B unavailable, C available -> transition to C
        val bDownCUps = runAdaptiveTransitionScenario(
            seed = SEED,
            profiles = profiles,
            groups = listOf(group),
            settings = settings,
            pingCtx = pingCtx,
            candidateOutcomes = mapOf(
                "B" to AdaptiveOutcome.TIMEOUT,
                "C" to AdaptiveOutcome.VERIFIED,
            ),
            cancelMidProbe = false,
            linkChangeMidProbe = false,
        )
        assertEquals("C", bDownCUps.finalActiveProfileId)
        assertEquals(1, bDownCUps.admitCount)
        assertEquals(1, bDownCUps.activeVerifiedCount)
        log("BLOCK_A scenario=AB_down_C_up final=${bDownCUps.finalActiveProfileId} phase=${bDownCUps.finalPhase} admits=${bDownCUps.admitCount} activeVerified=${bDownCUps.activeVerifiedCount}")

        // 2b) A, B, C all unavailable -> 0 fake successes
        val allDown = runAdaptiveTransitionScenario(
            seed = SEED,
            profiles = profiles,
            groups = listOf(group),
            settings = settings,
            pingCtx = pingCtx,
            candidateOutcomes = mapOf(
                "B" to AdaptiveOutcome.TRANSPORT,
                "C" to AdaptiveOutcome.TRANSPORT,
            ),
            cancelMidProbe = false,
            linkChangeMidProbe = false,
        )
        assertEquals(0, allDown.admitCount)
        assertEquals(0, allDown.activeVerifiedCount)
        assertEquals("A", allDown.finalActiveProfileId)
        log("BLOCK_A scenario=ABC_all_down final=${allDown.finalActiveProfileId} phase=${allDown.finalPhase} admits=${allDown.admitCount} activeVerified=${allDown.activeVerifiedCount}")

        // 3a) LinkChanged mid-probe -> 0 erroneous adoptions
        val linkChanged = runAdaptiveTransitionScenario(
            seed = SEED,
            profiles = profiles,
            groups = listOf(group),
            settings = settings,
            pingCtx = pingCtx,
            candidateOutcomes = mapOf(
                "B" to AdaptiveOutcome.VERIFIED,
                "C" to AdaptiveOutcome.VERIFIED,
            ),
            cancelMidProbe = false,
            linkChangeMidProbe = true,
        )
        assertEquals(0, linkChanged.admitCount)
        assertEquals(0, linkChanged.activeVerifiedCount)
        assertEquals("A", linkChanged.finalActiveProfileId)
        log("BLOCK_A scenario=link_changed_mid_probe final=${linkChanged.finalActiveProfileId} phase=${linkChanged.finalPhase} admits=${linkChanged.admitCount} activeVerified=${linkChanged.activeVerifiedCount}")

        // 3b) Cancel (SearchInvalidated / Stop) mid-probe -> 0 erroneous adoptions
        val cancelled = runAdaptiveTransitionScenario(
            seed = SEED,
            profiles = profiles,
            groups = listOf(group),
            settings = settings,
            pingCtx = pingCtx,
            candidateOutcomes = mapOf(
                "B" to AdaptiveOutcome.VERIFIED,
                "C" to AdaptiveOutcome.VERIFIED,
            ),
            cancelMidProbe = true,
            linkChangeMidProbe = false,
        )
        assertEquals(0, cancelled.admitCount)
        assertEquals(0, cancelled.activeVerifiedCount)
        assertEquals("A", cancelled.finalActiveProfileId)
        log("BLOCK_A scenario=cancel_mid_probe final=${cancelled.finalActiveProfileId} phase=${cancelled.finalPhase} admits=${cancelled.admitCount} activeVerified=${cancelled.activeVerifiedCount}")

        // 4) Empty candidate list (both real planner with emptyList() and stub empty wave) -> 0 fake successes
        val emptyPlanner = runAdaptiveTransitionScenario(
            seed = SEED,
            profiles = emptyList(),
            groups = listOf(group),
            settings = settings,
            pingCtx = pingCtx,
            candidateOutcomes = emptyMap(),
            cancelMidProbe = false,
            linkChangeMidProbe = false,
        )
        assertEquals(0, emptyPlanner.admitCount)
        assertEquals(0, emptyPlanner.activeVerifiedCount)
        log("BLOCK_A scenario=empty_candidates final=${emptyPlanner.finalActiveProfileId} phase=${emptyPlanner.finalPhase} admits=${emptyPlanner.admitCount} activeVerified=${emptyPlanner.activeVerifiedCount}")

        val stubEmptyController = AdaptiveController(
            planWave = { _, _ ->
                PlannedWave(emptyList(), 0, passExhausted = true, earliestUnblockAtMs = null, anyEligibleInScope = false)
            },
        )
        val keyA = CandidateKey("fpA", StrategyId.BASE, EngineKind.XRAY)
        var st = stubEmptyController.reduce(
            AdaptiveState(),
            AdaptiveEvent.StartSession(
                sessionEpoch = 1L,
                ownerEpoch = 1L,
                rootProfileId = "A",
                rootGroupId = group.id,
                activeProfileId = "A",
                activeKey = keyA,
                adaptiveAllowed = true,
                linkUsable = true,
                linkValidated = true,
                linkEpoch = 1L,
                linkStableAtElapsedMs = 0L,
            ),
            nowElapsedMs = 0L,
        ).state
        var stubAdmits = 0
        var stubVerified = 0
        var now = 0L
        repeat(6) { round ->
            now += 10_000L
            val tr = stubEmptyController.reduce(
                st,
                AdaptiveEvent.MainRoundCompleted(bothTransport(now - 50L, now, round.toLong() + 1L), keyA),
                now,
            )
            st = tr.state
            stubAdmits += tr.effects.count { it is AdaptiveEffect.Admit }
            if (tr.activeVerified) stubVerified++
            if (st.phase == AdaptivePhase.BACKOFF && st.nextRetryAtElapsedMs > now) {
                now = st.nextRetryAtElapsedMs
                val wakeTr = stubEmptyController.reduce(st, AdaptiveEvent.TimerWake, now)
                st = wakeTr.state
                stubAdmits += wakeTr.effects.count { it is AdaptiveEffect.Admit }
                if (wakeTr.activeVerified) stubVerified++
            }
        }
        assertEquals(0, stubAdmits)
        assertEquals(0, stubVerified)
        log("BLOCK_A scenario=empty_stub_wave phase=${st.phase} admits=$stubAdmits activeVerified=$stubVerified")
    }

    private fun runAdaptiveTransitionScenario(
        seed: Long,
        profiles: List<VpnProfile>,
        groups: List<SubscriptionGroup>,
        settings: AppSettings,
        pingCtx: FailoverPingContext,
        candidateOutcomes: Map<String, AdaptiveOutcome>,
        cancelMidProbe: Boolean,
        linkChangeMidProbe: Boolean,
    ): AdaptiveRunSummary {
        val rng = Random(seed)
        val controller = AdaptiveController(
            planWave = { state, nowElapsedMs ->
                CandidatePlanner.nextWave(
                    PlannerInput(
                        profiles = profiles,
                        groups = groups,
                        settings = settings,
                        rootProfileId = state.rootProfileId,
                        rootGroupId = state.rootGroupId,
                        activeProfileId = state.activeProfileId,
                        pingContext = pingCtx,
                        nowEpochSec = BENCH_NOW_EPOCH_SEC,
                        nowElapsedMs = nowElapsedMs,
                        maxWaveSize = 1,
                        isHeld = state.held,
                        waveIndex = state.waveIndex,
                        inFlight = state.inFlight.values.map { it.candidate },
                        activeKey = state.activeKey,
                    ),
                    state.ledger,
                )
            },
            jitter = { rng.nextDouble() },
        )

        val trace = mutableListOf<String>()
        var admitCount = 0
        var activeVerifiedCount = 0
        var now = 10_000L
        var linkEpoch = 1L
        var roundId = 1L
        val keyA = CandidateKey("fpA", StrategyId.BASE, EngineKind.XRAY)

        var state = controller.reduce(
            AdaptiveState(),
            AdaptiveEvent.StartSession(
                sessionEpoch = 1L,
                ownerEpoch = 1L,
                rootProfileId = "A",
                rootGroupId = groups.first().id,
                activeProfileId = "A",
                activeKey = keyA,
                adaptiveAllowed = true,
                linkUsable = true,
                linkValidated = true,
                linkEpoch = linkEpoch,
                linkStableAtElapsedMs = now,
            ),
            now,
        ).state
        trace.add("START:${state.phase}:${state.activeProfileId}")

        var step = 0
        while (step++ < 12 && admitCount == 0) {
            if (state.phase == AdaptivePhase.BACKOFF) {
                val wakeAt = maxOf(now + 1L, state.nextRetryAtElapsedMs)
                now = wakeAt
                val wakeTr = controller.reduce(state, AdaptiveEvent.TimerWake, now)
                state = wakeTr.state
                trace.add("WAKE@$now:${state.phase}:${state.reason}")
                if (state.phase != AdaptivePhase.WATCH && state.phase != AdaptivePhase.SEARCH) {
                    if (step > 4) break
                    continue
                }
            }

            if (state.phase == AdaptivePhase.WATCH) {
                val activeKey = state.activeKey ?: keyA
                val tr1 = controller.reduce(
                    state,
                    AdaptiveEvent.MainRoundCompleted(bothTransport(now - 50L, now, roundId++, linkEpoch), activeKey),
                    now,
                )
                state = tr1.state
                trace.add("FAIL1:${state.phase}")
                now += AdaptiveController.CONFIRM_MIN_DELAY_MS + 100L
            }

            if (state.phase == AdaptivePhase.CONFIRM) {
                val activeKey = state.activeKey ?: keyA
                val tr2 = controller.reduce(
                    state,
                    AdaptiveEvent.MainRoundCompleted(bothTransport(now - 50L, now, roundId++, linkEpoch), activeKey),
                    now,
                )
                state = tr2.state
                val launched = tr2.effects.filterIsInstance<AdaptiveEffect.LaunchTrial>()
                val controlReq = state.controlProbeRequestId
                trace.add("FAIL2:${state.phase}:launched=${launched.joinToString(",") { it.candidate.profileId }}")

                if (state.phase == AdaptivePhase.SEARCH && launched.isNotEmpty()) {
                    val trial = launched.first()
                    if (linkChangeMidProbe) {
                        linkEpoch++
                        val lc = controller.reduce(
                            state,
                            AdaptiveEvent.LinkChanged(
                                usable = false,
                                validated = false,
                                reason = AdaptiveReason.NO_LINK,
                                linkEpoch = linkEpoch,
                                stableAtElapsedMs = now + 50L,
                            ),
                            now + 50L,
                        )
                        state = lc.state
                        trace.add("LINK_LOST:${state.phase}")
                        val late = controller.reduce(
                            state,
                            AdaptiveEvent.TrialCompleted(trial.requestId, AdaptiveOutcome.VERIFIED, now + 80L),
                            now + 100L,
                        )
                        state = late.state
                        admitCount += late.effects.count { it is AdaptiveEffect.Admit }
                        if (late.activeVerified) activeVerifiedCount++
                        trace.add("LATE_VERIFIED:${state.phase}:admits=$admitCount")
                        break
                    }
                    if (cancelMidProbe) {
                        val stopTr = controller.reduce(state, AdaptiveEvent.StopOrManualStart, now + 50L)
                        state = stopTr.state
                        trace.add("STOP:${state.phase}")
                        val late = controller.reduce(
                            state,
                            AdaptiveEvent.TrialCompleted(trial.requestId, AdaptiveOutcome.VERIFIED, now + 80L),
                            now + 100L,
                        )
                        state = late.state
                        admitCount += late.effects.count { it is AdaptiveEffect.Admit }
                        if (late.activeVerified) activeVerifiedCount++
                        trace.add("LATE_VERIFIED:${state.phase}:admits=$admitCount")
                        break
                    }

                    now += 150L
                    val outcome = candidateOutcomes[trial.candidate.profileId] ?: AdaptiveOutcome.TRANSPORT
                    val trialTr = controller.reduce(
                        state,
                        AdaptiveEvent.TrialCompleted(trial.requestId, outcome, now),
                        now,
                    )
                    state = trialTr.state
                    trace.add("TRIAL_${trial.candidate.profileId}_$outcome:${state.phase}")

                    if (controlReq != null && state.phase == AdaptivePhase.SEARCH) {
                        now += 100L
                        val ctrlTr = controller.reduce(
                            state,
                            AdaptiveEvent.ControlProbeCompleted(controlReq, bothTransport(now - 40L, now, roundId++, linkEpoch)),
                            now,
                        )
                        state = ctrlTr.state
                        val admit = ctrlTr.effects.filterIsInstance<AdaptiveEffect.Admit>().firstOrNull()
                        if (admit != null) {
                            admitCount++
                            trace.add("ADMIT:${admit.candidate.profileId}")
                            now += 200L
                            val swTr = controller.reduce(
                                state,
                                AdaptiveEvent.SwitchResult(
                                    succeeded = true,
                                    tunAlive = true,
                                    cleanupConfirmed = true,
                                    newActiveProfileId = admit.candidate.profileId,
                                    newActiveKey = admit.candidate.key,
                                ),
                                now,
                            )
                            state = swTr.state
                            trace.add("SWITCH_OK:${state.phase}:${state.activeProfileId}")
                            now += 1_600L
                            val verTr = controller.reduce(
                                state,
                                AdaptiveEvent.MainRoundCompleted(successRound(now - 40L, now, roundId++, linkEpoch), admit.candidate.key),
                                now,
                            )
                            state = verTr.state
                            if (verTr.activeVerified) activeVerifiedCount++
                            trace.add("VERIFY:${state.phase}:activeVerified=${verTr.activeVerified}")
                        } else {
                            trace.add("CTRL_DONE:${state.phase}:${state.reason}")
                        }
                    }
                } else {
                    break
                }
            } else {
                break
            }
        }

        return AdaptiveRunSummary(
            trace = trace,
            admitCount = admitCount,
            activeVerifiedCount = activeVerifiedCount,
            finalPhase = state.phase,
            finalActiveProfileId = state.activeProfileId,
        )
    }

    // ------------------------------------------------------------------------
    // Block B: Server selection & 10-minute stability holdout table (160 scenarios)
    // ------------------------------------------------------------------------

    @Test
    fun blockB_serverSelectionAndTenMinuteStabilityHoldout() {
        val rng = Random(SEED)
        val scenarioCount = 160
        var scorerStable = 0
        var minPingStable = 0
        var nextCandScorerStable = 0
        var nextCandMinPingStable = 0
        var scorerLatencySum = 0L
        var minPingLatencySum = 0L
        var scorerViolations = 0
        var minPingViolations = 0
        var scorerWins = 0
        var minPingWins = 0
        var ties = 0

        for (s in 0 until scenarioCount) {
            val nowMs = BENCH_NOW_MS + s * 60_000L
            val scorer = ServerQualityScorer()
            val ctx = FailoverPingContext(
                networkType = PingNetworkType.WIFI,
                hy2ViaXray = true,
                nowMs = nowMs,
            )

            val allProfiles = mutableListOf<VpnProfile>()
            val dropOutcomeById = HashMap<String, Boolean>()

            // 8 candidate servers in target group g1 (VLESS/XRAY)
            for (i in 0 until 8) {
                val id = "s${s}_p$i"
                val archetype = when {
                    i < 3 -> 0 // fast but flaky
                    i < 6 -> 1 // moderate and stable
                    else -> 2  // medium reliability
                }
                val basePing = when (archetype) {
                    0 -> 25L + rng.nextInt(41)   // 25..65ms
                    1 -> 75L + rng.nextInt(66)   // 75..140ms
                    else -> 55L + rng.nextInt(56) // 55..110ms
                }
                val histSuccessProb = when (archetype) {
                    0 -> 0.50
                    1 -> 0.96
                    else -> 0.80
                }
                val dropProbNext10m = when (archetype) {
                    0 -> 0.55
                    1 -> 0.08
                    else -> 0.25
                }
                val jitterSpan = when (archetype) {
                    0 -> 140
                    1 -> 15
                    else -> 55
                }

                val p = syntheticVless(id, "n$i.example.invalid", "g1", order = i, latencyMs = basePing).copy(
                    pingStatus = PingStatus.REACHABLE,
                    pingMeasurement = PingMeasurement(
                        measuredAtMs = nowMs - (rng.nextInt(300) + 1) * 1_000L,
                        networkType = PingNetworkType.WIFI,
                        engine = PingEngine.XRAY,
                        hy2ViaXray = true,
                    ),
                )
                allProfiles.add(p)

                // Historical observations strictly BEFORE nowMs (algorithm cannot see future!)
                for (h in 10 downTo 1) {
                    val at = nowMs - h * 180_000L
                    val ok = rng.nextDouble() < histSuccessProb
                    if (ok) {
                        val sample = (basePing + rng.nextInt(jitterSpan)).coerceAtLeast(10L)
                        scorer.recordProbe(p, true, PingNetworkType.WIFI, PingEngine.XRAY, sample, at, connectDurationMs = 200L + rng.nextInt(400))
                    } else {
                        scorer.recordProbe(p, true, PingNetworkType.WIFI, PingEngine.XRAY, null, at)
                        if (rng.nextDouble() < 0.65) {
                            scorer.recordDrop(p, true, PingNetworkType.WIFI, PingEngine.XRAY, at + 5_000L)
                        }
                    }
                }
                // Hidden future 10-minute stability label (NOT visible to selector)
                dropOutcomeById[id] = rng.nextDouble() < dropProbNext10m
            }

            // 2 decoys in another group g2 with ultra-low ping (must never be chosen)
            for (d in 0 until 2) {
                allProfiles.add(
                    syntheticVless("s${s}_other$d", "other$d.example.invalid", "g2", order = 10 + d, latencyMs = 5L).copy(
                        pingStatus = PingStatus.REACHABLE,
                        pingMeasurement = PingMeasurement(nowMs - 1_000L, PingNetworkType.WIFI, PingEngine.XRAY, hy2ViaXray = true),
                    ),
                )
            }

            // 1 decoy Hysteria2 with mismatched engine flag (hy2ViaXray=false vs ctx=true)
            allProfiles.add(
                syntheticHy2("s${s}_hy2_wrong", "hy2wrong.example.invalid", "g1", order = 12, latencyMs = 3L).copy(
                    pingStatus = PingStatus.REACHABLE,
                    pingMeasurement = PingMeasurement(nowMs - 1_000L, PingNetworkType.WIFI, PingEngine.NATIVE_HY2, hy2ViaXray = false),
                ),
            )

            val groupScoped = FailoverSelector.inSelectedGroup(allProfiles, "s${s}_p0")

            val pickedScorer = checkNotNull(FailoverSelector.pickFastestReachable(groupScoped, ctx, qualityScorer = scorer))
            val pickedMinPing = checkNotNull(FailoverSelector.pickFastestReachable(groupScoped, ctx, qualityScorer = null))
            val nextScorer = checkNotNull(FailoverSelector.pickNextFailoverCandidate(groupScoped, emptySet(), ctx, qualityScorer = scorer))
            val nextMinPing = checkNotNull(FailoverSelector.pickNextFailoverCandidate(groupScoped, emptySet(), ctx, qualityScorer = null))

            if (pickedScorer.subscriptionId != "g1" || (pickedScorer.protocol == ProfileProtocol.HYSTERIA2 && pickedScorer.pingMeasurement?.hy2ViaXray != true)) {
                scorerViolations++
            }
            if (pickedMinPing.subscriptionId != "g1" || (pickedMinPing.protocol == ProfileProtocol.HYSTERIA2 && pickedMinPing.pingMeasurement?.hy2ViaXray != true)) {
                minPingViolations++
            }
            assertEquals("g1", nextScorer.subscriptionId)
            assertEquals("g1", nextMinPing.subscriptionId)

            val sOk = !(dropOutcomeById[pickedScorer.id] ?: true)
            val mOk = !(dropOutcomeById[pickedMinPing.id] ?: true)
            val nsOk = !(dropOutcomeById[nextScorer.id] ?: true)
            val nmOk = !(dropOutcomeById[nextMinPing.id] ?: true)

            if (sOk) scorerStable++
            if (mOk) minPingStable++
            if (nsOk) nextCandScorerStable++
            if (nmOk) nextCandMinPingStable++
            when {
                sOk && !mOk -> scorerWins++
                !sOk && mOk -> minPingWins++
                else -> ties++
            }
            scorerLatencySum += pickedScorer.latencyMs ?: 0L
            minPingLatencySum += pickedMinPing.latencyMs ?: 0L
        }

        assertEquals(0, scorerViolations)
        assertEquals(0, minPingViolations)

        val scorerPct = scorerStable * 100.0 / scenarioCount
        val minPingPct = minPingStable * 100.0 / scenarioCount
        val nextScorerPct = nextCandScorerStable * 100.0 / scenarioCount
        val nextMinPingPct = nextCandMinPingStable * 100.0 / scenarioCount
        val scorerAvgMs = scorerLatencySum.toDouble() / scenarioCount
        val minPingAvgMs = minPingLatencySum.toDouble() / scenarioCount

        log(
            "BLOCK_B scenarios=$scenarioCount " +
                "pickFastest_scorer_stable=$scorerStable/${scenarioCount} (${fmt(scorerPct)}%) avgMs=${fmt(scorerAvgMs)} violations=$scorerViolations | " +
                "pickFastest_minPing_stable=$minPingStable/${scenarioCount} (${fmt(minPingPct)}%) avgMs=${fmt(minPingAvgMs)} violations=$minPingViolations | " +
                "scorerWins=$scorerWins minPingWins=$minPingWins ties=$ties | " +
                "pickNext_scorer_stable=$nextCandScorerStable/${scenarioCount} (${fmt(nextScorerPct)}%) " +
                "pickNext_minPing_stable=$nextCandMinPingStable/${scenarioCount} (${fmt(nextMinPingPct)}%)"
        )
    }

    // ------------------------------------------------------------------------
    // Block C: Energy model (8 virtual hours + 30-min outage)
    // ------------------------------------------------------------------------

    @Test
    fun blockC_energyModelEightHoursAndOutage() {
        // Verify HevTrafficActivity really reports bidirectional under 2.5s adaptive polling.
        val activity = HevTrafficActivity()
        var evidence: HevActivityEvidence? = null
        for (i in 0L..6L) {
            evidence = activity.record(HevTrafficSample(i * 2_500L, 1L, 1L, TrafficCounters(i * 1_000L, i * 1_000L)))
        }
        assertTrue(checkNotNull(evidence).isBidirectional(15_000L, 1L, 1L))

        val normalInteractiveProbes = simulateProbeCount(EIGHT_HOURS_MS, BASE_PROBE_MS, MonitorPowerState.INTERACTIVE, bidirectional = false, adaptive = false)
        val adaptiveInteractiveProbes = simulateProbeCount(EIGHT_HOURS_MS, BASE_PROBE_MS, MonitorPowerState.INTERACTIVE, bidirectional = false, adaptive = true)
        val adaptiveInteractiveTrafficProbes = simulateProbeCount(EIGHT_HOURS_MS, BASE_PROBE_MS, MonitorPowerState.INTERACTIVE, bidirectional = true, adaptive = true)
        val normalScreenOffProbes = simulateProbeCount(EIGHT_HOURS_MS, BASE_PROBE_MS, MonitorPowerState.SCREEN_OFF, bidirectional = false, adaptive = false)
        val adaptiveScreenOffProbes = simulateProbeCount(EIGHT_HOURS_MS, BASE_PROBE_MS, MonitorPowerState.SCREEN_OFF, bidirectional = false, adaptive = true)
        val normalDozeProbes = simulateProbeCount(EIGHT_HOURS_MS, BASE_PROBE_MS, MonitorPowerState.DOZE, bidirectional = false, adaptive = false)
        val adaptiveDozeProbes = simulateProbeCount(EIGHT_HOURS_MS, BASE_PROBE_MS, MonitorPowerState.DOZE, bidirectional = false, adaptive = true)

        val hevInteractiveObs = EIGHT_HOURS_MS / statsPollIntervalMs(observing = true, interactive = true, dozing = false, adaptiveMonitorActive = false)
        val hevInteractiveObsAdaptive = EIGHT_HOURS_MS / statsPollIntervalMs(observing = true, interactive = true, dozing = false, adaptiveMonitorActive = true)
        val hevInteractiveNoObs = EIGHT_HOURS_MS / statsPollIntervalMs(observing = false, interactive = true, dozing = false, adaptiveMonitorActive = false)
        val hevInteractiveNoObsAdaptive = EIGHT_HOURS_MS / statsPollIntervalMs(observing = false, interactive = true, dozing = false, adaptiveMonitorActive = true)
        val hevScreenOff = EIGHT_HOURS_MS / statsPollIntervalMs(observing = false, interactive = false, dozing = false, adaptiveMonitorActive = false)
        val hevScreenOffAdaptive = EIGHT_HOURS_MS / statsPollIntervalMs(observing = false, interactive = false, dozing = false, adaptiveMonitorActive = true)
        val hevDoze = EIGHT_HOURS_MS / statsPollIntervalMs(observing = false, interactive = false, dozing = true, adaptiveMonitorActive = false)
        val hevDozeAdaptive = EIGHT_HOURS_MS / statsPollIntervalMs(observing = false, interactive = false, dozing = true, adaptiveMonitorActive = true)

        val outageInteractive = simulateOutageRetries(THIRTY_MINUTES_MS, BASE_PROBE_MS, MonitorPowerState.INTERACTIVE)
        val outageScreenOff = simulateOutageRetries(THIRTY_MINUTES_MS, BASE_PROBE_MS, MonitorPowerState.SCREEN_OFF)
        val outageDoze = simulateOutageRetries(THIRTY_MINUTES_MS, BASE_PROBE_MS, MonitorPowerState.DOZE)

        assertTrue(adaptiveScreenOffProbes < normalScreenOffProbes)
        assertTrue(adaptiveDozeProbes < adaptiveScreenOffProbes)
        assertTrue(adaptiveInteractiveTrafficProbes < adaptiveInteractiveProbes)
        assertTrue(outageDoze <= outageInteractive)

        log("BLOCK_C window=8h baseMs=$BASE_PROBE_MS INTERACTIVE_obs normal_probes=$normalInteractiveProbes adaptive_probes=$adaptiveInteractiveProbes hev_normal=$hevInteractiveObs hev_adaptive=$hevInteractiveObsAdaptive")
        log("BLOCK_C window=8h baseMs=$BASE_PROBE_MS INTERACTIVE_no_obs normal_probes=$normalInteractiveProbes adaptive_probes=$adaptiveInteractiveProbes hev_normal=$hevInteractiveNoObs hev_adaptive=$hevInteractiveNoObsAdaptive")
        log("BLOCK_C window=8h baseMs=$BASE_PROBE_MS INTERACTIVE_bidir_traffic adaptive_probes=$adaptiveInteractiveTrafficProbes hev_adaptive=$hevInteractiveNoObsAdaptive")
        log("BLOCK_C window=8h baseMs=$BASE_PROBE_MS SCREEN_OFF_idle normal_probes=$normalScreenOffProbes adaptive_probes=$adaptiveScreenOffProbes hev_normal=$hevScreenOff hev_adaptive=$hevScreenOffAdaptive")
        log("BLOCK_C window=8h baseMs=$BASE_PROBE_MS DOZE_idle normal_probes=$normalDozeProbes adaptive_probes=$adaptiveDozeProbes hev_normal=$hevDoze hev_adaptive=$hevDozeAdaptive")
        log("BLOCK_C outage=30m baseMs=$BASE_PROBE_MS retries_INTERACTIVE=$outageInteractive retries_SCREEN_OFF=$outageScreenOff retries_DOZE=$outageDoze")
    }

    private fun simulateProbeCount(
        windowMs: Long,
        baseMs: Long,
        power: MonitorPowerState,
        bidirectional: Boolean,
        adaptive: Boolean,
    ): Int {
        if (!adaptive) return (windowMs / baseMs).toInt()
        var now = 0L
        var lastVerifiedAt = 0L
        var probes = 0
        while (now < windowMs) {
            val delay = adaptiveProbeDelayMs(
                baseMs = baseMs,
                elapsedSinceVerifiedProbeMs = now - lastVerifiedAt,
                urgent = false,
                power = power,
                bidirectionalTraffic = bidirectional,
            )
            if (delay <= 0L) {
                probes++
                lastVerifiedAt = now
                val nextDelay = adaptiveProbeDelayMs(baseMs, 0L, false, power, bidirectional)
                now += maxOf(1_000L, nextDelay)
            } else {
                now += delay
            }
        }
        return probes
    }

    private fun simulateOutageRetries(
        windowMs: Long,
        baseMs: Long,
        power: MonitorPowerState,
    ): Int {
        var now = 0L
        var round = 1
        var retries = 0
        while (now < windowMs) {
            val wait = outageRetryBackoffMs(baseMs, round, power)
            if (now + wait > windowMs) break
            now += wait
            retries++
            round++
        }
        return retries
    }

    // ------------------------------------------------------------------------
    // Block D: Performance on large synthetic libraries (100..10_000)
    // ------------------------------------------------------------------------

    @Test
    fun blockD_largeLibraryPerformance() {
        val sizes = listOf(100, 500, 1_000, 5_000, 10_000)
        val ctx = FailoverPingContext(PingNetworkType.WIFI, hy2ViaXray = true, nowMs = BENCH_NOW_MS)

        for (size in sizes) {
            val profiles = generateSyntheticLibrary(size, SEED + size)

            val serColdMs = measureMs { LibraryJsonCodec.serializeProfiles(profiles).toString() }
            val jsonText = LibraryJsonCodec.serializeProfiles(profiles).toString()
            val serWarmMs = medianMs(3) { LibraryJsonCodec.serializeProfiles(profiles).toString() }

            val parseColdMs = measureMs { LibraryJsonCodec.parseProfiles(JSONArray(jsonText)) }
            val parseWarmMs = medianMs(3) { LibraryJsonCodec.parseProfiles(JSONArray(jsonText)) }

            val valNoCacheColdMs = measureMs { profiles.forEach { ProfileConfigValidator.validateProfile(it) } }
            val valIsUsableColdMs = measureMs { profiles.forEach { assertTrue(ProfileConfigValidator.isUsable(it)) } }
            val valIsUsableWarmMs = medianMs(3) { profiles.forEach { ProfileConfigValidator.isUsable(it) } }

            val ordColdMs = measureMs { FailoverSelector.orderedForFailover(profiles, pingContext = ctx) }
            val ordWarmMs = medianMs(3) { FailoverSelector.orderedForFailover(profiles, pingContext = ctx) }

            val fastColdMs = measureMs { FailoverSelector.pickFastestReachable(profiles, ctx) }
            val fastWarmMs = medianMs(3) { FailoverSelector.pickFastestReachable(profiles, ctx) }

            val nextColdMs = measureMs { FailoverSelector.pickNextFailoverCandidate(profiles, emptySet(), ctx) }
            val nextWarmMs = medianMs(3) { FailoverSelector.pickNextFailoverCandidate(profiles, emptySet(), ctx) }

            val lblColdMs = measureMs { profiles.forEach { protocolLabel(it.protocol, it.configJson) } }
            val lblWarmMs = medianMs(3) { profiles.forEach { protocolLabel(it.protocol, it.configJson) } }

            log(
                "BLOCK_D size=$size " +
                    "jsonSer_cold=${fmt(serColdMs)} jsonSer_med3=${fmt(serWarmMs)} " +
                    "jsonParse_cold=${fmt(parseColdMs)} jsonParse_med3=${fmt(parseWarmMs)} " +
                    "valNoCache=${fmt(valNoCacheColdMs)} valCache_cold=${fmt(valIsUsableColdMs)} valCache_med3=${fmt(valIsUsableWarmMs)} " +
                    "ordered_cold=${fmt(ordColdMs)} ordered_med3=${fmt(ordWarmMs)} " +
                    "fastest_cold=${fmt(fastColdMs)} fastest_med3=${fmt(fastWarmMs)} " +
                    "nextCand_cold=${fmt(nextColdMs)} nextCand_med3=${fmt(nextWarmMs)} " +
                    "protoLabel_cold=${fmt(lblColdMs)} protoLabel_med3=${fmt(lblWarmMs)} ms"
            )
        }
    }

    private fun generateSyntheticLibrary(count: Int, seed: Long): List<VpnProfile> {
        val rng = Random(seed)
        val result = ArrayList<VpnProfile>(count)
        for (i in 0 until count) {
            val groupId = "sub_${i % 10}"
            val latency = if (i % 7 == 0) null else 20L + rng.nextInt(400)
            val status = when {
                latency == null -> PingStatus.UNTESTED
                i % 19 == 0 -> PingStatus.INCONCLUSIVE
                else -> PingStatus.REACHABLE
            }
            val measuredAt = BENCH_NOW_MS - (rng.nextInt(1_500) + 1) * 1_000L
            val base = when (i % 5) {
                0 -> syntheticVless("p$i", "node-$i.example.invalid", groupId, i, latency)
                1 -> syntheticVmess("p$i", "node-$i.example.invalid", groupId, i, latency)
                2 -> syntheticTrojan("p$i", "node-$i.example.invalid", groupId, i, latency)
                3 -> syntheticSs("p$i", "node-$i.example.invalid", groupId, i, latency)
                else -> syntheticHy2("p$i", "node-$i.example.invalid", groupId, i, latency)
            }
            val hy2 = base.protocol == ProfileProtocol.HYSTERIA2
            result.add(
                base.copy(
                    pingStatus = status,
                    latencyMs = if (status == PingStatus.REACHABLE) latency else null,
                    pingMeasurement = if (status == PingStatus.UNTESTED) {
                        null
                    } else {
                        PingMeasurement(
                            measuredAtMs = measuredAt,
                            networkType = if (i % 3 == 0) PingNetworkType.CELLULAR else PingNetworkType.WIFI,
                            engine = if (hy2) PingEngine.XRAY else PingEngine.XRAY,
                            hy2ViaXray = if (hy2) true else null,
                        )
                    },
                    dedupKey = "syn_$i",
                ),
            )
        }
        return result
    }

    // ------------------------------------------------------------------------
    // Synthetic fixture helpers (no real domains, IPs, tokens or credentials)
    // ------------------------------------------------------------------------

    private fun parsedVless(
        id: String,
        host: String,
        groupId: String,
        order: Int,
        latencyMs: Long?,
        uuid: String,
    ): VpnProfile {
        val uri = "vless://$uuid@$host:443?encryption=none&security=tls&sni=$host&type=tcp#$id"
        return SubscriptionParser.parse(uri).single().copy(
            id = id,
            subscriptionId = groupId,
            originalOrder = order,
            latencyMs = latencyMs,
        )
    }

    private fun VpnProfile.withFreshWifiPing(): VpnProfile = copy(
        pingStatus = PingStatus.REACHABLE,
        pingMeasurement = PingMeasurement(
            measuredAtMs = BENCH_NOW_MS - 5_000L,
            networkType = PingNetworkType.WIFI,
            engine = PingEngine.XRAY,
            hy2ViaXray = true,
        ),
    )

    private fun syntheticVless(
        id: String,
        host: String,
        groupId: String,
        order: Int,
        latencyMs: Long?,
        uuid: String = "00000000-0000-0000-0000-000000000000",
    ): VpnProfile {
        val json = """{"outbounds":[{"protocol":"vless","settings":{"vnext":[{"address":"$host","port":443,"users":[{"id":"$uuid","encryption":"none"}]}]},"streamSettings":{"network":"tcp","security":"tls","tlsSettings":{"serverName":"$host"}}}]}"""
        return VpnProfile(
            id = id,
            name = "Synthetic VLESS $id",
            protocol = ProfileProtocol.VLESS,
            address = host,
            port = 443,
            rawUri = "vless://$uuid@$host:443?encryption=none&security=tls&sni=$host#$id",
            configJson = json,
            latencyMs = latencyMs,
            subscriptionId = groupId,
            originalOrder = order,
            dedupKey = "vless_$id",
        )
    }

    private fun syntheticVmess(id: String, host: String, groupId: String, order: Int, latencyMs: Long?): VpnProfile {
        val json = """{"outbounds":[{"protocol":"vmess","settings":{"vnext":[{"address":"$host","port":443,"users":[{"id":"00000000-0000-0000-0000-000000000000","security":"auto"}]}]},"streamSettings":{"network":"ws","security":"tls","tlsSettings":{"serverName":"$host"}}}]}"""
        return VpnProfile(
            id = id,
            name = "Synthetic VMess $id",
            protocol = ProfileProtocol.VMESS,
            address = host,
            port = 443,
            rawUri = "",
            configJson = json,
            latencyMs = latencyMs,
            subscriptionId = groupId,
            originalOrder = order,
            dedupKey = "vmess_$id",
        )
    }

    private fun syntheticTrojan(id: String, host: String, groupId: String, order: Int, latencyMs: Long?): VpnProfile {
        val json = """{"outbounds":[{"protocol":"trojan","settings":{"servers":[{"address":"$host","port":443,"password":"synthetic-$id"}]},"streamSettings":{"network":"tcp","security":"tls","tlsSettings":{"serverName":"$host"}}}]}"""
        return VpnProfile(
            id = id,
            name = "Synthetic Trojan $id",
            protocol = ProfileProtocol.TROJAN,
            address = host,
            port = 443,
            rawUri = "",
            configJson = json,
            latencyMs = latencyMs,
            subscriptionId = groupId,
            originalOrder = order,
            dedupKey = "trojan_$id",
        )
    }

    private fun syntheticSs(id: String, host: String, groupId: String, order: Int, latencyMs: Long?): VpnProfile {
        val json = """{"outbounds":[{"protocol":"shadowsocks","settings":{"servers":[{"address":"$host","port":8388,"method":"aes-128-gcm","password":"synthetic-$id"}]},"streamSettings":{"network":"tcp"}}]}"""
        return VpnProfile(
            id = id,
            name = "Synthetic SS $id",
            protocol = ProfileProtocol.SHADOWSOCKS,
            address = host,
            port = 8388,
            rawUri = "",
            configJson = json,
            latencyMs = latencyMs,
            subscriptionId = groupId,
            originalOrder = order,
            dedupKey = "ss_$id",
        )
    }

    private fun syntheticHy2(id: String, host: String, groupId: String, order: Int, latencyMs: Long?): VpnProfile {
        val json = """{"server":"$host:443","auth":"synthetic-$id","tls":{"sni":"$host"}}"""
        return VpnProfile(
            id = id,
            name = "Synthetic Hy2 $id",
            protocol = ProfileProtocol.HYSTERIA2,
            address = host,
            port = 443,
            rawUri = "hysteria2://synthetic-$id@$host:443?sni=$host#$id",
            configJson = json,
            latencyMs = latencyMs,
            subscriptionId = groupId,
            originalOrder = order,
            dedupKey = "hy2_$id",
        )
    }

    private fun bothTransport(startedMs: Long, finishedMs: Long, roundId: Long, revision: Long = 1L) = RoundEvidence(
        roundId = roundId,
        operationId = 1L,
        revision = revision,
        primary = ProbeAttemptOutcome(ProbeDestination.PRIMARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, false, false, 45L),
        secondary = ProbeAttemptOutcome(ProbeDestination.SECONDARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, false, false, 45L),
        startedElapsedMs = startedMs,
        finishedElapsedMs = finishedMs,
        probe = ActiveProbe(ProbeStage.CONNECT, Result.failure(IOException("synthetic transport drop"))),
        cancelled = false,
    )

    private fun successRound(startedMs: Long, finishedMs: Long, roundId: Long, revision: Long = 1L) = RoundEvidence(
        roundId = roundId,
        operationId = 1L,
        revision = revision,
        primary = ProbeAttemptOutcome(ProbeDestination.PRIMARY, ProbeVerdict.SUCCESS, ProbeStage.HTTP, false, false, 40L),
        secondary = null,
        startedElapsedMs = startedMs,
        finishedElapsedMs = finishedMs,
        probe = ActiveProbe(ProbeStage.HTTP, Result.success(40L)),
        cancelled = false,
    )

    private inline fun measureMs(block: () -> Unit): Double {
        val start = System.nanoTime()
        block()
        return (System.nanoTime() - start) / 1_000_000.0
    }

    private inline fun medianMs(repeats: Int, block: () -> Unit): Double {
        val samples = DoubleArray(repeats) { measureMs(block) }
        samples.sort()
        return samples[repeats / 2]
    }

    private fun fmt(v: Double): String = String.format(Locale.US, "%.2f", v)

    private fun log(msg: String) {
        println("$TAG $msg")
    }
}
