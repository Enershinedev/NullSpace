package com.mirage.vpn.vpn.adaptive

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
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.parser.SubscriptionParser
import com.mirage.vpn.vpn.runsRegularProbes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveRuntimeTest {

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
        primary = ProbeAttemptOutcome(ProbeDestination.PRIMARY, ProbeVerdict.SUCCESS, ProbeStage.HTTP, false, false, 40L),
        secondary = null,
        startedElapsedMs = startMs,
        finishedElapsedMs = endMs,
        probe = ActiveProbe.success(40L),
        cancelled = false,
    )

    private fun targetEvidence(roundId: Long, startMs: Long, endMs: Long): RoundEvidence = RoundEvidence(
        roundId = roundId,
        operationId = 1L,
        revision = 1L,
        primary = ProbeAttemptOutcome(ProbeDestination.PRIMARY, ProbeVerdict.TARGET, ProbeStage.HTTP, false, false, 50L),
        secondary = ProbeAttemptOutcome(ProbeDestination.SECONDARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, false, false, 50L),
        startedElapsedMs = startMs,
        finishedElapsedMs = endMs,
        probe = ActiveProbe.failure(ProbeStage.HTTP, RuntimeException("target")),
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

    private fun unvalidatedEnv(
        settings: AppSettings,
        linkEpoch: Long = 1L,
        dozing: Boolean = false,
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
        repeat(6) { yield() }
    }

    @Test
    fun unvalidatedDoubleTransport_controlTransport_candidate204_emitsExactlyOneWouldSwitch() = runBlocking {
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
        val trialDeferred = CompletableDeferred<TrialExecutionResult>()
        val wouldSwitches = mutableListOf<WouldSwitchRecord>()
        val published = mutableListOf<AdaptivePublishedStatus>()
        var wakes = 0

        val runtime = AdaptiveRuntime(
            session = session,
            sessionEpoch = session.sessionEpoch,
            ownerEpoch = session.ownerEpoch,
            scope = this,
            onWake = { wakes++ },
            readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, profileB), settings, "stamp-1") },
            runControlProbe = { controlDeferred.await() },
            runTrial = { candidate, _, _, _ ->
                assertEquals("B", candidate.profileId)
                trialDeferred.await()
            },
            onPublish = { published.add(it) },
            onWouldSwitch = { wouldSwitches.add(it) },
            nowElapsedMs = { now },
            dryRunSwitch = true,
        )

        runtime.syncEnvironment(unvalidatedEnv(settings), now)
        assertEquals(AdaptivePhase.WATCH, runtime.currentState.phase)

        // First full transport failure on unvalidated network -> CONFIRM
        runtime.onMainRoundCompleted(bothTransportEvidence(1L, now - 200L, now), activeKey, now)
        assertEquals(AdaptivePhase.CONFIRM, runtime.currentState.phase)
        assertEquals(0, wouldSwitches.size)

        // Repeated wakes before 3000 ms must not accelerate or trigger search
        now += 1_500L
        runtime.drainEvents(now)
        runtime.onMainRoundCompleted(bothTransportEvidence(2L, now - 100L, now), activeKey, now)
        assertEquals(AdaptivePhase.CONFIRM, runtime.currentState.phase)
        assertEquals(1_500L, runtime.nextWaitMs(now, 15_000L))

        // Second full transport failure starting >= 3000 ms after first failure -> SEARCH
        now += 1_600L // total +3100 ms since first failure
        runtime.onMainRoundCompleted(bothTransportEvidence(3L, now, now + 100L), activeKey, now + 100L)
        now += 100L
        assertEquals(AdaptivePhase.SEARCH, runtime.currentState.phase)
        assertTrue(runtime.isSearchInFlight())

        // Candidate B finishes 204 BEFORE control probe A -> must wait for control probe A
        trialDeferred.complete(TrialExecutionResult(AdaptiveOutcome.VERIFIED, now + 50L))
        pumpCoroutines()
        now += 50L
        runtime.drainEvents(now)
        assertEquals(0, wouldSwitches.size)
        assertEquals(AdaptivePhase.SEARCH, runtime.currentState.phase)

        // Control probe A confirms TRANSPORT×2 -> exactly one WouldSwitch(B) and BACKOFF
        controlDeferred.complete(bothTransportEvidence(4L, now, now + 100L))
        pumpCoroutines()
        now += 100L
        runtime.drainEvents(now)

        assertEquals(1, wouldSwitches.size)
        assertEquals("B", wouldSwitches.single().candidate.profileId)
        assertEquals(1, session.wouldSwitches.size)
        assertEquals(AdaptivePhase.BACKOFF, runtime.currentState.phase)
        assertFalse(runtime.isSearchInFlight())
        assertTrue(wakes > 0)
        assertTrue(published.any { it.phase == AdaptivePhase.SEARCH })
        assertEquals(AdaptivePhase.BACKOFF, published.last().phase)
        runtime.stopSession(now)
    }

    @Test
    fun activePathRecoversDuringSearch_cancelsCandidateAndEmitsNoWouldSwitch() = runBlocking {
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
        val trialDeferred = CompletableDeferred<TrialExecutionResult>()
        val wouldSwitches = mutableListOf<WouldSwitchRecord>()

        val runtime = AdaptiveRuntime(
            session = session,
            sessionEpoch = session.sessionEpoch,
            ownerEpoch = session.ownerEpoch,
            scope = this,
            onWake = {},
            readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, profileB), settings, "stamp-1") },
            runControlProbe = { controlDeferred.await() },
            runTrial = { _, _, _, _ -> trialDeferred.await() },
            onPublish = {},
            onWouldSwitch = { wouldSwitches.add(it) },
            nowElapsedMs = { now },
            dryRunSwitch = true,
        )

        runtime.syncEnvironment(unvalidatedEnv(settings), now)
        runtime.onMainRoundCompleted(bothTransportEvidence(1L, now, now), activeKey, now)
        now += 3_100L
        runtime.onMainRoundCompleted(bothTransportEvidence(2L, now, now + 50L), activeKey, now + 50L)
        now += 50L
        assertEquals(AdaptivePhase.SEARCH, runtime.currentState.phase)

        // B returns 204, then control probe A recovers with 204 -> decision must be cancelled!
        trialDeferred.complete(TrialExecutionResult(AdaptiveOutcome.VERIFIED, now + 20L))
        pumpCoroutines()
        now += 20L
        runtime.drainEvents(now)

        controlDeferred.complete(successEvidence(3L, now, now + 40L))
        pumpCoroutines()
        now += 40L
        runtime.drainEvents(now)

        assertEquals(0, wouldSwitches.size)
        assertEquals(AdaptivePhase.WATCH, runtime.currentState.phase)
        runtime.stopSession(now)
    }

    @Test
    fun targetAndLocalAndLinkChangeAndDozeAndStop_neverEmitWouldSwitchOrPostStopIpc() = runBlocking {
        var now = 20_000L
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

        val wouldSwitches = mutableListOf<WouldSwitchRecord>()
        val published = mutableListOf<AdaptivePublishedStatus>()
        var trialLaunches = 0

        val runtime = AdaptiveRuntime(
            session = session,
            sessionEpoch = session.sessionEpoch,
            ownerEpoch = session.ownerEpoch,
            scope = this,
            onWake = {},
            readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, profileB), settings, "stamp-1") },
            runControlProbe = { CompletableDeferred<RoundEvidence>().await() },
            runTrial = { _, _, _, _ ->
                trialLaunches++
                CompletableDeferred<TrialExecutionResult>().await()
            },
            onPublish = { published.add(it) },
            onWouldSwitch = { wouldSwitches.add(it) },
            nowElapsedMs = { now },
            dryRunSwitch = true,
        )

        runtime.syncEnvironment(unvalidatedEnv(settings, linkEpoch = 1L), now)

        // 1. TARGET must never trigger search
        runtime.onMainRoundCompleted(targetEvidence(1L, now, now + 50L), activeKey, now + 50L)
        now += 3_500L
        runtime.onMainRoundCompleted(targetEvidence(2L, now, now + 50L), activeKey, now + 50L)
        assertEquals(AdaptivePhase.WATCH, runtime.currentState.phase)
        assertEquals(0, trialLaunches)

        // 2. LOCAL must transition to REPAIR and allow repair completion -> VERIFY
        runtime.onMainRoundCompleted(localEvidence(3L, now, now + 10L), activeKey, now + 10L)
        assertEquals(AdaptivePhase.REPAIR, runtime.currentState.phase)
        runtime.onRepairFinished(repaired = true, nowMs = now + 20L)
        assertEquals(AdaptivePhase.VERIFY, runtime.currentState.phase)
        now += 2_000L
        runtime.onMainRoundCompleted(successEvidence(4L, now, now + 20L), activeKey, now + 20L)
        assertEquals(AdaptivePhase.WATCH, runtime.currentState.phase)

        // 3. Link change during SEARCH cancels trials and returns to WATCH
        runtime.onMainRoundCompleted(bothTransportEvidence(5L, now, now), activeKey, now)
        now += 3_100L
        runtime.onMainRoundCompleted(bothTransportEvidence(6L, now, now + 50L), activeKey, now + 50L)
        now += 50L
        pumpCoroutines()
        assertEquals(AdaptivePhase.SEARCH, runtime.currentState.phase)
        assertEquals(1, trialLaunches)

        runtime.syncEnvironment(unvalidatedEnv(settings, linkEpoch = 2L), now + 10L)
        assertEquals(AdaptivePhase.WATCH, runtime.currentState.phase)
        assertFalse(runtime.isSearchInFlight())

        // 4. Doze entry during SEARCH suspends to WAIT_LINK(IDLE) and cancels trials; exit returns to WATCH without probe storm
        now += 1_500L
        runtime.onMainRoundCompleted(bothTransportEvidence(7L, now, now), activeKey, now)
        now += 3_100L
        runtime.onMainRoundCompleted(bothTransportEvidence(8L, now, now + 50L), activeKey, now + 50L)
        now += 50L
        pumpCoroutines()
        assertEquals(AdaptivePhase.SEARCH, runtime.currentState.phase)
        assertEquals(2, trialLaunches)

        runtime.syncEnvironment(unvalidatedEnv(settings, linkEpoch = 2L, dozing = true), now + 10L)
        assertEquals(AdaptivePhase.WAIT_LINK, runtime.currentState.phase)
        assertEquals(AdaptiveReason.IDLE, runtime.currentState.reason)
        assertFalse(runtime.isSearchInFlight())
        runtime.syncEnvironment(unvalidatedEnv(settings, linkEpoch = 2L, dozing = false), now + 500L)
        assertEquals(AdaptivePhase.WATCH, runtime.currentState.phase)
        assertEquals(2, trialLaunches)

        // 5. STOP emits no further IPC publishes or WouldSwitch
        val publishedBeforeStop = published.size
        runtime.stopSession(now + 600L)
        session.terminate()
        runtime.onMainRoundCompleted(bothTransportEvidence(9L, now + 700L, now + 750L), activeKey, now + 750L)
        runtime.drainEvents(now + 800L)
        assertEquals(publishedBeforeStop, published.size)
        assertEquals(0, wouldSwitches.size)
    }

    @Test
    fun policyNarrowingMidSession_disablesSearchWithoutEnablingLegacyFailover() = runBlocking {
        val now = 10_000L
        val profileA = vlessProfile("A", "node-a.example.org")
        val settings = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = true, adaptiveOtherGroups = false)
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
            linkEpoch = 1L,
            linkStableAtElapsedMs = 2_000L,
            nowElapsedMs = now,
        )

        // Expanding adaptiveOtherGroups mid-session must be ignored
        val expanded = session.narrowPolicy(settings.copy(adaptiveOtherGroups = true))
        assertFalse(expanded!!.policy.adaptiveOtherGroups)
        assertTrue(session.isSessionAdaptive)

        // Narrowing adaptiveRecovery to false immediately disables search, but keeps isSessionAdaptive=true
        // so legacy failover never activates mid-incident (spec 5.2).
        val runtime = AdaptiveRuntime(
            session = session,
            sessionEpoch = session.sessionEpoch,
            ownerEpoch = session.ownerEpoch,
            scope = this,
            onWake = {},
            readLibrary = { AdaptiveLibrarySnapshot(emptyList(), listOf(profileA), settings, "s1") },
            runControlProbe = { successEvidence(1L, now, now) },
            runTrial = { _, _, _, _ -> TrialExecutionResult(AdaptiveOutcome.VERIFIED, now) },
            onPublish = {},
            nowElapsedMs = { now },
        )
        runtime.syncEnvironment(unvalidatedEnv(settings.copy(adaptiveRecovery = false)), now + 100L)
        assertEquals(AdaptivePhase.OFF, runtime.currentState.phase)
        assertEquals(AdaptiveReason.POLICY_CHANGED, runtime.currentState.reason)
        assertTrue(session.isSessionAdaptive)
        runtime.stopSession(now + 200L)
    }

    @Test
    fun nativeHy2GateAndCriticalMemoryPressure_preventProbeLaunch() = runBlocking {
        var now = 10_000L
        val profileA = vlessProfile("A", "node-a.example.org")
        val profileNativeHy2 = hy2GeckoProfile("H_GECKO", "node-h.example.org")
        val group = SubscriptionGroup(id = "g1", name = "Main")
        val settings = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = true, hy2ViaXray = true)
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

        var trialRuns = 0
        val runtime = AdaptiveRuntime(
            session = session,
            sessionEpoch = session.sessionEpoch,
            ownerEpoch = session.ownerEpoch,
            scope = this,
            onWake = {},
            readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, profileNativeHy2), settings, "s1") },
            runControlProbe = { bothTransportEvidence(9L, now, now) },
            runTrial = { _, _, _, _ ->
                trialRuns++
                TrialExecutionResult(AdaptiveOutcome.VERIFIED, now)
            },
            onPublish = {},
            nativeHy2Allowed = { false },
            nowElapsedMs = { now },
        )

        runtime.syncEnvironment(unvalidatedEnv(settings), now)
        runtime.onMainRoundCompleted(bothTransportEvidence(1L, now, now), activeKey, now)
        now += 3_100L
        runtime.onMainRoundCompleted(bothTransportEvidence(2L, now, now + 50L), activeKey, now + 50L)

        // Only backup is native Hy2 (gated off) -> NO_CANDIDATES, zero trial launches
        assertEquals(0, trialRuns)
        assertEquals(AdaptivePhase.BACKOFF, runtime.currentState.phase)
        assertEquals(AdaptiveReason.NO_CANDIDATES, runtime.currentState.reason)
        runtime.stopSession(now + 100L)
    }

    @Test
    fun criticalMemoryPressure_defersWaveBy60sWithoutLaunching() = runBlocking {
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

        var trialRuns = 0
        val runtime = AdaptiveRuntime(
            session = session,
            sessionEpoch = session.sessionEpoch,
            ownerEpoch = session.ownerEpoch,
            scope = this,
            onWake = {},
            readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, profileB), settings, "s1") },
            runControlProbe = { bothTransportEvidence(9L, now, now) },
            runTrial = { _, _, _, _ ->
                trialRuns++
                TrialExecutionResult(AdaptiveOutcome.VERIFIED, now)
            },
            onPublish = {},
            memoryPressure = { MemoryPressure.CRITICAL },
            nowElapsedMs = { now },
        )

        runtime.syncEnvironment(unvalidatedEnv(settings), now)
        runtime.onMainRoundCompleted(bothTransportEvidence(1L, now, now), activeKey, now)
        now += 3_100L
        runtime.onMainRoundCompleted(bothTransportEvidence(2L, now, now + 50L), activeKey, now + 50L)

        assertEquals(0, trialRuns)
        assertEquals(AdaptivePhase.BACKOFF, runtime.currentState.phase)
        assertEquals(now + 50L + AdaptiveRuntime.CRITICAL_MEMORY_RETRY_MS, runtime.currentState.nextRetryAtElapsedMs)
        runtime.stopSession(now + 100L)
    }

    @Test
    fun runsRegularProbes_keepsLegacyBehaviorAndEnablesWhenAdaptiveActive() {
        val monitorOff = AppSettings(monitorEnabled = false, autoFailoverEnabled = false)
        assertFalse(monitorOff.runsRegularProbes(failoverActive = false))
        assertTrue(monitorOff.runsRegularProbes(failoverActive = true))
        assertTrue(monitorOff.runsRegularProbes(failoverActive = false, adaptiveActive = true))
        assertEquals(com.mirage.vpn.BuildConfig.DEBUG, AdaptiveRuntimeFeatures.enabled)
        assertFalse(AppSettings().adaptiveRecovery)
        assertFalse(AdaptiveRuntimeFeatures.automaticNativeHy2Enabled)
    }
}
