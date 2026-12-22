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

class AdaptiveSwitchTest {

    private fun vlessProfile(id: String, host: String): VpnProfile {
        val uri = "vless://11111111-1111-1111-1111-111111111111@$host:443?encryption=none&security=tls&type=tcp&sni=$host#$id"
        return SubscriptionParser.parse(uri).single().copy(
            id = id,
            subscriptionId = "g1",
        )
    }

    @Test
    fun testSwitchSession_adoptsBWithSameTunFd_andVerifiesThroughMainSocks() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals(com.mirage.vpn.BuildConfig.DEBUG, AdaptiveRuntimeFeatures.enabled)
        assertFalse(AdaptiveRuntimeFeatures.automaticNativeHy2Enabled)

        AdaptiveRuntimeFeatures.setTestSwitchForTest(true)
        try {
            assertFalse(AdaptiveRuntimeFeatures.isDryRunSwitch)
            val admission = ProbeAdmission(context.noBackupFilesDir)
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
                assertSame(tunFd, tunOwner.acquire(tunPolicy, { true }) { error("TUN reopened") })

                val verify = session.markSwitchSucceeded(session.sessionEpoch, "B", decision.candidate.key, now)
                assertEquals(AdaptivePhase.VERIFY, verify?.phase)
                runtime.closeOwner()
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
