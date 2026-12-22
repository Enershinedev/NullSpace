package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.BuildConfig
import com.mirage.vpn.core.ActiveProbe
import com.mirage.vpn.core.ProbeAttemptOutcome
import com.mirage.vpn.core.ProbeDestination
import com.mirage.vpn.core.ProbeStage
import com.mirage.vpn.core.ProbeVerdict
import com.mirage.vpn.data.AdaptiveFeatures
import com.mirage.vpn.data.AdaptiveOutcome
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.LogSanitizer
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.parser.SubscriptionParser
import com.mirage.vpn.parser.SubscriptionRoute
import com.mirage.vpn.vpn.FailoverPingContext
import com.mirage.vpn.vpn.FailoverSelector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Card 12 JVM acceptance suite (spec section 14.1–14.2):
 * - Compares legacy OFF behavior (matching 0.4.0) vs BASE (1 slot) on identical library.
 * - Verifies 30 pairs of third-entry recovery (A & B down, C alive) and 30 pairs of transient/non-transport faults.
 * - Verifies release gates (BASE stays DEBUG-only until field P passes, maxProbeSlots = 1, automaticNativeHy2Enabled = false).
 * - Verifies held-TUN subscription route protection and zero synthetic secret leaks.
 */
class AdaptiveAcceptanceUnitTest {

    private fun vlessProfile(id: String, host: String, uuidSuffix: String, groupId: String = "g1"): VpnProfile {
        val uuid = "11111111-1111-1111-1111-$uuidSuffix"
        return SubscriptionParser.parse(
            "vless://$uuid@$host:443?encryption=none&security=tls&sni=$host&type=tcp#$id",
        ).single().copy(id = id, subscriptionId = groupId)
    }

    private fun bothTransport(roundId: Long, nowMs: Long): RoundEvidence = RoundEvidence(
        roundId = roundId,
        operationId = 1L,
        revision = 1L,
        primary = ProbeAttemptOutcome(ProbeDestination.PRIMARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, true, false, 120L),
        secondary = ProbeAttemptOutcome(ProbeDestination.SECONDARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, true, false, 120L),
        startedElapsedMs = nowMs - 200L,
        finishedElapsedMs = nowMs,
        probe = ActiveProbe.failure(ProbeStage.CONNECT, RuntimeException("transport")),
        cancelled = false,
    )

    private fun successRound(roundId: Long, nowMs: Long): RoundEvidence = RoundEvidence(
        roundId = roundId,
        operationId = 1L,
        revision = 1L,
        primary = ProbeAttemptOutcome(ProbeDestination.PRIMARY, ProbeVerdict.SUCCESS, ProbeStage.HTTP, false, false, 50L),
        secondary = null,
        startedElapsedMs = nowMs - 80L,
        finishedElapsedMs = nowMs,
        probe = ActiveProbe.success(50L),
        cancelled = false,
    )

    private fun targetRound(roundId: Long, nowMs: Long): RoundEvidence = RoundEvidence(
        roundId = roundId,
        operationId = 1L,
        revision = 1L,
        primary = ProbeAttemptOutcome(ProbeDestination.PRIMARY, ProbeVerdict.TARGET, ProbeStage.HTTP, false, false, 60L),
        secondary = ProbeAttemptOutcome(ProbeDestination.SECONDARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, false, false, 60L),
        startedElapsedMs = nowMs - 100L,
        finishedElapsedMs = nowMs,
        probe = ActiveProbe.failure(ProbeStage.HTTP, RuntimeException("target")),
        cancelled = false,
    )

    @Test
    fun acceptanceGatesKeepBaseInDebugAndSecondSlotDisabledUntilStandAndFieldVerified() {
        assertEquals(BuildConfig.DEBUG, AdaptiveFeatures.enabled)
        assertEquals(1, AdaptiveFeatures.maxProbeSlots)
        assertEquals(setOf(StrategyId.BASE), AdaptiveFeatures.allowedStrategies)
        assertTrue(AdaptiveFeatures.approvedExperiments.isEmpty())
        assertFalse(AdaptiveFeatures.automaticNativeHy2Enabled)
        assertFalse(AppSettings().adaptiveRecovery)
    }

    @Test
    fun offModeMatchesLegacyZeroAdaptiveActivity() {
        val pA = vlessProfile("pA", "a.example", "000000000001")
        val pB = vlessProfile("pB", "b.example", "000000000002")
        val pC = vlessProfile("pC", "c.example", "000000000003")
        val group = SubscriptionGroup("g1", "Main")
        val settings = AppSettings(adaptiveRecovery = false, autoFailoverEnabled = true)

        val controller = AdaptiveController(
            planWave = { _, _ -> error("OFF mode must never invoke planner") },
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
                adaptiveAllowed = false,
                linkUsable = true,
                linkValidated = true,
                linkEpoch = 1L,
                linkStableAtElapsedMs = 0L,
            ),
            10_000L,
        ).state
        assertEquals(AdaptivePhase.OFF, start.phase)

        val afterFail = controller.reduce(
            start,
            AdaptiveEvent.MainRoundCompleted(bothTransport(1L, 12_000L), start.activeKey!!),
            12_000L,
        )
        assertEquals(AdaptivePhase.OFF, afterFail.state.phase)
        assertTrue(afterFail.effects.isEmpty())

        // Legacy FailoverSelector order stays identical to 0.4.0 (picks B first blindly).
        val legacyNext = FailoverSelector.pickNextFailoverCandidate(
            profiles = listOf(pA, pB, pC),
            excludeIds = setOf(pA.id),
            pingContext = FailoverPingContext(PingNetworkType.CELLULAR, settings.hy2ViaXray),
        )
        assertEquals(pB.id, legacyNext?.id)
    }

    @Test
    fun thirtyPairedThirdEntryRecoveryTrialsCompareLegacyVsBaseSingleSlot() {
        val pA = vlessProfile("pA", "a.example", "000000000001")
        val pB = vlessProfile("pB", "b.example", "000000000002")
        val pC = vlessProfile("pC", "c.example", "000000000003")
        val group = SubscriptionGroup("g1", "Main")
        val settings = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = true)
        val activeKey = AdaptiveRuntime.buildActiveCandidateKey(pA, settings)

        var baseRecoveries = 0
        var baseSwitchesTotal = 0
        var legacySingleShotRecoveries = 0
        val baseLatenciesMs = LongArray(30)

        for (pair in 0 until 30) {
            // Legacy (0.4.0 / OFF): allows 1 automatic switch per outage -> picks B blindly -> fails because B is down.
            val legacyPick = FailoverSelector.pickNextFailoverCandidate(
                profiles = listOf(pA, pB, pC),
                excludeIds = setOf(pA.id),
                pingContext = FailoverPingContext(PingNetworkType.CELLULAR, settings.hy2ViaXray),
            )
            if (legacyPick?.id == pC.id) legacySingleShotRecoveries++

            // BASE (1 slot): rejects B in temp probe without stopping A, then finds C and admits exactly 1 switch.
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
                            maxWaveSize = 1,
                        ),
                        state.ledger,
                    )
                },
                jitter = { 0.0 },
            )
            val tConfirm = 20_000L
            var state = controller.reduce(
                AdaptiveState(),
                AdaptiveEvent.StartSession(
                    sessionEpoch = 1L,
                    ownerEpoch = 1L,
                    rootProfileId = pA.id,
                    rootGroupId = group.id,
                    activeProfileId = pA.id,
                    activeKey = activeKey,
                    adaptiveAllowed = true,
                    linkUsable = true,
                    linkValidated = false, // Also verifies unvalidated network support.
                    linkEpoch = 1L,
                    linkStableAtElapsedMs = 0L,
                ),
                10_000L,
            ).state

            // Confirmed double failure on A.
            state = controller.reduce(state, AdaptiveEvent.MainRoundCompleted(bothTransport(1L, tConfirm - 3_500L), activeKey), tConfirm - 3_500L).state
            var tr = controller.reduce(state, AdaptiveEvent.MainRoundCompleted(bothTransport(2L, tConfirm), activeKey), tConfirm)
            state = tr.state

            // Wave 1: probes B (fails TRANSPORT in 600ms) -> A is NOT stopped.
            val bLaunch = tr.effects.filterIsInstance<AdaptiveEffect.LaunchTrial>().single()
            assertEquals(pB.id, bLaunch.candidate.profileId)
            val ctrl1 = state.controlProbeRequestId!!
            state = controller.reduce(state, AdaptiveEvent.ControlProbeCompleted(ctrl1, bothTransport(ctrl1, tConfirm + 300L)), tConfirm + 300L).state
            tr = controller.reduce(state, AdaptiveEvent.TrialCompleted(bLaunch.requestId, AdaptiveOutcome.TRANSPORT, tConfirm + 600L), tConfirm + 600L)
            state = tr.state
            assertTrue(tr.effects.none { it is AdaptiveEffect.Admit })
            assertEquals(AdaptivePhase.BACKOFF, state.phase)

            // After backoff (5s) -> confirm pair (3s) -> Wave 2 picks C -> VERIFIED -> exactly 1 Admit!
            val tWake = state.nextRetryAtElapsedMs
            state = controller.reduce(state, AdaptiveEvent.TimerWake, tWake).state
            state = controller.reduce(state, AdaptiveEvent.MainRoundCompleted(bothTransport(3L, tWake), activeKey), tWake).state
            val tWave2 = tWake + AdaptiveController.CONFIRM_MIN_DELAY_MS + 300L
            tr = controller.reduce(state, AdaptiveEvent.MainRoundCompleted(bothTransport(4L, tWave2), activeKey), tWave2)
            state = tr.state
            val cLaunch = tr.effects.filterIsInstance<AdaptiveEffect.LaunchTrial>().single()
            assertEquals(pC.id, cLaunch.candidate.profileId)
            val ctrl2 = state.controlProbeRequestId!!
            state = controller.reduce(state, AdaptiveEvent.ControlProbeCompleted(ctrl2, bothTransport(ctrl2, tWave2 + 250L)), tWave2 + 250L).state
            val cRtt = 110L + (pair % 5) * 10L
            val tAdmit = tWave2 + 250L + cRtt
            tr = controller.reduce(state, AdaptiveEvent.TrialCompleted(cLaunch.requestId, AdaptiveOutcome.VERIFIED, tAdmit), tAdmit)
            val admits = tr.effects.filterIsInstance<AdaptiveEffect.Admit>()
            assertEquals(1, admits.size)
            assertEquals(pC.id, admits.single().candidate.profileId)
            baseRecoveries++
            baseSwitchesTotal += admits.size
            baseLatenciesMs[pair] = (tAdmit + 900L) - tConfirm
        }

        assertEquals(0, legacySingleShotRecoveries)
        assertEquals(30, baseRecoveries)
        assertEquals(30, baseSwitchesTotal)
        assertTrue(baseLatenciesMs.max() < 15_000L)
    }

    @Test
    fun thirtyTransientAndNonTransportFaultPairsProduceZeroFalseSwitches() {
        val pA = vlessProfile("pA", "a.example", "000000000001")
        val pB = vlessProfile("pB", "b.example", "000000000002")
        val group = SubscriptionGroup("g1", "Main")
        val settings = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = true)
        val activeKey = AdaptiveRuntime.buildActiveCandidateKey(pA, settings)

        var falseSwitches = 0
        for (i in 0 until 30) {
            val controller = AdaptiveController(
                planWave = { state, ts ->
                    CandidatePlanner.nextWave(
                        PlannerInput(
                            profiles = listOf(pA, pB),
                            groups = listOf(group),
                            settings = settings,
                            rootProfileId = pA.id,
                            rootGroupId = group.id,
                            activeProfileId = pA.id,
                            pingContext = FailoverPingContext(PingNetworkType.CELLULAR, settings.hy2ViaXray),
                            nowEpochSec = 1000L,
                            nowElapsedMs = ts,
                            maxWaveSize = 1,
                        ),
                        state.ledger,
                    )
                },
            )
            var state = controller.reduce(
                AdaptiveState(),
                AdaptiveEvent.StartSession(
                    sessionEpoch = 1L,
                    ownerEpoch = 1L,
                    rootProfileId = pA.id,
                    rootGroupId = group.id,
                    activeProfileId = pA.id,
                    activeKey = activeKey,
                    adaptiveAllowed = true,
                    linkUsable = true,
                    linkValidated = true,
                    linkEpoch = 1L,
                    linkStableAtElapsedMs = 0L,
                ),
                10_000L,
            ).state

            val tr = when (i % 3) {
                0 -> {
                    // Transient single failure followed by 204 recovery.
                    state = controller.reduce(state, AdaptiveEvent.MainRoundCompleted(bothTransport(1L, 12_000L), activeKey), 12_000L).state
                    controller.reduce(state, AdaptiveEvent.MainRoundCompleted(successRound(2L, 15_500L), activeKey), 15_500L)
                }
                1 -> {
                    // TARGET fault (e.g., 403/302 or cert mismatch on one target).
                    state = controller.reduce(state, AdaptiveEvent.MainRoundCompleted(bothTransport(1L, 12_000L), activeKey), 12_000L).state
                    controller.reduce(state, AdaptiveEvent.MainRoundCompleted(targetRound(2L, 15_500L), activeKey), 15_500L)
                }
                else -> {
                    // Control probe succeeds after double failure (primary recovered).
                    state = controller.reduce(state, AdaptiveEvent.MainRoundCompleted(bothTransport(1L, 12_000L), activeKey), 12_000L).state
                    val searchTr = controller.reduce(state, AdaptiveEvent.MainRoundCompleted(bothTransport(2L, 15_500L), activeKey), 15_500L)
                    val ctrl = searchTr.state.controlProbeRequestId!!
                    controller.reduce(searchTr.state, AdaptiveEvent.ControlProbeCompleted(ctrl, successRound(ctrl, 15_800L)), 15_800L)
                }
            }
            if (tr.effects.any { it is AdaptiveEffect.Admit || it is AdaptiveEffect.WouldSwitch }) {
                falseSwitches++
            }
        }
        assertEquals(0, falseSwitches)
    }

    @Test
    fun heldTunBlocksDirectSubscriptionTrafficAndLoggerRedactsSyntheticSecrets() {
        var directCalled = false
        val snapshot = com.mirage.vpn.data.VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            socksPort = 0,
            servicePid = 42,
            trafficHeld = true,
        )
        val result = runCatching {
            SubscriptionRoute().fetch(
                snapshot = snapshot,
                livePid = 42,
                auth = null,
                startPending = false,
                direct = {
                    directCalled = true
                    "direct"
                },
                viaTunnel = { "tunnel" },
            )
        }
        assertTrue(result.isFailure)
        assertFalse(directCalled)

        val secretUrl = "vless://secret-uuid-marker@secret.node.example:443?sni=secret-sni.example#SecretName"
        val hash64 = "a".repeat(64)
        val sanitized = LogSanitizer.redact("Failed url=$secretUrl hash=$hash64 pass=mySecretPass")
        assertFalse(sanitized.contains("secret-uuid-marker"))
        assertFalse(sanitized.contains("secret.node.example"))
        assertFalse(sanitized.contains(hash64))
    }
}
