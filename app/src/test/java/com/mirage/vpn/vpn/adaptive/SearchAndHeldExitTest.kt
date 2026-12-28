package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.BuildConfig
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
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.parser.SubscriptionParser
import com.mirage.vpn.vpn.MonitorRoundAdmission
import com.mirage.vpn.vpn.MonitorRoundCheck
import com.mirage.vpn.vpn.MonitorRoundContext
import com.mirage.vpn.vpn.MonitorRoundRejection
import com.mirage.vpn.vpn.PhysicalLink
import com.mirage.vpn.vpn.RecoveryCoordinator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class SearchAndHeldExitTest {

    private fun vlessProfile(id: String, host: String, groupId: String = "g1"): VpnProfile {
        val rawUri = "vless://11111111-1111-1111-1111-111111111111@$host:443" +
            "?encryption=none&security=tls&type=tcp&sni=$host#$id"
        return SubscriptionParser.parse(rawUri).single().copy(
            id = id,
            subscriptionId = groupId,
        )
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

    private fun localEvidence(roundId: Long, startMs: Long, endMs: Long): RoundEvidence = RoundEvidence(
        roundId = roundId,
        operationId = 1L,
        revision = 1L,
        primary = ProbeAttemptOutcome(ProbeDestination.PRIMARY, ProbeVerdict.LOCAL, ProbeStage.LOCAL, false, false, 5L),
        secondary = null,
        startedElapsedMs = startMs,
        finishedElapsedMs = endMs,
        probe = ActiveProbe.failure(ProbeStage.LOCAL, RuntimeException("local")),
        cancelled = false,
    )

    private fun envSnapshot(
        settings: AppSettings,
        dozing: Boolean = false,
        linkEpoch: Long = 1L,
        stamp: String = "stamp-1",
    ): AdaptiveEnvironmentSnapshot = AdaptiveEnvironmentSnapshot(
        settings = settings,
        linkEligibility = AdaptiveLinkEligibility.Eligible(
            validated = false,
            reason = AdaptiveReason.UNVALIDATED,
            networkHandle = 100L,
            pingNetworkType = PingNetworkType.CELLULAR,
            weakNetworkHint = true,
        ),
        linkSnapshot = AdaptiveLinkSnapshot(
            registrationEpoch = 1L,
            linkEpoch = linkEpoch,
            networkHandle = 100L,
            changedAtElapsedMs = 1_000L,
        ),
        dozing = dozing,
        screenOffOrPowerSave = false,
        libraryStamp = stamp,
    )

    private suspend fun pumpCoroutines() {
        repeat(8) { yield() }
    }

    @Test
    fun dozeEnterAndExitBetweenSync_exitsSearchCancelsJobsAndResumesCleanly() = runBlocking {
        var now = 10_000L
        val profileA = vlessProfile("A", "node-a.example.org")
        val profileB = vlessProfile("B", "node-b.example.org")
        val group = SubscriptionGroup(id = "g1", name = "Main")
        val settings = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = true)
        val activeKey = AdaptiveRuntime.buildActiveCandidateKey(profileA, settings)

        val session = AdaptiveSession()
        session.startManualSession(
            rootProfileId = profileA.id,
            rootGroupId = group.id,
            activeProfileId = profileA.id,
            activeKey = activeKey,
            settings = settings,
            linkUsable = true,
            linkValidated = false,
            linkEpoch = 1L,
            linkStableAtElapsedMs = 2_000L,
            nowElapsedMs = now,
        )

        val controlCancelled = AtomicBoolean(false)
        val trialCancelled = AtomicBoolean(false)
        val controlStarted = CompletableDeferred<Unit>()
        val trialStarted = CompletableDeferred<Unit>()

        val runtime = AdaptiveRuntime(
            session = session,
            sessionEpoch = session.sessionEpoch,
            ownerEpoch = session.ownerEpoch,
            scope = this,
            onWake = {},
            readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, profileB), settings, "stamp-1") },
            runControlProbe = {
                controlStarted.complete(Unit)
                try {
                    CompletableDeferred<RoundEvidence>().await()
                } catch (e: CancellationException) {
                    controlCancelled.set(true)
                    throw e
                }
            },
            runTrial = { _, _, _, _ ->
                trialStarted.complete(Unit)
                try {
                    CompletableDeferred<TrialExecutionResult>().await()
                } catch (e: CancellationException) {
                    trialCancelled.set(true)
                    throw e
                }
            },
            onPublish = {},
            nowElapsedMs = { now },
            dryRunSwitch = true,
        )

        runtime.syncEnvironment(envSnapshot(settings, dozing = false), now)
        runtime.onMainRoundCompleted(bothTransportEvidence(1L, now - 100L, now), activeKey, now)
        now += 3_100L
        runtime.onMainRoundCompleted(bothTransportEvidence(2L, now - 100L, now), activeKey, now)
        if (!BuildConfig.DEBUG) {
            runtime.assertSearchDenied()
            runtime.closeOwner()
            return@runBlocking
        }
        assertEquals(AdaptivePhase.SEARCH, runtime.currentState.phase)
        assertTrue(runtime.isSearchInFlight())

        runtime.awaitSignal(controlStarted, "controlStarted")
        runtime.awaitSignal(trialStarted, "trialStarted")

        // Doze enters (cancels active jobs) and exits BEFORE next syncEnvironment.
        runtime.invalidateAndWake(doze = true)
        pumpCoroutines()
        assertTrue(controlCancelled.get())
        assertTrue(trialCancelled.get())

        // Next syncEnvironment sees dozing = false (Doze already exited).
        now += 500L
        runtime.syncEnvironment(envSnapshot(settings, dozing = false), now)
        runtime.drainEvents(now)

        assertEquals(AdaptivePhase.WATCH, runtime.currentState.phase)
        assertFalse(runtime.isSearchInFlight())
        assertTrue(runtime.currentState.inFlight.isEmpty())
        assertNull(runtime.currentState.controlProbeRequestId)

        // Consumer is no longer stalled and accepts subsequent failure rounds.
        now += 500L
        runtime.onMainRoundCompleted(bothTransportEvidence(3L, now - 100L, now), activeKey, now)
        assertEquals(AdaptivePhase.CONFIRM, runtime.currentState.phase)

        runtime.stopSession(now)
    }

    @Test
    fun dozeEnterAndExitBetweenSync_inHeld_exitsOrphanedSearchAndStartsFreshWave() = runBlocking {
        var now = 20_000L
        val profileA = vlessProfile("A", "node-a.example.org")
        val profileB = vlessProfile("B", "node-b.example.org")
        val group = SubscriptionGroup(id = "g1", name = "Main")
        val settings = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = true)
        val keyA = AdaptiveRuntime.buildActiveCandidateKey(profileA, settings)

        val session = AdaptiveSession()
        session.startManualSession(
            rootProfileId = profileA.id,
            rootGroupId = group.id,
            activeProfileId = profileA.id,
            activeKey = keyA,
            settings = settings,
            linkUsable = true,
            linkValidated = false,
            linkEpoch = 1L,
            linkStableAtElapsedMs = 2_000L,
            nowElapsedMs = now,
        )
        session.markSwitchFailed(
            expectedSessionEpoch = session.sessionEpoch,
            tunAlive = true,
            cleanupConfirmed = true,
            failedKey = null,
            nowElapsedMs = now,
        )
        assertEquals(AdaptivePhase.HELD, session.state.phase)

        val trialLaunchCount = AtomicInteger(0)
        val firstTrialStarted = CompletableDeferred<Unit>()
        val firstTrialCancelled = AtomicBoolean(false)
        val secondTrialStarted = CompletableDeferred<Unit>()

        val runtime = AdaptiveRuntime(
            session = session,
            sessionEpoch = session.sessionEpoch,
            ownerEpoch = session.ownerEpoch,
            scope = this,
            onWake = {},
            readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, profileB), settings, "stamp-1") },
            runControlProbe = { error("HELD must not run control probe") },
            runTrial = { _, _, _, _ ->
                val n = trialLaunchCount.incrementAndGet()
                if (n == 1) {
                    firstTrialStarted.complete(Unit)
                    try {
                        CompletableDeferred<TrialExecutionResult>().await()
                    } catch (e: CancellationException) {
                        firstTrialCancelled.set(true)
                        throw e
                    }
                } else {
                    secondTrialStarted.complete(Unit)
                    TrialExecutionResult(AdaptiveOutcome.VERIFIED, now + 50L)
                }
            },
            onPublish = {},
            nowElapsedMs = { now },
            dryRunSwitch = true,
        )

        runtime.syncEnvironment(envSnapshot(settings, dozing = false), now)
        runtime.triggerTimerWake(now)
        if (!BuildConfig.DEBUG) {
            runtime.assertSearchDenied()
            runtime.closeOwner()
            return@runBlocking
        }
        assertEquals(AdaptivePhase.SEARCH, runtime.currentState.phase)
        runtime.awaitSignal(firstTrialStarted, "firstTrialStarted")

        // Doze enters and exits between sync passes.
        runtime.invalidateAndWake(doze = true)
        pumpCoroutines()
        assertTrue(firstTrialCancelled.get())

        now += 500L
        runtime.syncEnvironment(envSnapshot(settings, dozing = false), now)
        runtime.awaitSignal(secondTrialStarted, "secondTrialStarted")
        pumpCoroutines()
        now += 100L
        runtime.drainEvents(now)

        assertEquals(2, trialLaunchCount.get())
        assertEquals(1, session.wouldSwitches.size)
        runtime.stopSession(now)
    }

    @Test
    fun transferOwnership_duringSearch_clearsOldRequestsAndLeavesNoOrphanedJobs() = runBlocking {
        var now = 10_000L
        val profileA = vlessProfile("A", "node-a.example.org")
        val profileB = vlessProfile("B", "node-b.example.org")
        val group = SubscriptionGroup(id = "g1", name = "Main")
        val settings = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = true)
        val activeKey = AdaptiveRuntime.buildActiveCandidateKey(profileA, settings)

        val session = AdaptiveSession()
        session.startManualSession(
            rootProfileId = profileA.id,
            rootGroupId = group.id,
            activeProfileId = profileA.id,
            activeKey = activeKey,
            settings = settings,
            linkUsable = true,
            linkValidated = false,
            linkEpoch = 1L,
            linkStableAtElapsedMs = 2_000L,
            nowElapsedMs = now,
        )

        val controlStarted = CompletableDeferred<Unit>()
        val trialStarted = CompletableDeferred<Unit>()
        val controlCancelled = AtomicBoolean(false)
        val trialCancelled = AtomicBoolean(false)

        val oldOwnerEpoch = session.ownerEpoch
        val oldRuntime = AdaptiveRuntime(
            session = session,
            sessionEpoch = session.sessionEpoch,
            ownerEpoch = oldOwnerEpoch,
            scope = this,
            onWake = {},
            readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, profileB), settings, "stamp-1") },
            runControlProbe = {
                controlStarted.complete(Unit)
                try {
                    CompletableDeferred<RoundEvidence>().await()
                } catch (e: CancellationException) {
                    controlCancelled.set(true)
                    throw e
                }
            },
            runTrial = { _, _, _, _ ->
                trialStarted.complete(Unit)
                try {
                    CompletableDeferred<TrialExecutionResult>().await()
                } catch (e: CancellationException) {
                    trialCancelled.set(true)
                    throw e
                }
            },
            onPublish = {},
            nowElapsedMs = { now },
            dryRunSwitch = true,
        )

        oldRuntime.syncEnvironment(envSnapshot(settings), now)
        oldRuntime.onMainRoundCompleted(bothTransportEvidence(1L, now - 100L, now), activeKey, now)
        now += 3_100L
        oldRuntime.onMainRoundCompleted(bothTransportEvidence(2L, now - 100L, now), activeKey, now)
        if (!BuildConfig.DEBUG) {
            oldRuntime.assertSearchDenied()
            oldRuntime.closeOwner()
            return@runBlocking
        }
        assertEquals(AdaptivePhase.SEARCH, session.state.phase)
        assertTrue(session.state.inFlight.isNotEmpty())
        assertTrue(session.state.controlProbeRequestId != null)
        oldRuntime.awaitSignal(controlStarted, "controlStarted")
        oldRuntime.awaitSignal(trialStarted, "trialStarted")

        // Transfer ownership to a new consumer.
        oldRuntime.closeOwner()
        val newOwnerEpoch = session.transferOwnership()
        pumpCoroutines()

        assertNotEquals(oldOwnerEpoch, newOwnerEpoch)
        assertTrue(controlCancelled.get())
        assertTrue(trialCancelled.get())
        assertEquals(AdaptivePhase.WATCH, session.state.phase)
        assertTrue(session.state.inFlight.isEmpty())
        assertNull(session.state.controlProbeRequestId)
        assertNull(session.state.pendingWinner)
        assertFalse(session.state.awaitingCleanupForAdmit)
        assertTrue(session.state.ledger.reservedLaunches.isEmpty())

        val newRuntime = AdaptiveRuntime(
            session = session,
            sessionEpoch = session.sessionEpoch,
            ownerEpoch = newOwnerEpoch,
            scope = this,
            onWake = {},
            readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, profileB), settings, "stamp-1") },
            runControlProbe = { bothTransportEvidence(99L, now, now + 10L) },
            runTrial = { _, _, _, _ -> TrialExecutionResult(AdaptiveOutcome.VERIFIED, now + 10L) },
            onPublish = {},
            nowElapsedMs = { now },
            dryRunSwitch = true,
        )

        assertFalse(newRuntime.isSearchInFlight())
        newRuntime.syncEnvironment(envSnapshot(settings), now)
        newRuntime.onMainRoundCompleted(bothTransportEvidence(3L, now - 100L, now), activeKey, now)
        assertEquals(AdaptivePhase.CONFIRM, newRuntime.currentState.phase)

        newRuntime.stopSession(now)
    }

    @Test
    fun controlProbeLocalWithoutExternalSignal_requestsSingleRepairAndExitsRepairPhase() = runBlocking {
        var now = 10_000L
        val profileA = vlessProfile("A", "node-a.example.org")
        val profileB = vlessProfile("B", "node-b.example.org")
        val group = SubscriptionGroup(id = "g1", name = "Main")
        val settings = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = true)
        val activeKey = AdaptiveRuntime.buildActiveCandidateKey(profileA, settings)

        val session = AdaptiveSession()
        session.startManualSession(
            rootProfileId = profileA.id,
            rootGroupId = group.id,
            activeProfileId = profileA.id,
            activeKey = activeKey,
            settings = settings,
            linkUsable = true,
            linkValidated = false,
            linkEpoch = 1L,
            linkStableAtElapsedMs = 2_000L,
            nowElapsedMs = now,
        )

        val controlDeferred = CompletableDeferred<RoundEvidence>()
        val trialStarted = CompletableDeferred<Unit>()
        val trialCancelled = AtomicBoolean(false)

        val runtime = AdaptiveRuntime(
            session = session,
            sessionEpoch = session.sessionEpoch,
            ownerEpoch = session.ownerEpoch,
            scope = this,
            onWake = {},
            readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, profileB), settings, "stamp-1") },
            runControlProbe = { controlDeferred.await() },
            runTrial = { _, _, _, _ ->
                trialStarted.complete(Unit)
                try {
                    CompletableDeferred<TrialExecutionResult>().await()
                } catch (e: CancellationException) {
                    trialCancelled.set(true)
                    throw e
                }
            },
            onPublish = {},
            nowElapsedMs = { now },
            dryRunSwitch = true,
        )

        runtime.syncEnvironment(envSnapshot(settings), now)
        runtime.onMainRoundCompleted(bothTransportEvidence(1L, now - 100L, now), activeKey, now)
        now += 3_100L
        runtime.onMainRoundCompleted(bothTransportEvidence(2L, now - 100L, now), activeKey, now)
        if (!BuildConfig.DEBUG) {
            runtime.assertSearchDenied()
            runtime.closeOwner()
            return@runBlocking
        }
        assertEquals(AdaptivePhase.SEARCH, runtime.currentState.phase)
        runtime.awaitSignal(trialStarted, "trialStarted")

        // Control probe fails with LOCAL while no external ticket.local arrived.
        controlDeferred.complete(localEvidence(10L, now, now + 5L))
        pumpCoroutines()
        now += 10L
        runtime.drainEvents(now)
        pumpCoroutines()

        assertTrue(trialCancelled.get())
        assertEquals(AdaptivePhase.REPAIR, runtime.currentState.phase)
        assertEquals(AdaptiveReason.LOCAL, runtime.currentState.reason)
        assertEquals(0L, runtime.nextWaitMs(now, 15_000L))

        // Regular monitor round would be rejected with PHASE_DISALLOWED while in REPAIR.
        val coordinator = RecoveryCoordinator { now }
        coordinator.update(PhysicalLink("cell1", "CELLULAR", validated = false, signature = "sig"))
        now += coordinator.delayMs()
        val ticket = coordinator.take()
        assertFalse(ticket.local)
        val roundCheck = MonitorRoundAdmission.checkLocked(
            context = MonitorRoundContext(
                opId = 1L,
                ticket = ticket,
                coordinatorIdentity = CoordinatorIdentity(coordinator),
                bridgeGeneration = 1L,
                sessionEpoch = session.sessionEpoch,
                ownerEpoch = session.ownerEpoch,
                linkEpoch = 1L,
                policyDigest = session.policy?.effectiveSettingsDigest,
                adaptiveActive = true,
            ),
            recovery = coordinator,
            currentBridgeGeneration = 1L,
            currentLinkEpoch = 1L,
            adaptiveSession = session,
        )
        assertEquals(MonitorRoundCheck.Rejected(MonitorRoundRejection.PHASE_DISALLOWED), roundCheck)

        // Pending repair is handed off exactly once.
        assertTrue(runtime.consumePendingLocalRepair())
        assertFalse(runtime.consumePendingLocalRepair())

        // After single repair finishes, state exits REPAIR cleanly.
        runtime.onRepairFinished(repaired = true, nowMs = now + 100L)
        assertEquals(AdaptivePhase.VERIFY, runtime.currentState.phase)

        runtime.stopSession(now + 100L)
    }

    @Test
    fun heldSearch_transientLockErrorRetriesAndRecovers() = runBlocking {
        var now = 30_000L
        val profileA = vlessProfile("A", "node-a.example.org")
        val profileB = vlessProfile("B", "node-b.example.org")
        val group = SubscriptionGroup(id = "g1", name = "Main")
        val settings = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = true)
        val keyA = AdaptiveRuntime.buildActiveCandidateKey(profileA, settings)

        val session = AdaptiveSession()
        session.startManualSession(
            rootProfileId = profileA.id,
            rootGroupId = group.id,
            activeProfileId = profileA.id,
            activeKey = keyA,
            settings = settings,
            linkUsable = true,
            linkValidated = false,
            linkEpoch = 1L,
            linkStableAtElapsedMs = 2_000L,
            nowElapsedMs = now,
        )
        session.markSwitchFailed(
            expectedSessionEpoch = session.sessionEpoch,
            tunAlive = true,
            cleanupConfirmed = true,
            failedKey = null,
            nowElapsedMs = now,
        )

        val wake = Channel<Unit>(Channel.CONFLATED)
        val trialRan = CompletableDeferred<Unit>()
        val readAttempts = AtomicInteger(0)
        val errorCount = AtomicInteger(0)
        val operationCurrent = AtomicBoolean(true)

        val runtime = AdaptiveRuntime(
            session = session,
            sessionEpoch = session.sessionEpoch,
            ownerEpoch = session.ownerEpoch,
            scope = this,
            onWake = { wake.trySend(Unit) },
            readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, profileB), settings, "stamp-1") },
            runControlProbe = { error("HELD must not run control probe") },
            runTrial = { _, _, _, _ ->
                trialRan.complete(Unit)
                TrialExecutionResult(AdaptiveOutcome.VERIFIED, now + 50L)
            },
            onPublish = {},
            nowElapsedMs = { now },
            dryRunSwitch = true,
        )

        val heldSearch = HeldSearch(
            operationId = 1L,
            runtime = runtime,
            wakeChannel = wake,
            isOperationCurrent = { operationCurrent.get() },
            isTunValid = { true },
            readEnvironment = {
                val attempt = readAttempts.incrementAndGet()
                if (attempt <= 2) {
                    throw IOException("Simulated file lock error #$attempt")
                }
                envSnapshot(settings, dozing = false)
            },
            nowElapsedMs = { now },
            maxEnvironmentErrorRetries = 3,
            environmentErrorRetryDelayMs = 1L,
            onEnvironmentError = { _, _ -> errorCount.incrementAndGet() },
        )

        val job = heldSearch.start(this)
        try {
            withTimeout(5_000L) {
                if (BuildConfig.DEBUG) {
                    trialRan.await()
                } else {
                    while (session.state.reason != AdaptiveReason.POLICY_CHANGED) kotlinx.coroutines.yield()
                    runtime.assertSearchDenied()
                    assertTrue(session.state.trafficHeld)
                    assertFalse(trialRan.isCompleted)
                }
            }
            assertEquals(2, errorCount.get())
            assertTrue(readAttempts.get() >= 3)
        } finally {
            operationCurrent.set(false)
            job.cancel()
            withTimeout(5_000L) { job.join() }
        }
    }

    @Test
    fun heldSearch_persistentLockErrorStopsAfterBoundedRetries() = runBlocking {
        val now = 30_000L
        val profileA = vlessProfile("A", "node-a.example.org")
        val settings = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = true)
        val keyA = AdaptiveRuntime.buildActiveCandidateKey(profileA, settings)

        val session = AdaptiveSession()
        session.startManualSession(
            rootProfileId = profileA.id,
            rootGroupId = "g1",
            activeProfileId = profileA.id,
            activeKey = keyA,
            settings = settings,
            linkUsable = true,
            linkValidated = false,
            linkEpoch = 1L,
            linkStableAtElapsedMs = 2_000L,
            nowElapsedMs = now,
        )
        session.markSwitchFailed(
            expectedSessionEpoch = session.sessionEpoch,
            tunAlive = true,
            cleanupConfirmed = true,
            failedKey = null,
            nowElapsedMs = now,
        )

        val wake = Channel<Unit>(Channel.CONFLATED)
        val readAttempts = AtomicInteger(0)
        val errorsRecorded = mutableListOf<Int>()
        val loopExited = AtomicInteger(0)

        val runtime = AdaptiveRuntime(
            session = session,
            sessionEpoch = session.sessionEpoch,
            ownerEpoch = session.ownerEpoch,
            scope = this,
            onWake = { wake.trySend(Unit) },
            readLibrary = { error("unused") },
            runControlProbe = { error("unused") },
            runTrial = { _, _, _, _ -> error("unused") },
            onPublish = {},
            nowElapsedMs = { now },
            dryRunSwitch = true,
        )

        val heldSearch = HeldSearch(
            operationId = 1L,
            runtime = runtime,
            wakeChannel = wake,
            isOperationCurrent = { true },
            isTunValid = { true },
            readEnvironment = {
                readAttempts.incrementAndGet()
                throw IOException("Persistent lock failure")
            },
            nowElapsedMs = { now },
            onLoopExit = { loopExited.incrementAndGet() },
            maxEnvironmentErrorRetries = 3,
            environmentErrorRetryDelayMs = 1L,
            onEnvironmentError = { _, count -> errorsRecorded.add(count) },
        )

        val job = heldSearch.start(this)
        withTimeout(5_000L) {
            job.join()
        }

        // Initial attempt + 3 retries = 4 attempts total, then clean exit.
        assertEquals(4, readAttempts.get())
        assertEquals(listOf(1, 2, 3, 4), errorsRecorded)
        assertEquals(1, loopExited.get())
    }

    @Test
    fun heldSearch_cancellationAndStopTerminateRetriesImmediately() = runBlocking {
        val now = 30_000L
        val profileA = vlessProfile("A", "node-a.example.org")
        val settings = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = true)
        val keyA = AdaptiveRuntime.buildActiveCandidateKey(profileA, settings)

        // 1. CancellationException from readEnvironment must NOT be retried.
        run {
            val session = AdaptiveSession()
            session.startManualSession(
                rootProfileId = profileA.id,
                rootGroupId = "g1",
                activeProfileId = profileA.id,
                activeKey = keyA,
                settings = settings,
                linkUsable = true,
                linkValidated = false,
                linkEpoch = 1L,
                linkStableAtElapsedMs = 2_000L,
                nowElapsedMs = now,
            )
            session.markSwitchFailed(session.sessionEpoch, tunAlive = true, cleanupConfirmed = true, failedKey = null, nowElapsedMs = now)

            val attempts = AtomicInteger(0)
            val errors = AtomicInteger(0)
            val exited = AtomicInteger(0)
            val wake = Channel<Unit>(Channel.CONFLATED)
            val runtime = AdaptiveRuntime(
                session = session,
                sessionEpoch = session.sessionEpoch,
                ownerEpoch = session.ownerEpoch,
                scope = this,
                onWake = { wake.trySend(Unit) },
                readLibrary = { error("unused") },
                runControlProbe = { error("unused") },
                runTrial = { _, _, _, _ -> error("unused") },
                onPublish = {},
                nowElapsedMs = { now },
                dryRunSwitch = true,
            )
            val heldSearch = HeldSearch(
                operationId = 1L,
                runtime = runtime,
                wakeChannel = wake,
                isOperationCurrent = { true },
                isTunValid = { true },
                readEnvironment = {
                    attempts.incrementAndGet()
                    throw CancellationException("STOP")
                },
                nowElapsedMs = { now },
                onLoopExit = { exited.incrementAndGet() },
                maxEnvironmentErrorRetries = 3,
                environmentErrorRetryDelayMs = 60_000L,
                onEnvironmentError = { _, _ -> errors.incrementAndGet() },
            )
            val job = heldSearch.start(this)
            withTimeout(5_000L) { job.join() }
            assertEquals(1, attempts.get())
            assertEquals(0, errors.get())
            assertEquals(1, exited.get())
        }

        // 2. STOP (job.cancel) during retry backoff terminates retries immediately.
        run {
            val session = AdaptiveSession()
            session.startManualSession(
                rootProfileId = profileA.id,
                rootGroupId = "g1",
                activeProfileId = profileA.id,
                activeKey = keyA,
                settings = settings,
                linkUsable = true,
                linkValidated = false,
                linkEpoch = 1L,
                linkStableAtElapsedMs = 2_000L,
                nowElapsedMs = now,
            )
            session.markSwitchFailed(session.sessionEpoch, tunAlive = true, cleanupConfirmed = true, failedKey = null, nowElapsedMs = now)

            val attempts = AtomicInteger(0)
            val firstErrorSeen = CompletableDeferred<Unit>()
            val exited = AtomicInteger(0)
            val wake = Channel<Unit>(Channel.CONFLATED)
            val runtime = AdaptiveRuntime(
                session = session,
                sessionEpoch = session.sessionEpoch,
                ownerEpoch = session.ownerEpoch,
                scope = this,
                onWake = { wake.trySend(Unit) },
                readLibrary = { error("unused") },
                runControlProbe = { error("unused") },
                runTrial = { _, _, _, _ -> error("unused") },
                onPublish = {},
                nowElapsedMs = { now },
                dryRunSwitch = true,
            )
            val heldSearch = HeldSearch(
                operationId = 2L,
                runtime = runtime,
                wakeChannel = wake,
                isOperationCurrent = { true },
                isTunValid = { true },
                readEnvironment = {
                    attempts.incrementAndGet()
                    throw IOException("Lock error before STOP")
                },
                nowElapsedMs = { now },
                onLoopExit = { exited.incrementAndGet() },
                maxEnvironmentErrorRetries = 5,
                environmentErrorRetryDelayMs = 60_000L,
                onEnvironmentError = { _, _ -> firstErrorSeen.complete(Unit) },
            )
            val job = heldSearch.start(this)
            withTimeout(5_000L) {
                firstErrorSeen.await()
                job.cancel()
                job.join()
            }
            assertEquals(1, attempts.get())
            assertEquals(1, exited.get())
        }
    }
}
