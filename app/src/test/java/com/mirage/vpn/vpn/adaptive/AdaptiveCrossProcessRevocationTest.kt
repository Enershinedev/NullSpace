package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.BuildConfig
import com.mirage.vpn.core.ActiveProbe
import com.mirage.vpn.core.CoreValidationResult
import com.mirage.vpn.core.ProbeAttemptOutcome
import com.mirage.vpn.core.ProbeDestination
import com.mirage.vpn.core.ProbeStage
import com.mirage.vpn.core.ProbeVerdict
import com.mirage.vpn.core.adaptive.AdaptivePlan
import com.mirage.vpn.core.adaptive.AdaptivePlanResult
import com.mirage.vpn.core.adaptive.ProjectionResult
import com.mirage.vpn.core.adaptive.StrategyProjector
import com.mirage.vpn.data.ADAPTIVE_CONSENT_SCHEMA_VERSION
import com.mirage.vpn.data.AdaptiveHmac
import com.mirage.vpn.data.AdaptiveLibrarySnapshot
import com.mirage.vpn.data.AdaptiveOutcome
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AdaptiveReason
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.CandidateKey
import com.mirage.vpn.data.ConnectionHealth
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.OuterTransport
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.SocksCredentials
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.parser.SubscriptionParser
import com.mirage.vpn.vpn.ConnectionMonitor
import com.mirage.vpn.vpn.FailoverPingContext
import com.mirage.vpn.vpn.MonitorRoundAdmission
import com.mirage.vpn.vpn.MonitorRoundApplyResult
import com.mirage.vpn.vpn.MonitorRoundContext
import com.mirage.vpn.vpn.Outage
import com.mirage.vpn.vpn.PhysicalLink
import com.mirage.vpn.vpn.RecoveryBudget
import com.mirage.vpn.vpn.RecoveryCoordinator
import com.mirage.vpn.vpn.TunPolicy
import com.mirage.vpn.vpn.TunnelCommands
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * B-07 acceptance tests:
 * - Single effective policy enforced across planner, worker (`:adaptiveN`), projector, and adopt.
 * - Revoking every flag before `RUN` rejects stale snapshot in worker before Xray starts.
 * - Revoking every flag between `VERIFIED` and `adopt` rejects stale decision with no winner carryover.
 * - Turning adaptive OFF mid-incident cancels active trials, prevents new probes in `OFF`,
 *   and suppresses legacy failover in the same incident.
 */
class AdaptiveCrossProcessRevocationTest {

    private fun vlessProfile(
        id: String,
        host: String,
        groupId: String = "g1",
        uuid: String = "11111111-1111-1111-1111-111111111111",
    ): VpnProfile {
        val rawUri = "vless://$uuid@$host:443?encryption=none&security=tls&type=tcp&sni=$host#$id"
        return SubscriptionParser.parse(rawUri).single().copy(
            id = id,
            subscriptionId = groupId,
        )
    }

    private fun hy2GeckoProfile(id: String, host: String, groupId: String = "g1"): VpnProfile {
        val rawUri = "hysteria2://secret@$host:443?obfs=gecko&obfs-password=longpassword123&sni=$host#$id"
        return SubscriptionParser.parse(rawUri).single().copy(
            id = id,
            subscriptionId = groupId,
        )
    }

    private fun fullConsentedSettings(selectedProfileId: String = "A"): AppSettings = AppSettings(
        adaptiveRecovery = true,
        autoFailoverEnabled = true,
        adaptiveOtherGroups = true,
        adaptiveRemember = true,
        adaptiveCarrierHint = true,
        adaptiveExperiments = true,
        adaptiveConsentVersion = ADAPTIVE_CONSENT_SCHEMA_VERSION,
        adaptiveDualSlotConsent = true,
        adaptiveAutoNativeHy2Consent = true,
        adaptiveExperimentsConsent = true,
        adaptiveResetGeneration = 2L,
        selectedProfileId = selectedProfileId,
        hy2ViaXray = true,
    )

    private fun allFlagRevocations(base: AppSettings): List<Pair<String, AppSettings>> = listOf(
        "adaptiveRecovery=false" to base.copy(adaptiveRecovery = false),
        "autoFailoverEnabled=false" to base.copy(autoFailoverEnabled = false),
        "adaptiveOtherGroups=false" to base.copy(adaptiveOtherGroups = false),
        "adaptiveExperimentsConsent=false" to base.copy(adaptiveExperimentsConsent = false, adaptiveExperiments = true),
        "adaptiveDualSlotConsent=false" to base.copy(adaptiveDualSlotConsent = false),
        "adaptiveAutoNativeHy2Consent=false" to base.copy(adaptiveAutoNativeHy2Consent = false),
        "adaptiveConsentVersion=0" to base.copy(adaptiveConsentVersion = 0),
        "adaptiveResetGeneration bumped" to base.copy(adaptiveResetGeneration = base.adaptiveResetGeneration + 1L),
    )

    private fun bothTransportEvidence(roundId: Long, startMs: Long, endMs: Long): RoundEvidence = RoundEvidence(
        roundId = roundId,
        operationId = 1L,
        revision = 1L,
        primary = ProbeAttemptOutcome(ProbeDestination.PRIMARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, false, false, endMs - startMs),
        secondary = ProbeAttemptOutcome(ProbeDestination.SECONDARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, false, false, endMs - startMs),
        startedElapsedMs = startMs,
        finishedElapsedMs = endMs,
        probe = ActiveProbe.failure(ProbeStage.CONNECT, RuntimeException("transport")),
        cancelled = false,
    )

    @Test
    fun revokeEveryFlagBeforeWorkerRunRejectsStaleSnapshot() {
        val group = SubscriptionGroup("g1", "Main")
        val profile = vlessProfile("B", "node-b.example.com", uuid = "22222222-2222-2222-2222-222222222222")
        val baseSettings = fullConsentedSettings(selectedProfileId = "A")
        val nonce = ProbeDigest.generateNonce()

        val request = ProbeRunRequest(
            requestId = 10L,
            profileId = profile.id,
            strategyId = StrategyId.BASE,
            expectedConfigDigest = ProbeDigest.profileConfigDigest(nonce, profile),
            settingsDigest = ProbeDigest.settingsDigest(nonce, baseSettings),
            nonce = nonce,
            networkHandle = 77L,
            expiresElapsedMs = 30_000L,
        )

        val admitted = evaluateWorkerRunAdmission(
            request = request,
            subscriptions = listOf(group),
            profiles = listOf(profile),
            settings = baseSettings,
        )
        if (BuildConfig.DEBUG) {
            assertTrue("Expected matching snapshot to be admitted, got $admitted", admitted is WorkerRunAdmission.Admitted)
        } else {
            assertEquals(WorkerRunAdmission.Rejected("adaptive_recovery_disabled"), admitted)
        }

        for ((label, revokedSettings) in allFlagRevocations(baseSettings)) {
            val res = evaluateWorkerRunAdmission(
                request = request,
                subscriptions = listOf(group),
                profiles = listOf(profile),
                settings = revokedSettings,
            )
            assertTrue(
                "Worker must reject stale RUN snapshot when $label, got $res",
                res is WorkerRunAdmission.Rejected,
            )
        }

        // Even if a request was signed while adaptiveRecovery=false, worker must reject it.
        val offSettings = baseSettings.copy(adaptiveRecovery = false)
        val offRequest = request.copy(settingsDigest = ProbeDigest.settingsDigest(nonce, offSettings))
        val offRes = evaluateWorkerRunAdmission(
            request = offRequest,
            subscriptions = listOf(group),
            profiles = listOf(profile),
            settings = offSettings,
        )
        assertEquals(WorkerRunAdmission.Rejected("adaptive_recovery_disabled"), offRes)
    }

    @Test
    fun revokeEveryFlagBetweenVerifiedAndAdoptRejectsStaleDecisionAndPreventsCarryover() = runBlocking {
        val group1 = SubscriptionGroup("g1", "Main")
        val group2 = SubscriptionGroup("g2", "Other")
        val profileA = vlessProfile("A", "node-a.example.com", groupId = "g1", uuid = "11111111-1111-1111-1111-111111111111")
        val profileB = vlessProfile("B", "node-b.example.com", groupId = "g2", uuid = "22222222-2222-2222-2222-222222222222")
        val baseSettings = fullConsentedSettings(selectedProfileId = "A")

        for ((label, revokedSettings) in allFlagRevocations(baseSettings)) {
            val policySnapshot = AdaptivePolicySnapshot.capture(baseSettings)
            val recovery = RecoveryCoordinator { 19_000L }.apply {
                update(PhysicalLink("wifi-1", "WIFI", true))
            }
            val ticket = recovery.take()
            val linkSnap = AdaptiveLinkSnapshot(
                registrationEpoch = 1L,
                linkEpoch = 1L,
                networkHandle = 77L,
                changedAtElapsedMs = 0L,
            )
            val linkElig = AdaptiveLinkEligibility.Eligible(
                validated = true,
                reason = AdaptiveReason.NONE,
                networkHandle = 77L,
                pingNetworkType = PingNetworkType.WIFI,
                weakNetworkHint = false,
            )
            val activeKey = CandidateKey(AdaptiveHmac.profileFingerprint(profileA), StrategyId.BASE, EngineKind.XRAY)
            val candidate = PlannedCandidate(
                key = CandidateKey(AdaptiveHmac.profileFingerprint(profileB), StrategyId.BASE, EngineKind.XRAY),
                profileId = profileB.id,
                groupId = profileB.subscriptionId,
                outer = OuterTransport.TCP,
                endpointKey = profileB.address,
                credentialKey = "cred-B",
                ordinal = 0,
            )

            val session = AdaptiveSession()
            session.startManualSession(
                rootProfileId = profileA.id,
                rootGroupId = group1.id,
                activeProfileId = profileA.id,
                activeKey = activeKey,
                settings = baseSettings,
                linkUsable = true,
                linkValidated = true,
                linkEpoch = 1L,
                linkStableAtElapsedMs = 0L,
                nowElapsedMs = 10_000L,
            )
            val launchContext = TrialLaunchContext(
                requestId = 5L,
                sessionEpoch = session.sessionEpoch,
                ownerEpoch = session.ownerEpoch,
                opId = 1L,
                coordinator = recovery,
                coordinatorIdentity = CoordinatorIdentity(recovery),
                ticket = ticket,
                registrationEpoch = 1L,
                linkEpoch = 1L,
                networkHandle = 77L,
                wasValidated = true,
                bridgeGeneration = 1L,
                policySnapshot = policySnapshot,
                sourceFingerprint = activeKey.fingerprint,
                selectedAtPlan = "A",
                candidateKey = candidate.key,
                profileId = candidate.profileId,
            )

            // Transition session to SWITCH as if VERIFIED just completed.
            session.updateState(
                session.sessionEpoch,
                session.ownerEpoch,
                session.state.copy(phase = AdaptivePhase.SWITCH, preSwitchLedger = session.state.ledger),
            )

            val decision = AdaptiveDecision.fromVerifiedTrial(
                launchContext = launchContext,
                candidate = candidate,
                requestId = 5L,
                trialFinishedElapsedMs = 18_500L,
                rootProfileId = profileA.id,
                rootGroupId = group1.id,
                activeProfileId = profileA.id,
                acceptedCommandId = 1L,
                fromHeld = false,
                currentSessionEpoch = session.sessionEpoch,
                currentOwnerEpoch = session.ownerEpoch,
                currentOpId = 1L,
                currentCoordinator = recovery,
                currentTicket = ticket,
                currentLinkSnapshot = linkSnap,
                currentLinkEligibility = linkElig,
                currentBridgeGeneration = 1L,
                currentPolicy = session.policy,
                currentSelectedAtPlan = "A",
                currentSourceFingerprint = activeKey.fingerprint,
            )!!

            // 1. Pre-adopt with revoked disk settings MUST reject.
            val revokedLib = AdaptiveLibrarySnapshot(listOf(group1, group2), listOf(profileA, profileB), revokedSettings, "s1")
            val preInput = AdaptivePreAdoptInput(
                allProbeSlotsClean = true,
                pendingStopId = null,
                lastStartId = 1L,
                library = revokedLib,
                recheckedLibraryStamp = "s1",
                resolvedTunPolicy = TunPolicy.resolve(revokedSettings, ownUid = 42) { null },
                tunMatchesCurrent = true,
                runtimeRunningWithSocks = true,
                liveLinkEligibility = linkElig,
                nowElapsedMs = 19_000L,
                nowEpochSec = 1_000L,
                nativeHy2Allowed = true,
            )
            val preRes = decision.validateBeforeNetworkLock(preInput)
            assertTrue("Pre-adopt must reject when $label, got $preRes", preRes is AdaptivePreAdoptResult.Rejected)

            // 2. Latch narrowing into session -> commitIfCurrentLocked MUST reject and never displace opId=1.
            session.narrowPolicy(revokedSettings)
            val commands = TunnelCommands(this)
            commands.submit(startId = 1) {}
            val adoptRes = decision.commitIfCurrentLocked(
                commands = commands,
                expected = 1L,
                operation = Job(),
                onAccepted = {},
                networkInput = AdaptiveNetworkCheckInput(linkSnap, 77L, recovery, 1L),
                commitInput = AdaptiveCommitCheckInput(true, "A", session, 19_000L, nativeHy2Allowed = true),
            )
            assertTrue("commitIfCurrentLocked must reject when $label, got $adoptRes", adoptRes is AdaptiveAdoptResult.Rejected)
            assertTrue("opId=1 must remain current when $label", commands.isCurrent(1L))
            commands.close()

            // 3. Post-adopt guard MUST also reject.
            val postRes = decision.validatePostAdopt(
                AdaptivePostAdoptInput(
                    hasPendingStart = false,
                    pendingStopId = null,
                    lastStartId = 1L,
                    liveSettings = revokedSettings,
                    session = session,
                    adoptedOwnerEpoch = session.ownerEpoch,
                    tunMatchesCurrent = true,
                    trackerSnapshot = linkSnap,
                    physicalNetworkMatches = true,
                    liveLinkEligibility = linkElig,
                    nativeHy2Allowed = true,
                ),
            )
            assertTrue("validatePostAdopt must reject when $label, got $postRes", postRes != null)

            // 4. Stale launchContext MUST NOT be re-signed under the narrowed policy (no winner carryover).
            val reBuilt = AdaptiveDecision.fromVerifiedTrial(
                launchContext = launchContext,
                candidate = candidate,
                requestId = 5L,
                trialFinishedElapsedMs = 18_500L,
                rootProfileId = profileA.id,
                rootGroupId = group1.id,
                activeProfileId = profileA.id,
                acceptedCommandId = 1L,
                fromHeld = false,
                currentSessionEpoch = session.sessionEpoch,
                currentOwnerEpoch = session.ownerEpoch,
                currentOpId = 1L,
                currentCoordinator = recovery,
                currentTicket = ticket,
                currentLinkSnapshot = linkSnap,
                currentLinkEligibility = linkElig,
                currentBridgeGeneration = 1L,
                currentPolicy = session.policy,
                currentSelectedAtPlan = "A",
                currentSourceFingerprint = activeKey.fingerprint,
            )
            assertNull("Winner must not carry over after $label", reBuilt)
        }
    }

    @Test
    fun singleEffectivePolicyEnforcedAcrossPlannerWorkerProjectorAndAdopt() = runBlocking {
        val group = SubscriptionGroup("g1", "Main")
        val pA = vlessProfile("A", "node-a.example.com", uuid = "11111111-1111-1111-1111-111111111111")
        val pB = vlessProfile("B", "node-b.example.com", uuid = "22222222-2222-2222-2222-222222222222")
        val pC = vlessProfile("C", "node-c.example.com", uuid = "33333333-3333-3333-3333-333333333333")
        val pHy2 = hy2GeckoProfile("H", "hy2.example.com")
        val auth = SocksCredentials.generate(23456)

        // 1. adaptiveRecovery=false -> Planner, Worker, Projector, and AdaptivePlan all reject.
        val offSettings = fullConsentedSettings().copy(adaptiveRecovery = false)
        val offWave = CandidatePlanner.nextWave(
            PlannerInput(
                profiles = listOf(pA, pB, pC),
                groups = listOf(group),
                settings = offSettings,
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
        assertTrue(offWave.candidates.isEmpty())
        assertEquals(AdaptiveReason.POLICY_CHANGED, offWave.failureReason)
        assertTrue(
            StrategyProjector.project(
                profile = pB,
                strategy = StrategyId.BASE,
                settings = offSettings,
                requireAdaptiveRecovery = true,
            ) is ProjectionResult.Rejected,
        )
        assertTrue(
            AdaptivePlan.build(
                profile = pB,
                settings = offSettings,
                auth = auth,
                strategy = StrategyId.BASE,
                requireAdaptiveRecovery = true,
            ) { CoreValidationResult(true, "ok") } is AdaptivePlanResult.Rejected,
        )

        // 2. Dual-slot consent revoked -> Planner caps wave to 1 even when maxWaveSize=2.
        val singleSlotSettings = fullConsentedSettings().copy(adaptiveDualSlotConsent = false)
        val singleSlotWave = CandidatePlanner.nextWave(
            PlannerInput(
                profiles = listOf(pA, pB, pC),
                groups = listOf(group),
                settings = singleSlotSettings,
                rootProfileId = pA.id,
                rootGroupId = group.id,
                activeProfileId = pA.id,
                pingContext = FailoverPingContext(PingNetworkType.WIFI, true),
                nowEpochSec = 1_000L,
                nowElapsedMs = 10_000L,
                maxWaveSize = 2,
                effectivePolicy = AdaptiveEffectivePolicy.resolve(singleSlotSettings, configuredMaxSlots = 2),
            ),
            SearchLedger(),
        )
        assertEquals(if (BuildConfig.DEBUG) 1 else 0, singleSlotWave.candidates.size)

        // 3. Auto native Hy2 consent revoked -> Planner excludes NATIVE_HY2 even when build gate is open.
        val noNativeSettings = fullConsentedSettings().copy(adaptiveAutoNativeHy2Consent = false)
        val noNativeWave = CandidatePlanner.nextWave(
            PlannerInput(
                profiles = listOf(pA, pHy2),
                groups = listOf(group),
                settings = noNativeSettings,
                rootProfileId = pA.id,
                rootGroupId = group.id,
                activeProfileId = pA.id,
                pingContext = FailoverPingContext(PingNetworkType.WIFI, true),
                nowEpochSec = 1_000L,
                nowElapsedMs = 10_000L,
                maxWaveSize = 2,
                effectivePolicy = AdaptiveEffectivePolicy.resolve(
                    noNativeSettings,
                    configuredMaxSlots = 2,
                    nativeHy2GateEnabled = true,
                ),
            ),
            SearchLedger(),
        )
        assertTrue("NATIVE_HY2 must be excluded without consent", noNativeWave.candidates.isEmpty())
    }

    @Test
    fun turningAdaptiveOffMidIncidentCancelsActiveTrialsPreventsNewProbesAndSuppressesLegacyFailover() = runBlocking {
        val group = SubscriptionGroup("g1", "Main")
        val pA = vlessProfile("A", "node-a.example.com", uuid = "11111111-1111-1111-1111-111111111111")
        val pB = vlessProfile("B", "node-b.example.com", uuid = "22222222-2222-2222-2222-222222222222")
        val initialSettings = fullConsentedSettings(selectedProfileId = "A")
        val offSettings = initialSettings.copy(adaptiveRecovery = false)
        val activeKey = AdaptiveRuntime.buildActiveCandidateKey(pA, initialSettings)

        var currentSettings = initialSettings
        var now = 10_000L
        val trialStarted = CompletableDeferred<Unit>()
        val trialCancelled = CompletableDeferred<Unit>()
        val trialLaunches = AtomicInteger(0)
        val admits = AtomicInteger(0)

        val session = AdaptiveSession()
        session.startManualSession(
            rootProfileId = pA.id,
            rootGroupId = group.id,
            activeProfileId = pA.id,
            activeKey = activeKey,
            settings = initialSettings,
            linkUsable = true,
            linkValidated = true,
            linkEpoch = 1L,
            linkStableAtElapsedMs = 0L,
            nowElapsedMs = now,
        )

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val runtime = AdaptiveRuntime(
                session = session,
                sessionEpoch = session.sessionEpoch,
                ownerEpoch = session.ownerEpoch,
                scope = scope,
                onWake = {},
                readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(pA, pB), currentSettings, "s1") },
                runControlProbe = { CompletableDeferred<RoundEvidence>().await() },
                runTrial = { _, _, _, _ ->
                    trialLaunches.incrementAndGet()
                    trialStarted.complete(Unit)
                    try {
                        CompletableDeferred<TrialExecutionResult>().await()
                    } catch (e: CancellationException) {
                        trialCancelled.complete(Unit)
                        throw e
                    }
                },
                onPublish = {},
                onAdmitSwitch = { _, _, _ -> admits.incrementAndGet() },
                nowElapsedMs = { now },
                dryRunSwitch = false,
            )

            val linkSnap = AdaptiveLinkSnapshot(
                registrationEpoch = 1L,
                linkEpoch = 1L,
                networkHandle = 77L,
                changedAtElapsedMs = 0L,
            )
            val linkElig = AdaptiveLinkEligibility.Eligible(
                validated = true,
                reason = AdaptiveReason.NONE,
                networkHandle = 77L,
                pingNetworkType = PingNetworkType.WIFI,
                weakNetworkHint = false,
            )
            fun envFor(s: AppSettings) = AdaptiveEnvironmentSnapshot(s, linkElig, linkSnap, false, false, "s1")

            runtime.syncEnvironment(envFor(initialSettings), now)
            runtime.onMainRoundCompleted(bothTransportEvidence(1L, now, now + 50L), activeKey, now + 50L)
            now += 3_100L
            runtime.onMainRoundCompleted(bothTransportEvidence(2L, now, now + 50L), activeKey, now + 50L)
            now += 50L

            if (BuildConfig.DEBUG) {
                assertEquals(AdaptivePhase.SEARCH, runtime.currentState.phase)
                withTimeout(5_000L) { trialStarted.await() }
            } else {
                runtime.assertSearchDenied()
                assertFalse(trialStarted.isCompleted)
            }
            assertEquals(if (BuildConfig.DEBUG) 1 else 0, trialLaunches.get())

            // Revoke adaptiveRecovery mid-incident -> active trial cancelled, phase becomes OFF.
            currentSettings = offSettings
            runtime.syncEnvironment(envFor(offSettings), now + 100L)
            now += 200L
            runtime.drainEvents(now)

            assertEquals(AdaptivePhase.OFF, session.state.phase)
            assertNull(session.state.pendingWinner)
            assertTrue(session.state.inFlight.isEmpty())
            assertFalse(session.isSearchAuthorized)
            assertTrue("Session must remain adaptive-origin to suppress legacy failover", session.isSessionAdaptive)
            if (BuildConfig.DEBUG) withTimeout(5_000L) { trialCancelled.await() }
            assertEquals(BuildConfig.DEBUG, trialCancelled.isCompleted)

            // No new probes in OFF, and toggling OFF->ON mid-session must not resurrect search.
            runtime.onMainRoundCompleted(bothTransportEvidence(3L, now, now + 50L), activeKey, now + 50L)
            now += 3_100L
            runtime.onMainRoundCompleted(bothTransportEvidence(4L, now, now + 50L), activeKey, now + 50L)
            currentSettings = initialSettings
            runtime.syncEnvironment(envFor(initialSettings), now + 100L)
            runtime.triggerTimerWake(now + 200L)
            runtime.drainEvents(now + 200L)

            assertEquals(AdaptivePhase.OFF, session.state.phase)
            assertEquals("No new trials may launch in OFF", if (BuildConfig.DEBUG) 1 else 0, trialLaunches.get())
            assertEquals("No switch may be admitted after OFF", 0, admits.get())

            // Legacy failover must stay suppressed in the same incident even with autoFailoverEnabled=true.
            val recovery = RecoveryCoordinator { now }.apply {
                update(PhysicalLink("wifi-1", "WIFI", true))
            }
            val ticket = recovery.take()
            val monitor = ConnectionMonitor()
            val outage = Outage()
            val budget = RecoveryBudget(now = { now })
            val commands = TunnelCommands(this)
            commands.submit(startId = 1) {}
            val roundCtx = MonitorRoundContext(
                opId = 1L,
                ticket = ticket,
                coordinatorIdentity = CoordinatorIdentity(recovery),
                bridgeGeneration = 1L,
                sessionEpoch = session.sessionEpoch,
                ownerEpoch = session.ownerEpoch,
                linkEpoch = 1L,
                policyDigest = session.policy?.effectiveSettingsDigest,
                adaptiveActive = false,
            )

            val r1 = MonitorRoundAdmission.applyLocked(
                context = roundCtx,
                recovery = recovery,
                currentBridgeGeneration = 1L,
                currentLinkEpoch = 1L,
                adaptiveSession = session,
                monitor = monitor,
                outage = outage,
                budget = budget,
                commands = commands,
                verdict = ProbeVerdict.TRANSPORT,
                revision = ticket.revision,
                regular = true,
                initialAutoFailoverEnabled = true,
                initialSelectedProfileId = "A",
                profileId = "A",
                startedAsAdaptive = session.isSessionAdaptive,
                stall = false,
                attempted = false,
                isRunning = { true },
                currentHealth = { ConnectionHealth.HEALTHY },
            ) as MonitorRoundApplyResult.Applied
            assertNull(r1.failover)

            val r2 = MonitorRoundAdmission.applyLocked(
                context = roundCtx,
                recovery = recovery,
                currentBridgeGeneration = 1L,
                currentLinkEpoch = 1L,
                adaptiveSession = session,
                monitor = monitor,
                outage = outage,
                budget = budget,
                commands = commands,
                verdict = ProbeVerdict.TRANSPORT,
                revision = ticket.revision,
                regular = true,
                initialAutoFailoverEnabled = true,
                initialSelectedProfileId = "A",
                profileId = "A",
                startedAsAdaptive = session.isSessionAdaptive,
                stall = false,
                attempted = false,
                isRunning = { true },
                currentHealth = { ConnectionHealth.CHECKING },
            ) as MonitorRoundApplyResult.Applied
            assertEquals(ConnectionHealth.PATH_UNAVAILABLE, r2.sample)
            assertNull("Legacy failover must remain suppressed in same incident after adaptive OFF", r2.failover)

            commands.close()
            runtime.stopSession(now + 300L)
        } finally {
            scope.cancel()
        }
    }
}
