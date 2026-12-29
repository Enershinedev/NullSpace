package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.core.ActiveProbe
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
import com.mirage.vpn.data.CandidateKey
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.data.withAutoNativeHy2Consent
import com.mirage.vpn.data.withDualSlotConsent
import com.mirage.vpn.data.withExperimentsConsent
import com.mirage.vpn.parser.ShareLinkParsers
import com.mirage.vpn.vpn.MonitorRoundAdmission
import com.mirage.vpn.vpn.MonitorRoundContext
import com.mirage.vpn.vpn.PhysicalLink
import com.mirage.vpn.vpn.RecoveryCoordinator
import com.mirage.vpn.vpn.TunPolicy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Targeted regression tests for Release readiness of BASE adaptive recovery and fixes
 * DEF-01, DEF-02, DEF-03, DEF-07, VPN-03.
 */
class AdaptiveReleaseReadinessRegressionTest {

    private fun vless(id: String, host: String, groupId: String = "g1"): VpnProfile =
        ShareLinkParsers.parseUri(
            "vless://11111111-1111-1111-1111-${id.padEnd(12, '0').take(12)}@$host:443?security=tls&sni=$host&type=tcp#$id",
            0,
        )!!.copy(id = id, subscriptionId = groupId)

    private fun transportRound(roundId: Long, nowMs: Long): RoundEvidence = RoundEvidence(
        roundId = roundId,
        operationId = 1L,
        revision = 1L,
        primary = ProbeAttemptOutcome(ProbeDestination.PRIMARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, false, false, 80L),
        secondary = ProbeAttemptOutcome(ProbeDestination.SECONDARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, false, false, 80L),
        startedElapsedMs = nowMs - 80L,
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
        startedElapsedMs = nowMs - 50L,
        finishedElapsedMs = nowMs,
        probe = ActiveProbe.success(50L),
        cancelled = false,
    )

    @Test
    fun def01_releasePolicyAndSnapshotParityBlockPersistedDebugConsentsWhileEnablingOptInBase() {
        assertTrue(AdaptiveFeatures.enabled)
        assertFalse(AppSettings().adaptiveRecovery)

        val migratedFromDebug = AppSettings(
            adaptiveRecovery = true,
            autoFailoverEnabled = true,
            adaptiveOtherGroups = true,
            adaptiveRemember = true,
            adaptiveCarrierHint = true,
        ).withDualSlotConsent(true)
            .withAutoNativeHy2Consent(true)
            .withExperimentsConsent(true)

        val resolved = AdaptiveEffectivePolicy.resolve(
            settings = migratedFromDebug,
            isDebugBuild = false,
            configuredMaxSlots = 2,
            nativeHy2GateEnabled = true,
            nativeNonBaseGateEnabled = true,
        )
        val fromSnapshot = AdaptivePolicySnapshot.capture(migratedFromDebug).toEffectivePolicy(
            isDebugBuild = false,
            configuredMaxSlots = 2,
            nativeHy2GateEnabled = true,
            nativeNonBaseGateEnabled = true,
        )

        assertEquals(resolved, fromSnapshot)
        assertTrue(resolved.adaptiveRecovery)
        assertEquals(1, resolved.maxProbeSlots)
        assertFalse(resolved.experimentsAllowed)
        assertFalse(resolved.dualSlotAllowed)
        assertFalse(resolved.autoNativeHy2Allowed)
        assertFalse(resolved.autoNativeNonBaseAllowed)
        assertTrue(resolved.isStrategyAllowed(StrategyId.BASE, isDebugBuild = false, requireAdaptiveRecovery = true))
        for (nonBase in StrategyId.entries.filter { it != StrategyId.BASE }) {
            assertFalse(
                "Release policy must reject $nonBase even with migrated Debug consents",
                resolved.isStrategyAllowed(nonBase, isDebugBuild = false, requireAdaptiveRecovery = true),
            )
        }
    }

    @Test
    fun def02_markRepairSucceededExitsRepairPhaseIntoVerifyAfterFullProfileReconnect() {
        val pA = vless("pA", "a.example.org")
        val settings = AppSettings(selectedProfileId = pA.id, adaptiveRecovery = true, autoFailoverEnabled = true)
        val keyA = AdaptiveRuntime.buildActiveCandidateKey(pA, settings)
        val session = AdaptiveSession()
        session.startManualSession(
            rootProfileId = pA.id,
            rootGroupId = "g1",
            activeProfileId = pA.id,
            activeKey = keyA,
            settings = settings,
            linkUsable = true,
            linkValidated = true,
            linkEpoch = 1L,
            linkStableAtElapsedMs = 0L,
            nowElapsedMs = 1_000L,
        )

        val controller = AdaptiveController(planWave = { _, _ -> PlannedWave(emptyList(), 0, false, null, false) })
        val repairTr = controller.reduce(session.state, AdaptiveEvent.LocalFault(cleanupConfirmed = true), 2_000L)
        assertTrue(session.updateState(session.sessionEpoch, session.ownerEpoch, repairTr.state))
        assertEquals(AdaptivePhase.REPAIR, session.state.phase)

        val afterReconnect = session.markRepairSucceeded(session.sessionEpoch, nowElapsedMs = 3_500L)
        assertNotNull(afterReconnect)
        assertEquals(AdaptivePhase.VERIFY, afterReconnect!!.phase)
        assertEquals(AdaptivePhase.VERIFY, session.state.phase)
    }

    @Test
    fun def03_asyncNarrowPolicyBeforeSyncEnvironmentStillCancelsActiveSearch() = runBlocking {
        val group = SubscriptionGroup("g1", "Main")
        val group2 = SubscriptionGroup("g2", "Backup")
        val pA = vless("pA", "a.example.org", "g1")
        val pB = vless("pB", "b.example.org", "g2")
        val initialSettings = AppSettings(
            selectedProfileId = pA.id,
            adaptiveRecovery = true,
            autoFailoverEnabled = true,
            adaptiveOtherGroups = true,
        )
        val narrowedSettings = initialSettings.copy(adaptiveOtherGroups = false)
        val keyA = AdaptiveRuntime.buildActiveCandidateKey(pA, initialSettings)
        val session = AdaptiveSession()
        var now = 10_000L
        session.startManualSession(pA.id, "g1", pA.id, keyA, initialSettings, true, true, 1L, 0L, nowElapsedMs = now)

        val trialStarted = CompletableDeferred<Unit>()
        val trialCancelled = CompletableDeferred<Unit>()
        val linkSnap = AdaptiveLinkSnapshot(
            registrationEpoch = 1L,
            linkEpoch = 1L,
            networkHandle = 55L,
            changedAtElapsedMs = 0L,
        )
        val linkElig = AdaptiveLinkEligibility.Eligible(
            validated = true,
            reason = AdaptiveReason.NONE,
            networkHandle = 55L,
            pingNetworkType = PingNetworkType.WIFI,
            weakNetworkHint = false,
        )

        var currentSettings = initialSettings
        val runtime = AdaptiveRuntime(
            session = session,
            sessionEpoch = session.sessionEpoch,
            ownerEpoch = session.ownerEpoch,
            scope = this,
            onWake = {},
            readLibrary = { AdaptiveLibrarySnapshot(listOf(group, group2), listOf(pA, pB), currentSettings, "s1") },
            runControlProbe = { reqId -> transportRound(reqId, now) },
            runTrial = { _, _, _, _ ->
                trialStarted.complete(Unit)
                try {
                    CompletableDeferred<Unit>().await()
                } finally {
                    trialCancelled.complete(Unit)
                }
                TrialExecutionResult(AdaptiveOutcome.CANCELLED, now)
            },
            onPublish = {},
            nowElapsedMs = { now },
            dryRunSwitch = false,
        )

        runtime.syncEnvironment(AdaptiveEnvironmentSnapshot(initialSettings, linkElig, linkSnap, false, false, "s1"), now)
        runtime.onMainRoundCompleted(transportRound(1L, now + 50L), keyA, now + 50L)
        now += 3_200L
        runtime.onMainRoundCompleted(transportRound(2L, now + 50L), keyA, now + 50L)
        now += 50L
        assertEquals(AdaptivePhase.SEARCH, runtime.currentState.phase)
        withTimeout(3_000L) { trialStarted.await() }

        // Simulate commandReceiver calling session.narrowPolicy asynchronously BEFORE syncEnvironment runs.
        currentSettings = narrowedSettings
        val asyncOutcome = session.narrowPolicy(narrowedSettings)
        assertNotNull(asyncOutcome)
        assertTrue(asyncOutcome!!.scopeNarrowed)

        // Now syncEnvironment runs with the already-narrowed settings: must still cancel the in-flight trial!
        runtime.syncEnvironment(AdaptiveEnvironmentSnapshot(narrowedSettings, linkElig, linkSnap, false, false, "s1"), now + 100L)
        withTimeout(3_000L) { trialCancelled.await() }
        assertTrue(trialCancelled.isCompleted)
        assertTrue(runtime.currentState.inFlight.isEmpty())
        runtime.closeOwner()
    }

    @Test
    fun def07_promoteBackFromBackupBToOriginalRootAIsAllowedAfterOwnPromotion() = runBlocking {
        val group = SubscriptionGroup("g1", "Main")
        val pA = vless("pA", "a.example.org")
        val pB = vless("pB", "b.example.org")
        val settings = AppSettings(selectedProfileId = pA.id, adaptiveRecovery = true, autoFailoverEnabled = true)
        val keyA = AdaptiveRuntime.buildActiveCandidateKey(pA, settings)
        val keyB = AdaptiveRuntime.buildActiveCandidateKey(pB, settings)
        val session = AdaptiveSession()
        session.startManualSession(pA.id, "g1", pA.id, keyA, settings, true, true, 1L, 0L, nowElapsedMs = 1_000L)
        assertTrue(session.recordOwnPromotion(session.sessionEpoch, session.ownerEpoch, pB.id, keyB.fingerprint))
        assertEquals(pB.id, session.expectedSelectedProfileId)

        val runtime = AdaptiveRuntime(
            session = session,
            sessionEpoch = session.sessionEpoch,
            ownerEpoch = session.ownerEpoch,
            scope = this,
            onWake = {},
            readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(pA, pB), settings, "s1") },
            runControlProbe = { reqId -> successRound(reqId, 20_000L) },
            runTrial = { _, _, _, _ -> TrialExecutionResult(AdaptiveOutcome.CANCELLED, 20_000L) },
            onPublish = {},
            nowElapsedMs = { 20_000L },
            dryRunSwitch = false,
        )

        val recovery = RecoveryCoordinator { 20_000L }.apply {
            update(PhysicalLink("wifi-1", "WIFI", validated = true))
        }
        val ticket = recovery.take()
        val stableTracker = StableConfirmationTracker()
        val promotedIds = mutableListOf<String>()

        val ctx = MonitorRoundContext(
            opId = 3L,
            ticket = ticket,
            coordinatorIdentity = CoordinatorIdentity(recovery),
            bridgeGeneration = 1L,
            sessionEpoch = session.sessionEpoch,
            ownerEpoch = session.ownerEpoch,
            linkEpoch = 1L,
            policyDigest = session.policy!!.effectiveSettingsDigest,
            adaptiveActive = true,
            healthOnly = false,
            roundId = 1L,
        )

        // Two confirmed rounds on pA (10s+ apart) while expectedSelectedProfileId is pB -> must promote pA!
        MonitorRoundAdmission.applyAdaptiveFollowUp(
            context = ctx,
            evidence = successRound(1L, 20_000L),
            activeKey = keyA,
            profileId = pA.id,
            nowRoundMs = 20_000L,
            fallbackWaitMs = 15_000L,
            adaptiveSession = session,
            adaptiveRuntime = runtime,
            stableTracker = stableTracker,
            isRoundCurrent = { true },
            readLiveSettings = { settings.copy(selectedProfileId = pB.id) },
            onRecordHistorySuccess = { _, _, _ -> },
            onPromoteProfile = { _, _, _ ->
                promotedIds.add(pA.id)
                true
            },
            onPromotionRecorded = {},
        )
        MonitorRoundAdmission.applyAdaptiveFollowUp(
            context = ctx.copy(roundId = 2L),
            evidence = successRound(2L, 35_000L),
            activeKey = keyA,
            profileId = pA.id,
            nowRoundMs = 35_000L,
            fallbackWaitMs = 15_000L,
            adaptiveSession = session,
            adaptiveRuntime = runtime,
            stableTracker = stableTracker,
            isRoundCurrent = { true },
            readLiveSettings = { settings.copy(selectedProfileId = pB.id) },
            onRecordHistorySuccess = { _, _, _ -> },
            onPromoteProfile = { _, _, _ ->
                promotedIds.add(pA.id)
                true
            },
            onPromotionRecorded = {},
        )

        assertEquals(listOf(pA.id), promotedIds)
        assertEquals(pA.id, session.expectedSelectedProfileId)
        runtime.closeOwner()
    }

    @Test
    fun vpn03_alwaysOnBaselineStopIdDoesNotBlockAdaptiveSwitchWhileNewerStopDoes() {
        val group = SubscriptionGroup("g1", "Main")
        val pA = vless("pA", "a.example.org")
        val pB = vless("pB", "b.example.org")
        val settings = AppSettings(selectedProfileId = pA.id, adaptiveRecovery = true, autoFailoverEnabled = true)
        val keyA = AdaptiveRuntime.buildActiveCandidateKey(pA, settings)
        val keyB = AdaptiveRuntime.buildActiveCandidateKey(pB, settings)
        val session = AdaptiveSession()
        session.startManualSession(pA.id, "g1", pA.id, keyA, settings, true, true, 1L, 0L, nowElapsedMs = 1_000L)

        val recovery = RecoveryCoordinator { 10_000L }.apply {
            update(PhysicalLink("wifi-1", "WIFI", validated = true))
        }
        val ticket = recovery.take()
        val policy = session.policy!!
        val tunPolicy = TunPolicy.resolve(settings, ownUid = 42) { null }
        val lib = AdaptiveLibrarySnapshot(listOf(group), listOf(pA, pB), settings, stamp = "s1")
        val candidate = PlannedCandidate(
            profileId = pB.id,
            groupId = group.id,
            key = keyB,
            outer = com.mirage.vpn.data.OuterTransport.TCP,
            endpointKey = "epB",
            credentialKey = "crB",
            ordinal = 0,
        )
        val token = AttemptToken(
            sessionEpoch = session.sessionEpoch,
            ownerEpoch = session.ownerEpoch,
            opId = 1L,
            registrationEpoch = 1L,
            linkEpoch = 1L,
            coordinatorIdentity = CoordinatorIdentity(recovery),
            ticketRevision = ticket.revision,
            bridgeGeneration = 1L,
            settingsDigest = policy.effectiveSettingsDigest,
            sourceFingerprint = keyA.fingerprint,
            selectedAtPlan = pA.id,
            candidateKey = keyB,
            requestId = 9L,
        )
        val decision = AdaptiveDecision(
            token = token,
            candidate = candidate,
            trialFinishedElapsedMs = 10_000L,
            rootProfileId = pA.id,
            rootGroupId = group.id,
            activeProfileId = pA.id,
            expectedPolicy = policy,
            expectedNetworkHandle = 77L,
            coordinator = recovery,
            ticket = ticket,
            acceptedCommandId = 0L, // Always-on start
            wasValidated = true,
            fromHeld = false,
            baselineStopId = 5L, // Historical stop:<5> predating Always-on
        )
        val basePre = AdaptivePreAdoptInput(
            allProbeSlotsClean = true,
            pendingStopId = 5L,
            lastStartId = null,
            library = lib,
            recheckedLibraryStamp = "s1",
            resolvedTunPolicy = tunPolicy,
            tunMatchesCurrent = true,
            runtimeRunningWithSocks = true,
            runtimeHeldWithValidTun = false,
            liveLinkEligibility = AdaptiveLinkEligibility.Eligible(true, AdaptiveReason.NONE, 77L, PingNetworkType.WIFI, false),
            nowElapsedMs = 11_000L,
            nowEpochSec = 1_000L,
            nativeHy2Allowed = false,
            hasPendingStart = false,
        )

        // Historical stop id == baselineStopId must NOT reject Always-on adaptive switch.
        val valid = decision.validateBeforeNetworkLock(basePre)
        assertTrue("Expected Valid for historical stop id <= baselineStopId, got $valid", valid is AdaptivePreAdoptResult.Valid)

        // Newer stop id > baselineStopId MUST reject.
        val newerStop = decision.validateBeforeNetworkLock(basePre.copy(pendingStopId = 6L))
        assertEquals(AdaptivePreAdoptResult.Rejected(AdaptiveSwitchRejection.MANUAL_COMMAND_PENDING), newerStop)

        // Read failure (-1L) MUST fail closed.
        val readFailure = decision.validateBeforeNetworkLock(basePre.copy(pendingStopId = -1L))
        assertEquals(AdaptivePreAdoptResult.Rejected(AdaptiveSwitchRejection.MANUAL_COMMAND_PENDING), readFailure)

        // Post-adopt guard must apply the same rule.
        val adoptedOwner = session.markSwitchAdopted(session.sessionEpoch, session.ownerEpoch, 11_000L)!!
        val basePost = AdaptivePostAdoptInput(
            hasPendingStart = false,
            pendingStopId = 5L,
            lastStartId = null,
            liveSettings = settings,
            session = session,
            adoptedOwnerEpoch = adoptedOwner,
            tunMatchesCurrent = true,
            trackerSnapshot = AdaptiveLinkSnapshot(1L, 1L, 77L, null, null, false, 0L),
            physicalNetworkMatches = true,
            liveLinkEligibility = AdaptiveLinkEligibility.Eligible(true, AdaptiveReason.NONE, 77L, PingNetworkType.WIFI, false),
            nativeHy2Allowed = false,
        )
        assertNull(decision.validatePostAdopt(basePost))
        assertEquals(AdaptiveSwitchRejection.MANUAL_COMMAND_PENDING, decision.validatePostAdopt(basePost.copy(pendingStopId = 6L)))
        assertEquals(AdaptiveSwitchRejection.MANUAL_COMMAND_PENDING, decision.validatePostAdopt(basePost.copy(pendingStopId = -1L)))
    }
}
