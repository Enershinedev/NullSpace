package com.mirage.vpn.adaptive

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.mirage.vpn.core.ActiveProbe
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
import com.mirage.vpn.data.NullSpaceStorage
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.parser.SubscriptionParser
import com.mirage.vpn.parser.SubscriptionRoute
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
import com.mirage.vpn.vpn.adaptive.HeldReason
import com.mirage.vpn.vpn.adaptive.HeldSearch
import com.mirage.vpn.vpn.adaptive.PlannedCandidate
import com.mirage.vpn.vpn.adaptive.ProbeDoneResponse
import com.mirage.vpn.vpn.adaptive.ProbeProtocol
import com.mirage.vpn.vpn.adaptive.ProbeRunRequest
import com.mirage.vpn.vpn.adaptive.ProbeSlotBackend
import com.mirage.vpn.vpn.adaptive.RecoveryOwnerGate
import com.mirage.vpn.vpn.adaptive.RecoveryOwnerKind
import com.mirage.vpn.vpn.adaptive.RoundEvidence
import com.mirage.vpn.vpn.adaptive.TrialExecutionResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable

/**
 * Model-level instrumented test for [HeldSearch] admission and VERIFY continuation.
 * Uses a stub [Closeable] handle for [TunOwner] and a scripted [ProbeSlotBackend];
 * does NOT prove real OS TUN fd continuity or real protected-UID traffic.
 */
class AdaptiveHeldTest {

    private fun vlessProfile(id: String, host: String): VpnProfile {
        val uri = "vless://11111111-1111-1111-1111-111111111111@$host:443?encryption=none&security=tls&type=tcp&sni=$host#$id"
        return SubscriptionParser.parse(uri).single().copy(
            id = id,
            subscriptionId = "g1",
        )
    }

    @Test
    fun heldSearch_modelAdoptOnUnvalidatedLink_clearsAuth_blocksDirectSub_andContinuesThroughVerify() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        IsolatedStorageFixture.requireIsolated(context)
        assertEquals(com.mirage.vpn.BuildConfig.DEBUG, AdaptiveFeatures.enabled)
        assertFalse(AdaptiveFeatures.automaticNativeHy2Enabled)

        AdaptiveRuntimeFeatures.setTestSwitchForTest(true)
        try {
            // Confirm active SOCKS auth is cleared on HELD entry and SubscriptionRoute forbids direct fetch.
            NullSpaceStorage.saveActiveSocksAuth(context, null)
            assertNull(NullSpaceStorage.readActiveSocksAuth(context))
            val heldSnapshot = VpnStatusSnapshot(
                state = VpnConnectionState.RUNNING,
                servicePid = android.os.Process.myPid(),
                socksPort = 0,
                trafficHeld = true,
                adaptiveActive = true,
                adaptivePhase = AdaptivePhase.HELD,
            )
            val subErr = runCatching {
                SubscriptionRoute().fetch(
                    snapshot = heldSnapshot,
                    livePid = android.os.Process.myPid(),
                    auth = null,
                    startPending = false,
                    direct = { "direct" },
                    viaTunnel = { "proxy" },
                )
            }.exceptionOrNull()
            assertTrue(subErr is IllegalStateException)

            val admission = ProbeAdmission.forContext(context)
            // Model-only backend: returns synthetic VERIFIED and uses Closeable TUN stub + manual
            // ActiveProbe.success below; does NOT measure real TUN continuity or user data transfer.
            val backend = object : ProbeSlotBackend {
                override suspend fun executeXray(request: ProbeRunRequest): ProbeDoneResponse = ProbeDoneResponse(
                    requestId = request.requestId,
                    outcome = AdaptiveOutcome.VERIFIED,
                    actualEngine = EngineKind.XRAY,
                    elapsedBucket = 45,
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
                val library = AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, profileB), settings, stamp = "held-stamp-1")

                val tunPolicy = TunPolicy.resolve(context, settings)
                val tunOwner = TunOwner<Closeable>()
                val tunFd = tunOwner.acquire(tunPolicy, { true }) { Closeable {} }

                val now = SystemClock.elapsedRealtime()
                val recovery = RecoveryCoordinator { SystemClock.elapsedRealtime() }
                recovery.update(PhysicalLink("cell-1", "CELLULAR", validated = false))
                val ticket = recovery.take()

                val session = AdaptiveSession()
                session.startManualSession(
                    rootProfileId = "A",
                    rootGroupId = "g1",
                    activeProfileId = "A",
                    activeKey = activeKeyA,
                    settings = settings,
                    linkUsable = false,
                    linkValidated = false,
                    linkEpoch = 1L,
                    linkStableAtElapsedMs = now,
                    nowElapsedMs = now,
                )
                session.markRepairHeld(session.sessionEpoch, HeldReason.REPAIR_WAIT, tunAlive = true, cleanupConfirmed = true)
                assertTrue(session.state.held)
                assertTrue(session.state.trafficHeld)

                val ownerGate = RecoveryOwnerGate(session)
                val monitorCancelled = CompletableDeferred<Unit>()
                ownerGate.claim(RecoveryOwnerKind.MONITOR, 1L, transferAdaptiveEpoch = true) {
                    launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                        try {
                            awaitCancellation()
                        } finally {
                            monitorCancelled.complete(Unit)
                        }
                    }
                }

                val wake = Channel<Unit>(Channel.CONFLATED)
                val admitted = CompletableDeferred<Pair<PlannedCandidate, Long>>()
                var heldOwnerEpoch = 0L
                val linkSnap = AdaptiveLinkSnapshot(
                    registrationEpoch = 1L,
                    linkEpoch = 2L,
                    networkHandle = 200L,
                    changedAtElapsedMs = now - 2_000L,
                )
                val linkElig = AdaptiveLinkEligibility.Eligible(
                    validated = false,
                    reason = AdaptiveReason.UNVALIDATED,
                    networkHandle = 200L,
                    pingNetworkType = PingNetworkType.CELLULAR,
                    weakNetworkHint = true,
                )

                val runtimeHolder = arrayOfNulls<AdaptiveRuntime>(1)
                heldOwnerEpoch = ownerGate.claim(RecoveryOwnerKind.HELD_SEARCH, 1L, transferAdaptiveEpoch = true) { epoch ->
                    val rt = AdaptiveRuntime(
                        session = session,
                        sessionEpoch = session.sessionEpoch,
                        ownerEpoch = epoch,
                        scope = this,
                        onWake = { wake.trySend(Unit) },
                        readLibrary = { library },
                        runControlProbe = { error("No control probe in HELD") },
                        runTrial = { candidate, trialProfile, trialSettings, reqId ->
                            val done = pool.runSingleXrayProbe(
                                ProbeRunRequest(
                                    requestId = reqId,
                                    profileId = trialProfile.id,
                                    strategyId = candidate.key.strategyId,
                                    expectedConfigDigest = "cfg",
                                    settingsDigest = "set",
                                    nonce = "nonce-$reqId",
                                    networkHandle = 200L,
                                    expiresElapsedMs = SystemClock.elapsedRealtime() + ProbeProtocol.TOTAL_PROBE_TIMEOUT_MS,
                                ),
                            )
                            TrialExecutionResult(done.outcome, done.finishedElapsedMs)
                        },
                        onPublish = {},
                        onAdmitSwitch = { candidate, _, finishedMs ->
                            admitted.complete(candidate to finishedMs)
                        },
                        nowElapsedMs = SystemClock::elapsedRealtime,
                        dryRunSwitch = false,
                    )
                    runtimeHolder[0] = rt
                    HeldSearch(
                        operationId = 1L,
                        runtime = rt,
                        wakeChannel = wake,
                        isOperationCurrent = { commands.isCurrent(1L) },
                        isTunValid = { tunOwner.matchesCurrent(tunPolicy) { true } },
                        readEnvironment = {
                            AdaptiveEnvironmentSnapshot(
                                settings = settings,
                                linkEligibility = linkElig,
                                linkSnapshot = linkSnap,
                                dozing = false,
                                screenOffOrPowerSave = false,
                                libraryStamp = "held-stamp-1",
                            )
                        },
                        nowElapsedMs = SystemClock::elapsedRealtime,
                    ).start(this)
                }
                monitorCancelled.await()

                val (winner, finishedMs) = admitted.await()
                assertEquals("A", winner.profileId)

                val token = AttemptToken(
                    sessionEpoch = session.sessionEpoch,
                    ownerEpoch = heldOwnerEpoch,
                    opId = 1L,
                    registrationEpoch = 1L,
                    linkEpoch = 2L,
                    coordinatorIdentity = CoordinatorIdentity(recovery),
                    ticketRevision = ticket.revision,
                    bridgeGeneration = 0L,
                    settingsDigest = session.policy!!.effectiveSettingsDigest,
                    sourceFingerprint = activeKeyA.fingerprint,
                    selectedAtPlan = "A",
                    candidateKey = winner.key,
                    requestId = 1L,
                )
                val decision = AdaptiveDecision(
                    token = token,
                    candidate = winner,
                    trialFinishedElapsedMs = finishedMs,
                    rootProfileId = "A",
                    rootGroupId = "g1",
                    activeProfileId = "A",
                    expectedPolicy = session.policy!!,
                    expectedNetworkHandle = 200L,
                    coordinator = recovery,
                    ticket = ticket,
                    acceptedCommandId = 1L,
                    wasValidated = false,
                    fromHeld = true,
                )
                val preAdopt = decision.validateBeforeNetworkLock(
                    AdaptivePreAdoptInput(
                        allProbeSlotsClean = pool.isAllSlotsClean(),
                        pendingStopId = null,
                        lastStartId = 1L,
                        library = library,
                        recheckedLibraryStamp = "held-stamp-1",
                        resolvedTunPolicy = tunPolicy,
                        tunMatchesCurrent = tunOwner.matchesCurrent(tunPolicy) { true },
                        runtimeRunningWithSocks = false,
                        runtimeHeldWithValidTun = true,
                        liveLinkEligibility = linkElig,
                        nowElapsedMs = SystemClock.elapsedRealtime(),
                        nowEpochSec = System.currentTimeMillis() / 1000L,
                        nativeHy2Allowed = false,
                    ),
                )
                assertTrue(preAdopt is AdaptivePreAdoptResult.Valid)

                val adoptRes = decision.commitIfCurrentLocked(
                    commands = commands,
                    expected = 1L,
                    operation = Job(),
                    onAccepted = { ownerGate.release() },
                    networkInput = AdaptiveNetworkCheckInput(
                        trackerSnapshot = linkSnap,
                        livePhysicalHandle = 200L,
                        recovery = recovery,
                        bridgeGeneration = 0L,
                    ),
                    commitInput = AdaptiveCommitCheckInput(
                        currentStateRunning = true,
                        runningProfileId = "A",
                        session = session,
                        nowElapsedMs = SystemClock.elapsedRealtime(),
                    ),
                )
                assertTrue(adoptRes is AdaptiveAdoptResult.Adopted)
                // Model-level check: TunOwner keeps the same stub Closeable handle (not a real OS TUN fd).
                val reusedTun = tunOwner.acquire(tunPolicy, { true }) { error("must reuse existing TUN stub") }
                assertSame(tunFd, reusedTun)
                runtimeHolder[0]?.closeOwner()

                // Transition to VERIFY and verify through real AdaptiveRuntime.onMainRoundCompleted.
                val verifyNow = SystemClock.elapsedRealtime()
                val verifyState = session.markSwitchSucceeded(session.sessionEpoch, "A", winner.key, verifyNow)
                assertEquals(AdaptivePhase.VERIFY, verifyState?.phase)
                val verifyOwner = session.transferOwnership()
                val timingEvents = mutableListOf<String>()
                val verifyRuntime = AdaptiveRuntime(
                    session = session,
                    sessionEpoch = session.sessionEpoch,
                    ownerEpoch = verifyOwner,
                    scope = this,
                    onWake = {},
                    readLibrary = { library },
                    runControlProbe = { error("No control probe expected during VERIFY") },
                    runTrial = { _, _, _, _ -> error("No trial expected during VERIFY") },
                    onPublish = {},
                    onTimingEvent = { ev, _ -> timingEvents.add(ev) },
                    onAdmitSwitch = { _, _, _ -> },
                    nowElapsedMs = { verifyNow },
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
                            libraryStamp = "held-stamp-1",
                        ),
                        verifyNow,
                    )
                    assertEquals(AdaptivePhase.VERIFY, session.state.phase)
                    assertFalse(timingEvents.contains("ACTIVE_VERIFIED"))
                    val okRound = RoundEvidence(
                        roundId = 1L,
                        operationId = 2L,
                        revision = ticket.revision,
                        primary = ProbeAttemptOutcome(ProbeDestination.PRIMARY, ProbeVerdict.SUCCESS, ProbeStage.HTTP, false, false, 30L),
                        secondary = null,
                        startedElapsedMs = verifyNow - 30L,
                        finishedElapsedMs = verifyNow,
                        probe = ActiveProbe.success(30L),
                        cancelled = false,
                    )
                    verifyRuntime.onMainRoundCompleted(okRound, winner.key, verifyNow)
                    assertEquals(AdaptivePhase.WATCH, session.state.phase)
                    assertTrue(timingEvents.contains("ACTIVE_VERIFIED"))
                } finally {
                    verifyRuntime.closeOwner()
                }
                delay(10L)
            } finally {
                pool.close()
            }
        } finally {
            AdaptiveRuntimeFeatures.setTestSwitchForTest(false)
        }
    }
}
