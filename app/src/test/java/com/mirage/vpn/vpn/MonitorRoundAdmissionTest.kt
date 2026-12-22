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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MonitorRoundAdmissionTest {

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
}
