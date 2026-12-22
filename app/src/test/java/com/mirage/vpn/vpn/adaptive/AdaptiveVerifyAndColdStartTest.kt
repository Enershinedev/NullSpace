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
import com.mirage.vpn.data.ConnectionHealth
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.parser.SubscriptionParser
import com.mirage.vpn.vpn.ColdStartFailurePolicy
import com.mirage.vpn.vpn.ConnectionAlerts
import com.mirage.vpn.vpn.Outage
import com.mirage.vpn.vpn.acceptsAlertAction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveVerifyAndColdStartTest {

    private fun vlessProfile(id: String, host: String): VpnProfile {
        val rawUri = "vless://11111111-1111-1111-1111-111111111111@$host:443" +
            "?encryption=none&security=tls&type=tcp&sni=$host#$id"
        return SubscriptionParser.parse(rawUri).single().copy(id = id, subscriptionId = "g1")
    }

    private fun successEvidence(roundId: Long, startMs: Long, endMs: Long) = RoundEvidence(
        roundId = roundId,
        operationId = 2L,
        revision = 1L,
        primary = ProbeAttemptOutcome(ProbeDestination.PRIMARY, ProbeVerdict.SUCCESS, ProbeStage.HTTP, false, false, 35L),
        secondary = null,
        startedElapsedMs = startMs,
        finishedElapsedMs = endMs,
        probe = ActiveProbe.success(35L),
        cancelled = false,
    )

    private fun bothTransportEvidence(roundId: Long, startMs: Long, endMs: Long) = RoundEvidence(
        roundId = roundId,
        operationId = 2L,
        revision = 1L,
        primary = ProbeAttemptOutcome(ProbeDestination.PRIMARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, false, false, 90L),
        secondary = ProbeAttemptOutcome(ProbeDestination.SECONDARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, false, false, 90L),
        startedElapsedMs = startMs,
        finishedElapsedMs = endMs,
        probe = ActiveProbe.failure(ProbeStage.CONNECT, RuntimeException("transport")),
        cancelled = false,
    )

    private fun targetEvidence(roundId: Long, startMs: Long, endMs: Long) = RoundEvidence(
        roundId = roundId,
        operationId = 2L,
        revision = 1L,
        primary = ProbeAttemptOutcome(ProbeDestination.PRIMARY, ProbeVerdict.TARGET, ProbeStage.HTTP, false, false, 50L),
        secondary = ProbeAttemptOutcome(ProbeDestination.SECONDARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, false, false, 50L),
        startedElapsedMs = startMs,
        finishedElapsedMs = endMs,
        probe = ActiveProbe.failure(ProbeStage.HTTP, RuntimeException("target")),
        cancelled = false,
    )

    private fun localEvidence(roundId: Long, startMs: Long, endMs: Long) = RoundEvidence(
        roundId = roundId,
        operationId = 2L,
        revision = 1L,
        primary = ProbeAttemptOutcome(ProbeDestination.PRIMARY, ProbeVerdict.LOCAL, ProbeStage.LOCAL, false, false, 5L),
        secondary = null,
        startedElapsedMs = startMs,
        finishedElapsedMs = endMs,
        probe = ActiveProbe.failure(ProbeStage.LOCAL, RuntimeException("local")),
        cancelled = false,
    )

    private fun env(
        settings: AppSettings,
        linkEpoch: Long = 1L,
        validated: Boolean = true,
        usable: Boolean = true,
    ) = AdaptiveEnvironmentSnapshot(
        settings = settings,
        linkEligibility = if (usable) {
            AdaptiveLinkEligibility.Eligible(
                validated = validated,
                reason = if (validated) AdaptiveReason.NONE else AdaptiveReason.UNVALIDATED,
                networkHandle = 100L + linkEpoch,
                pingNetworkType = PingNetworkType.WIFI,
                weakNetworkHint = !validated,
            )
        } else {
            AdaptiveLinkEligibility.Ineligible(AdaptiveReason.NO_LINK)
        },
        linkSnapshot = AdaptiveLinkSnapshot(
            registrationEpoch = 1L,
            linkEpoch = linkEpoch,
            networkHandle = if (usable) 100L + linkEpoch else null,
            changedAtElapsedMs = 1_000L,
        ),
        dozing = false,
        screenOffOrPowerSave = false,
        libraryStamp = "s1",
    )

    @Test
    fun a03_adoptThenNewRuntimeSameNetwork_preservesVerifyUntilFreshMain204() = runBlocking {
        var now = 20_000L
        val profileA = vlessProfile("A", "node-a.example.org")
        val profileB = vlessProfile("B", "node-b.example.org")
        val group = SubscriptionGroup(id = "g1", name = "Main")
        val settings = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = true)
        val keyA = AdaptiveRuntime.buildActiveCandidateKey(profileA, settings)
        val keyB = AdaptiveRuntime.buildActiveCandidateKey(profileB, settings)

        val session = AdaptiveSession()
        session.startManualSession(
            rootProfileId = profileA.id,
            rootGroupId = group.id,
            activeProfileId = profileA.id,
            activeKey = keyA,
            settings = settings,
            linkUsable = true,
            linkValidated = true,
            linkEpoch = 1L,
            linkStableAtElapsedMs = 2_000L,
            nowElapsedMs = now,
        )

        // Adopt switch to B -> markSwitchSucceeded -> VERIFY
        val adoptedOwner = session.markSwitchAdopted(session.sessionEpoch, session.ownerEpoch, now)
        assertTrue(adoptedOwner != null)
        val verifyState = session.markSwitchSucceeded(session.sessionEpoch, profileB.id, keyB, now + 100L)
        assertEquals(AdaptivePhase.VERIFY, verifyState?.phase)

        // New monitor claims ownership and creates a brand new AdaptiveRuntime
        val newOwnerEpoch = session.transferOwnership()
        val timingEvents = mutableListOf<String>()
        val newRuntime = AdaptiveRuntime(
            session = session,
            sessionEpoch = session.sessionEpoch,
            ownerEpoch = newOwnerEpoch,
            scope = this,
            onWake = {},
            readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, profileB), settings, "s1") },
            runControlProbe = { CompletableDeferred<RoundEvidence>().await() },
            runTrial = { _, _, _, _ -> CompletableDeferred<TrialExecutionResult>().await() },
            onPublish = {},
            onTimingEvent = { ev, _ -> timingEvents.add(ev) },
            nowElapsedMs = { now },
        )

        // First syncEnvironment on the SAME unchanged network MUST keep VERIFY (not reset to WATCH!)
        now += 200L
        newRuntime.syncEnvironment(env(settings, linkEpoch = 1L, validated = true), now)
        assertEquals(AdaptivePhase.VERIFY, newRuntime.currentState.phase)
        assertFalse(timingEvents.contains("ACTIVE_VERIFIED"))

        // Fresh main SOCKS 204 confirms recovery -> VERIFY -> WATCH + ACTIVE_VERIFIED
        now += 1_500L
        newRuntime.onMainRoundCompleted(successEvidence(1L, now, now + 35L), keyB, now + 35L)
        assertEquals(AdaptivePhase.WATCH, newRuntime.currentState.phase)
        assertTrue(timingEvents.contains("ACTIVE_VERIFIED"))
        newRuntime.stopSession(now + 100L)
    }

    @Test
    fun a03_verifyHandlesNegativeProbesLocalFaultNetworkChangeAndStop() = runBlocking {
        val profileA = vlessProfile("A", "node-a.example.org")
        val profileB = vlessProfile("B", "node-b.example.org")
        val group = SubscriptionGroup(id = "g1", name = "Main")
        val settings = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = true)
        val keyA = AdaptiveRuntime.buildActiveCandidateKey(profileA, settings)
        val keyB = AdaptiveRuntime.buildActiveCandidateKey(profileB, settings)

        fun createVerifyRuntime(nowRef: () -> Long): Pair<AdaptiveSession, AdaptiveRuntime> {
            val session = AdaptiveSession()
            session.startManualSession(
                rootProfileId = profileA.id,
                rootGroupId = group.id,
                activeProfileId = profileA.id,
                activeKey = keyA,
                settings = settings,
                linkUsable = true,
                linkValidated = true,
                linkEpoch = 1L,
                linkStableAtElapsedMs = 2_000L,
                nowElapsedMs = nowRef(),
            )
            session.markSwitchAdopted(session.sessionEpoch, session.ownerEpoch, nowRef())
            session.markSwitchSucceeded(session.sessionEpoch, profileB.id, keyB, nowRef())
            val newOwner = session.transferOwnership()
            val runtime = AdaptiveRuntime(
                session = session,
                sessionEpoch = session.sessionEpoch,
                ownerEpoch = newOwner,
                scope = this,
                onWake = {},
                readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, profileB), settings, "s1") },
                runControlProbe = { CompletableDeferred<RoundEvidence>().await() },
                runTrial = { _, _, _, _ -> CompletableDeferred<TrialExecutionResult>().await() },
                onPublish = {},
                nowElapsedMs = nowRef,
            )
            runtime.syncEnvironment(env(settings, linkEpoch = 1L, validated = true), nowRef())
            return session to runtime
        }

        // 1. Negative transport probe in VERIFY -> CONFIRM (not WATCH)
        run {
            val now = 20_000L
            val (_, runtime) = createVerifyRuntime { now }
            assertEquals(AdaptivePhase.VERIFY, runtime.currentState.phase)
            runtime.onMainRoundCompleted(bothTransportEvidence(1L, now, now + 90L), keyB, now + 90L)
            assertEquals(AdaptivePhase.CONFIRM, runtime.currentState.phase)
            runtime.stopSession(now + 100L)
        }

        // 2. Negative TARGET probe in VERIFY -> BACKOFF (not WATCH)
        run {
            val now = 20_000L
            val (_, runtime) = createVerifyRuntime { now }
            runtime.onMainRoundCompleted(targetEvidence(2L, now, now + 50L), keyB, now + 50L)
            assertEquals(AdaptivePhase.BACKOFF, runtime.currentState.phase)
            runtime.stopSession(now + 100L)
        }

        // 3. Local fault in VERIFY -> REPAIR (not WATCH)
        run {
            val now = 20_000L
            val (_, runtime) = createVerifyRuntime { now }
            runtime.onMainRoundCompleted(localEvidence(3L, now, now + 5L), keyB, now + 5L)
            assertEquals(AdaptivePhase.REPAIR, runtime.currentState.phase)
            runtime.stopSession(now + 100L)
        }

        // 4. Real network change in VERIFY invalidates evidence
        run {
            val now = 20_000L
            val (_, runtime) = createVerifyRuntime { now }
            runtime.syncEnvironment(env(settings, linkEpoch = 2L, validated = true), now + 50L)
            assertEquals(2L, runtime.currentState.linkEpoch)
            assertEquals(AdaptivePhase.WATCH, runtime.currentState.phase)
            runtime.stopSession(now + 100L)
        }

        // 5. STOP in VERIFY -> OFF immediately
        run {
            val now = 20_000L
            val (_, runtime) = createVerifyRuntime { now }
            runtime.stopSession(now + 10L)
            assertEquals(AdaptivePhase.OFF, runtime.currentState.phase)
        }
    }

    @Test
    fun alertSessionCheckAndSingleRestoredNotificationAfterConfirmedIncident() {
        val outage = Outage()
        // Without a prior confirmed incident, verifiedHealth() is HEALTHY (no RESTORED alert)
        assertEquals(ConnectionHealth.HEALTHY, outage.verifiedHealth())

        // After confirmed incident (including unvalidated PROBE_ERROR), first verification yields RESTORED once
        outage.confirm(ConnectionHealth.PROBE_ERROR)
        assertEquals(ConnectionHealth.RESTORED, outage.verifiedHealth())
        assertEquals(ConnectionHealth.HEALTHY, outage.verifiedHealth())

        // Alert action session check (§9.2): RECONNECT accepted only for matching active sessionId
        val heldSnapshot = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            profileId = "A",
            health = ConnectionHealth.PROBE_ERROR,
            trafficHeld = true,
            socksPort = 0,
        )
        assertTrue(heldSnapshot.acceptsAlertAction(ConnectionAlerts.RECONNECT, "abc123", "abc123"))
        assertFalse(heldSnapshot.acceptsAlertAction(ConnectionAlerts.RECONNECT, "stale9", "abc123"))
        assertFalse(heldSnapshot.acceptsAlertAction(ConnectionAlerts.RECONNECT, null, "abc123"))
    }

    @Test
    fun coldStartInvalidConfigWithoutTun_blocksOutageCascadeWhenAdaptiveActive_keepsOffModeControl() {
        // Adaptive mode active, no live TUN, backup available -> MUST NOT cascade Outage.next
        assertTrue(
            ColdStartFailurePolicy.isAdaptiveColdStartWithoutTun(
                adaptiveRuntimeEnabled = true,
                adaptiveRecoverySetting = true,
                hasLiveTun = false,
                isAdaptiveSwitchDecision = false,
            ),
        )
        assertFalse(
            ColdStartFailurePolicy.shouldCascadeOutageNext(
                badProfile = true,
                hasBackup = true,
                hasFailedProfile = true,
                adaptiveRuntimeEnabled = true,
                adaptiveRecoverySetting = true,
                hasLiveTun = false,
            ),
        )

        // Control: OFF mode (adaptiveRecovery = false) -> legacy Outage.next cascade stays enabled
        assertTrue(
            ColdStartFailurePolicy.shouldCascadeOutageNext(
                badProfile = true,
                hasBackup = true,
                hasFailedProfile = true,
                adaptiveRuntimeEnabled = true,
                adaptiveRecoverySetting = false,
                hasLiveTun = false,
            ),
        )

        // Control: release / runtime disabled -> legacy Outage.next cascade stays enabled
        assertTrue(
            ColdStartFailurePolicy.shouldCascadeOutageNext(
                badProfile = true,
                hasBackup = true,
                hasFailedProfile = true,
                adaptiveRuntimeEnabled = false,
                adaptiveRecoverySetting = true,
                hasLiveTun = false,
            ),
        )

        // Already-adopted switch decision is handled by its own SWITCH_FAILED path
        assertFalse(
            ColdStartFailurePolicy.isAdaptiveColdStartWithoutTun(
                adaptiveRuntimeEnabled = true,
                adaptiveRecoverySetting = true,
                hasLiveTun = false,
                isAdaptiveSwitchDecision = true,
            ),
        )
    }
}
