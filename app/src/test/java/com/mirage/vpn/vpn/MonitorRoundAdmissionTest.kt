package com.mirage.vpn.vpn

import com.mirage.vpn.core.ActiveProbe
import com.mirage.vpn.core.ProbeAttemptOutcome
import com.mirage.vpn.core.ProbeDestination
import com.mirage.vpn.core.ProbeStage
import com.mirage.vpn.core.ProbeVerdict
import com.mirage.vpn.data.AdaptiveLibrarySnapshot
import com.mirage.vpn.data.AdaptiveOutcome
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AdaptiveReason
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.ConnectionHealth
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.parser.SubscriptionParser
import com.mirage.vpn.vpn.adaptive.AdaptiveEnvironmentSnapshot
import com.mirage.vpn.vpn.adaptive.AdaptiveLinkEligibility
import com.mirage.vpn.vpn.adaptive.AdaptiveLinkSnapshot
import com.mirage.vpn.vpn.adaptive.AdaptiveRuntime
import com.mirage.vpn.vpn.adaptive.AdaptiveSession
import com.mirage.vpn.vpn.adaptive.CoordinatorIdentity
import com.mirage.vpn.vpn.adaptive.RoundEvidence
import com.mirage.vpn.vpn.adaptive.StableConfirmationTracker
import com.mirage.vpn.vpn.adaptive.StablePathToken
import com.mirage.vpn.vpn.adaptive.TrialExecutionResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MonitorRoundAdmissionTest {
    @Test
    fun duplicateDeliveryCannotConfirmFailureOrOverwriteLaterSuccess() = runBlocking {
        var now = 0L
        val coordinator = RecoveryCoordinator { now }
        coordinator.update(PhysicalLink("wifi", "WIFI", true))
        val commands = TunnelCommands(this)
        commands.submit { }
        val context = MonitorRoundContext(
            1L, coordinator.take(), CoordinatorIdentity(coordinator), 1L,
            0L, 0L, 0L, null, adaptiveActive = false,
        )
        val monitor = ConnectionMonitor()
        val session = AdaptiveSession()
        val outage = Outage()
        val budget = RecoveryBudget({ now })
        var samples = 0
        var health = ConnectionHealth.HEALTHY
        fun deliver(id: Long, verdict: ProbeVerdict) = MonitorRoundAdmission.applyLocked(
            context.copy(roundId = id), coordinator, 1L, 0L, session, monitor, outage, budget,
            commands, verdict, coordinator.revision, regular = true, initialAutoFailoverEnabled = true,
            initialSelectedProfileId = "A", profileId = "A", startedAsAdaptive = false,
            stall = false, attempted = false, isRunning = { true }, currentHealth = { health },
            onBeforeSample = { samples++ }, onPublishHealth = { health = it },
            onConfirmLoss = { health = it },
        )
        try {
            val first = deliver(1, ProbeVerdict.TRANSPORT) as MonitorRoundApplyResult.Applied
            assertEquals(ConnectionHealth.CHECKING, first.sample)
            assertNull(first.failover)
            now += 3_000
            assertEquals(MonitorRoundApplyResult.Skipped, deliver(1, ProbeVerdict.TRANSPORT))
            assertEquals(1, samples)
            assertEquals(ConnectionHealth.CHECKING, health)
            val second = deliver(2, ProbeVerdict.TRANSPORT) as MonitorRoundApplyResult.Applied
            assertNotNull(second.failover)
            assertEquals(ConnectionHealth.PATH_UNAVAILABLE, health)
            deliver(3, ProbeVerdict.SUCCESS)
            assertEquals(MonitorRoundApplyResult.Skipped, deliver(2, ProbeVerdict.TRANSPORT))
            assertEquals(ConnectionHealth.HEALTHY, health)
            assertEquals(3, samples)
        } finally {
            commands.close()
        }
    }

    @Test
    fun routeUnknownAllowsExistingSocks204WithoutAdaptiveActions() = runBlocking {
        val now = 10_000L
        val coordinator = RecoveryCoordinator { now }
        coordinator.update(PhysicalLink("wifi", "WIFI", validated = true, signature = "a"))
        val commands = TunnelCommands(this)
        val ready = CompletableDeferred<Long>()
        assertTrue(commands.submit { ready.complete(it) })
        val profile = vlessProfile("A", "node.example.org")
        val settings = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = true)
        val session = AdaptiveSession()
        session.startManualSession(
            "A", "g1", "A", AdaptiveRuntime.buildActiveCandidateKey(profile, settings), settings,
            linkUsable = false, linkValidated = false, linkEpoch = 1L, linkStableAtElapsedMs = 0L,
        )
        val state = session.state.copy(reason = AdaptiveReason.ROUTE_UNKNOWN)
        assertTrue(session.updateState(session.sessionEpoch, session.ownerEpoch, state))
        assertTrue(MonitorRoundAdmission.canCheckExistingTunnel(state))
        assertTrue(MonitorRoundAdmission.canCheckExistingTunnel(state.copy(reason = AdaptiveReason.NO_LINK)))
        for (excluded in listOf(
            state.copy(reason = AdaptiveReason.PORTAL), state.copy(dozing = true),
            state.copy(held = true), state.copy(trafficHeld = true), state.copy(awaitingVerification = true),
            state.copy(phase = AdaptivePhase.REPAIR), state.copy(phase = AdaptivePhase.SEARCH),
        )) assertFalse(MonitorRoundAdmission.canCheckExistingTunnel(excluded))

        val context = MonitorRoundContext(
            ready.await(), coordinator.take(), CoordinatorIdentity(coordinator), 10L,
            session.sessionEpoch, session.ownerEpoch, 1L, session.policy?.effectiveSettingsDigest,
            adaptiveActive = false, healthOnly = true,
        )
        var health = ConnectionHealth.CHECKING
        val monitor = ConnectionMonitor()
        fun apply(verdict: ProbeVerdict, epoch: Long = 1L) = MonitorRoundAdmission.applyLocked(
            context, coordinator, 10L, epoch, session, monitor, Outage(), RecoveryBudget({ now }, { 0L }),
            commands, verdict, coordinator.revision, regular = true, initialAutoFailoverEnabled = true,
            initialSelectedProfileId = "B", profileId = "A", startedAsAdaptive = true, stall = true,
            attempted = false, isRunning = { true }, currentHealth = { health }, onPublishHealth = { health = it },
            onConfirmLoss = { health = it },
        )
        assertTrue(apply(ProbeVerdict.SUCCESS, 2L) is MonitorRoundApplyResult.Rejected)
        assertEquals(ConnectionHealth.CHECKING, health)
        val success = apply(ProbeVerdict.SUCCESS) as MonitorRoundApplyResult.Applied
        assertEquals(ConnectionHealth.HEALTHY, health)
        assertFalse(success.adaptiveFollowUpAllowed)
        assertFalse(success.promoteSelectedProfile)
        assertEquals(state, session.state)
        apply(ProbeVerdict.TRANSPORT)
        val failure = apply(ProbeVerdict.TRANSPORT) as MonitorRoundApplyResult.Applied
        assertEquals(ConnectionHealth.PATH_UNAVAILABLE, health)
        assertNull(failure.fault)
        assertNull(failure.failover)
        assertFalse(failure.adaptiveFollowUpAllowed)
        session.transferOwnership()
        assertTrue(apply(ProbeVerdict.SUCCESS) is MonitorRoundApplyResult.Rejected)
        assertEquals(ConnectionHealth.PATH_UNAVAILABLE, health)
        commands.close()
    }


    private fun vlessProfile(id: String, host: String): VpnProfile {
        val rawUri = "vless://11111111-1111-1111-1111-111111111111@$host:443" +
            "?encryption=none&security=tls&type=tcp&sni=$host#$id"
        return SubscriptionParser.parse(rawUri).single().copy(id = id, subscriptionId = "g1")
    }

    private fun successEvidence(roundId: Long, rev: Long, startMs: Long, endMs: Long) = RoundEvidence(
        roundId = roundId,
        operationId = 1L,
        revision = rev,
        primary = ProbeAttemptOutcome(ProbeDestination.PRIMARY, ProbeVerdict.SUCCESS, ProbeStage.HTTP, false, false, 40L),
        secondary = null,
        startedElapsedMs = startMs,
        finishedElapsedMs = endMs,
        probe = ActiveProbe.success(40L),
        cancelled = false,
    )

    private fun bothTransportEvidence(roundId: Long, rev: Long, startMs: Long, endMs: Long) = RoundEvidence(
        roundId = roundId,
        operationId = 1L,
        revision = rev,
        primary = ProbeAttemptOutcome(ProbeDestination.PRIMARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, false, false, 80L),
        secondary = ProbeAttemptOutcome(ProbeDestination.SECONDARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, false, false, 80L),
        startedElapsedMs = startMs,
        finishedElapsedMs = endMs,
        probe = ActiveProbe.failure(ProbeStage.CONNECT, RuntimeException("transport")),
        cancelled = false,
    )

    @Test
    fun auxiliaryProbePeekPreservesConfirmationDelayAndPendingLocal() {
        var now = 10_000L
        val coordinator = RecoveryCoordinator { now }
        val wifi = PhysicalLink("net1", "WIFI", validated = true, signature = "sig1")

        coordinator.update(wifi)
        now += coordinator.delayMs()
        val mainTicket = coordinator.take()

        // Main monitor schedules 3-second confirmation window after first failure
        assertEquals(3_000L, coordinator.scheduleConfirmation(mainTicket))
        assertEquals(3_000L, coordinator.delayMs())

        // Auxiliary probe reads non-mutating peek(): must preserve 3000ms confirmation deadline
        val aux1 = coordinator.peek()
        assertEquals(mainTicket.revision, aux1.revision)
        assertTrue(aux1.ready)
        assertFalse(aux1.local)
        assertEquals(3_000L, coordinator.delayMs())

        now += 1_000L
        assertEquals(2_000L, coordinator.delayMs())
        val aux2 = coordinator.peek()
        assertEquals(2_000L, coordinator.delayMs())
        assertTrue(coordinator.valid(mainTicket))

        // Local fault arrives; auxiliary peek() must preserve pendingLocal for main monitor
        assertTrue(coordinator.localSignal())
        assertEquals(0L, coordinator.delayMs())
        assertFalse(coordinator.valid(mainTicket))
        val auxWithLocal = coordinator.peek()
        assertTrue(auxWithLocal.local)
        // pendingLocal is still intact for the main monitor's take()
        assertEquals(0L, coordinator.delayMs())
        assertFalse(coordinator.valid(mainTicket))
        val takenByMain = coordinator.take()
        assertTrue(takenByMain.local)
        // Confirmation deadline still preserved after localSignal take()
        assertEquals(2_000L, coordinator.delayMs())
    }

    @Test
    fun barrierBetweenProbeAwaitAndApply_networkChangeDropsOld204AndOldTransportWithZeroSideEffects(): Unit = runBlocking {
        var now = 20_000L
        val networkLock = Any()
        val coordinator = RecoveryCoordinator { now }
        val monitor = ConnectionMonitor()
        val commands = TunnelCommands(this)
        val stableTracker = StableConfirmationTracker()
        val profileA = vlessProfile("A", "node-a.example.org")
        val profileB = vlessProfile("B", "node-b.example.org")
        val group = SubscriptionGroup(id = "g1", name = "Main")
        val settings = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = true, adaptiveRemember = true)
        val activeKey = AdaptiveRuntime.buildActiveCandidateKey(profileB, settings)

        val session = AdaptiveSession()
        session.startManualSession(
            rootProfileId = profileA.id,
            rootGroupId = group.id,
            activeProfileId = profileB.id,
            activeKey = activeKey,
            settings = settings,
            linkUsable = true,
            linkValidated = true,
            linkEpoch = 1L,
            linkStableAtElapsedMs = 1_000L,
            nowElapsedMs = now,
        )

        var historyWrites = 0
        var promotions = 0
        var alertsShown = 0
        var linkEpoch = 1L

        val runtime = AdaptiveRuntime(
            session = session,
            sessionEpoch = session.sessionEpoch,
            ownerEpoch = session.ownerEpoch,
            scope = this,
            onWake = {},
            readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, profileB), settings, "s1") },
            runControlProbe = { successEvidence(99L, 1L, now, now) },
            runTrial = { _, _, _, _ -> TrialExecutionResult(AdaptiveOutcome.VERIFIED, now) },
            onPublish = {},
            nowElapsedMs = { now },
        )
        runtime.syncEnvironment(
            AdaptiveEnvironmentSnapshot(
                settings = settings,
                linkEligibility = AdaptiveLinkEligibility.Eligible(true, AdaptiveReason.NONE, 100L, PingNetworkType.WIFI, false),
                linkSnapshot = AdaptiveLinkSnapshot(
                    registrationEpoch = 1L,
                    linkEpoch = linkEpoch,
                    networkHandle = 100L,
                    changedAtElapsedMs = 1_000L,
                ),
                dozing = false,
                screenOffOrPowerSave = false,
                libraryStamp = "s1",
            ),
            now,
        )

        val opIdDeferred = CompletableDeferred<Long>()
        val opHold = CompletableDeferred<Unit>()
        assertTrue(commands.submit { id ->
            opIdDeferred.complete(id)
            opHold.await()
        })
        val opId = opIdDeferred.await()

        val wifi = PhysicalLink("wifi1", "WIFI", validated = true, signature = "s1")
        val cell = PhysicalLink("cell2", "CELLULAR", validated = true, signature = "s2")
        coordinator.update(wifi)
        now += coordinator.delayMs()

        suspend fun runRoundWithBarrier(
            evidence: RoundEvidence,
            mutateAtBarrier: () -> Unit,
        ): Boolean {
            val ticket = synchronized(networkLock) { coordinator.take() }
            val context = synchronized(networkLock) {
                MonitorRoundContext(
                    opId = opId,
                    ticket = ticket,
                    coordinatorIdentity = CoordinatorIdentity(coordinator),
                    bridgeGeneration = 1L,
                    sessionEpoch = session.sessionEpoch,
                    ownerEpoch = session.ownerEpoch,
                    linkEpoch = linkEpoch,
                    policyDigest = session.policy?.effectiveSettingsDigest,
                    adaptiveActive = true,
                )
            }
            val reachedBarrier = CompletableDeferred<Unit>()
            val releaseBarrier = CompletableDeferred<Unit>()
            val task = async {
                reachedBarrier.complete(Unit)
                releaseBarrier.await()
                evidence
            }
            reachedBarrier.await()
            mutateAtBarrier()
            releaseBarrier.complete(Unit)
            val completedEvidence = task.await()

            var admitted = false
            synchronized(networkLock) {
                val check = MonitorRoundAdmission.checkLocked(
                    context = context,
                    recovery = coordinator,
                    currentBridgeGeneration = 1L,
                    currentLinkEpoch = linkEpoch,
                    adaptiveSession = session,
                )
                if (check is MonitorRoundCheck.Rejected) {
                    if (check.shouldResetMonitor) monitor.reset()
                    return@synchronized
                }
                val sample = monitor.sample(ticket.revision, coordinator.revision, ticket.ready, completedEvidence.verdict!!)
                    ?: return@synchronized
                commands.commit(opId) {
                    admitted = true
                    if (sample == ConnectionHealth.RESTORED || sample == ConnectionHealth.PATH_UNAVAILABLE) {
                        alertsShown++
                    }
                }
            }
            if (!admitted) return false

            // Downstream consumers — MUST NOT run when rejected
            if (completedEvidence.verdict == ProbeVerdict.SUCCESS) {
                val token = StablePathToken(context.sessionEpoch, opId, context.linkEpoch, activeKey)
                if (stableTracker.onSuccess(token, now)) {
                    historyWrites++
                    if (stableTracker.markPromoted(opId)) promotions++
                }
            } else {
                stableTracker.onFailure()
            }
            runtime.onMainRoundCompleted(completedEvidence, activeKey, now)
            runtime.drainEvents(now)
            return true
        }

        // Case 1: Network changes at barrier, old 204 returns -> rejected, 0 side effects
        val admittedOld204 = runRoundWithBarrier(
            evidence = successEvidence(1L, coordinator.revision, now, now + 50L),
            mutateAtBarrier = {
                synchronized(networkLock) {
                    coordinator.update(cell)
                    linkEpoch++
                }
            },
        )
        assertFalse(admittedOld204)
        assertEquals(0, historyWrites)
        assertEquals(0, promotions)
        assertEquals(0, alertsShown)
        assertEquals(AdaptivePhase.WATCH, runtime.currentState.phase)
        assertNull(runtime.currentState.firstFailure)

        // Advance settle for cell, then change network again at barrier and return old transport failure
        now += coordinator.delayMs()
        val admittedOldTransport = runRoundWithBarrier(
            evidence = bothTransportEvidence(2L, coordinator.revision, now, now + 50L),
            mutateAtBarrier = {
                synchronized(networkLock) {
                    coordinator.update(wifi)
                    linkEpoch++
                }
            },
        )
        assertFalse(admittedOldTransport)
        assertEquals(0, historyWrites)
        assertEquals(0, promotions)
        assertEquals(0, alertsShown)
        assertEquals(AdaptivePhase.WATCH, runtime.currentState.phase)
        assertNull(runtime.currentState.firstFailure)

        // Positive current case: settle on wifi, two valid 204 rounds >= 10s apart -> all consumers observe them
        now += coordinator.delayMs()
        assertTrue(runRoundWithBarrier(successEvidence(3L, coordinator.revision, now, now + 40L)) {})
        assertEquals(0, historyWrites) // first confirmation alone does not write history yet
        now += 11_000L
        assertTrue(runRoundWithBarrier(successEvidence(4L, coordinator.revision, now, now + 40L)) {})
        assertEquals(1, historyWrites)
        assertEquals(1, promotions)
        assertEquals(AdaptivePhase.WATCH, runtime.currentState.phase)

        runtime.stopSession(now + 100L)
        opHold.complete(Unit)
    }

    @Test
    fun rejectsOnCommandSessionOwnerPolicyBridgeAndLocalFaultChanges() {
        var now = 10_000L
        val coordinator = RecoveryCoordinator { now }
        coordinator.update(PhysicalLink("n1", "WIFI", validated = true, signature = "s1"))
        now += coordinator.delayMs()
        val ticket = coordinator.take()

        val profileA = vlessProfile("A", "node-a.example.org")
        val settings = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = true)
        val activeKey = AdaptiveRuntime.buildActiveCandidateKey(profileA, settings)
        val session = AdaptiveSession()
        session.startManualSession(
            rootProfileId = profileA.id,
            rootGroupId = "g1",
            activeProfileId = profileA.id,
            activeKey = activeKey,
            settings = settings,
            linkUsable = true,
            linkValidated = true,
            linkEpoch = 5L,
            linkStableAtElapsedMs = 1_000L,
            nowElapsedMs = now,
        )

        fun baseContext() = MonitorRoundContext(
            opId = 1L,
            ticket = ticket,
            coordinatorIdentity = CoordinatorIdentity(coordinator),
            bridgeGeneration = 10L,
            sessionEpoch = session.sessionEpoch,
            ownerEpoch = session.ownerEpoch,
            linkEpoch = 5L,
            policyDigest = session.policy?.effectiveSettingsDigest,
            adaptiveActive = true,
        )

        // Baseline valid
        assertEquals(
            MonitorRoundCheck.Admitted,
            MonitorRoundAdmission.checkLocked(baseContext(), coordinator, 10L, 5L, session),
        )

        // Different coordinator instance
        val otherCoord = RecoveryCoordinator { now }
        assertEquals(
            MonitorRoundCheck.Rejected(MonitorRoundRejection.COORDINATOR_CHANGED),
            MonitorRoundAdmission.checkLocked(baseContext(), otherCoord, 10L, 5L, session),
        )

        // Bridge generation changed
        assertEquals(
            MonitorRoundCheck.Rejected(MonitorRoundRejection.BRIDGE_CHANGED),
            MonitorRoundAdmission.checkLocked(baseContext(), coordinator, 11L, 5L, session),
        )

        // Link epoch changed
        assertEquals(
            MonitorRoundCheck.Rejected(MonitorRoundRejection.LINK_EPOCH_CHANGED),
            MonitorRoundAdmission.checkLocked(baseContext(), coordinator, 10L, 6L, session),
        )

        // Local fault signaled (pendingLocal)
        coordinator.localSignal()
        assertEquals(
            MonitorRoundCheck.Rejected(MonitorRoundRejection.TICKET_INVALID),
            MonitorRoundAdmission.checkLocked(baseContext(), coordinator, 10L, 5L, session),
        )
        coordinator.take() // clear pendingLocal for next checks

        // Policy narrowed
        val ctxBeforeNarrow = baseContext()
        session.narrowPolicy(settings.copy(autoFailoverEnabled = false))
        assertEquals(
            MonitorRoundCheck.Rejected(MonitorRoundRejection.POLICY_CHANGED),
            MonitorRoundAdmission.checkLocked(ctxBeforeNarrow, coordinator, 10L, 5L, session),
        )

        // Owner transferred
        val ctxBeforeTransfer = baseContext()
        session.transferOwnership()
        assertEquals(
            MonitorRoundCheck.Rejected(MonitorRoundRejection.OWNER_CHANGED),
            MonitorRoundAdmission.checkLocked(ctxBeforeTransfer, coordinator, 10L, 5L, session),
        )
    }

    @Test
    fun k03_barriersAfterAwaitAndAfterStillValid_allMutationsRejectWithZeroSideEffects(): Unit = runBlocking {
        val profileA = vlessProfile("A", "node-a.example.org")
        val profileB = vlessProfile("B", "node-b.example.org")
        val group = SubscriptionGroup(id = "g1", name = "Main")
        val settings = AppSettings(
            monitorEnabled = true,
            adaptiveRecovery = true,
            autoFailoverEnabled = true,
            adaptiveRemember = true,
        )
        val activeKey = AdaptiveRuntime.buildActiveCandidateKey(profileB, settings)
        val wifi = PhysicalLink("wifi1", "WIFI", validated = true, signature = "s1")
        val cell = PhysicalLink("cell2", "CELLULAR", validated = true, signature = "s2")

        suspend fun runMutationCase(
            verdict: ProbeVerdict,
            barrierInsideFollowUpRead: Boolean,
            mutate: (
                commands: TunnelCommands,
                session: AdaptiveSession,
                getCoord: () -> RecoveryCoordinator,
                setCoord: (RecoveryCoordinator) -> Unit,
                incLinkEpoch: () -> Unit,
                incBridge: () -> Unit,
            ) -> Unit,
        ) {
            var now = 40_000L
            val networkLock = Any()
            var coordinator = RecoveryCoordinator { now }
            coordinator.update(wifi)
            now += coordinator.delayMs()

            val monitor = ConnectionMonitor()
            val outage = Outage()
            val budget = RecoveryBudget({ now }, { 0L })
            val commands = TunnelCommands(this)
            val opReady = CompletableDeferred<Long>()
            val opHold = CompletableDeferred<Unit>()
            assertTrue(commands.submit { id ->
                opReady.complete(id)
                opHold.await()
            })
            val opId = opReady.await()

            val session = AdaptiveSession()
            session.startManualSession(
                rootProfileId = profileA.id,
                rootGroupId = group.id,
                activeProfileId = profileB.id,
                activeKey = activeKey,
                settings = settings,
                linkUsable = true,
                linkValidated = true,
                linkEpoch = 1L,
                linkStableAtElapsedMs = 1_000L,
                nowElapsedMs = now,
            )
            val runtime = AdaptiveRuntime(
                session = session,
                sessionEpoch = session.sessionEpoch,
                ownerEpoch = session.ownerEpoch,
                scope = this,
                onWake = {},
                readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, profileB), settings, "s1") },
                runControlProbe = { CompletableDeferred<RoundEvidence>().await() },
                runTrial = { _, _, _, _ -> CompletableDeferred<TrialExecutionResult>().await() },
                onPublish = {},
                nowElapsedMs = { now },
            )
            var linkEpoch = 1L
            var bridgeGen = 10L
            val stableTracker = StableConfirmationTracker()
            val ticket = coordinator.take()
            val context = MonitorRoundContext(
                opId = opId,
                ticket = ticket,
                coordinatorIdentity = CoordinatorIdentity(coordinator),
                bridgeGeneration = bridgeGen,
                sessionEpoch = session.sessionEpoch,
                ownerEpoch = session.ownerEpoch,
                linkEpoch = linkEpoch,
                policyDigest = session.policy?.effectiveSettingsDigest,
                adaptiveActive = session.isSearchAuthorized,
            )

            // Pre-seed stableTracker with 1st success at t=now-11s so a 2nd admitted success would trigger history & promotion!
            val seedToken = StablePathToken(
                sessionEpoch = session.sessionEpoch,
                opId = opId,
                linkEpoch = linkEpoch,
                candidateKey = activeKey,
                ownerEpoch = session.ownerEpoch,
                resetGeneration = settings.adaptiveResetGeneration,
                policyDigest = session.policy!!.effectiveSettingsDigest,
                revision = ticket.revision,
                bridgeGeneration = bridgeGen,
            )
            assertFalse(stableTracker.onSuccess(seedToken, now - 11_000L))

            var historyWrites = 0
            var promotions = 0
            var alertsShown = 0
            val evidence = if (verdict == ProbeVerdict.SUCCESS) {
                successEvidence(1L, ticket.revision, now, now + 30L)
            } else {
                bothTransportEvidence(1L, ticket.revision, now, now + 30L)
            }

            if (!barrierInsideFollowUpRead) {
                // Barrier 1: after task.await, before applyLocked
                mutate(commands, session, { coordinator }, { coordinator = it }, { linkEpoch++ }, { bridgeGen++ })
            }

            val applyResult = synchronized(networkLock) {
                MonitorRoundAdmission.applyLocked(
                    context = context,
                    recovery = coordinator,
                    currentBridgeGeneration = bridgeGen,
                    currentLinkEpoch = linkEpoch,
                    adaptiveSession = session,
                    monitor = monitor,
                    outage = outage,
                    budget = budget,
                    commands = commands,
                    verdict = verdict,
                    revision = ticket.revision,
                    regular = true,
                    initialAutoFailoverEnabled = true,
                    initialSelectedProfileId = profileA.id,
                    profileId = profileB.id,
                    startedAsAdaptive = true,
                    stall = false,
                    attempted = false,
                    isRunning = { true },
                    currentHealth = { ConnectionHealth.UNVERIFIED },
                    onConfirmLoss = { alertsShown++ },
                    onRestored = { alertsShown++ },
                )
            }

            if (!barrierInsideFollowUpRead) {
                assertTrue(
                    "Expected Rejected or Skipped at barrier 1, got $applyResult",
                    applyResult is MonitorRoundApplyResult.Rejected || applyResult is MonitorRoundApplyResult.Skipped,
                )
                assertEquals(0, alertsShown)
                assertEquals(0, historyWrites)
                assertEquals(0, promotions)
                assertEquals(AdaptivePhase.WATCH, runtime.currentState.phase)
                assertNull(runtime.currentState.firstFailure)
            } else {
                val applied = applyResult as MonitorRoundApplyResult.Applied
                assertTrue(applied.adaptiveFollowUpAllowed)
                val isRoundCurrent: () -> Boolean = {
                    commands.isCurrent(opId) && synchronized(networkLock) {
                        MonitorRoundAdmission.checkLocked(
                            context = context,
                            recovery = coordinator,
                            currentBridgeGeneration = bridgeGen,
                            currentLinkEpoch = linkEpoch,
                            adaptiveSession = session,
                        ) is MonitorRoundCheck.Admitted
                    }
                }
                // Barrier 2: after first stillValid check, during readLiveSettings (for SUCCESS) or before onMainRoundCompleted
                val nextWait = MonitorRoundAdmission.applyAdaptiveFollowUp(
                    context = context,
                    evidence = evidence,
                    activeKey = activeKey,
                    profileId = profileB.id,
                    nowRoundMs = now + 30L,
                    fallbackWaitMs = 15_000L,
                    adaptiveSession = session,
                    adaptiveRuntime = runtime,
                    stableTracker = stableTracker,
                    isRoundCurrent = isRoundCurrent,
                    readLiveSettings = {
                        mutate(commands, session, { coordinator }, { coordinator = it }, { linkEpoch++ }, { bridgeGen++ })
                        settings
                    },
                    onRecordHistorySuccess = { _, _, auth -> if (auth()) historyWrites++ },
                    onPromoteProfile = { _, _, auth ->
                        if (auth()) {
                            promotions++
                            true
                        } else {
                            false
                        }
                    },
                )
                if (verdict == ProbeVerdict.SUCCESS) {
                    assertNull("Expected follow-up to be rejected after barrier 2 mutation", nextWait)
                }
                assertEquals(0, historyWrites)
                assertEquals(0, promotions)
                assertFalse(stableTracker.isPromoted(opId))
                assertNull(runtime.currentState.firstFailure)
            }

            opHold.complete(Unit)
            runtime.stopSession(now + 100L)
        }

        val mutations: List<(TunnelCommands, AdaptiveSession, () -> RecoveryCoordinator, (RecoveryCoordinator) -> Unit, () -> Unit, () -> Unit) -> Unit> = listOf(
            // 1. STOP / superseding command
            { cmds, _, _, _, _, _ -> cmds.submit(isStop = true) {} },
            // 2. Owner transfer
            { _, sess, _, _, _, _ -> sess.transferOwnership() },
            // 3. Coordinator replacement
            { _, _, _, setCoord, _, _ -> setCoord(RecoveryCoordinator { 50_000L }) },
            // 4. Ticket revision change
            { _, _, getCoord, _, _, _ -> getCoord().update(cell) },
            // 5. Link epoch change
            { _, _, _, _, incLink, _ -> incLink() },
            // 6. Bridge generation change
            { _, _, _, _, _, incBridge -> incBridge() },
            // 7. Policy narrowing (adaptiveRecovery = false)
            { _, sess, _, _, _, _ -> sess.narrowPolicy(settings.copy(adaptiveRecovery = false)) },
            // 8. Local fault signal (pendingLocal)
            { _, _, getCoord, _, _, _ -> getCoord().localSignal() },
        )

        for (m in mutations) {
            runMutationCase(ProbeVerdict.SUCCESS, barrierInsideFollowUpRead = false, mutate = m)
            runMutationCase(ProbeVerdict.TRANSPORT, barrierInsideFollowUpRead = false, mutate = m)
            runMutationCase(ProbeVerdict.SUCCESS, barrierInsideFollowUpRead = true, mutate = m)
        }

        // Positive unchanged context: 2 successes >= 10s apart -> 1 history write, 1 promotion, runtime updated.
        run {
            var now = 50_000L
            val coordinator = RecoveryCoordinator { now }
            coordinator.update(wifi)
            now += coordinator.delayMs()
            val commands = TunnelCommands(this)
            val opReady = CompletableDeferred<Long>()
            val opHold = CompletableDeferred<Unit>()
            assertTrue(commands.submit { id ->
                opReady.complete(id)
                opHold.await()
            })
            val opId = opReady.await()
            val session = AdaptiveSession()
            session.startManualSession(
                rootProfileId = profileA.id,
                rootGroupId = group.id,
                activeProfileId = profileB.id,
                activeKey = activeKey,
                settings = settings,
                linkUsable = true,
                linkValidated = true,
                linkEpoch = 1L,
                linkStableAtElapsedMs = 1_000L,
                nowElapsedMs = now,
            )
            val runtime = AdaptiveRuntime(
                session = session,
                sessionEpoch = session.sessionEpoch,
                ownerEpoch = session.ownerEpoch,
                scope = this,
                onWake = {},
                readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, profileB), settings, "s1") },
                runControlProbe = { CompletableDeferred<RoundEvidence>().await() },
                runTrial = { _, _, _, _ -> CompletableDeferred<TrialExecutionResult>().await() },
                onPublish = {},
                nowElapsedMs = { now },
            )
            val stableTracker = StableConfirmationTracker()
            val ticket = coordinator.take()
            val context = MonitorRoundContext(
                opId = opId,
                ticket = ticket,
                coordinatorIdentity = CoordinatorIdentity(coordinator),
                bridgeGeneration = 10L,
                sessionEpoch = session.sessionEpoch,
                ownerEpoch = session.ownerEpoch,
                linkEpoch = 1L,
                policyDigest = session.policy?.effectiveSettingsDigest,
                adaptiveActive = session.isSearchAuthorized,
            )
            val isRoundCurrent: () -> Boolean = {
                commands.isCurrent(opId) && MonitorRoundAdmission.checkLocked(
                    context = context,
                    recovery = coordinator,
                    currentBridgeGeneration = 10L,
                    currentLinkEpoch = 1L,
                    adaptiveSession = session,
                ) is MonitorRoundCheck.Admitted
            }
            var historyWrites = 0
            var promotions = 0
            assertTrue(
                MonitorRoundAdmission.applyAdaptiveFollowUp(
                    context = context,
                    evidence = successEvidence(1L, ticket.revision, now, now + 30L),
                    activeKey = activeKey,
                    profileId = profileB.id,
                    nowRoundMs = now + 30L,
                    fallbackWaitMs = 15_000L,
                    adaptiveSession = session,
                    adaptiveRuntime = runtime,
                    stableTracker = stableTracker,
                    isRoundCurrent = isRoundCurrent,
                    readLiveSettings = { settings },
                    onRecordHistorySuccess = { _, _, auth -> if (auth()) historyWrites++ },
                    onPromoteProfile = { _, _, auth -> if (auth()) { promotions++; true } else false },
                ) != null,
            )
            assertEquals(0, historyWrites)
            assertEquals(0, promotions)

            now += 11_000L
            assertTrue(
                MonitorRoundAdmission.applyAdaptiveFollowUp(
                    context = context,
                    evidence = successEvidence(2L, ticket.revision, now, now + 30L),
                    activeKey = activeKey,
                    profileId = profileB.id,
                    nowRoundMs = now + 30L,
                    fallbackWaitMs = 15_000L,
                    adaptiveSession = session,
                    adaptiveRuntime = runtime,
                    stableTracker = stableTracker,
                    isRoundCurrent = isRoundCurrent,
                    readLiveSettings = { settings },
                    onRecordHistorySuccess = { _, _, auth -> if (auth()) historyWrites++ },
                    onPromoteProfile = { _, _, auth -> if (auth()) { promotions++; true } else false },
                ) != null,
            )
            assertEquals(1, historyWrites)
            assertEquals(1, promotions)
            assertEquals(profileB.id, session.expectedSelectedProfileId)

            opHold.complete(Unit)
            runtime.stopSession(now + 100L)
        }
    }

    @Test
    fun a12_waitLinkAndDisallowedPhases_rejectMainRound204WithZeroSideEffects(): Unit = runBlocking {
        var now = 60_000L
        val coordinator = RecoveryCoordinator { now }
        coordinator.update(PhysicalLink("wifi1", "WIFI", validated = true, signature = "s1"))
        now += coordinator.delayMs()
        val ticket = coordinator.take()

        val profileA = vlessProfile("A", "node-a.example.org")
        val profileB = vlessProfile("B", "node-b.example.org")
        val group = SubscriptionGroup(id = "g1", name = "Main")
        val settings = AppSettings(
            monitorEnabled = true,
            adaptiveRecovery = true,
            autoFailoverEnabled = true,
            adaptiveRemember = true,
        )
        val activeKey = AdaptiveRuntime.buildActiveCandidateKey(profileB, settings)

        val commands = TunnelCommands(this)
        val opReady = CompletableDeferred<Long>()
        val opHold = CompletableDeferred<Unit>()
        assertTrue(commands.submit { id ->
            opReady.complete(id)
            opHold.await()
        })
        val opId = opReady.await()

        val session = AdaptiveSession()
        session.startManualSession(
            rootProfileId = profileA.id,
            rootGroupId = group.id,
            activeProfileId = profileB.id,
            activeKey = activeKey,
            settings = settings,
            linkUsable = true,
            linkValidated = true,
            linkEpoch = 1L,
            linkStableAtElapsedMs = 1_000L,
            nowElapsedMs = now,
        )
        val runtime = AdaptiveRuntime(
            session = session,
            sessionEpoch = session.sessionEpoch,
            ownerEpoch = session.ownerEpoch,
            scope = this,
            onWake = {},
            readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, profileB), settings, "s1") },
            runControlProbe = { CompletableDeferred<RoundEvidence>().await() },
            runTrial = { _, _, _, _ -> CompletableDeferred<TrialExecutionResult>().await() },
            onPublish = {},
            nowElapsedMs = { now },
        )

        val context = MonitorRoundContext(
            opId = opId,
            ticket = ticket,
            coordinatorIdentity = CoordinatorIdentity(coordinator),
            bridgeGeneration = 10L,
            sessionEpoch = session.sessionEpoch,
            ownerEpoch = session.ownerEpoch,
            linkEpoch = 1L,
            policyDigest = session.policy?.effectiveSettingsDigest,
            adaptiveActive = true,
        )

        // Transition session to WAIT_LINK (e.g. excluded-UID link ineligible/captive portal while physical network still present).
        runtime.syncEnvironment(
            AdaptiveEnvironmentSnapshot(
                settings = settings,
                linkEligibility = AdaptiveLinkEligibility.Ineligible(AdaptiveReason.PORTAL),
                linkSnapshot = AdaptiveLinkSnapshot(registrationEpoch = 1L, linkEpoch = 1L, networkHandle = 100L, changedAtElapsedMs = 1_000L),
                dozing = false,
                screenOffOrPowerSave = false,
                libraryStamp = "s1",
            ),
            now,
        )
        assertEquals(AdaptivePhase.WAIT_LINK, session.state.phase)

        // 1. checkLocked rejects WAIT_LINK with PHASE_DISALLOWED.
        assertEquals(
            MonitorRoundCheck.Rejected(MonitorRoundRejection.PHASE_DISALLOWED),
            MonitorRoundAdmission.checkLocked(context, coordinator, 10L, 1L, session),
        )

        // 2. All non-main-round phases are disallowed; WATCH/CONFIRM/VERIFY/BACKOFF are allowed.
        for (disallowed in listOf(
            AdaptivePhase.OFF,
            AdaptivePhase.WAIT_LINK,
            AdaptivePhase.REPAIR,
            AdaptivePhase.BLOCKED_LOCAL,
            AdaptivePhase.HELD,
            AdaptivePhase.SWITCH,
            AdaptivePhase.SEARCH,
        )) {
            assertFalse("Phase $disallowed must be disallowed", MonitorRoundAdmission.isAdaptivePhaseAllowedForMainRound(disallowed))
        }
        for (allowed in listOf(
            AdaptivePhase.WATCH,
            AdaptivePhase.CONFIRM,
            AdaptivePhase.VERIFY,
            AdaptivePhase.BACKOFF,
        )) {
            assertTrue("Phase $allowed must be allowed", MonitorRoundAdmission.isAdaptivePhaseAllowedForMainRound(allowed))
        }

        // 3. WAIT_LINK + 204 through applyAdaptiveFollowUp produces zero side effects and does NOT leave WAIT_LINK.
        val stableTracker = StableConfirmationTracker()
        val seedToken = StablePathToken(
            sessionEpoch = session.sessionEpoch,
            opId = opId,
            linkEpoch = 1L,
            candidateKey = activeKey,
            ownerEpoch = session.ownerEpoch,
            resetGeneration = settings.adaptiveResetGeneration,
            policyDigest = session.policy!!.effectiveSettingsDigest,
            revision = ticket.revision,
            bridgeGeneration = 10L,
        )
        assertFalse(stableTracker.onSuccess(seedToken, now - 11_000L))
        var historyWrites = 0
        var promotions = 0
        val nextWait = MonitorRoundAdmission.applyAdaptiveFollowUp(
            context = context,
            evidence = successEvidence(1L, ticket.revision, now, now + 30L),
            activeKey = activeKey,
            profileId = profileB.id,
            nowRoundMs = now + 30L,
            fallbackWaitMs = 15_000L,
            adaptiveSession = session,
            adaptiveRuntime = runtime,
            stableTracker = stableTracker,
            isRoundCurrent = {
                commands.isCurrent(opId) && MonitorRoundAdmission.checkLocked(context, coordinator, 10L, 1L, session) is MonitorRoundCheck.Admitted
            },
            readLiveSettings = { settings },
            onRecordHistorySuccess = { _, _, auth -> if (auth()) historyWrites++ },
            onPromoteProfile = { _, _, auth -> if (auth()) { promotions++; true } else false },
        )
        assertNull(nextWait)
        assertEquals(0, historyWrites)
        assertEquals(0, promotions)
        assertFalse(stableTracker.isPromoted(opId))
        assertEquals(AdaptivePhase.WAIT_LINK, session.state.phase)

        // 4. Even direct AdaptiveController.MainRoundCompleted(204) in WAIT_LINK keeps WAIT_LINK.
        runtime.onMainRoundCompleted(successEvidence(2L, ticket.revision, now, now + 40L), activeKey, now + 40L)
        assertEquals(AdaptivePhase.WAIT_LINK, session.state.phase)

        opHold.complete(Unit)
        runtime.stopSession(now + 100L)
    }

    @Test
    fun a12_offToOnBetweenRounds_policyNarrowing_andPendingStart_blockEffectsWhileValidControlAccepted(): Unit = runBlocking {
        val profileA = vlessProfile("A", "node-a.example.org")
        val profileB = vlessProfile("B", "node-b.example.org")
        val group = SubscriptionGroup(id = "g1", name = "Main")
        val onSettings = AppSettings(
            monitorEnabled = true,
            adaptiveRecovery = true,
            autoFailoverEnabled = true,
            adaptiveOtherGroups = true,
            adaptiveRemember = true,
        )
        val activeKey = AdaptiveRuntime.buildActiveCandidateKey(profileB, onSettings)
        val wifi = PhysicalLink("wifi1", "WIFI", validated = true, signature = "s1")

        // Case 1: OFF during round 1 (204), then OFF->ON between rounds -> 0 promotions, 0 history writes, stays OFF.
        run {
            var now = 70_000L
            val coordinator = RecoveryCoordinator { now }
            coordinator.update(wifi)
            now += coordinator.delayMs()
            val commands = TunnelCommands(this)
            val opReady = CompletableDeferred<Long>()
            val opHold = CompletableDeferred<Unit>()
            assertTrue(commands.submit { id -> opReady.complete(id); opHold.await() })
            val opId = opReady.await()

            val session = AdaptiveSession()
            session.startManualSession(
                rootProfileId = profileA.id,
                rootGroupId = group.id,
                activeProfileId = profileB.id,
                activeKey = activeKey,
                settings = onSettings,
                linkUsable = true,
                linkValidated = true,
                linkEpoch = 1L,
                linkStableAtElapsedMs = 1_000L,
                nowElapsedMs = now,
            )
            val runtime = AdaptiveRuntime(
                session = session,
                sessionEpoch = session.sessionEpoch,
                ownerEpoch = session.ownerEpoch,
                scope = this,
                onWake = {},
                readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, profileB), onSettings, "s1") },
                runControlProbe = { CompletableDeferred<RoundEvidence>().await() },
                runTrial = { _, _, _, _ -> CompletableDeferred<TrialExecutionResult>().await() },
                onPublish = {},
                nowElapsedMs = { now },
            )
            val stableTracker = StableConfirmationTracker()
            val ticket = coordinator.take()
            val ctx = MonitorRoundContext(
                opId = opId,
                ticket = ticket,
                coordinatorIdentity = CoordinatorIdentity(coordinator),
                bridgeGeneration = 10L,
                sessionEpoch = session.sessionEpoch,
                ownerEpoch = session.ownerEpoch,
                linkEpoch = 1L,
                policyDigest = session.policy?.effectiveSettingsDigest,
                adaptiveActive = true,
            )
            var historyWrites = 0
            var promotions = 0
            val isRoundCurrent: () -> Boolean = {
                commands.isCurrent(opId) && !commands.hasPendingStart() &&
                    MonitorRoundAdmission.checkLocked(ctx, coordinator, 10L, 1L, session) is MonitorRoundCheck.Admitted
            }

            // Round 1 completes 204 while disk settings were flipped OFF (adaptiveRecovery = false).
            val r1 = MonitorRoundAdmission.applyAdaptiveFollowUp(
                context = ctx,
                evidence = successEvidence(1L, ticket.revision, now, now + 30L),
                activeKey = activeKey,
                profileId = profileB.id,
                nowRoundMs = now + 30L,
                fallbackWaitMs = 15_000L,
                adaptiveSession = session,
                adaptiveRuntime = runtime,
                stableTracker = stableTracker,
                isRoundCurrent = isRoundCurrent,
                readLiveSettings = { onSettings.copy(adaptiveRecovery = false) },
                onRecordHistorySuccess = { _, _, auth -> if (auth()) historyWrites++ },
                onPromoteProfile = { _, _, auth -> if (auth()) { promotions++; true } else false },
            )
            assertNull(r1)
            assertEquals(AdaptivePhase.OFF, session.state.phase)
            assertFalse(session.isSearchAuthorized)

            // User flips OFF -> ON between rounds! Session must stay OFF and reject Round 2.
            now += 15_000L
            runtime.syncEnvironment(
                AdaptiveEnvironmentSnapshot(
                    settings = onSettings, // adaptiveRecovery = true again!
                    linkEligibility = AdaptiveLinkEligibility.Eligible(true, AdaptiveReason.NONE, 100L, PingNetworkType.WIFI, false),
                    linkSnapshot = AdaptiveLinkSnapshot(registrationEpoch = 1L, linkEpoch = 1L, networkHandle = 100L, changedAtElapsedMs = 1_000L),
                    dozing = false,
                    screenOffOrPowerSave = false,
                    libraryStamp = "s2",
                ),
                now,
            )
            assertEquals(AdaptivePhase.OFF, session.state.phase)
            assertFalse(session.isSearchAuthorized)
            val r2 = MonitorRoundAdmission.applyAdaptiveFollowUp(
                context = ctx,
                evidence = successEvidence(2L, ticket.revision, now, now + 30L),
                activeKey = activeKey,
                profileId = profileB.id,
                nowRoundMs = now + 30L,
                fallbackWaitMs = 15_000L,
                adaptiveSession = session,
                adaptiveRuntime = runtime,
                stableTracker = stableTracker,
                isRoundCurrent = isRoundCurrent,
                readLiveSettings = { onSettings },
                onRecordHistorySuccess = { _, _, auth -> if (auth()) historyWrites++ },
                onPromoteProfile = { _, _, auth -> if (auth()) { promotions++; true } else false },
            )
            assertNull(r2)
            assertEquals(0, historyWrites)
            assertEquals(0, promotions)
            assertFalse(stableTracker.isPromoted(opId))

            opHold.complete(Unit)
            runtime.stopSession(now + 100L)
        }

        // Case 2: Non-SUCCESS (TRANSPORT) round sees narrowed policy on disk -> rejected before onMainRoundCompleted (no CONFIRM/SEARCH/SWITCH).
        run {
            var now = 80_000L
            val coordinator = RecoveryCoordinator { now }
            coordinator.update(wifi)
            now += coordinator.delayMs()
            val commands = TunnelCommands(this)
            val opReady = CompletableDeferred<Long>()
            val opHold = CompletableDeferred<Unit>()
            assertTrue(commands.submit { id -> opReady.complete(id); opHold.await() })
            val opId = opReady.await()

            val session = AdaptiveSession()
            session.startManualSession(
                rootProfileId = profileA.id,
                rootGroupId = group.id,
                activeProfileId = profileB.id,
                activeKey = activeKey,
                settings = onSettings,
                linkUsable = true,
                linkValidated = true,
                linkEpoch = 1L,
                linkStableAtElapsedMs = 1_000L,
                nowElapsedMs = now,
            )
            var trialRuns = 0
            val runtime = AdaptiveRuntime(
                session = session,
                sessionEpoch = session.sessionEpoch,
                ownerEpoch = session.ownerEpoch,
                scope = this,
                onWake = {},
                readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, profileB), onSettings, "s1") },
                runControlProbe = { CompletableDeferred<RoundEvidence>().await() },
                runTrial = { _, _, _, _ -> trialRuns++; CompletableDeferred<TrialExecutionResult>().await() },
                onPublish = {},
                nowElapsedMs = { now },
            )
            val stableTracker = StableConfirmationTracker()
            val ticket = coordinator.take()
            val ctx = MonitorRoundContext(
                opId = opId,
                ticket = ticket,
                coordinatorIdentity = CoordinatorIdentity(coordinator),
                bridgeGeneration = 10L,
                sessionEpoch = session.sessionEpoch,
                ownerEpoch = session.ownerEpoch,
                linkEpoch = 1L,
                policyDigest = session.policy?.effectiveSettingsDigest,
                adaptiveActive = true,
            )
            val rFail = MonitorRoundAdmission.applyAdaptiveFollowUp(
                context = ctx,
                evidence = bothTransportEvidence(1L, ticket.revision, now, now + 30L),
                activeKey = activeKey,
                profileId = profileB.id,
                nowRoundMs = now + 30L,
                fallbackWaitMs = 15_000L,
                adaptiveSession = session,
                adaptiveRuntime = runtime,
                stableTracker = stableTracker,
                isRoundCurrent = {
                    commands.isCurrent(opId) && !commands.hasPendingStart() &&
                        MonitorRoundAdmission.checkLocked(ctx, coordinator, 10L, 1L, session) is MonitorRoundCheck.Admitted
                },
                readLiveSettings = { onSettings.copy(autoFailoverEnabled = false) },
                onRecordHistorySuccess = { _, _, _ -> },
                onPromoteProfile = { _, _, _ -> false },
            )
            assertNull(rFail)
            assertNull(session.state.firstFailure)
            assertEquals(AdaptivePhase.WATCH, session.state.phase)
            assertFalse(session.policy!!.autoFailoverEnabled)
            assertEquals(0, trialRuns)

            // Pending START registered -> applyLocked suppresses adaptiveFollowUpAllowed.
            val pendingHold = CompletableDeferred<Unit>()
            commands.registerPendingStart(startId = 2, dispatchedCommandId = 50L) { pendingHold.await() }
            assertTrue(commands.hasPendingStart())
            val monitor = ConnectionMonitor()
            val outage = Outage()
            val budget = RecoveryBudget({ now }, { 0L })
            val ctxAfterNarrow = ctx.copy(policyDigest = session.policy?.effectiveSettingsDigest)
            val appliedWithPending = MonitorRoundAdmission.applyLocked(
                context = ctxAfterNarrow,
                recovery = coordinator,
                currentBridgeGeneration = 10L,
                currentLinkEpoch = 1L,
                adaptiveSession = session,
                monitor = monitor,
                outage = outage,
                budget = budget,
                commands = commands,
                verdict = ProbeVerdict.SUCCESS,
                revision = ticket.revision,
                regular = true,
                initialAutoFailoverEnabled = true,
                initialSelectedProfileId = profileA.id,
                profileId = profileB.id,
                startedAsAdaptive = true,
                stall = false,
                attempted = false,
                isRunning = { true },
                currentHealth = { ConnectionHealth.CHECKING },
            ) as MonitorRoundApplyResult.Applied
            assertFalse("Pending START must suppress adaptive follow-up", appliedWithPending.adaptiveFollowUpAllowed)

            pendingHold.complete(Unit)
            opHold.complete(Unit)
            runtime.stopSession(now + 100L)
        }
    }

    @Test
    fun a13_repairAndRevisionChangeBetween204_noHistoryOrPromotion_cleanPairPassesOnce(): Unit = runBlocking {
        val profileA = vlessProfile("A", "node-a.example.org")
        val profileB = vlessProfile("B", "node-b.example.org")
        val group = SubscriptionGroup(id = "g1", name = "Main")
        val settings = AppSettings(
            monitorEnabled = true,
            adaptiveRecovery = true,
            autoFailoverEnabled = true,
            adaptiveRemember = true,
            adaptiveResetGeneration = 1L,
        )
        val activeKey = AdaptiveRuntime.buildActiveCandidateKey(profileB, settings)
        val wifi1 = PhysicalLink("wifi1", "WIFI", validated = true, signature = "sig1")
        val wifi2 = PhysicalLink("wifi2", "WIFI", validated = true, signature = "sig2")

        var now = 40_000L
        val coordinator = RecoveryCoordinator { now }
        coordinator.update(wifi1)
        now += coordinator.delayMs()

        val commands = TunnelCommands(this)
        val opReady = CompletableDeferred<Long>()
        val opHold = CompletableDeferred<Unit>()
        assertTrue(commands.submit { id ->
            opReady.complete(id)
            opHold.await()
        })
        val opId = opReady.await()

        val session = AdaptiveSession()
        session.startManualSession(
            rootProfileId = profileA.id,
            rootGroupId = group.id,
            activeProfileId = profileB.id,
            activeKey = activeKey,
            settings = settings,
            linkUsable = true,
            linkValidated = true,
            linkEpoch = 1L,
            linkStableAtElapsedMs = 1_000L,
            nowElapsedMs = now,
        )
        val runtime = AdaptiveRuntime(
            session = session,
            sessionEpoch = session.sessionEpoch,
            ownerEpoch = session.ownerEpoch,
            scope = this,
            onWake = {},
            readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, profileB), settings, "s1") },
            runControlProbe = { CompletableDeferred<RoundEvidence>().await() },
            runTrial = { _, _, _, _ -> CompletableDeferred<TrialExecutionResult>().await() },
            onPublish = {},
            nowElapsedMs = { now },
        )

        val stableTracker = StableConfirmationTracker()
        var bridgeGen = 10L
        var historyWrites = 0
        var promotions = 0

        fun runSuccessRound(roundId: Long, atMs: Long): Long? {
            val ticket = coordinator.take()
            val ctx = MonitorRoundContext(
                opId = opId,
                ticket = ticket,
                coordinatorIdentity = CoordinatorIdentity(coordinator),
                bridgeGeneration = bridgeGen,
                sessionEpoch = session.sessionEpoch,
                ownerEpoch = session.ownerEpoch,
                linkEpoch = 1L,
                policyDigest = session.policy?.effectiveSettingsDigest,
                adaptiveActive = session.isSearchAuthorized,
            )
            return MonitorRoundAdmission.applyAdaptiveFollowUp(
                context = ctx,
                evidence = successEvidence(roundId, ticket.revision, atMs, atMs + 20L),
                activeKey = activeKey,
                profileId = profileB.id,
                nowRoundMs = atMs + 20L,
                fallbackWaitMs = 15_000L,
                adaptiveSession = session,
                adaptiveRuntime = runtime,
                stableTracker = stableTracker,
                isRoundCurrent = {
                    commands.isCurrent(opId) && !commands.hasPendingStart() &&
                        MonitorRoundAdmission.checkLocked(ctx, coordinator, bridgeGen, 1L, session) is MonitorRoundCheck.Admitted
                },
                readLiveSettings = { settings },
                onRecordHistorySuccess = { _, _, auth -> if (auth()) historyWrites++ },
                onPromoteProfile = { _, _, auth -> if (auth()) { promotions++; true } else false },
            )
        }

        // 1st 204 on (rev=1, bridge=10)
        assertNotNull(runSuccessRound(1L, now))
        assertEquals(0, historyWrites)
        assertEquals(0, promotions)

        // Repair bumps bridgeGeneration (10 -> 11) before 2nd 204
        bridgeGen = 11L
        now += 12_000L
        assertNotNull(runSuccessRound(2L, now))
        assertEquals("Repair between 204s must not write history", 0, historyWrites)
        assertEquals("Repair between 204s must not promote B", 0, promotions)

        // Network change bumps ticket.revision before next 204 (linkEpoch unchanged)
        now += 12_000L
        coordinator.update(wifi2)
        now += coordinator.delayMs()
        assertNotNull(runSuccessRound(3L, now))
        assertEquals("Network revision change between 204s must not write history", 0, historyWrites)
        assertEquals("Network revision change between 204s must not promote B", 0, promotions)

        // Clean 2nd 204 >= 10s later on the same (rev, bridge=11) completes the pair once
        now += 11_000L
        assertNotNull(runSuccessRound(4L, now))
        assertEquals(1, historyWrites)
        assertEquals(1, promotions)
        assertTrue(stableTracker.isPromoted(opId))

        // Another 204 on same pair must NOT promote a second time
        now += 11_000L
        assertNotNull(runSuccessRound(5L, now))
        assertEquals(1, promotions)

        opHold.complete(Unit)
        runtime.stopSession(now + 100L)
    }
}
