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

    private fun vlessProfile(
        id: String,
        host: String,
        port: Int = 443,
        groupId: String = "g1",
        uuid: String = "11111111-1111-1111-1111-111111111111",
    ): VpnProfile {
        val rawUri = "vless://$uuid@$host:$port" +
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

    @Test
    fun a01_narrowAutoFailoverDuringSearch_exitsSearchAndRestoresMainMonitorWithoutInfiniteWakeLoop() = runBlocking {
        var now = 10_000L
        val profileA = vlessProfile("A", "node-a.example.org", groupId = "g1")
        val profileB = vlessProfile("B", "node-b.example.org", groupId = "g1")
        val group = SubscriptionGroup(id = "g1", name = "Main")
        val initialSettings = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = true)
        val activeKey = AdaptiveRuntime.buildActiveCandidateKey(profileA, initialSettings)

        val session = AdaptiveSession()
        session.startManualSession(
            rootProfileId = profileA.id,
            rootGroupId = group.id,
            activeProfileId = profileA.id,
            activeKey = activeKey,
            settings = initialSettings,
            linkUsable = true,
            linkValidated = true,
            linkEpoch = 1L,
            linkStableAtElapsedMs = 2_000L,
            nowElapsedMs = now,
        )

        val controlDeferred = CompletableDeferred<RoundEvidence>()
        val trialDeferred = CompletableDeferred<TrialExecutionResult>()
        var currentSettings = initialSettings
        var wakes = 0
        var controlCalls = 0
        var trialCalls = 0
        val admits = mutableListOf<String>()
        val wouldSwitches = mutableListOf<WouldSwitchRecord>()

        val runtime = AdaptiveRuntime(
            session = session,
            sessionEpoch = session.sessionEpoch,
            ownerEpoch = session.ownerEpoch,
            scope = this,
            onWake = { wakes++ },
            readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, profileB), currentSettings, "s1") },
            runControlProbe = {
                controlCalls++
                controlDeferred.await()
            },
            runTrial = { _, _, _, _ ->
                trialCalls++
                trialDeferred.await()
            },
            onPublish = {},
            onWouldSwitch = { wouldSwitches.add(it) },
            onAdmitSwitch = { cand, _, _ -> admits.add(cand.profileId) },
            nowElapsedMs = { now },
            dryRunSwitch = false,
        )

        runtime.syncEnvironment(unvalidatedEnv(currentSettings), now)
        runtime.onMainRoundCompleted(bothTransportEvidence(1L, now - 100L, now), activeKey, now)
        now += 3_100L
        runtime.onMainRoundCompleted(bothTransportEvidence(2L, now, now + 50L), activeKey, now + 50L)
        now += 50L
        pumpCoroutines()

        assertEquals(AdaptivePhase.SEARCH, runtime.currentState.phase)
        assertTrue(runtime.isSearchInFlight())
        assertEquals(1, controlCalls)
        assertEquals(1, trialCalls)
        val probesUsedBefore = runtime.currentState.ledger.probeStarts.size

        // Narrow autoFailoverEnabled = false while keeping adaptiveRecovery = true
        val wakesBefore = wakes
        currentSettings = initialSettings.copy(autoFailoverEnabled = false)
        runtime.syncEnvironment(unvalidatedEnv(currentSettings), now + 100L)
        now += 100L

        // Late VERIFIED from cancelled trial and late transport failure from control must be ignored
        trialDeferred.complete(TrialExecutionResult(AdaptiveOutcome.VERIFIED, now))
        controlDeferred.complete(bothTransportEvidence(99L, now, now + 10L))
        pumpCoroutines()

        // Simulate 99 virtual monitor wakes — must NOT stay stuck in SEARCH
        var searchInFlightCount = 0
        repeat(99) {
            now += 10_000L
            runtime.drainEvents(now)
            if (runtime.isSearchInFlight()) searchInFlightCount++
        }

        assertEquals(0, searchInFlightCount)
        assertFalse(runtime.isSearchInFlight())
        assertEquals(AdaptivePhase.WATCH, runtime.currentState.phase)
        assertTrue(runtime.currentState.inFlight.isEmpty())
        assertEquals(null, runtime.currentState.controlProbeRequestId)
        assertEquals(null, runtime.currentState.pendingWinner)
        assertFalse(runtime.currentState.awaitingCleanupForAdmit)
        assertTrue(wakes > wakesBefore)
        assertTrue(admits.isEmpty())
        assertTrue(wouldSwitches.isEmpty())
        assertEquals(probesUsedBefore, runtime.currentState.ledger.probeStarts.size)

        // Main SOCKS probe is allowed again and works normally
        runtime.onMainRoundCompleted(successEvidence(100L, now, now + 30L), activeKey, now + 30L)
        assertEquals(AdaptivePhase.WATCH, runtime.currentState.phase)
        assertTrue(session.isSessionAdaptive)
        runtime.stopSession(now + 100L)
    }

    @Test
    fun a01_narrowOtherGroupsAndResetAndFullDisable_revokeRightsAndDoNotStickInSearch() = runBlocking {
        // 1. Narrow otherGroups
        run {
            var now = 10_000L
            val profileA = vlessProfile("A", "node-a.example.org", groupId = "g1")
            val profileB = vlessProfile("B", "node-b.example.org", groupId = "g2")
            val g1 = SubscriptionGroup(id = "g1", name = "G1")
            val g2 = SubscriptionGroup(id = "g2", name = "G2")
            val initial = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = true, adaptiveOtherGroups = true)
            val activeKey = AdaptiveRuntime.buildActiveCandidateKey(profileA, initial)
            val session = AdaptiveSession()
            session.startManualSession(
                rootProfileId = profileA.id,
                rootGroupId = g1.id,
                activeProfileId = profileA.id,
                activeKey = activeKey,
                settings = initial,
                linkUsable = true,
                linkValidated = true,
                linkEpoch = 1L,
                linkStableAtElapsedMs = 2_000L,
                nowElapsedMs = now,
            )
            val runtime = AdaptiveRuntime(
                session = session,
                sessionEpoch = session.sessionEpoch,
                ownerEpoch = session.ownerEpoch,
                scope = this,
                onWake = {},
                readLibrary = { AdaptiveLibrarySnapshot(listOf(g1, g2), listOf(profileA, profileB), initial, "s1") },
                runControlProbe = { CompletableDeferred<RoundEvidence>().await() },
                runTrial = { _, _, _, _ -> CompletableDeferred<TrialExecutionResult>().await() },
                onPublish = {},
                nowElapsedMs = { now },
                dryRunSwitch = false,
            )
            runtime.syncEnvironment(unvalidatedEnv(initial), now)
            runtime.onMainRoundCompleted(bothTransportEvidence(1L, now, now), activeKey, now)
            now += 3_100L
            runtime.onMainRoundCompleted(bothTransportEvidence(2L, now, now + 50L), activeKey, now + 50L)
            now += 50L
            pumpCoroutines()
            assertTrue(runtime.isSearchInFlight())

            runtime.syncEnvironment(unvalidatedEnv(initial.copy(adaptiveOtherGroups = false)), now + 50L)
            pumpCoroutines()
            runtime.drainEvents(now + 100L)
            assertFalse(runtime.isSearchInFlight())
            assertEquals(AdaptivePhase.WATCH, runtime.currentState.phase)
            runtime.stopSession(now + 200L)
        }

        // 2. History resetGeneration bump during SEARCH
        run {
            var now = 10_000L
            val profileA = vlessProfile("A", "node-a.example.org", groupId = "g1")
            val profileB = vlessProfile("B", "node-b.example.org", groupId = "g1")
            val g1 = SubscriptionGroup(id = "g1", name = "G1")
            val initial = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = true, adaptiveResetGeneration = 1L)
            val activeKey = AdaptiveRuntime.buildActiveCandidateKey(profileA, initial)
            val session = AdaptiveSession()
            session.startManualSession(
                rootProfileId = profileA.id,
                rootGroupId = g1.id,
                activeProfileId = profileA.id,
                activeKey = activeKey,
                settings = initial,
                linkUsable = true,
                linkValidated = true,
                linkEpoch = 1L,
                linkStableAtElapsedMs = 2_000L,
                nowElapsedMs = now,
            )
            val runtime = AdaptiveRuntime(
                session = session,
                sessionEpoch = session.sessionEpoch,
                ownerEpoch = session.ownerEpoch,
                scope = this,
                onWake = {},
                readLibrary = { AdaptiveLibrarySnapshot(listOf(g1), listOf(profileA, profileB), initial, "s1") },
                runControlProbe = { CompletableDeferred<RoundEvidence>().await() },
                runTrial = { _, _, _, _ -> CompletableDeferred<TrialExecutionResult>().await() },
                onPublish = {},
                nowElapsedMs = { now },
                dryRunSwitch = false,
            )
            runtime.syncEnvironment(unvalidatedEnv(initial), now)
            runtime.onMainRoundCompleted(bothTransportEvidence(1L, now, now), activeKey, now)
            now += 3_100L
            runtime.onMainRoundCompleted(bothTransportEvidence(2L, now, now + 50L), activeKey, now + 50L)
            now += 50L
            pumpCoroutines()
            assertTrue(runtime.isSearchInFlight())

            runtime.syncEnvironment(unvalidatedEnv(initial.copy(adaptiveResetGeneration = 2L)), now + 50L)
            pumpCoroutines()
            runtime.drainEvents(now + 100L)
            assertFalse(runtime.isSearchInFlight())
            assertEquals(AdaptivePhase.WATCH, runtime.currentState.phase)
            runtime.stopSession(now + 200L)
        }

        // 3. Full disable (adaptiveRecovery = false) during SEARCH: OFF, jobs cancelled, legacy failover stays suppressed
        run {
            var now = 10_000L
            val profileA = vlessProfile("A", "node-a.example.org", groupId = "g1")
            val profileB = vlessProfile("B", "node-b.example.org", groupId = "g1")
            val g1 = SubscriptionGroup(id = "g1", name = "G1")
            val initial = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = true)
            val activeKey = AdaptiveRuntime.buildActiveCandidateKey(profileA, initial)
            val session = AdaptiveSession()
            session.startManualSession(
                rootProfileId = profileA.id,
                rootGroupId = g1.id,
                activeProfileId = profileA.id,
                activeKey = activeKey,
                settings = initial,
                linkUsable = true,
                linkValidated = true,
                linkEpoch = 1L,
                linkStableAtElapsedMs = 2_000L,
                nowElapsedMs = now,
            )
            var controlCancelled = false
            var trialCancelled = false
            val runtime = AdaptiveRuntime(
                session = session,
                sessionEpoch = session.sessionEpoch,
                ownerEpoch = session.ownerEpoch,
                scope = this,
                onWake = {},
                readLibrary = { AdaptiveLibrarySnapshot(listOf(g1), listOf(profileA, profileB), initial, "s1") },
                runControlProbe = {
                    try {
                        CompletableDeferred<RoundEvidence>().await()
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        controlCancelled = true
                        throw e
                    }
                },
                runTrial = { _, _, _, _ ->
                    try {
                        CompletableDeferred<TrialExecutionResult>().await()
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        trialCancelled = true
                        throw e
                    }
                },
                onPublish = {},
                nowElapsedMs = { now },
                dryRunSwitch = false,
            )
            runtime.syncEnvironment(unvalidatedEnv(initial), now)
            runtime.onMainRoundCompleted(bothTransportEvidence(1L, now, now), activeKey, now)
            now += 3_100L
            runtime.onMainRoundCompleted(bothTransportEvidence(2L, now, now + 50L), activeKey, now + 50L)
            now += 50L
            pumpCoroutines()
            assertTrue(runtime.isSearchInFlight())

            runtime.syncEnvironment(unvalidatedEnv(initial.copy(adaptiveRecovery = false)), now + 50L)
            pumpCoroutines()
            assertEquals(AdaptivePhase.OFF, runtime.currentState.phase)
            assertEquals(AdaptiveReason.POLICY_CHANGED, runtime.currentState.reason)
            assertFalse(runtime.isSearchInFlight())
            assertTrue(controlCancelled)
            assertTrue(trialCancelled)
            assertTrue(session.isSessionAdaptive)
            runtime.stopSession(now + 200L)
        }
    }

    @Test
    fun a01_readLibraryFailureInPlannerAndTrialLaunch_neverSticksInSearchOrPenalizesServer() = runBlocking {
        // 1. readLibrary fails during wave planning
        run {
            var now = 10_000L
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
                linkEpoch = 1L,
                linkStableAtElapsedMs = 2_000L,
                nowElapsedMs = now,
            )
            var trialCalls = 0
            val runtime = AdaptiveRuntime(
                session = session,
                sessionEpoch = session.sessionEpoch,
                ownerEpoch = session.ownerEpoch,
                scope = this,
                onWake = {},
                readLibrary = { throw java.io.IOException("disk read error") },
                runControlProbe = { bothTransportEvidence(9L, now, now) },
                runTrial = { _, _, _, _ ->
                    trialCalls++
                    TrialExecutionResult(AdaptiveOutcome.VERIFIED, now)
                },
                onPublish = {},
                nowElapsedMs = { now },
                dryRunSwitch = false,
            )
            runtime.syncEnvironment(unvalidatedEnv(settings), now)
            runtime.onMainRoundCompleted(bothTransportEvidence(1L, now, now), activeKey, now)
            now += 3_100L
            runtime.onMainRoundCompleted(bothTransportEvidence(2L, now, now + 50L), activeKey, now + 50L)
            assertEquals(0, trialCalls)
            assertFalse(runtime.isSearchInFlight())
            assertEquals(AdaptivePhase.BACKOFF, runtime.currentState.phase)
            assertEquals(AdaptiveReason.LOCAL, runtime.currentState.reason)
            assertTrue(runtime.currentState.ledger.penalties.isEmpty())
            runtime.stopSession(now + 100L)
        }

        // 2. readLibrary succeeds for planning, fails inside trial launch
        run {
            var now = 10_000L
            val profileA = vlessProfile("A", "node-a.example.org")
            val profileB = vlessProfile("B", "node-b.example.org")
            val group = SubscriptionGroup(id = "g1", name = "Main")
            val settings = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = true)
            val activeKey = AdaptiveRuntime.buildActiveCandidateKey(profileA, settings)
            val keyB = AdaptiveRuntime.buildActiveCandidateKey(profileB, settings)
            val session = AdaptiveSession()
            session.startManualSession(
                rootProfileId = profileA.id,
                rootGroupId = group.id,
                activeProfileId = profileA.id,
                activeKey = activeKey,
                settings = settings,
                linkUsable = true,
                linkValidated = true,
                linkEpoch = 1L,
                linkStableAtElapsedMs = 2_000L,
                nowElapsedMs = now,
            )
            var reads = 0
            val controlDeferred = CompletableDeferred<RoundEvidence>()
            val runtime = AdaptiveRuntime(
                session = session,
                sessionEpoch = session.sessionEpoch,
                ownerEpoch = session.ownerEpoch,
                scope = this,
                onWake = {},
                readLibrary = {
                    reads++
                    if (reads == 1) {
                        AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, profileB), settings, "s1")
                    } else {
                        throw java.io.IOException("transient read error")
                    }
                },
                runControlProbe = { controlDeferred.await() },
                runTrial = { _, _, _, _ -> TrialExecutionResult(AdaptiveOutcome.VERIFIED, now) },
                onPublish = {},
                nowElapsedMs = { now },
                dryRunSwitch = false,
            )
            runtime.syncEnvironment(unvalidatedEnv(settings), now)
            runtime.onMainRoundCompleted(bothTransportEvidence(1L, now, now), activeKey, now)
            now += 3_100L
            runtime.onMainRoundCompleted(bothTransportEvidence(2L, now, now + 50L), activeKey, now + 50L)
            now += 50L
            pumpCoroutines()
            runtime.drainEvents(now + 10L)

            // Trial failed with LOCAL, not stuck in inFlight, and profileB has NO penalty
            assertTrue(runtime.currentState.inFlight.isEmpty())
            assertFalse(runtime.currentState.ledger.isBlocked(keyB, now + 10L))

            // Control finishes -> wave completes cleanly to BACKOFF
            controlDeferred.complete(bothTransportEvidence(3L, now + 10L, now + 20L))
            pumpCoroutines()
            runtime.drainEvents(now + 20L)
            assertFalse(runtime.isSearchInFlight())
            assertEquals(AdaptivePhase.BACKOFF, runtime.currentState.phase)
            assertFalse(runtime.currentState.ledger.isBlocked(keyB, now + 20L))
            runtime.stopSession(now + 100L)
        }
    }

    @Test
    fun a01_controlTrialBothOrders_held_ownerTransfer_andCleanupNotFaked() = runBlocking {
        // 1. Trial VERIFIED first (pendingWinner) -> narrow policy -> late control TRANSPORT => no admit
        run {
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
                linkValidated = true,
                linkEpoch = 1L,
                linkStableAtElapsedMs = 2_000L,
                nowElapsedMs = now,
            )
            val controlDeferred = CompletableDeferred<RoundEvidence>()
            val trialDeferred = CompletableDeferred<TrialExecutionResult>()
            val admits = mutableListOf<String>()
            val runtime = AdaptiveRuntime(
                session = session,
                sessionEpoch = session.sessionEpoch,
                ownerEpoch = session.ownerEpoch,
                scope = this,
                onWake = {},
                readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, profileB), settings, "s1") },
                runControlProbe = { controlDeferred.await() },
                runTrial = { _, _, _, _ -> trialDeferred.await() },
                onPublish = {},
                onAdmitSwitch = { c, _, _ -> admits.add(c.profileId) },
                nowElapsedMs = { now },
                dryRunSwitch = false,
            )
            runtime.syncEnvironment(unvalidatedEnv(settings), now)
            runtime.onMainRoundCompleted(bothTransportEvidence(1L, now, now), activeKey, now)
            now += 3_100L
            runtime.onMainRoundCompleted(bothTransportEvidence(2L, now, now + 50L), activeKey, now + 50L)
            now += 50L
            pumpCoroutines()

            trialDeferred.complete(TrialExecutionResult(AdaptiveOutcome.VERIFIED, now + 10L))
            pumpCoroutines()
            runtime.drainEvents(now + 10L)
            assertTrue(runtime.currentState.pendingWinner != null)

            // Narrow autoFailover -> revokes pendingWinner and control probe
            runtime.syncEnvironment(unvalidatedEnv(settings.copy(autoFailoverEnabled = false)), now + 20L)
            controlDeferred.complete(bothTransportEvidence(3L, now + 20L, now + 30L))
            pumpCoroutines()
            runtime.drainEvents(now + 30L)
            assertTrue(admits.isEmpty())
            assertEquals(AdaptivePhase.WATCH, runtime.currentState.phase)
            assertEquals(null, runtime.currentState.pendingWinner)
            runtime.stopSession(now + 100L)
        }

        // 2. Control TRANSPORT first -> narrow policy -> late trial VERIFIED => no admit
        run {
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
                linkValidated = true,
                linkEpoch = 1L,
                linkStableAtElapsedMs = 2_000L,
                nowElapsedMs = now,
            )
            val controlDeferred = CompletableDeferred<RoundEvidence>()
            val trialDeferred = CompletableDeferred<TrialExecutionResult>()
            val admits = mutableListOf<String>()
            val runtime = AdaptiveRuntime(
                session = session,
                sessionEpoch = session.sessionEpoch,
                ownerEpoch = session.ownerEpoch,
                scope = this,
                onWake = {},
                readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, profileB), settings, "s1") },
                runControlProbe = { controlDeferred.await() },
                runTrial = { _, _, _, _ -> trialDeferred.await() },
                onPublish = {},
                onAdmitSwitch = { c, _, _ -> admits.add(c.profileId) },
                nowElapsedMs = { now },
                dryRunSwitch = false,
            )
            runtime.syncEnvironment(unvalidatedEnv(settings), now)
            runtime.onMainRoundCompleted(bothTransportEvidence(1L, now, now), activeKey, now)
            now += 3_100L
            runtime.onMainRoundCompleted(bothTransportEvidence(2L, now, now + 50L), activeKey, now + 50L)
            now += 50L
            pumpCoroutines()

            controlDeferred.complete(bothTransportEvidence(3L, now + 10L, now + 20L))
            pumpCoroutines()
            runtime.drainEvents(now + 20L)
            assertTrue(runtime.currentState.controlConfirmedFailure)

            runtime.syncEnvironment(unvalidatedEnv(settings.copy(autoFailoverEnabled = false)), now + 30L)
            trialDeferred.complete(TrialExecutionResult(AdaptiveOutcome.VERIFIED, now + 30L))
            pumpCoroutines()
            runtime.drainEvents(now + 40L)
            assertTrue(admits.isEmpty())
            assertEquals(AdaptivePhase.WATCH, runtime.currentState.phase)
            runtime.stopSession(now + 100L)
        }

        // 3. HELD state + narrow policy -> transitions cleanly without stuck old trial, and STOP terminates to OFF
        run {
            var now = 10_000L
            val profileA = vlessProfile("A", "node-a.example.org")
            val profileB = vlessProfile("B", "node-b.example.org")
            val group = SubscriptionGroup(id = "g1", name = "Main")
            var currentSettings = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = true)
            val activeKey = AdaptiveRuntime.buildActiveCandidateKey(profileA, currentSettings)
            val session = AdaptiveSession()
            session.startManualSession(
                rootProfileId = profileA.id,
                rootGroupId = group.id,
                activeProfileId = profileA.id,
                activeKey = activeKey,
                settings = currentSettings,
                linkUsable = true,
                linkValidated = true,
                linkEpoch = 1L,
                linkStableAtElapsedMs = 2_000L,
                nowElapsedMs = now,
            )
            session.markSwitchAdopted(session.sessionEpoch, session.ownerEpoch, now)
            session.markSwitchFailed(session.sessionEpoch, tunAlive = true, cleanupConfirmed = true, failedKey = null, nowElapsedMs = now)
            val trialProfileIds = mutableListOf<String>()
            val trialDeferreds = mutableListOf<CompletableDeferred<TrialExecutionResult>>()
            val runtime = AdaptiveRuntime(
                session = session,
                sessionEpoch = session.sessionEpoch,
                ownerEpoch = session.ownerEpoch,
                scope = this,
                onWake = {},
                readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, profileB), currentSettings, "s1") },
                runControlProbe = { bothTransportEvidence(1L, now, now) },
                runTrial = { cand, _, _, _ ->
                    trialProfileIds.add(cand.profileId)
                    CompletableDeferred<TrialExecutionResult>().also { trialDeferreds.add(it) }.await()
                },
                onPublish = {},
                nowElapsedMs = { now },
                dryRunSwitch = false,
            )
            runtime.syncEnvironment(unvalidatedEnv(currentSettings), now)
            runtime.triggerTimerWake(now)
            pumpCoroutines()
            assertEquals(AdaptivePhase.SEARCH, runtime.currentState.phase)
            assertEquals(1, trialProfileIds.size)

            // Narrow autoFailoverEnabled=false in HELD: old trial revoked, new wave may only test active BASE A
            currentSettings = currentSettings.copy(autoFailoverEnabled = false)
            runtime.syncEnvironment(unvalidatedEnv(currentSettings), now + 50L)
            pumpCoroutines()
            assertTrue(trialProfileIds.all { it == "A" })

            // Owner transfer revokes this runtime completely
            session.transferOwnership()
            runtime.drainEvents(now + 100L)
            runtime.stopSession(now + 150L)
        }

        // 4. Cleanup confirmation is NOT faked before cancelled trial finishes finally block
        run {
            var now = 10_000L
            val profileA = vlessProfile("A", "node-a.example.org", uuid = "11111111-1111-1111-1111-111111111111")
            val profileB = vlessProfile("B", "node-b.example.org", uuid = "22222222-2222-2222-2222-222222222222")
            val profileC = vlessProfile("C", "node-c.example.org", uuid = "33333333-3333-3333-3333-333333333333")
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
                linkValidated = true,
                linkEpoch = 1L,
                linkStableAtElapsedMs = 2_000L,
                nowElapsedMs = now,
            )
            val controlDeferred = CompletableDeferred<RoundEvidence>()
            val trialCStarted = CompletableDeferred<Unit>()
            val trialCDeferred = CompletableDeferred<TrialExecutionResult>()
            val trialBCleanupGate = CompletableDeferred<Unit>()
            val admits = mutableListOf<String>()
            val runtime = AdaptiveRuntime(
                session = session,
                sessionEpoch = session.sessionEpoch,
                ownerEpoch = session.ownerEpoch,
                scope = this,
                onWake = {},
                readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, profileB, profileC), settings, "s1") },
                runControlProbe = { controlDeferred.await() },
                runTrial = { cand, _, _, _ ->
                    if (cand.profileId == "B") {
                        try {
                            CompletableDeferred<TrialExecutionResult>().await()
                        } finally {
                            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                                trialBCleanupGate.await()
                            }
                        }
                    } else {
                        trialCStarted.complete(Unit)
                        trialCDeferred.await()
                    }
                },
                onPublish = {},
                onAdmitSwitch = { c, _, _ -> admits.add(c.profileId) },
                maxProbeSlots = { 2 },
                nowElapsedMs = { now },
                dryRunSwitch = false,
            )
            runtime.syncEnvironment(unvalidatedEnv(settings), now)
            runtime.onMainRoundCompleted(bothTransportEvidence(1L, now, now), activeKey, now)
            now += 3_100L
            runtime.onMainRoundCompleted(bothTransportEvidence(2L, now, now + 50L), activeKey, now + 50L)
            now += 50L
            // Wait until staggered slot 1 (C) has entered runTrial while slot 0 (B) is active
            trialCStarted.await()

            // Control confirms failure, C verifies -> B is cancelling, must wait for B's physical cleanup!
            controlDeferred.complete(bothTransportEvidence(3L, now + 10L, now + 20L))
            trialCDeferred.complete(TrialExecutionResult(AdaptiveOutcome.VERIFIED, now + 20L))
            pumpCoroutines()
            runtime.drainEvents(now + 20L)

            // B is still inside NonCancellable cleanup: must NOT have admitted C yet!
            assertTrue(runtime.currentState.awaitingCleanupForAdmit)
            assertTrue(admits.isEmpty())

            // Policy narrows while B is still cleaning up -> awaitingCleanupForAdmit revoked, finishing B must NOT admit C
            runtime.syncEnvironment(unvalidatedEnv(settings.copy(autoFailoverEnabled = false)), now + 30L)
            trialBCleanupGate.complete(Unit)
            pumpCoroutines()
            runtime.drainEvents(now + 40L)
            assertTrue(admits.isEmpty())
            assertEquals(AdaptivePhase.WATCH, runtime.currentState.phase)
            runtime.stopSession(now + 100L)
        }
    }
}
