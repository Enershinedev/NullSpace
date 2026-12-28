package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.BuildConfig
import com.mirage.vpn.core.ActiveProbe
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
import com.mirage.vpn.data.CandidateKey
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.OuterTransport
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.SplitTunnelMode
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.parser.SubscriptionParser
import com.mirage.vpn.vpn.PhysicalLink
import com.mirage.vpn.vpn.RecoveryCoordinator
import com.mirage.vpn.vpn.TunOwner
import com.mirage.vpn.vpn.TunPolicy
import com.mirage.vpn.vpn.TunnelCommands
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable

class AdaptiveDecisionTest {
    @Test
    fun finalGateRejectsChangesDuringPlanValidationBeforeAdopt() {
        val f = createFixture()
        val initial = f.preAdoptInput
        val library = checkNotNull(initial.library)
        fun rejected(live: AdaptivePreAdoptInput) =
            (f.decision.recheckAfterPlan(initial, live) as AdaptivePreAdoptResult.Rejected).rejection

        assertPreAdoptPolicy(f.decision.recheckAfterPlan(initial, initial))
        assertEquals(AdaptiveSwitchRejection.MANUAL_COMMAND_PENDING, rejected(initial.copy(pendingStopId = 11L)))
        assertEquals(AdaptiveSwitchRejection.MANUAL_COMMAND_PENDING, rejected(initial.copy(hasPendingStart = true)))
        assertEquals(AdaptiveSwitchRejection.LIBRARY_STAMP_CHANGED, rejected(initial.copy(
            library = library.copy(stamp = "new"), recheckedLibraryStamp = "new",
        )))
        assertEquals(AdaptiveSwitchRejection.POLICY_CHANGED, rejected(initial.copy(
            library = library.copy(settings = library.settings.copy(adaptiveRecovery = false)),
        )))
        assertEquals(AdaptiveSwitchRejection.TRIAL_STALE, rejected(initial.copy(nowElapsedMs = 26_501L)))
    }


    private fun vlessProfile(id: String, host: String, port: Int = 443, groupId: String = "g1"): VpnProfile {
        val rawUri = "vless://11111111-1111-1111-1111-111111111111@$host:$port" +
            "?encryption=none&security=tls&type=tcp&sni=$host#$id"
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

    private fun plannedCandidate(
        profile: VpnProfile,
        strategyId: StrategyId = StrategyId.BASE,
        engineKind: EngineKind = EngineKind.XRAY,
        ordinal: Int = 0,
        expiresElapsedMs: Long? = null,
    ): PlannedCandidate = PlannedCandidate(
        key = CandidateKey(
            fingerprint = AdaptiveHmac.profileFingerprint(profile),
            strategyId = strategyId,
            engineKind = engineKind,
        ),
        profileId = profile.id,
        groupId = profile.subscriptionId,
        outer = OuterTransport.TCP,
        endpointKey = profile.address,
        credentialKey = "cred-${profile.id}",
        ordinal = ordinal,
        expiresElapsedMs = expiresElapsedMs,
    )

    private fun tunPolicy(settings: AppSettings, appUid: Int = 10100): TunPolicy =
        TunPolicy.resolve(settings, ownUid = 42) { pkg ->
            when (pkg) {
                "com.example.app" -> appUid
                else -> null
            }
        }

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

    private fun successEvidence(roundId: Long, startMs: Long, endMs: Long): RoundEvidence = RoundEvidence(
        roundId = roundId,
        operationId = 1L,
        revision = 1L,
        primary = ProbeAttemptOutcome(ProbeDestination.PRIMARY, ProbeVerdict.SUCCESS, ProbeStage.HTTP, false, false, 35L),
        secondary = null,
        startedElapsedMs = startMs,
        finishedElapsedMs = endMs,
        probe = ActiveProbe.success(35L),
        cancelled = false,
    )

    private data class SwitchFixture(
        val group: SubscriptionGroup,
        val profileA: VpnProfile,
        val profileB: VpnProfile,
        val settings: AppSettings,
        val policySnapshot: AdaptivePolicySnapshot,
        val tunOwner: TunOwner<Closeable>,
        val tunFd: Closeable,
        val tunPolicy: TunPolicy,
        val recovery: RecoveryCoordinator,
        val ticket: RecoveryCoordinator.Ticket,
        val linkSnapshot: AdaptiveLinkSnapshot,
        val linkEligibility: AdaptiveLinkEligibility.Eligible,
        val session: AdaptiveSession,
        val candidateB: PlannedCandidate,
        val decision: AdaptiveDecision,
        val preAdoptInput: AdaptivePreAdoptInput,
        val networkInput: AdaptiveNetworkCheckInput,
    )

    private fun createFixture(
        nowElapsedMs: Long = 20_000L,
        nowEpochSec: Long = 1_700_000_000L,
        validated: Boolean = false,
        settings: AppSettings = AppSettings(
            selectedProfileId = "A",
            adaptiveRecovery = true,
            autoFailoverEnabled = true,
            splitTunnelEnabled = true,
            splitTunnelMode = SplitTunnelMode.EXCLUDE,
            excludedApps = setOf("com.example.app"),
        ),
        opId: Long = 1L,
    ): SwitchFixture {
        val group = SubscriptionGroup(id = "g1", name = "Main")
        val profileA = vlessProfile("A", "node-a.example.org")
        val profileB = vlessProfile("B", "node-b.example.org")
        val policySnapshot = AdaptivePolicySnapshot.capture(settings)
        val resolvedTun = tunPolicy(settings)
        val tunOwner = TunOwner<Closeable>()
        val tunFd = tunOwner.acquire(resolvedTun, { true }) { Closeable {} }

        val recovery = RecoveryCoordinator { nowElapsedMs }
        recovery.update(PhysicalLink("cell-1", "CELLULAR", validated))
        val ticket = recovery.take()

        val linkSnapshot = AdaptiveLinkSnapshot(
            registrationEpoch = 3L,
            linkEpoch = 7L,
            networkHandle = 100L,
            changedAtElapsedMs = 1_000L,
        )
        val linkEligibility = AdaptiveLinkEligibility.Eligible(
            validated = validated,
            reason = if (validated) AdaptiveReason.NONE else AdaptiveReason.UNVALIDATED,
            networkHandle = 100L,
            pingNetworkType = PingNetworkType.CELLULAR,
            weakNetworkHint = !validated,
        )

        val candidateB = plannedCandidate(profileB)
        val activeKeyA = AdaptiveRuntime.buildActiveCandidateKey(profileA, settings)
        val session = AdaptiveSession()
        val controller = AdaptiveController(
            planWave = { _, _ -> PlannedWave(listOf(candidateB), 0, false, null, true) },
            dryRunSwitch = false,
        )
        session.startManualSession(
            rootProfileId = profileA.id,
            rootGroupId = group.id,
            activeProfileId = profileA.id,
            activeKey = activeKeyA,
            settings = settings,
            linkUsable = true,
            linkValidated = validated,
            linkEpoch = 7L,
            linkStableAtElapsedMs = 2_000L,
            controller = controller,
            nowElapsedMs = 5_000L,
        )
        // Drive session into SWITCH phase so it matches pre-adopt runtime state.
        var st = session.state
        st = controller.reduce(st, AdaptiveEvent.MainRoundCompleted(bothTransportEvidence(1L, 10_000L, 10_100L), activeKeyA), 10_100L).state
        val searchTr = controller.reduce(st, AdaptiveEvent.MainRoundCompleted(bothTransportEvidence(2L, 13_200L, 13_300L), activeKeyA), 13_300L)
        st = searchTr.state
        val ctrlReq = searchTr.effects.filterIsInstance<AdaptiveEffect.ProbeCurrent>().single().requestId
        val trialReq = searchTr.effects.filterIsInstance<AdaptiveEffect.LaunchTrial>().single().requestId
        st = controller.reduce(st, AdaptiveEvent.TrialCompleted(trialReq, AdaptiveOutcome.VERIFIED, 18_500L), 18_500L).state
        st = controller.reduce(st, AdaptiveEvent.ControlProbeCompleted(ctrlReq, bothTransportEvidence(ctrlReq, 13_300L, 19_000L)), 19_000L).state
        assertEquals(AdaptivePhase.SWITCH, st.phase)
        assertTrue(session.updateState(session.sessionEpoch, session.ownerEpoch, st))

        val token = AttemptToken(
            sessionEpoch = session.sessionEpoch,
            ownerEpoch = session.ownerEpoch,
            opId = opId,
            registrationEpoch = linkSnapshot.registrationEpoch,
            linkEpoch = linkSnapshot.linkEpoch,
            coordinatorIdentity = CoordinatorIdentity(recovery),
            ticketRevision = ticket.revision,
            bridgeGeneration = 5L,
            settingsDigest = policySnapshot.effectiveSettingsDigest,
            sourceFingerprint = AdaptiveHmac.profileFingerprint(profileA),
            selectedAtPlan = settings.selectedProfileId,
            candidateKey = candidateB.key,
            requestId = trialReq,
        )
        val decision = AdaptiveDecision(
            token = token,
            candidate = candidateB,
            trialFinishedElapsedMs = 18_500L,
            rootProfileId = profileA.id,
            rootGroupId = group.id,
            activeProfileId = profileA.id,
            expectedPolicy = policySnapshot,
            expectedNetworkHandle = 100L,
            coordinator = recovery,
            ticket = ticket,
            acceptedCommandId = 10L,
            wasValidated = validated,
        )
        val library = AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, profileB), settings, "stamp-1")
        val preAdoptInput = AdaptivePreAdoptInput(
            allProbeSlotsClean = true,
            pendingStopId = null,
            lastStartId = 10L,
            library = library,
            recheckedLibraryStamp = "stamp-1",
            resolvedTunPolicy = resolvedTun,
            tunMatchesCurrent = tunOwner.matchesCurrent(resolvedTun) { true },
            runtimeRunningWithSocks = true,
            liveLinkEligibility = linkEligibility,
            nowElapsedMs = nowElapsedMs,
            nowEpochSec = nowEpochSec,
            nativeHy2Allowed = false,
        )
        val networkInput = AdaptiveNetworkCheckInput(
            trackerSnapshot = linkSnapshot,
            livePhysicalHandle = 100L,
            recovery = recovery,
            bridgeGeneration = 5L,
        )
        return SwitchFixture(
            group = group,
            profileA = profileA,
            profileB = profileB,
            settings = settings,
            policySnapshot = policySnapshot,
            tunOwner = tunOwner,
            tunFd = tunFd,
            tunPolicy = resolvedTun,
            recovery = recovery,
            ticket = ticket,
            linkSnapshot = linkSnapshot,
            linkEligibility = linkEligibility,
            session = session,
            candidateB = candidateB,
            decision = decision,
            preAdoptInput = preAdoptInput,
            networkInput = networkInput,
        )
    }

    @Test
    fun adoptAtoB_preservesTunFd_andVerifiesThroughMainSocks() = runBlocking {
        val f = createFixture(validated = false)
        val commands = TunnelCommands(this)
        commands.submit(startId = 1) {}
        assertTrue(commands.isCurrent(1L))

        val pre = f.decision.validateBeforeNetworkLock(f.preAdoptInput)
        if (!BuildConfig.DEBUG) {
            assertPreAdoptPolicy(pre)
            assertTrue(commands.isCurrent(1L))
            commands.close()
            return@runBlocking
        }
        assertTrue("Expected valid pre-adopt, got $pre", pre is AdaptivePreAdoptResult.Valid)

        val switchJob = Job()
        var cancelledReloads = false
        val oldOwner = f.session.ownerEpoch
        val adopt = f.decision.commitIfCurrentLocked(
            commands = commands,
            expected = 1L,
            operation = switchJob,
            onAccepted = { cancelledReloads = true },
            networkInput = f.networkInput,
            commitInput = AdaptiveCommitCheckInput(true, "A", f.session, 20_000L),
        )
        assertTrue("Expected Adopted, got $adopt", adopt is AdaptiveAdoptResult.Adopted)
        assertEquals(2L, (adopt as AdaptiveAdoptResult.Adopted).newOpId)
        assertTrue(cancelledReloads)
        assertFalse(commands.isCurrent(1L))
        assertTrue(commands.isCurrent(2L))
        assertFalse("Old ownerEpoch must be invalidated upon adopt", f.session.isOwnerCurrent(f.session.sessionEpoch, oldOwner))

        // TUN acquire must reuse the exact same fd object without closing it.
        val reused = f.tunOwner.acquire(f.tunPolicy, { true }) { error("Must not establish new TUN") }
        assertSame(f.tunFd, reused)

        // Core & HEV start succeeds -> VERIFY phase with B as active profile.
        val verifyState = f.session.markSwitchSucceeded(
            expectedSessionEpoch = f.session.sessionEpoch,
            newActiveProfileId = f.profileB.id,
            newActiveKey = f.candidateB.key,
            nowElapsedMs = 20_500L,
        )
        assertNotNull(verifyState)
        assertEquals(AdaptivePhase.VERIFY, verifyState!!.phase)
        assertEquals("B", verifyState.activeProfileId)
        assertEquals(f.candidateB.key, verifyState.activeKey)

        // Main SOCKS 204 confirms recovery -> WATCH.
        val newOwner = f.session.transferOwnership()
        val controller = AdaptiveController(planWave = { _, _ -> PlannedWave(emptyList(), 0, false, null, false) })
        val watchTr = controller.reduce(
            f.session.state,
            AdaptiveEvent.MainRoundCompleted(successEvidence(10L, 22_000L, 22_050L), f.candidateB.key),
            22_050L,
        )
        assertTrue(f.session.updateState(f.session.sessionEpoch, newOwner, watchTr.state))
        assertEquals(AdaptivePhase.WATCH, f.session.state.phase)
        assertEquals("B", f.session.state.activeProfileId)

        commands.close()
    }

    @Test
    fun preAdoptRejections_coverProfileRemoval_stamp_userSelection_uid_dns_stale_slots_andManualCommands() {
        val f = createFixture()

        // 1. Unclean probe slots.
        assertEquals(
            AdaptiveSwitchRejection.PROBE_SLOTS_UNCLEAN,
            (f.decision.validateBeforeNetworkLock(f.preAdoptInput.copy(allProbeSlotsClean = false)) as AdaptivePreAdoptResult.Rejected).rejection,
        )

        // 2. Pending STOP command.
        assertEquals(
            AdaptiveSwitchRejection.MANUAL_COMMAND_PENDING,
            (f.decision.validateBeforeNetworkLock(f.preAdoptInput.copy(pendingStopId = 11L)) as AdaptivePreAdoptResult.Rejected).rejection,
        )

        // 3. Newer manual START command queued.
        assertEquals(
            AdaptiveSwitchRejection.MANUAL_COMMAND_PENDING,
            (f.decision.validateBeforeNetworkLock(f.preAdoptInput.copy(lastStartId = 11L)) as AdaptivePreAdoptResult.Rejected).rejection,
        )

        // 4. Library stamp changed mid-check.
        assertEquals(
            AdaptiveSwitchRejection.LIBRARY_STAMP_CHANGED,
            (f.decision.validateBeforeNetworkLock(f.preAdoptInput.copy(recheckedLibraryStamp = "stamp-2")) as AdaptivePreAdoptResult.Rejected).rejection,
        )

        // 5. Profile B deleted from library.
        val libWithoutB = f.preAdoptInput.library!!.copy(profiles = listOf(f.profileA))
        assertEquals(
            AdaptiveSwitchRejection.PROFILE_MISSING,
            (f.decision.validateBeforeNetworkLock(f.preAdoptInput.copy(library = libWithoutB)) as AdaptivePreAdoptResult.Rejected).rejection,
        )

        // 6. Profile B modified (fingerprint changed).
        val modifiedB = f.profileB.copy(port = 8443)
        val libModifiedB = f.preAdoptInput.library.copy(profiles = listOf(f.profileA, modifiedB))
        assertEquals(
            AdaptiveSwitchRejection.FINGERPRINT_CHANGED,
            (f.decision.validateBeforeNetworkLock(f.preAdoptInput.copy(library = libModifiedB)) as AdaptivePreAdoptResult.Rejected).rejection,
        )

        // 7. Group expired.
        val expiredGroup = f.group.copy(expireEpochSec = f.preAdoptInput.nowEpochSec)
        val libExpired = f.preAdoptInput.library.copy(subscriptions = listOf(expiredGroup))
        assertEquals(
            AdaptiveSwitchRejection.GROUP_MISSING_OR_EXPIRED,
            (f.decision.validateBeforeNetworkLock(f.preAdoptInput.copy(library = libExpired)) as AdaptivePreAdoptResult.Rejected).rejection,
        )

        // 8. User selected another profile in UI.
        val libUserSelectedC = f.preAdoptInput.library.copy(settings = f.settings.copy(selectedProfileId = "C"))
        assertEquals(
            AdaptiveSwitchRejection.USER_SELECTION_CHANGED,
            (f.decision.validateBeforeNetworkLock(f.preAdoptInput.copy(library = libUserSelectedC)) as AdaptivePreAdoptResult.Rejected).rejection,
        )

        // 9. DNS changed -> settingsDigest mismatch.
        val dnsChangedSettings = f.settings.copy(dnsServer = "9.9.9.9")
        val libDnsChanged = f.preAdoptInput.library.copy(settings = dnsChangedSettings)
        assertEquals(
            AdaptiveSwitchRejection.POLICY_CHANGED,
            (f.decision.validateBeforeNetworkLock(f.preAdoptInput.copy(library = libDnsChanged)) as AdaptivePreAdoptResult.Rejected).rejection,
        )

        // 10. App UID changed -> TunPolicy mismatch -> early reject without recreating TUN.
        val changedUidPolicy = tunPolicy(f.settings, appUid = 10999)
        assertFalse(f.tunOwner.matchesCurrent(changedUidPolicy) { true })
        assertEquals(
            AdaptiveSwitchRejection.TUN_POLICY_CHANGED,
            (f.decision.validateBeforeNetworkLock(
                f.preAdoptInput.copy(resolvedTunPolicy = changedUidPolicy, tunMatchesCurrent = false),
            ) as AdaptivePreAdoptResult.Rejected).rejection,
        )

        // 10b. Dormant split-tunnel list edit (allowedApps while active mode is EXCLUDE) does NOT reject pre-adopt.
        val dormantChangedSettings = f.settings.copy(allowedApps = setOf("com.dormant.browser"))
        val libDormantChanged = f.preAdoptInput.library.copy(settings = dormantChangedSettings)
        assertPreAdoptPolicy(f.decision.validateBeforeNetworkLock(f.preAdoptInput.copy(library = libDormantChanged)))

        // 11. Trial result older than 8 s -> stale.
        assertEquals(
            AdaptiveSwitchRejection.TRIAL_STALE,
            (f.decision.validateBeforeNetworkLock(f.preAdoptInput.copy(nowElapsedMs = 18_500L + 8_001L)) as AdaptivePreAdoptResult.Rejected).rejection,
        )

        // 12. Native Hy2 disabled gate.
        val hy2 = hy2GeckoProfile("H", "hy2.example.org")
        val hy2Decision = f.decision.copy(candidate = plannedCandidate(hy2, engineKind = EngineKind.NATIVE_HY2))
        assertEquals(
            AdaptiveSwitchRejection.NATIVE_HY2_DISABLED,
            (hy2Decision.validateBeforeNetworkLock(f.preAdoptInput.copy(nativeHy2Allowed = false)) as AdaptivePreAdoptResult.Rejected).rejection,
        )
    }

    @Test
    fun networkAndCommandRaces_rejectBeforeAdopt_andRestoreSwitchBudget() = runBlocking {
        val f = createFixture()
        val commands = TunnelCommands(this)
        commands.submit(startId = 1) {}

        // 1. SIM / route handoff changes linkEpoch.
        val handoffSnap = f.linkSnapshot.copy(linkEpoch = f.linkSnapshot.linkEpoch + 1)
        val rLink = f.decision.commitIfCurrentLocked(
            commands, 1L, Job(), {},
            f.networkInput.copy(trackerSnapshot = handoffSnap),
            AdaptiveCommitCheckInput(true, "A", f.session, 20_000L),
        )
        assertEquals(AdaptiveSwitchRejection.LINK_CHANGED, (rLink as AdaptiveAdoptResult.Rejected).rejection)

        // 2. Replaced RecoveryCoordinator instance with same revision number.
        val otherRecovery = RecoveryCoordinator { 20_000L }.also { it.update(PhysicalLink("cell-1", "CELLULAR", false)) }
        val rCoord = f.decision.commitIfCurrentLocked(
            commands, 1L, Job(), {},
            f.networkInput.copy(recovery = otherRecovery),
            AdaptiveCommitCheckInput(true, "A", f.session, 20_000L),
        )
        assertEquals(AdaptiveSwitchRejection.COORDINATOR_CHANGED, (rCoord as AdaptiveAdoptResult.Rejected).rejection)

        // 3. Local fault raised on coordinator invalidates ticket.
        f.recovery.localSignal()
        val rLocal = f.decision.commitIfCurrentLocked(
            commands, 1L, Job(), {},
            f.networkInput,
            AdaptiveCommitCheckInput(true, "A", f.session, 20_000L),
        )
        assertEquals(AdaptiveSwitchRejection.TICKET_INVALID, (rLocal as AdaptiveAdoptResult.Rejected).rejection)
        f.recovery.take()

        // 4. Pre-adopt rejection restores preSwitchLedger so switch budget is not wasted.
        val controller = AdaptiveController(planWave = { _, _ -> PlannedWave(emptyList(), 0, false, null, false) })
        val rejectedTr = controller.reduce(f.session.state, AdaptiveEvent.AdmitRejected(AdaptiveReason.ROUTE_UNKNOWN), 20_100L)
        assertEquals(AdaptivePhase.WATCH, rejectedTr.state.phase)
        assertTrue(rejectedTr.state.ledger.canSwitch(20_100L))

        // 5. Manual STOP supersedes command before adopt.
        commands.submit(startId = 2) {}
        val rStop = f.decision.commitIfCurrentLocked(
            commands, 1L, Job(), {},
            f.networkInput,
            AdaptiveCommitCheckInput(true, "A", f.session, 20_000L),
        )
        assertEquals(AdaptiveSwitchRejection.COMMAND_SUPERSEDED, (rStop as AdaptiveAdoptResult.Rejected).rejection)
        commands.close()
    }

    @Test
    fun sameProfileWithDifferentProjectionIsDistinctKey_sameKeyIsRejected() = runBlocking {
        val f = createFixture()
        val commands = TunnelCommands(this)
        commands.submit(startId = 1) {}

        // Same profile A with identical key (BASE/XRAY) must be rejected.
        val sameKeyDecision = f.decision.copy(
            candidate = plannedCandidate(f.profileA, StrategyId.BASE, EngineKind.XRAY),
        )
        val sameKeyResult = sameKeyDecision.commitIfCurrentLocked(
            commands, 1L, Job(), {},
            f.networkInput,
            AdaptiveCommitCheckInput(true, "A", f.session, 20_000L),
        )
        assertEquals(if (BuildConfig.DEBUG) AdaptiveSwitchRejection.SCOPE_VIOLATION else AdaptiveSwitchRejection.STRATEGY_DISALLOWED, (sameKeyResult as AdaptiveAdoptResult.Rejected).rejection)

        // Same profile A with distinct projection key (TLS_RECORD_1/XRAY) is distinct and allowed to adopt
        // when TLS_RECORD_1 is enabled by the effective policy.
        AdaptiveRuntimeFeatures.setTlsRecordForTest(true)
        try {
            val distinctProjectionDecision = f.decision.copy(
                candidate = plannedCandidate(f.profileA, StrategyId.TLS_RECORD_1, EngineKind.XRAY),
            )
            val distinctResult = distinctProjectionDecision.commitIfCurrentLocked(
                commands, 1L, Job(), {},
                f.networkInput,
                AdaptiveCommitCheckInput(true, "A", f.session, 20_000L),
            )
            if (!BuildConfig.DEBUG) {
                assertEquals(AdaptiveAdoptResult.Rejected(AdaptiveSwitchRejection.STRATEGY_DISALLOWED), distinctResult)
                assertTrue(commands.isCurrent(1L))
                commands.close()
                return@runBlocking
            }
            assertTrue("Expected distinct projection key to adopt, got $distinctResult", distinctResult is AdaptiveAdoptResult.Adopted)
        } finally {
            AdaptiveRuntimeFeatures.setTlsRecordForTest(false)
        }
        commands.close()
    }

    @Test
    fun postAdoptFailure_holdsTunSafelyWithoutCascadingSwitch_andLateCallbacksAreIgnored() = runBlocking {
        val f = createFixture()
        val commands = TunnelCommands(this)
        commands.submit(startId = 1) {}
        val oldOwner = f.session.ownerEpoch

        val adopted = f.decision.commitIfCurrentLocked(
            commands, 1L, Job(), {},
            f.networkInput,
            AdaptiveCommitCheckInput(true, "A", f.session, 20_000L),
        )
        if (!BuildConfig.DEBUG) {
            assertEquals(AdaptiveAdoptResult.Rejected(AdaptiveSwitchRejection.STRATEGY_DISALLOWED), adopted)
            assertEquals(oldOwner, f.session.ownerEpoch)
            assertTrue(commands.isCurrent(1L))
            commands.close()
            return@runBlocking
        }
        assertTrue(adopted is AdaptiveAdoptResult.Adopted)

        // Late callback from old consumer (e.g. delayed active 204 or stale AdmitRejected) must be dropped.
        assertFalse(f.session.updateState(f.session.sessionEpoch, oldOwner, f.session.state.copy(phase = AdaptivePhase.WATCH)))
        assertEquals(AdaptivePhase.SWITCH, f.session.state.phase)

        // Failure after adopt with live TUN and clean stop -> HELD / BACKOFF with trafficHeld=true and B penalized 120s.
        val heldState = f.session.markSwitchFailed(
            expectedSessionEpoch = f.session.sessionEpoch,
            tunAlive = true,
            cleanupConfirmed = true,
            failedKey = f.candidateB.key,
            nowElapsedMs = 21_000L,
        )
        assertNotNull(heldState)
        assertTrue(heldState!!.held)
        assertTrue(heldState.trafficHeld)
        assertTrue(heldState.ledger.isBlocked(f.candidateB.key, 21_000L + 119_999L))
        commands.close()
    }

    @Test
    fun runtimeSwitchMode_triggersAdmit_andRollbackRestoresWouldSwitch() = runBlocking {
        val group = SubscriptionGroup(id = "g1", name = "Main")
        val profileA = vlessProfile("A", "node-a.example.org")
        val profileB = vlessProfile("B", "node-b.example.org")
        val settings = AppSettings(selectedProfileId = "A", adaptiveRecovery = true, autoFailoverEnabled = true)
        val activeKeyA = AdaptiveRuntime.buildActiveCandidateKey(profileA, settings)

        // 1. Test switch mode (dryRunSwitch = false) emits onAdmitSwitch instead of WouldSwitch.
        AdaptiveRuntimeFeatures.setDryRunSearchForTest(false)
        AdaptiveRuntimeFeatures.setTestSwitchForTest(true)
        try {
            if (!BuildConfig.DEBUG) {
                assertTrue(AdaptiveRuntimeFeatures.isDryRunSwitch)
                assertFalse(AdaptiveRuntimeFeatures.isTestSwitchEnabled)
                assertFalse(AdaptiveRuntimeFeatures.isAdaptiveRuntimeEnabled)
                return@runBlocking
            }
            assertFalse(AdaptiveRuntimeFeatures.isDryRunSwitch)
            val session = AdaptiveSession()
            session.startManualSession(
                rootProfileId = "A",
                rootGroupId = "g1",
                activeProfileId = "A",
                activeKey = activeKeyA,
                settings = settings,
                linkUsable = true,
                linkValidated = false,
                linkEpoch = 1L,
                linkStableAtElapsedMs = 1_000L,
                nowElapsedMs = 5_000L,
            )
            var now = 10_000L
            val admittedCandidates = mutableListOf<PlannedCandidate>()
            val runtime = AdaptiveRuntime(
                session = session,
                sessionEpoch = session.sessionEpoch,
                ownerEpoch = session.ownerEpoch,
                scope = this,
                onWake = {},
                readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, profileB), settings, "s1") },
                runControlProbe = { reqId -> bothTransportEvidence(reqId, now, now + 50L) },
                runTrial = { _, _, _, _ -> TrialExecutionResult(AdaptiveOutcome.VERIFIED, now + 40L) },
                onPublish = {},
                onAdmitSwitch = { cand, _, _ -> admittedCandidates.add(cand) },
                nowElapsedMs = { now },
                dryRunSwitch = AdaptiveRuntimeFeatures.isDryRunSwitch,
            )
            runtime.onMainRoundCompleted(bothTransportEvidence(1L, 10_000L, 10_100L), activeKeyA, 10_100L)
            now = 13_200L
            runtime.onMainRoundCompleted(bothTransportEvidence(2L, 13_200L, 13_300L), activeKeyA, 13_300L)
            repeat(6) { yield() }
            now = 13_400L
            runtime.drainEvents(now)

            assertEquals(1, admittedCandidates.size)
            assertEquals("B", admittedCandidates.single().profileId)
            assertEquals(0, session.wouldSwitches.size)
            assertEquals(AdaptivePhase.SWITCH, session.state.phase)

            // Rejecting before adopt via notifyAdmitRejected returns cleanly to WATCH without touching core.
            runtime.notifyAdmitRejected(AdaptiveReason.ROUTE_UNKNOWN)
            repeat(6) { yield() }
            runtime.drainEvents(now + 10L)
            assertEquals(AdaptivePhase.WATCH, session.state.phase)
            runtime.closeOwner()
        } finally {
            AdaptiveRuntimeFeatures.setTestSwitchForTest(false)
        }

        // 2. Rollback to dry-run restores WouldSwitch.
        AdaptiveRuntimeFeatures.setDryRunSearchForTest(true)
        try {
            assertTrue(AdaptiveRuntimeFeatures.isDryRunSwitch)
        } finally {
            AdaptiveRuntimeFeatures.setDryRunSearchForTest(false)
        }
    }

    @Test
    fun ownPromotionUnblocksSubsequentBToCWhileManualDAndDisableRetainAuthority() {
        val f = createFixture()
        val profileC = vlessProfile("C", "c.example.org")
        val fpA = AdaptiveHmac.profileFingerprint(f.profileA)
        val fpB = AdaptiveHmac.profileFingerprint(f.profileB)
        val settingsA = f.settings.copy(selectedProfileId = "A", adaptiveRecovery = true, autoFailoverEnabled = true)

        val session = AdaptiveSession()
        val keyA = CandidateKey(fpA, StrategyId.BASE, EngineKind.XRAY)
        val keyB = CandidateKey(fpB, StrategyId.BASE, EngineKind.XRAY)
        session.startManualSession(
            rootProfileId = "A",
            rootGroupId = f.group.id,
            activeProfileId = "A",
            activeKey = keyA,
            settings = settingsA,
            linkUsable = true,
            linkValidated = true,
            linkEpoch = 1L,
            linkStableAtElapsedMs = 0L,
            nowElapsedMs = 1_000L,
            initialSelectedProfileId = "A",
            initialSourceFingerprint = fpA,
        )
        assertEquals("A", session.expectedSelectedProfileId)

        // Two confirmed main-path successes on B separated by >= 10 s promote A -> B.
        val tracker = StableConfirmationTracker()
        val stableToken = StablePathToken(session.sessionEpoch, opId = 2L, linkEpoch = 1L, candidateKey = keyB)
        assertFalse(tracker.onSuccess(stableToken, 10_000L))
        assertFalse(tracker.onSuccess(stableToken, 19_999L))
        assertTrue(tracker.onSuccess(stableToken, 20_000L))

        val libBeforePromote = com.mirage.vpn.data.LibraryState(
            subscriptions = listOf(f.group),
            profiles = listOf(f.profileA, f.profileB, profileC),
            selectedProfileId = "A",
        )
        val libAfterPromote = AdaptiveProfilePromoter.applyPromotionToLibrary(
            state = libBeforePromote,
            settings = settingsA,
            expectedSelectedProfileId = session.expectedSelectedProfileId,
            expectedSourceFingerprint = session.expectedSourceFingerprint,
            activeProfileId = "B",
            expectedActiveFingerprint = fpB,
            expectedResetGeneration = settingsA.adaptiveResetGeneration,
        )
        assertEquals("B", libAfterPromote.selectedProfileId)
        assertTrue(session.recordOwnPromotion(session.sessionEpoch, session.ownerEpoch, "B", fpB))
        assertEquals("B", session.expectedSelectedProfileId)
        assertEquals(fpB, session.expectedSourceFingerprint)

        // Subsequent B -> C uses updated expectedSelectedProfileId ("B") and passes pre-adopt validation.
        val candC = plannedCandidate(profileC)
        val tokenBC = f.decision.token.copy(
            sourceFingerprint = fpB,
            selectedAtPlan = session.expectedSelectedProfileId,
            candidateKey = candC.key,
        )
        val decisionBC = f.decision.copy(
            token = tokenBC,
            candidate = candC,
            activeProfileId = "B",
        )
        val snapAfterPromote = AdaptiveLibrarySnapshot(
            subscriptions = listOf(f.group),
            profiles = listOf(f.profileA, f.profileB, profileC),
            settings = settingsA.copy(selectedProfileId = "B"),
            stamp = f.preAdoptInput.library!!.stamp,
        )
        assertPreAdoptPolicy(decisionBC.validateBeforeNetworkLock(f.preAdoptInput.copy(library = snapAfterPromote)))

        // If user manually selected D instead, decision B -> C is rejected with USER_SELECTION_CHANGED.
        val snapManualD = snapAfterPromote.copy(settings = settingsA.copy(selectedProfileId = "D"))
        val rejectedD = decisionBC.validateBeforeNetworkLock(f.preAdoptInput.copy(library = snapManualD))
        assertEquals(
            AdaptiveSwitchRejection.USER_SELECTION_CHANGED,
            (rejectedD as AdaptivePreAdoptResult.Rejected).rejection,
        )

        // Turning off adaptiveRecovery preserves startedAsAdaptive (no sudden legacy failover)
        // while revoking recordOwnPromotion authority.
        val narrowed = session.narrowPolicy(settingsA.copy(adaptiveRecovery = false))
        assertTrue(narrowed!!.disabledNow)
        assertTrue("startedAsAdaptive must stay true to block legacy failover", session.isSessionAdaptive)
        assertFalse(session.recordOwnPromotion(session.sessionEpoch, session.ownerEpoch, "C", candC.key.fingerprint))
        assertEquals("B", session.expectedSelectedProfileId)
    }

    @Test
    fun k04_fromVerifiedTrial_rejectsStaleRevisionCoordinatorBridgeOwnerPolicyAndHeld_acceptsUnchanged(): Unit = runBlocking {
        fun verifyMode(fromHeld: Boolean) {
            val f = createFixture(validated = false)
            val startTicket = f.recovery.peek()
            val launchContext = TrialLaunchContext(
                requestId = 42L,
                sessionEpoch = f.session.sessionEpoch,
                ownerEpoch = f.session.ownerEpoch,
                opId = 1L,
                coordinator = f.recovery,
                coordinatorIdentity = CoordinatorIdentity(f.recovery),
                ticket = startTicket,
                registrationEpoch = f.linkSnapshot.registrationEpoch,
                linkEpoch = f.linkSnapshot.linkEpoch,
                networkHandle = f.linkEligibility.networkHandle,
                wasValidated = f.linkEligibility.validated,
                bridgeGeneration = 10L,
                policySnapshot = f.policySnapshot,
                sourceFingerprint = AdaptiveHmac.profileFingerprint(f.profileA),
                selectedAtPlan = "A",
                candidateKey = f.candidateB.key,
                profileId = f.profileB.id,
            )

            fun buildDecision(
                coord: RecoveryCoordinator = f.recovery,
                ticket: RecoveryCoordinator.Ticket? = coord.peek(),
                linkSnap: AdaptiveLinkSnapshot = f.linkSnapshot,
                linkElig: AdaptiveLinkEligibility = f.linkEligibility,
                bridgeGen: Long = 10L,
                policy: AdaptivePolicySnapshot? = f.policySnapshot,
                ownerEpoch: Long = f.session.ownerEpoch,
                selectedAtPlan: String? = "A",
                requestId: Long = 42L,
            ): AdaptiveDecision? = AdaptiveDecision.fromVerifiedTrial(
                launchContext = launchContext,
                candidate = f.candidateB,
                requestId = requestId,
                trialFinishedElapsedMs = 20_500L,
                rootProfileId = f.profileA.id,
                rootGroupId = f.group.id,
                activeProfileId = f.profileA.id,
                acceptedCommandId = 1L,
                fromHeld = fromHeld,
                currentSessionEpoch = f.session.sessionEpoch,
                currentOwnerEpoch = ownerEpoch,
                currentOpId = 1L,
                currentCoordinator = coord,
                currentTicket = ticket,
                currentLinkSnapshot = linkSnap,
                currentLinkEligibility = linkElig,
                currentBridgeGeneration = bridgeGen,
                currentPolicy = policy,
                currentSelectedAtPlan = selectedAtPlan,
                currentSourceFingerprint = AdaptiveHmac.profileFingerprint(f.profileA),
            )

            // 1. Positive unchanged context -> valid decision bound to original launchContext
            val ok = buildDecision()
            assertNotNull("Expected valid decision for unchanged context (fromHeld=$fromHeld)", ok)
            assertEquals(startTicket.revision, ok!!.token.ticketRevision)
            assertEquals(10L, ok.token.bridgeGeneration)
            assertEquals(fromHeld, ok.fromHeld)

            // 2. Same networkHandle and linkEpoch, but different physical ticket.revision -> MUST REJECT (no re-signing!)
            val updatedCoord = RecoveryCoordinator { 20_100L }
            updatedCoord.update(PhysicalLink("cell-1", "CELLULAR", validated = false, signature = "sig-1"))
            updatedCoord.take()
            // Force a matching launchContext on updatedCoord, then bump revision while keeping networkHandle & linkEpoch identical
            val launchOnUpdated = launchContext.copy(
                coordinator = updatedCoord,
                coordinatorIdentity = CoordinatorIdentity(updatedCoord),
                ticket = updatedCoord.peek(),
            )
            updatedCoord.update(PhysicalLink("cell-1", "CELLULAR", validated = false, signature = "sig-2"))
            val rejectedByRev = AdaptiveDecision.fromVerifiedTrial(
                launchContext = launchOnUpdated,
                candidate = f.candidateB,
                requestId = 42L,
                trialFinishedElapsedMs = 20_500L,
                rootProfileId = f.profileA.id,
                rootGroupId = f.group.id,
                activeProfileId = f.profileA.id,
                acceptedCommandId = 1L,
                fromHeld = fromHeld,
                currentSessionEpoch = f.session.sessionEpoch,
                currentOwnerEpoch = f.session.ownerEpoch,
                currentOpId = 1L,
                currentCoordinator = updatedCoord,
                currentTicket = updatedCoord.peek(),
                currentLinkSnapshot = f.linkSnapshot, // same linkEpoch!
                currentLinkEligibility = f.linkEligibility, // same networkHandle!
                currentBridgeGeneration = 10L,
                currentPolicy = f.policySnapshot,
                currentSelectedAtPlan = "A",
                currentSourceFingerprint = AdaptiveHmac.profileFingerprint(f.profileA),
            )
            assertEquals(null, rejectedByRev)

            // 3. Coordinator replaced (even with same revision number) -> MUST REJECT
            val otherCoord = RecoveryCoordinator { 20_000L }
            otherCoord.update(PhysicalLink("cell-1", "CELLULAR", validated = false))
            assertEquals(startTicket.revision, otherCoord.peek().revision)
            assertEquals(null, buildDecision(coord = otherCoord, ticket = otherCoord.peek()))

            // 4. Bridge generation changed -> MUST REJECT
            assertEquals(null, buildDecision(bridgeGen = 11L))

            // 5. Owner changed -> MUST REJECT
            assertEquals(null, buildDecision(ownerEpoch = f.session.ownerEpoch + 1L))

            // 6. Policy narrowed -> MUST REJECT
            val narrowedPolicy = f.policySnapshot.narrowWith(f.settings.copy(autoFailoverEnabled = false))
            assertEquals(null, buildDecision(policy = narrowedPolicy))

            // 7. Selected profile changed -> MUST REJECT
            assertEquals(null, buildDecision(selectedAtPlan = "D"))

            // 8. RequestId mismatch -> MUST REJECT
            assertEquals(null, buildDecision(requestId = 99L))

            // 9. Local fault signaled (pendingLocal) -> MUST REJECT without consuming pendingLocal
            f.recovery.localSignal()
            assertEquals(null, buildDecision())
            assertTrue("peek() must preserve pendingLocal for main monitor", f.recovery.peek().local)
        }

        verifyMode(fromHeld = false)
        verifyMode(fromHeld = true)
    }

    @Test
    fun a12_stale8001msAfterIo_pendingStart_stop_local_policyNarrowing_andPostAdoptGuard(): Unit = runBlocking {
        // 1. Trial passes pre-adopt at 7900ms, then I/O advances clock to 8001ms -> commitIfCurrentLocked rejects TRIAL_STALE!
        run {
            val f = createFixture(nowElapsedMs = 18_500L + 7_900L)
            val commands = TunnelCommands(this)
            commands.submit(startId = 1) {}
            assertPreAdoptPolicy(f.decision.validateBeforeNetworkLock(f.preAdoptInput))

            var acceptedCalled = false
            val staleAdopt = f.decision.commitIfCurrentLocked(
                commands = commands,
                expected = 1L,
                operation = Job(),
                onAccepted = { acceptedCalled = true },
                networkInput = f.networkInput,
                commitInput = AdaptiveCommitCheckInput(true, "A", f.session, 18_500L + 8_001L),
            )
            assertEquals(AdaptiveSwitchRejection.TRIAL_STALE, (staleAdopt as AdaptiveAdoptResult.Rejected).rejection)
            assertFalse(acceptedCalled)
            assertTrue("Stale 8001ms winner must not displace opId=1", commands.isCurrent(1L))
            commands.close()
        }

        // 2. Pending START registered -> rejected in both validateBeforeNetworkLock and commitIfCurrentLocked!
        run {
            val f = createFixture()
            val commands = TunnelCommands(this)
            commands.submit(startId = 1) {}
            val pendingHold = kotlinx.coroutines.CompletableDeferred<Unit>()
            commands.registerPendingStart(startId = 2, dispatchedCommandId = 11L) { pendingHold.await() }
            assertTrue(commands.hasPendingStart())

            val prePending = f.decision.validateBeforeNetworkLock(f.preAdoptInput.copy(hasPendingStart = true))
            assertEquals(
                AdaptiveSwitchRejection.MANUAL_COMMAND_PENDING,
                (prePending as AdaptivePreAdoptResult.Rejected).rejection,
            )

            var acceptedCalled = false
            val adoptPending = f.decision.commitIfCurrentLocked(
                commands = commands,
                expected = 1L,
                operation = Job(),
                onAccepted = { acceptedCalled = true },
                networkInput = f.networkInput,
                commitInput = AdaptiveCommitCheckInput(true, "A", f.session, 20_000L),
            )
            assertEquals(
                AdaptiveSwitchRejection.MANUAL_COMMAND_PENDING,
                (adoptPending as AdaptiveAdoptResult.Rejected).rejection,
            )
            assertFalse(acceptedCalled)
            assertTrue("Pending START must prevent adopt from displacing opId=1", commands.isCurrent(1L))
            pendingHold.complete(Unit)
            commands.close()
        }

        // 3. Policy narrowing (hy2ViaXray in pre-adopt, and in-memory session narrowing while in SWITCH before adopt) -> POLICY_CHANGED.
        run {
            val f = createFixture()
            val libHy2Changed = f.preAdoptInput.library!!.copy(settings = f.settings.copy(hy2ViaXray = !f.settings.hy2ViaXray))
            assertEquals(
                AdaptiveSwitchRejection.POLICY_CHANGED,
                (f.decision.validateBeforeNetworkLock(f.preAdoptInput.copy(library = libHy2Changed)) as AdaptivePreAdoptResult.Rejected).rejection,
            )

            val commands = TunnelCommands(this)
            commands.submit(startId = 1) {}
            // Narrow autoFailoverEnabled while session.state.phase is still SWITCH.
            f.session.narrowPolicy(f.settings.copy(autoFailoverEnabled = false))
            assertEquals(AdaptivePhase.SWITCH, f.session.state.phase)
            val adoptNarrowed = f.decision.commitIfCurrentLocked(
                commands = commands,
                expected = 1L,
                operation = Job(),
                onAccepted = {},
                networkInput = f.networkInput,
                commitInput = AdaptiveCommitCheckInput(true, "A", f.session, 20_000L),
            )
            assertEquals(
                AdaptiveSwitchRejection.POLICY_CHANGED,
                (adoptNarrowed as AdaptiveAdoptResult.Rejected).rejection,
            )
            assertTrue(commands.isCurrent(1L))
            commands.close()
        }

        // 4. Valid control at exact 8000ms boundary -> accepted, and post-adopt guard (ensureAdaptiveReady logic) checks every mutation.
        run {
            val f = createFixture(nowElapsedMs = 18_500L + 8_000L)
            val commands = TunnelCommands(this)
            commands.submit(startId = 1) {}
            if (!BuildConfig.DEBUG) {
                assertPreAdoptPolicy(f.decision.validateBeforeNetworkLock(f.preAdoptInput))
                assertTrue(commands.isCurrent(1L))
                commands.close()
                return@run
            }
            assertTrue(f.decision.validateBeforeNetworkLock(f.preAdoptInput) is AdaptivePreAdoptResult.Valid)

            val adoptOk = f.decision.commitIfCurrentLocked(
                commands = commands,
                expected = 1L,
                operation = Job(),
                onAccepted = {},
                networkInput = f.networkInput,
                commitInput = AdaptiveCommitCheckInput(true, "A", f.session, 18_500L + 8_000L),
            ) as AdaptiveAdoptResult.Adopted
            assertEquals(2L, adoptOk.newOpId)
            assertTrue(adoptOk.adoptedOwnerEpoch > f.decision.token.ownerEpoch)

            val basePost = AdaptivePostAdoptInput(
                hasPendingStart = false,
                pendingStopId = null,
                lastStartId = 10L,
                liveSettings = f.settings,
                session = f.session,
                adoptedOwnerEpoch = adoptOk.adoptedOwnerEpoch,
                tunMatchesCurrent = true,
                trackerSnapshot = f.linkSnapshot,
                physicalNetworkMatches = true,
                liveLinkEligibility = f.linkEligibility,
            )
            // Valid control accepted
            assertEquals(null, f.decision.validatePostAdopt(basePost))

            // Post-adopt mutations all rejected
            assertEquals(AdaptiveSwitchRejection.MANUAL_COMMAND_PENDING, f.decision.validatePostAdopt(basePost.copy(hasPendingStart = true)))
            assertEquals(AdaptiveSwitchRejection.MANUAL_COMMAND_PENDING, f.decision.validatePostAdopt(basePost.copy(pendingStopId = 12L)))
            assertEquals(AdaptiveSwitchRejection.MANUAL_COMMAND_PENDING, f.decision.validatePostAdopt(basePost.copy(lastStartId = 11L)))
            assertEquals(AdaptiveSwitchRejection.LIBRARY_READ_FAILED, f.decision.validatePostAdopt(basePost.copy(liveSettings = null)))
            assertEquals(AdaptiveSwitchRejection.USER_SELECTION_CHANGED, f.decision.validatePostAdopt(basePost.copy(liveSettings = f.settings.copy(selectedProfileId = "C"))))
            assertEquals(AdaptiveSwitchRejection.POLICY_CHANGED, f.decision.validatePostAdopt(basePost.copy(liveSettings = f.settings.copy(adaptiveRecovery = false))))
            assertEquals(AdaptiveSwitchRejection.POLICY_CHANGED, f.decision.validatePostAdopt(basePost.copy(liveSettings = f.settings.copy(autoFailoverEnabled = false))))
            assertEquals(AdaptiveSwitchRejection.POLICY_CHANGED, f.decision.validatePostAdopt(basePost.copy(liveSettings = f.settings.copy(hy2ViaXray = !f.settings.hy2ViaXray))))
            assertEquals(AdaptiveSwitchRejection.TUN_POLICY_CHANGED, f.decision.validatePostAdopt(basePost.copy(tunMatchesCurrent = false)))
            assertEquals(AdaptiveSwitchRejection.LINK_CHANGED, f.decision.validatePostAdopt(basePost.copy(trackerSnapshot = f.linkSnapshot.copy(linkEpoch = f.linkSnapshot.linkEpoch + 1L))))
            assertEquals(AdaptiveSwitchRejection.TICKET_INVALID, f.decision.validatePostAdopt(basePost.copy(physicalNetworkMatches = false)))
            assertEquals(AdaptiveSwitchRejection.LINK_INELIGIBLE, f.decision.validatePostAdopt(basePost.copy(liveLinkEligibility = AdaptiveLinkEligibility.Ineligible(AdaptiveReason.NO_LINK))))
            assertEquals(AdaptiveSwitchRejection.OWNER_CHANGED, f.decision.validatePostAdopt(basePost.copy(adoptedOwnerEpoch = adoptOk.adoptedOwnerEpoch - 1L)))

            commands.close()
        }
    }
}
