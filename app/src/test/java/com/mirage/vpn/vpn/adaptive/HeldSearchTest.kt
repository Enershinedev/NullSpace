package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.BuildConfig
import com.mirage.vpn.core.ActiveProbe
import com.mirage.vpn.core.ProbeAttemptOutcome
import com.mirage.vpn.core.ProbeDestination
import com.mirage.vpn.core.ProbeStage
import com.mirage.vpn.core.ProbeVerdict
import com.mirage.vpn.data.AdaptiveFeatures
import com.mirage.vpn.data.AdaptiveHmac
import com.mirage.vpn.data.AdaptiveLibrarySnapshot
import com.mirage.vpn.data.AdaptiveOutcome
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AdaptiveReason
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.ConnectionHealth
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.parser.SubscriptionParser
import com.mirage.vpn.parser.SubscriptionRoute
import com.mirage.vpn.vpn.Outage
import com.mirage.vpn.vpn.PhysicalLink
import com.mirage.vpn.vpn.RecoveryCoordinator
import com.mirage.vpn.vpn.TunPolicy
import com.mirage.vpn.vpn.TunnelCommands
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HeldSearchTest {

    private fun vlessProfile(id: String, host: String, groupId: String = "g1"): VpnProfile {
        val uri = "vless://11111111-1111-1111-1111-111111111111@$host:443?encryption=none&security=tls&type=tcp&sni=$host#$id"
        return SubscriptionParser.parse(uri).single().copy(
            id = id,
            subscriptionId = groupId,
        )
    }

    private fun transportRound(roundId: Long, startedMs: Long, finishedMs: Long): RoundEvidence {
        val fail = ActiveProbe.failure(ProbeStage.CONNECT, java.io.IOException("transport"))
        val p = ProbeAttemptOutcome(ProbeDestination.PRIMARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, false, false, 50L)
        val s = ProbeAttemptOutcome(ProbeDestination.SECONDARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, false, false, 50L)
        return RoundEvidence(
            roundId = roundId,
            operationId = 1L,
            revision = 1L,
            primary = p,
            secondary = s,
            startedElapsedMs = startedMs,
            finishedElapsedMs = finishedMs,
            probe = fail,
            cancelled = false,
        )
    }

    private fun envSnapshot(
        settings: AppSettings,
        usable: Boolean,
        validated: Boolean,
        linkEpoch: Long,
        stableAtMs: Long,
        dozing: Boolean = false,
        screenOffOrPowerSave: Boolean = false,
        handle: Long = 100L,
        stamp: String = "stamp-1",
    ): AdaptiveEnvironmentSnapshot {
        val eligibility = if (usable) {
            AdaptiveLinkEligibility.Eligible(
                validated = validated,
                reason = if (validated) AdaptiveReason.NONE else AdaptiveReason.UNVALIDATED,
                networkHandle = handle,
                pingNetworkType = PingNetworkType.CELLULAR,
                weakNetworkHint = !validated,
            )
        } else {
            AdaptiveLinkEligibility.Ineligible(AdaptiveReason.NO_LINK)
        }
        return AdaptiveEnvironmentSnapshot(
            settings = settings,
            linkEligibility = eligibility,
            linkSnapshot = AdaptiveLinkSnapshot(
                registrationEpoch = 1L,
                linkEpoch = linkEpoch,
                networkHandle = if (usable) handle else null,
                changedAtElapsedMs = (stableAtMs - 1_000L).coerceAtLeast(0L),
            ),
            dozing = dozing,
            screenOffOrPowerSave = screenOffOrPowerSave,
            libraryStamp = stamp,
        )
    }

    @Test
    fun userFacingFlagAndAutomaticNativeHy2RemainClosed() {
        assertEquals(com.mirage.vpn.BuildConfig.DEBUG, AdaptiveFeatures.enabled)
        assertFalse(AppSettings().adaptiveRecovery)
        assertFalse(AdaptiveFeatures.automaticNativeHy2Enabled)
    }

    @Test
    fun recoveryOwnerGateEnforcesSingleOwnerAndCancelsPreviousConsumer() = runBlocking {
        val session = AdaptiveSession()
        val pA = vlessProfile("A", "node-a.example.org")
        val settings = AppSettings(selectedProfileId = "A", adaptiveRecovery = true, autoFailoverEnabled = true)
        session.startManualSession(
            rootProfileId = "A",
            rootGroupId = "g1",
            activeProfileId = "A",
            activeKey = AdaptiveRuntime.buildActiveCandidateKey(pA, settings),
            settings = settings,
            linkUsable = true,
            linkValidated = true,
            linkEpoch = 1L,
            linkStableAtElapsedMs = 0L,
        )
        val gate = RecoveryOwnerGate(session)
        val monitorCancelled = CompletableDeferred<Unit>()
        var monitorJobRef: Job? = null

        val monitorEpoch = gate.claim(RecoveryOwnerKind.MONITOR, operationId = 10L, transferAdaptiveEpoch = true) {
            launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    monitorCancelled.complete(Unit)
                }
            }.also { monitorJobRef = it }
        }
        assertEquals(RecoveryOwnerKind.MONITOR, gate.kind)
        assertEquals(10L, gate.operationId)

        val heldCancelled = CompletableDeferred<Unit>()
        val heldEpoch = gate.claim(RecoveryOwnerKind.HELD_SEARCH, operationId = 10L, transferAdaptiveEpoch = true) {
            launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    heldCancelled.complete(Unit)
                }
            }
        }
        monitorCancelled.await()
        assertTrue(monitorJobRef!!.isCancelled)
        assertNotEquals(monitorEpoch, heldEpoch)
        assertFalse(session.isOwnerCurrent(session.sessionEpoch, monitorEpoch))
        assertTrue(session.isOwnerCurrent(session.sessionEpoch, heldEpoch))
        assertEquals(RecoveryOwnerKind.HELD_SEARCH, gate.kind)

        // Handoff back to MONITOR stops HeldSearch before starting monitor.
        val monitor2Epoch = gate.claim(RecoveryOwnerKind.MONITOR, operationId = 11L, transferAdaptiveEpoch = true) {
            launch { awaitCancellation() }
        }
        heldCancelled.await()
        assertNotEquals(heldEpoch, monitor2Epoch)
        assertEquals(RecoveryOwnerKind.MONITOR, gate.kind)
        assertEquals(11L, gate.operationId)

        gate.release()
        assertEquals(RecoveryOwnerKind.NONE, gate.kind)
    }

    @Test
    fun distinguishesLiveCoreOutage_CleanHeldTun_andUnconfirmedCleanup() {
        val pA = vlessProfile("A", "node-a.example.org")
        val pB = vlessProfile("B", "node-b.example.org")
        val settings = AppSettings(selectedProfileId = "A", adaptiveRecovery = true, autoFailoverEnabled = true)
        val keyA = AdaptiveRuntime.buildActiveCandidateKey(pA, settings)
        val keyB = AdaptiveRuntime.buildActiveCandidateKey(pB, settings)

        // 1. Live core with two TRANSPORT failures -> SEARCH/BACKOFF, never HELD/trafficHeld.
        val liveController = AdaptiveController(planWave = { _, _ ->
            PlannedWave(emptyList(), 0, false, 60_000L, true)
        })
        var liveState = liveController.reduce(
            AdaptiveState(),
            AdaptiveEvent.StartSession(1L, 1L, "A", "g1", "A", keyA, true, true, false, 1L, 0L),
            nowElapsedMs = 1_000L,
        ).state
        liveState = liveController.reduce(
            liveState,
            AdaptiveEvent.MainRoundCompleted(transportRound(1L, 2_000L, 2_100L), keyA),
            nowElapsedMs = 2_100L,
        ).state
        assertEquals(AdaptivePhase.CONFIRM, liveState.phase)
        assertFalse(liveState.held)
        assertFalse(liveState.trafficHeld)

        liveState = liveController.reduce(
            liveState,
            AdaptiveEvent.MainRoundCompleted(transportRound(2L, 5_200L, 5_300L), keyA),
            nowElapsedMs = 5_300L,
        ).state
        assertFalse(liveState.held)
        assertFalse(liveState.trafficHeld)

        // 2. Valid TUN without core + confirmed cleanup -> HELD, trafficHeld = true.
        val heldSession = AdaptiveSession()
        heldSession.startManualSession("A", "g1", "A", keyA, settings, true, false, 1L, 0L)
        val switchFailedClean = heldSession.markSwitchFailed(
            expectedSessionEpoch = heldSession.sessionEpoch,
            tunAlive = true,
            cleanupConfirmed = true,
            failedKey = keyB,
            nowElapsedMs = 10_000L,
        )!!
        assertEquals(AdaptivePhase.HELD, switchFailedClean.phase)
        assertTrue(switchFailedClean.held)
        assertTrue(switchFailedClean.trafficHeld)

        // 3. Unconfirmed cleanup -> BLOCKED_LOCAL, held = false, trafficHeld = false (forbids HeldSearch).
        val unconfirmedSession = AdaptiveSession()
        unconfirmedSession.startManualSession("A", "g1", "A", keyA, settings, true, false, 1L, 0L)
        val unconfirmed = unconfirmedSession.markSwitchFailed(
            expectedSessionEpoch = unconfirmedSession.sessionEpoch,
            tunAlive = true,
            cleanupConfirmed = false,
            failedKey = keyB,
            nowElapsedMs = 10_000L,
        )!!
        assertEquals(AdaptivePhase.BLOCKED_LOCAL, unconfirmed.phase)
        assertEquals(AdaptiveReason.CLEANUP, unconfirmed.reason)
        assertFalse(unconfirmed.held)
        assertFalse(unconfirmed.trafficHeld)

        // 4. Repair HOLD (local budget exhausted) -> BLOCKED_LOCAL with trafficHeld = true, no HeldSearch.
        val repairHoldSession = AdaptiveSession()
        repairHoldSession.startManualSession("A", "g1", "A", keyA, settings, true, true, 1L, 0L)
        val repairHold = repairHoldSession.markRepairHeld(
            expectedSessionEpoch = repairHoldSession.sessionEpoch,
            reason = HeldReason.REPAIR_HOLD,
            tunAlive = true,
            cleanupConfirmed = true,
        )!!
        assertEquals(AdaptivePhase.BLOCKED_LOCAL, repairHold.phase)
        assertEquals(AdaptiveReason.LOCAL, repairHold.reason)
        assertTrue(repairHold.trafficHeld)
        assertFalse(HeldReason.REPAIR_HOLD.allowsHeldSearch)
        assertTrue(HeldReason.REPAIR_WAIT.allowsHeldSearch)
        assertTrue(HeldReason.SWITCH_FAILED.allowsHeldSearch)
        assertFalse(HeldReason.CLEANUP_UNCONFIRMED.allowsHeldSearch)
    }

    @Test
    fun heldTunReturnOfUnvalidatedLink_admitsBaseAndPreventsDirectSubscriptionAndFalseRestored() = runBlocking {
        val pA = vlessProfile("A", "node-a.example.org")
        val pB = vlessProfile("B", "node-b.example.org")
        val group = SubscriptionGroup(id = "g1", name = "Main")
        val settings = AppSettings(selectedProfileId = "A", adaptiveRecovery = true, autoFailoverEnabled = true)
        val keyA = AdaptiveRuntime.buildActiveCandidateKey(pA, settings)
        val library = AdaptiveLibrarySnapshot(listOf(group), listOf(pA, pB), settings, stamp = "stamp-1")

        // Verify SubscriptionRoute blocks direct fetch when trafficHeld=true, socksPort=0, auth=null.
        val heldSnapshot = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            servicePid = 42,
            socksPort = 0,
            trafficHeld = true,
            adaptiveActive = true,
            adaptivePhase = AdaptivePhase.HELD,
        )
        var directCalled = false
        val thrown = runCatching {
            SubscriptionRoute().fetch(
                snapshot = heldSnapshot,
                livePid = 42,
                auth = null,
                startPending = false,
                direct = { directCalled = true; "direct" },
                viaTunnel = { "proxy" },
            )
        }.exceptionOrNull()
        assertTrue(thrown is IllegalStateException)
        assertFalse(directCalled)

        // Verify Outage does not emit false RESTORED until real 204 on main SOCKS.
        val outage = Outage()
        outage.confirm(ConnectionHealth.LOCAL_ERROR)
        assertEquals(ConnectionHealth.LOCAL_ERROR, outage.failure)

        // Start session in HELD + WAIT_LINK (no network yet).
        var now = 10_000L
        val session = AdaptiveSession()
        session.startManualSession("A", "g1", "A", keyA, settings, linkUsable = false, linkValidated = false, linkEpoch = 1L, linkStableAtElapsedMs = 0L, nowElapsedMs = now)
        session.markRepairHeld(session.sessionEpoch, HeldReason.REPAIR_WAIT, tunAlive = true, cleanupConfirmed = true)
        assertEquals(AdaptivePhase.WAIT_LINK, session.state.phase)
        assertTrue(session.state.held)
        assertTrue(session.state.trafficHeld)

        val ownerEpoch = session.transferOwnership()
        val wake = Channel<Unit>(Channel.CONFLATED)
        val admittedCandidates = mutableListOf<PlannedCandidate>()
        val trialFinished = CompletableDeferred<Unit>()
        var controlProbeCalls = 0

        val runtime = AdaptiveRuntime(
            session = session,
            sessionEpoch = session.sessionEpoch,
            ownerEpoch = ownerEpoch,
            scope = this,
            onWake = { wake.trySend(Unit) },
            readLibrary = { library },
            runControlProbe = {
                controlProbeCalls++
                error("Control probe must never run in HELD mode (socksPort=0)")
            },
            runTrial = { candidate, _, _, _ ->
                trialFinished.complete(Unit)
                TrialExecutionResult(AdaptiveOutcome.VERIFIED, now)
            },
            onPublish = {},
            onAdmitSwitch = { candidate, _, _ -> admittedCandidates.add(candidate) },
            nowElapsedMs = { now },
            dryRunSwitch = false,
        )

        val heldSearch = HeldSearch(
            operationId = 1L,
            runtime = runtime,
            wakeChannel = wake,
            isOperationCurrent = { true },
            isTunValid = { true },
            readEnvironment = { envSnapshot(settings, usable = false, validated = false, linkEpoch = 1L, stableAtMs = 0L) },
            nowElapsedMs = { now },
        )

        // Step 1: no link -> stays WAIT_LINK.
        heldSearch.stepOnce(envSnapshot(settings, usable = false, validated = false, linkEpoch = 1L, stableAtMs = 0L), now)
        assertEquals(AdaptivePhase.WAIT_LINK, session.state.phase)

        // Step 2: unvalidated cellular link returns (linkEpoch = 2, stable at now).
        now = 15_000L
        val unvalidatedEnv = envSnapshot(settings, usable = true, validated = false, linkEpoch = 2L, stableAtMs = now)
        heldSearch.stepOnce(unvalidatedEnv, now)
        if (!BuildConfig.DEBUG) {
            runtime.assertSearchDenied()
            assertTrue(session.state.trafficHeld)
            assertTrue(admittedCandidates.isEmpty())
            assertEquals(0, controlProbeCalls)
            runtime.closeOwner()
            return@runBlocking
        }
        runtime.awaitSignal(trialFinished, "trialFinished")
        // Drain trial completion event.
        for (i in 0 until 20) {
            runtime.drainEvents(now)
            if (admittedCandidates.isNotEmpty()) break
            delay(5L)
        }
        assertEquals(0, controlProbeCalls)
        assertEquals(1, admittedCandidates.size)
        // In HELD mode, root BASE ("A") is tried first!
        assertEquals("A", admittedCandidates.single().profileId)
        assertEquals(AdaptivePhase.SWITCH, session.state.phase)

        // Step 3: Verify AdaptiveDecision(fromHeld = true) accepts restarting root BASE "A" when socksPort=0 & trafficHeld=true.
        val commands = TunnelCommands(this)
        commands.submit(startId = 1) {}
        val recovery = RecoveryCoordinator { now }
        recovery.update(PhysicalLink("cell-2", "CELLULAR", validated = false))
        val ticket = recovery.take()
        val policy = TunPolicy(mtu = 1400, ipv6 = false, bypassLan = true, dns = listOf("1.1.1.1"), includeOnly = false, apps = emptyMap())
        val token = AttemptToken(
            sessionEpoch = session.sessionEpoch,
            ownerEpoch = ownerEpoch,
            opId = 1L,
            registrationEpoch = 1L,
            linkEpoch = 2L,
            coordinatorIdentity = CoordinatorIdentity(recovery),
            ticketRevision = ticket.revision,
            bridgeGeneration = 0L,
            settingsDigest = session.policy!!.effectiveSettingsDigest,
            sourceFingerprint = keyA.fingerprint,
            selectedAtPlan = "A",
            candidateKey = admittedCandidates.single().key,
            requestId = 1L,
        )
        val decision = AdaptiveDecision(
            token = token,
            candidate = admittedCandidates.single(),
            trialFinishedElapsedMs = now,
            rootProfileId = "A",
            rootGroupId = "g1",
            activeProfileId = "A",
            expectedPolicy = session.policy!!,
            expectedNetworkHandle = 100L,
            coordinator = recovery,
            ticket = ticket,
            acceptedCommandId = 1L,
            wasValidated = false,
            fromHeld = true,
        )
        val preAdopt = decision.validateBeforeNetworkLock(
            AdaptivePreAdoptInput(
                allProbeSlotsClean = true,
                pendingStopId = null,
                lastStartId = 1L,
                library = library,
                recheckedLibraryStamp = "stamp-1",
                resolvedTunPolicy = policy,
                tunMatchesCurrent = true,
                runtimeRunningWithSocks = false,
                runtimeHeldWithValidTun = true,
                liveLinkEligibility = unvalidatedEnv.linkEligibility,
                nowElapsedMs = now,
                nowEpochSec = 1000L,
                nativeHy2Allowed = false,
            ),
        )
        assertTrue("Expected Valid preAdopt from HELD, got $preAdopt", preAdopt is AdaptivePreAdoptResult.Valid)

        val adoptRes = decision.commitIfCurrentLocked(
            commands = commands,
            expected = 1L,
            operation = Job(),
            onAccepted = {},
            networkInput = AdaptiveNetworkCheckInput(
                trackerSnapshot = unvalidatedEnv.linkSnapshot,
                livePhysicalHandle = 100L,
                recovery = recovery,
                bridgeGeneration = 0L,
            ),
            commitInput = AdaptiveCommitCheckInput(
                currentStateRunning = true,
                runningProfileId = "A",
                session = session,
                nowElapsedMs = now,
            ),
        )
        assertTrue("Expected Adopted from HELD, got $adoptRes", adoptRes is AdaptiveAdoptResult.Adopted)
        // Outage still has failure until main SOCKS 204 arrives.
        assertNotNull(outage.failure)
        assertEquals(ConnectionHealth.RESTORED, outage.verifiedHealth())
        assertNull(outage.failure)

        runtime.closeOwner()
    }

    @Test
    fun thirtyMinuteMassOutageSimulation_respectsQuotasAndRecoversWhenOneEntryOpens() {
        val pA = vlessProfile("A", "node-a.example.org")
        val pB = vlessProfile("B", "node-b.example.org")
        val pC = vlessProfile("C", "node-c.example.org")
        val group = SubscriptionGroup(id = "g1", name = "Main")
        val settings = AppSettings(selectedProfileId = "A", adaptiveRecovery = true, autoFailoverEnabled = true)
        val keyA = AdaptiveRuntime.buildActiveCandidateKey(pA, settings)

        val outageDurationMs = 30 * 60_000L // 30 minutes
        val probeTimestamps = mutableListOf<Long>()
        val probeProfiles = mutableListOf<String>()
        var admitted: PlannedCandidate? = null

        val controller = AdaptiveController(
            planWave = { st, now ->
                CandidatePlanner.nextWave(
                    PlannerInput(
                        profiles = listOf(pA, pB, pC),
                        groups = listOf(group),
                        settings = settings,
                        rootProfileId = st.rootProfileId,
                        rootGroupId = st.rootGroupId,
                        activeProfileId = st.activeProfileId,
                        pingContext = com.mirage.vpn.vpn.FailoverPingContext(PingNetworkType.CELLULAR, false),
                        nowEpochSec = 1000L,
                        nowElapsedMs = now,
                        maxWaveSize = 1,
                        isHeld = st.held,
                        waveIndex = st.waveIndex,
                        inFlight = st.inFlight.values.map { it.candidate },
                    ),
                    ledger = st.ledger,
                )
            },
            jitter = { 0.5 }, // 5% jitter inside 0..10%
            dryRunSwitch = false,
        )

        var now = 0L
        var state = controller.reduce(
            AdaptiveState(),
            AdaptiveEvent.StartSession(1L, 1L, "A", "g1", "A", keyA, true, true, false, 1L, 0L),
            now,
        ).state
        // Enter HELD cleanly after switch failure (socksPort=0, trafficHeld=true).
        state = state.copy(phase = AdaptivePhase.HELD, held = true, trafficHeld = true, reason = AdaptiveReason.CLEANUP)

        var nextWake = 0L
        var steps = 0
        while (now <= outageDurationMs + 10 * 60_000L && admitted == null && steps < 500) {
            steps++
            if (nextWake > now) now = nextWake
            val tr = controller.reduce(state, AdaptiveEvent.TimerWake, now)
            state = tr.state
            nextWake = Long.MAX_VALUE

            val launched = tr.effects.filterIsInstance<AdaptiveEffect.LaunchTrial>()
            for (eff in launched) {
                probeTimestamps.add(now)
                probeProfiles.add(eff.candidate.profileId)
                // Enforce sliding window budgets at every single launch!
                val count2m = probeTimestamps.count { now - it < SearchLedger.PROBE_WINDOW_SHORT_MS }
                val count30m = probeTimestamps.count { now - it < SearchLedger.PROBE_WINDOW_LONG_MS }
                assertTrue("2-min quota exceeded: $count2m at t=$now", count2m <= SearchLedger.MAX_PROBES_2M)
                assertTrue("30-min quota exceeded: $count30m at t=$now", count30m <= SearchLedger.MAX_PROBES_30M)

                // Mass outage: all entries fail for 30 minutes; entry C opens at t >= 30 min.
                val outcome = if (now >= outageDurationMs && eff.candidate.profileId == "C") {
                    AdaptiveOutcome.VERIFIED
                } else {
                    AdaptiveOutcome.TRANSPORT
                }
                now += 250L
                val doneTr = controller.reduce(
                    state,
                    AdaptiveEvent.TrialCompleted(eff.requestId, outcome, now),
                    now,
                )
                state = doneTr.state
                for (doneEff in doneTr.effects) {
                    when (doneEff) {
                        is AdaptiveEffect.Admit -> admitted = doneEff.candidate
                        is AdaptiveEffect.WakeAt -> nextWake = minOf(nextWake, doneEff.atElapsedMs)
                        else -> Unit
                    }
                }
            }
            for (eff in tr.effects) {
                if (eff is AdaptiveEffect.WakeAt) {
                    nextWake = minOf(nextWake, eff.atElapsedMs)
                }
            }
            if (admitted == null) {
                assertTrue("HeldSearch must always schedule next wake during outage", nextWake in (now + 1)..Long.MAX_VALUE)
            }
        }

        if (!BuildConfig.DEBUG) {
            assertTrue(state.trafficHeld)
            assertEquals(AdaptiveReason.POLICY_CHANGED, state.reason)
            assertTrue(probeTimestamps.isEmpty())
            assertNull(admitted)
            return
        }
        assertNotNull("Entry C must be recovered after opening at 30 min", admitted)
        assertEquals("C", admitted!!.profileId)
        assertTrue("First held attempt should try root BASE A", probeProfiles.first() == "A")
        assertEquals(AdaptivePhase.SWITCH, state.phase)
        // Verify total launches during 30m window stayed within 18.
        val launchesDuringOutage = probeTimestamps.count { it < outageDurationMs }
        assertTrue("Launches during 30m outage ($launchesDuringOutage) must be <= 18", launchesDuringOutage in 1..18)
    }

    @Test
    fun dozeAndStopDuringBackoff_cancelCleanlyWithoutPenaltyOrLateEvents() = runBlocking {
        val pA = vlessProfile("A", "node-a.example.org")
        val group = SubscriptionGroup(id = "g1", name = "Main")
        val settings = AppSettings(selectedProfileId = "A", adaptiveRecovery = true, autoFailoverEnabled = true)
        val keyA = AdaptiveRuntime.buildActiveCandidateKey(pA, settings)
        val library = AdaptiveLibrarySnapshot(listOf(group), listOf(pA), settings, stamp = "stamp-1")

        var now = 1_000L
        val session = AdaptiveSession()
        session.startManualSession("A", "g1", "A", keyA, settings, true, true, 1L, 0L, nowElapsedMs = now)
        session.markRepairHeld(session.sessionEpoch, HeldReason.REPAIR_WAIT, tunAlive = true, cleanupConfirmed = true)
        val ownerEpoch = session.transferOwnership()

        val wake = Channel<Unit>(Channel.CONFLATED)
        var trialCalls = 0
        val publishedAfterStop = mutableListOf<AdaptivePublishedStatus>()
        var stoppedFlag = false

        val runtime = AdaptiveRuntime(
            session = session,
            sessionEpoch = session.sessionEpoch,
            ownerEpoch = ownerEpoch,
            scope = this,
            onWake = { wake.trySend(Unit) },
            readLibrary = { library },
            runControlProbe = { error("no control probe in HELD") },
            runTrial = { _, _, _, _ ->
                trialCalls++
                TrialExecutionResult(AdaptiveOutcome.TRANSPORT, now)
            },
            onPublish = { status ->
                if (stoppedFlag) publishedAfterStop.add(status)
            },
            nowElapsedMs = { now },
            dryRunSwitch = false,
        )

        val heldSearch = HeldSearch(
            operationId = 1L,
            runtime = runtime,
            wakeChannel = wake,
            isOperationCurrent = { !stoppedFlag },
            isTunValid = { true },
            readEnvironment = { envSnapshot(settings, usable = true, validated = true, linkEpoch = 1L, stableAtMs = 0L) },
            nowElapsedMs = { now },
        )

        // Launch first wave -> fails -> enters BACKOFF.
        heldSearch.stepOnce(envSnapshot(settings, usable = true, validated = true, linkEpoch = 1L, stableAtMs = 0L), now)
        for (i in 0 until 20) {
            runtime.drainEvents(now)
            if (session.state.phase == AdaptivePhase.BACKOFF) break
            delay(5L)
        }
        assertEquals(AdaptivePhase.BACKOFF, session.state.phase)
        if (!BuildConfig.DEBUG) runtime.assertSearchDenied()
        assertEquals(if (BuildConfig.DEBUG) 1 else 0, trialCalls)

        // Enter Doze during BACKOFF -> WAIT_LINK (IDLE), no probes launched.
        now += 1_000L
        heldSearch.stepOnce(envSnapshot(settings, usable = true, validated = true, linkEpoch = 1L, stableAtMs = 0L, dozing = true), now)
        assertEquals(AdaptivePhase.WAIT_LINK, session.state.phase)
        assertEquals(AdaptiveReason.IDLE, session.state.reason)

        // Exit Doze -> returns to BACKOFF/HELD, no spurious probe before backoff deadline.
        now += 1_000L
        heldSearch.stepOnce(envSnapshot(settings, usable = true, validated = true, linkEpoch = 1L, stableAtMs = 0L, dozing = false), now)
        assertEquals(if (BuildConfig.DEBUG) 1 else 0, trialCalls)

        // STOP / revoke during backoff -> OFF, trafficHeld = false, zero subsequent publishes.
        stoppedFlag = true
        runtime.stopSession(now)
        session.terminate()
        assertEquals(AdaptivePhase.OFF, session.state.phase)
        assertFalse(session.state.trafficHeld)
        assertNull(heldSearch.stepOnce(envSnapshot(settings, usable = true, validated = true, linkEpoch = 1L, stableAtMs = 0L), now + 60_000L))
        assertTrue(publishedAfterStop.isEmpty())
    }
}
