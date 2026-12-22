package com.mirage.vpn.adaptive

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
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
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.parser.SubscriptionParser
import com.mirage.vpn.vpn.PhysicalLink
import com.mirage.vpn.vpn.RecoveryCoordinator
import com.mirage.vpn.vpn.TunOwner
import com.mirage.vpn.vpn.TunPolicy
import com.mirage.vpn.vpn.TunnelCommands
import com.mirage.vpn.vpn.adaptive.AdaptiveAdoptResult
import com.mirage.vpn.vpn.adaptive.AdaptiveCommitCheckInput
import com.mirage.vpn.vpn.adaptive.AdaptiveDecision
import com.mirage.vpn.vpn.adaptive.AdaptiveEnvironmentSnapshot
import com.mirage.vpn.vpn.adaptive.AdaptiveLinkEligibility
import com.mirage.vpn.vpn.adaptive.AdaptiveLinkSnapshot
import com.mirage.vpn.vpn.adaptive.AdaptiveNetworkCheckInput
import com.mirage.vpn.vpn.adaptive.AdaptivePreAdoptInput
import com.mirage.vpn.vpn.adaptive.AdaptivePreAdoptResult
import com.mirage.vpn.vpn.adaptive.AdaptiveRuntime
import com.mirage.vpn.vpn.adaptive.AdaptiveRuntimeFeatures
import com.mirage.vpn.vpn.adaptive.AdaptiveSession
import com.mirage.vpn.vpn.adaptive.AttemptToken
import com.mirage.vpn.vpn.adaptive.CandidateProbePool
import com.mirage.vpn.vpn.adaptive.CoordinatorIdentity
import com.mirage.vpn.vpn.adaptive.PlannedCandidate
import com.mirage.vpn.vpn.adaptive.ProbeDoneResponse
import com.mirage.vpn.vpn.adaptive.ProbeProtocol
import com.mirage.vpn.vpn.adaptive.ProbeRunRequest
import com.mirage.vpn.vpn.adaptive.ProbeSlotBackend
import com.mirage.vpn.vpn.adaptive.RoundEvidence
import com.mirage.vpn.vpn.adaptive.TrialExecutionResult
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable

/**
 * Model-level instrumented tests for adaptive switch admission and VERIFY handoff.
 * Uses a stub [Closeable] handle for [TunOwner] and a scripted [ProbeSlotBackend];
 * does NOT prove real Android TUN ParcelFileDescriptor continuity or real SOCKS/HEV traffic
 * (see [RealTunStandTest] for the gated real-TUN stand scenario).
 */
class AdaptiveSwitchTest {

    private fun vlessProfile(id: String, host: String): VpnProfile {
        val uri = "vless://11111111-1111-1111-1111-111111111111@$host:443?encryption=none&security=tls&type=tcp&sni=$host#$id"
        return SubscriptionParser.parse(uri).single().copy(
            id = id,
            subscriptionId = "g1",
        )
    }

    @Test
    fun modelSwitchSession_reusesCloseableTunStubAndEntersVerify() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        IsolatedStorageFixture.requireIsolated(context)
        assertEquals(com.mirage.vpn.BuildConfig.DEBUG, AdaptiveRuntimeFeatures.enabled)
        assertFalse(AdaptiveRuntimeFeatures.automaticNativeHy2Enabled)

        AdaptiveRuntimeFeatures.setTestSwitchForTest(true)
        try {
            assertFalse(AdaptiveRuntimeFeatures.isDryRunSwitch)
            val admission = ProbeAdmission.forContext(context)
            val backend = object : ProbeSlotBackend {
                override suspend fun executeXray(request: ProbeRunRequest): ProbeDoneResponse = ProbeDoneResponse(
                    requestId = request.requestId,
                    outcome = AdaptiveOutcome.VERIFIED,
                    actualEngine = EngineKind.XRAY,
                    elapsedBucket = 40,
                    finishedElapsedMs = SystemClock.elapsedRealtime(),
                )

                override fun hasUnconfirmedCleanup(): Boolean = false
                override fun close() = Unit
            }
            val pool = CandidateProbePool(admission = admission, xrayBackend = backend)
            val commands = TunnelCommands(this)
            try {
                commands.submit(startId = 1) {}
                val profileA = vlessProfile("A", "node-a.example.org")
                val profileB = vlessProfile("B", "node-b.example.org")
                val group = SubscriptionGroup(id = "g1", name = "Main")
                val settings = AppSettings(selectedProfileId = "A", adaptiveRecovery = true, autoFailoverEnabled = true)
                val activeKeyA = AdaptiveRuntime.buildActiveCandidateKey(profileA, settings)

                val tunPolicy = TunPolicy.resolve(context, settings)
                val tunOwner = TunOwner<Closeable>()
                val tunFd = tunOwner.acquire(tunPolicy, { true }) { Closeable {} }

                var now = SystemClock.elapsedRealtime()
                val recovery = RecoveryCoordinator { now }
                recovery.update(PhysicalLink("cell-1", "CELLULAR", validated = false))
                val ticket = recovery.take()

                val linkSnap = AdaptiveLinkSnapshot(
                    registrationEpoch = 1L,
                    linkEpoch = 1L,
                    networkHandle = 100L,
                    changedAtElapsedMs = now - 2_000L,
                )
                val linkElig = AdaptiveLinkEligibility.Eligible(
                    validated = false,
                    reason = AdaptiveReason.UNVALIDATED,
                    networkHandle = 100L,
                    pingNetworkType = PingNetworkType.CELLULAR,
                    weakNetworkHint = true,
                )

                val session = AdaptiveSession()
                session.startManualSession(
                    rootProfileId = profileA.id,
                    rootGroupId = group.id,
                    activeProfileId = profileA.id,
                    activeKey = activeKeyA,
                    settings = settings,
                    linkUsable = true,
                    linkValidated = false,
                    linkEpoch = 1L,
                    linkStableAtElapsedMs = now - 2_000L,
                    nowElapsedMs = now,
                )

                var admittedDecision: AdaptiveDecision? = null
                val runtime = AdaptiveRuntime(
                    session = session,
                    sessionEpoch = session.sessionEpoch,
                    ownerEpoch = session.ownerEpoch,
                    scope = this,
                    onWake = {},
                    readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, profileB), settings, "s1") },
                    runControlProbe = { reqId ->
                        val t = SystemClock.elapsedRealtime()
                        RoundEvidence(
                            roundId = reqId,
                            operationId = 1L,
                            revision = ticket.revision,
                            primary = ProbeAttemptOutcome(ProbeDestination.PRIMARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, false, false, 15L),
                            secondary = ProbeAttemptOutcome(ProbeDestination.SECONDARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, false, false, 15L),
                            startedElapsedMs = t - 15L,
                            finishedElapsedMs = t,
                            probe = ActiveProbe.failure(ProbeStage.CONNECT, RuntimeException("transport")),
                            cancelled = false,
                        )
                    },
                    runTrial = { candidate, trialProfile, _, reqId ->
                        val done = pool.runSingleXrayProbe(
                            ProbeRunRequest(
                                requestId = reqId,
                                profileId = trialProfile.id,
                                strategyId = candidate.key.strategyId,
                                expectedConfigDigest = "d",
                                settingsDigest = "s",
                                nonce = "n",
                                networkHandle = 100L,
                                expiresElapsedMs = SystemClock.elapsedRealtime() + ProbeProtocol.TOTAL_PROBE_TIMEOUT_MS,
                            ),
                        )
                        TrialExecutionResult(done.outcome, done.finishedElapsedMs)
                    },
                    onPublish = {},
                    onAdmitSwitch = { candidate: PlannedCandidate, reqId: Long, finMs: Long ->
                        val policySnap = session.policy!!
                        admittedDecision = AdaptiveDecision(
                            token = AttemptToken(
                                sessionEpoch = session.sessionEpoch,
                                ownerEpoch = session.ownerEpoch,
                                opId = 1L,
                                registrationEpoch = linkSnap.registrationEpoch,
                                linkEpoch = linkSnap.linkEpoch,
                                coordinatorIdentity = CoordinatorIdentity(recovery),
                                ticketRevision = ticket.revision,
                                bridgeGeneration = 1L,
                                settingsDigest = policySnap.effectiveSettingsDigest,
                                sourceFingerprint = AdaptiveHmac.profileFingerprint(profileA),
                                selectedAtPlan = settings.selectedProfileId,
                                candidateKey = candidate.key,
                                requestId = reqId,
                            ),
                            candidate = candidate,
                            trialFinishedElapsedMs = finMs,
                            rootProfileId = profileA.id,
                            rootGroupId = group.id,
                            activeProfileId = profileA.id,
                            expectedPolicy = policySnap,
                            expectedNetworkHandle = 100L,
                            coordinator = recovery,
                            ticket = ticket,
                            acceptedCommandId = 1L,
                            wasValidated = false,
                        )
                    },
                    nowElapsedMs = { now },
                    dryRunSwitch = AdaptiveRuntimeFeatures.isDryRunSwitch,
                )

                runtime.syncEnvironment(
                    AdaptiveEnvironmentSnapshot(
                        settings = settings,
                        linkEligibility = linkElig,
                        linkSnapshot = linkSnap,
                        dozing = false,
                        screenOffOrPowerSave = false,
                        libraryStamp = "s1",
                    ),
                    now,
                )

                val r1 = RoundEvidence(
                    roundId = 1L,
                    operationId = 1L,
                    revision = ticket.revision,
                    primary = ProbeAttemptOutcome(ProbeDestination.PRIMARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, false, false, 15L),
                    secondary = ProbeAttemptOutcome(ProbeDestination.SECONDARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, false, false, 15L),
                    startedElapsedMs = now - 15L,
                    finishedElapsedMs = now,
                    probe = ActiveProbe.failure(ProbeStage.CONNECT, RuntimeException("transport")),
                    cancelled = false,
                )
                runtime.onMainRoundCompleted(r1, activeKeyA, now)
                now += 3_100L
                val r2 = r1.copy(roundId = 2L, startedElapsedMs = now - 15L, finishedElapsedMs = now)
                runtime.onMainRoundCompleted(r2, activeKeyA, now)

                repeat(20) {
                    delay(20L)
                    now = SystemClock.elapsedRealtime()
                    runtime.drainEvents(now)
                    if (admittedDecision != null) return@repeat
                }

                val decision = requireNotNull(admittedDecision) { "Expected AdaptiveDecision for B" }
                assertEquals("B", decision.candidate.profileId)

                val preAdopt = decision.validateBeforeNetworkLock(
                    AdaptivePreAdoptInput(
                        allProbeSlotsClean = pool.isAllSlotsClean(),
                        pendingStopId = null,
                        lastStartId = 1L,
                        library = AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, profileB), settings, "s1"),
                        recheckedLibraryStamp = "s1",
                        resolvedTunPolicy = tunPolicy,
                        tunMatchesCurrent = tunOwner.matchesCurrent(tunPolicy) { true },
                        runtimeRunningWithSocks = true,
                        liveLinkEligibility = linkElig,
                        nowElapsedMs = now,
                        nowEpochSec = System.currentTimeMillis() / 1000L,
                        nativeHy2Allowed = false,
                    ),
                )
                assertTrue("Expected valid pre-adopt: $preAdopt", preAdopt is AdaptivePreAdoptResult.Valid)

                val adopt = decision.commitIfCurrentLocked(
                    commands = commands,
                    expected = 1L,
                    operation = Job(),
                    onAccepted = {},
                    networkInput = AdaptiveNetworkCheckInput(linkSnap, 100L, recovery, 1L),
                    commitInput = AdaptiveCommitCheckInput(true, "A", session, now),
                )
                assertTrue("Expected Adopted: $adopt", adopt is AdaptiveAdoptResult.Adopted)
                // Model-level check: TunOwner keeps the same stub Closeable handle (not a real OS TUN fd).
                assertSame(tunFd, tunOwner.acquire(tunPolicy, { true }) { error("TUN stub reopened") })

                // This step only enters VERIFY; main 204 confirmation is NOT achieved yet.
                val verify = session.markSwitchSucceeded(session.sessionEpoch, "B", decision.candidate.key, now)
                assertEquals(AdaptivePhase.VERIFY, verify?.phase)
                runtime.closeOwner()

                // Continue through real main-probe handling in a fresh runtime for the new operation.
                val verifyOwnerEpoch = session.transferOwnership()
                val timingEvents = mutableListOf<String>()
                val verifyRuntime = AdaptiveRuntime(
                    session = session,
                    sessionEpoch = session.sessionEpoch,
                    ownerEpoch = verifyOwnerEpoch,
                    scope = this,
                    onWake = {},
                    readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, profileB), settings, "s1") },
                    runControlProbe = { error("Control probe not expected during VERIFY") },
                    runTrial = { _, _, _, _ -> error("Trial not expected before double VERIFY failure") },
                    onPublish = {},
                    onTimingEvent = { ev, _ -> timingEvents.add(ev) },
                    onAdmitSwitch = { _, _, _ -> },
                    nowElapsedMs = { now },
                    dryRunSwitch = false,
                )
                try {
                    verifyRuntime.syncEnvironment(
                        AdaptiveEnvironmentSnapshot(
                            settings = settings,
                            linkEligibility = linkElig,
                            linkSnapshot = linkSnap,
                            dozing = false,
                            screenOffOrPowerSave = false,
                            libraryStamp = "s1",
                        ),
                        now,
                    )
                    // Missing main probe keeps VERIFY (never auto-promotes to WATCH).
                    assertEquals(AdaptivePhase.VERIFY, session.state.phase)
                    assertFalse(timingEvents.contains("ACTIVE_VERIFIED"))

                    // First failed main probe in VERIFY does not claim recovery.
                    now += 500L
                    val failedVerifyRound = RoundEvidence(
                        roundId = 10L,
                        operationId = 2L,
                        revision = ticket.revision,
                        primary = ProbeAttemptOutcome(ProbeDestination.PRIMARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, false, false, 20L),
                        secondary = ProbeAttemptOutcome(ProbeDestination.SECONDARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, false, false, 20L),
                        startedElapsedMs = now - 20L,
                        finishedElapsedMs = now,
                        probe = ActiveProbe.failure(ProbeStage.CONNECT, RuntimeException("verify-transport")),
                        cancelled = false,
                    )
                    verifyRuntime.onMainRoundCompleted(failedVerifyRound, decision.candidate.key, now)
                    assertEquals(AdaptivePhase.CONFIRM, session.state.phase)
                    assertFalse(timingEvents.contains("ACTIVE_VERIFIED"))

                    // Real main-probe 204 transitions VERIFY -> WATCH with ACTIVE_VERIFIED timing event.
                    now += 500L
                    val okVerifyRound = RoundEvidence(
                        roundId = 11L,
                        operationId = 2L,
                        revision = ticket.revision,
                        primary = ProbeAttemptOutcome(ProbeDestination.PRIMARY, ProbeVerdict.SUCCESS, ProbeStage.HTTP, false, false, 25L),
                        secondary = null,
                        startedElapsedMs = now - 25L,
                        finishedElapsedMs = now,
                        probe = ActiveProbe.success(25L),
                        cancelled = false,
                    )
                    verifyRuntime.onMainRoundCompleted(okVerifyRound, decision.candidate.key, now)
                    assertEquals(AdaptivePhase.WATCH, session.state.phase)
                    assertTrue(timingEvents.contains("ACTIVE_VERIFIED"))
                } finally {
                    verifyRuntime.closeOwner()
                }
                tunOwner.close()
            } finally {
                commands.close()
                pool.close()
            }
        } finally {
            AdaptiveRuntimeFeatures.setTestSwitchForTest(false)
        }
        assertFalse(AdaptiveRuntimeFeatures.isTestSwitchEnabled)
    }
}
