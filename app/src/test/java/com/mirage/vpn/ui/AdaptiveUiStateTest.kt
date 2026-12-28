package com.mirage.vpn.ui

import com.mirage.vpn.vpn.adaptive.assertSearchDenied
import com.mirage.vpn.BuildConfig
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
import com.mirage.vpn.data.LibraryJsonCodec
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.parser.ShareLinkParsers
import com.mirage.vpn.vpn.FailoverPingContext
import com.mirage.vpn.vpn.VpnStateSync
import com.mirage.vpn.vpn.adaptive.AdaptiveCapabilitiesSnapshot
import com.mirage.vpn.vpn.adaptive.AdaptiveEnvironmentSnapshot
import com.mirage.vpn.vpn.adaptive.AdaptiveLinkEligibility
import com.mirage.vpn.vpn.adaptive.AdaptiveLinkPropertiesSnapshot
import com.mirage.vpn.vpn.adaptive.AdaptiveLinkSnapshot
import com.mirage.vpn.vpn.adaptive.AdaptiveRuntime
import com.mirage.vpn.vpn.adaptive.AdaptiveSession
import com.mirage.vpn.vpn.adaptive.AdaptiveTransport
import com.mirage.vpn.vpn.adaptive.CandidatePlanner
import com.mirage.vpn.vpn.adaptive.PlannerInput
import com.mirage.vpn.vpn.adaptive.RoundEvidence
import com.mirage.vpn.vpn.adaptive.SearchLedger
import com.mirage.vpn.vpn.adaptive.TrialExecutionResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveUiStateTest {

    @Test
    fun defaultsAreOffSingleSlotBaseOnlyAndDebugGated() {
        val (legacy, _) = LibraryJsonCodec.parseSettings(JSONObject("{}"), true, true)
        assertFalse(legacy.adaptiveRecovery)
        assertTrue(legacy.adaptiveRemember)
        assertFalse(legacy.adaptiveOtherGroups)
        assertFalse(legacy.adaptiveCarrierHint)
        assertFalse(legacy.adaptiveExperiments)
        assertEquals(BuildConfig.DEBUG, AdaptiveFeatures.enabled)
        assertEquals(1, AdaptiveFeatures.maxProbeSlots)
        assertEquals(setOf(StrategyId.BASE), AdaptiveFeatures.allowedStrategies)
        assertFalse(AdaptiveFeatures.automaticNativeHy2Enabled)
    }

    @Test
    fun adaptiveWithoutAutoFailoverNeverSelectsOtherProfile() {
        val group = SubscriptionGroup(id = "sub1", name = "Main", url = "https://example.com/sub")
        val pA = ShareLinkParsers.parseUri(
            "vless://11111111-1111-1111-1111-111111111111@93.184.216.34:443?security=tls&sni=example.com&type=tcp#A",
            0,
        )!!.copy(id = "pA", subscriptionId = group.id)
        val pB = ShareLinkParsers.parseUri(
            "vless://11111111-1111-1111-1111-111111111111@93.184.216.35:443?security=tls&sni=example.com&type=tcp#B",
            1,
        )!!.copy(id = "pB", subscriptionId = group.id)

        val settings = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = false)
        val wave = CandidatePlanner.nextWave(
            input = PlannerInput(
                profiles = listOf(pA, pB),
                groups = listOf(group),
                settings = settings,
                rootProfileId = pA.id,
                rootGroupId = group.id,
                activeProfileId = pA.id,
                pingContext = FailoverPingContext(null, settings.hy2ViaXray),
                nowEpochSec = 1_790_000_000L,
                nowElapsedMs = 10_000L,
                maxWaveSize = 1,
                isHeld = false,
            ),
            ledger = SearchLedger(),
        )
        assertTrue(wave.candidates.isEmpty())
    }

    @Test
    fun needsAdaptiveReconnectAndBaseReturnWorkWithoutDroppingTunnel() {
        val runningOff = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            socksPort = 10808,
            adaptiveActive = false,
            strategy = StrategyId.BASE,
        )
        // Turning adaptive ON while running requires reconnect.
        assertTrue(VpnStateSync.needsAdaptiveReconnect(runningOff, AppSettings(adaptiveRecovery = true), featureEnabled = true))
        assertFalse(VpnStateSync.needsAdaptiveReconnect(runningOff, AppSettings(adaptiveRecovery = false), featureEnabled = true))
        assertFalse(VpnStateSync.needsAdaptiveReconnect(runningOff, AppSettings(adaptiveRecovery = true), featureEnabled = false))

        // Running with non-BASE strategy and turning adaptive OFF requires BASE return action.
        val runningVariant = runningOff.copy(adaptiveActive = true, strategy = StrategyId.TLS_RECORD_1)
        assertTrue(VpnStateSync.needsBaseReturnAction(runningVariant, AppSettings(adaptiveRecovery = false)))
        assertTrue(VpnStateSync.needsAdaptiveReconnect(runningVariant, AppSettings(adaptiveRecovery = false), featureEnabled = true))

        // Running BASE with adaptive ON -> no BASE return needed.
        val runningBase = runningOff.copy(adaptiveActive = true, strategy = StrategyId.BASE)
        assertFalse(VpnStateSync.needsBaseReturnAction(runningBase, AppSettings(adaptiveRecovery = true)))
        assertFalse(VpnStateSync.needsAdaptiveReconnect(runningBase, AppSettings(adaptiveRecovery = true), featureEnabled = true))

        // UI restart / stale PID clears adaptive fields and retry deadline.
        val stale = runningBase.copy(
            servicePid = 111,
            adaptivePhase = AdaptivePhase.BACKOFF,
            nextRetryAtElapsedMs = 99_999L,
            trafficHeld = true,
        )
        val reconciled = VpnStateSync.reconcileSnapshot(stale, liveVpnPid = 222, systemVpnActive = false, nowMs = 5_000L)
        assertTrue(reconciled.corrected)
        assertFalse(reconciled.snapshot.adaptiveActive)
        assertEquals(AdaptivePhase.OFF, reconciled.snapshot.adaptivePhase)
        assertEquals(0L, reconciled.snapshot.nextRetryAtElapsedMs)
        assertFalse(reconciled.snapshot.trafficHeld)
    }

    @Test
    fun disablingAdaptiveDuringActiveTrialCancelsSearchAndKeepsLegacyFailoverOff() = runBlocking {
        val group = SubscriptionGroup(id = "sub1", name = "Main", url = "https://example.com/sub")
        val pA = ShareLinkParsers.parseUri(
            "vless://11111111-1111-1111-1111-111111111111@93.184.216.34:443?security=tls&sni=example.com&type=tcp#A",
            0,
        )!!.copy(id = "pA", subscriptionId = group.id)
        val pB = ShareLinkParsers.parseUri(
            "vless://11111111-1111-1111-1111-111111111111@93.184.216.35:443?security=tls&sni=example.com&type=tcp#B",
            1,
        )!!.copy(id = "pB", subscriptionId = group.id)

        val settingsOn = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = true)
        val activeKey = AdaptiveRuntime.buildActiveCandidateKey(pA, settingsOn)
        val session = AdaptiveSession()
        val now = 20_000L
        session.startManualSession(
            rootProfileId = pA.id,
            rootGroupId = group.id,
            activeProfileId = pA.id,
            activeKey = activeKey,
            settings = settingsOn,
            linkUsable = true,
            linkValidated = true,
            linkEpoch = 1L,
            linkStableAtElapsedMs = 0L,
            nowElapsedMs = now,
        )

        val trialStarted = CompletableDeferred<Unit>()
        val trialCancelled = CompletableDeferred<Unit>()
        val runtime = AdaptiveRuntime(
            session = session,
            sessionEpoch = session.sessionEpoch,
            ownerEpoch = session.ownerEpoch,
            scope = this,
            onWake = {},
            readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(pA, pB), settingsOn, "stamp-1") },
            runControlProbe = {
                RoundEvidence(
                    roundId = it,
                    operationId = 1L,
                    revision = 1L,
                    primary = ProbeAttemptOutcome(ProbeDestination.PRIMARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, false, false, 100L),
                    secondary = ProbeAttemptOutcome(ProbeDestination.SECONDARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, false, false, 100L),
                    startedElapsedMs = now,
                    finishedElapsedMs = now + 100L,
                    probe = null,
                    cancelled = false,
                )
            },
            runTrial = { _, _, _, _ ->
                trialStarted.complete(Unit)
                try {
                    CompletableDeferred<Unit>().await()
                } finally {
                    trialCancelled.complete(Unit)
                }
                TrialExecutionResult(AdaptiveOutcome.CANCELLED, now + 200L)
            },
            onPublish = {},
            nowElapsedMs = { now + 5_000L },
            dryRunSwitch = true,
        )

        val linkSnap = AdaptiveLinkSnapshot(
            registrationEpoch = 1L,
            linkEpoch = 1L,
            networkHandle = 1L,
            capabilities = AdaptiveCapabilitiesSnapshot(true, true, true, false, true, false, true, AdaptiveTransport.WIFI),
            linkProperties = AdaptiveLinkPropertiesSnapshot("wlan0", setOf("93.184.216.1"), setOf("8.8.8.8"), false, null, true, false, 1500),
        )
        val linkElig = AdaptiveLinkEligibility.Eligible(true, AdaptiveReason.NONE, 1L, null, false)
        runtime.syncEnvironment(
            AdaptiveEnvironmentSnapshot(
                settings = settingsOn,
                linkEligibility = linkElig,
                linkSnapshot = linkSnap,
                dozing = false,
                screenOffOrPowerSave = false,
                libraryStamp = "stamp-1",
            ),
            nowMs = now,
        )

        val failure = RoundEvidence(
            roundId = 1L,
            operationId = 1L,
            revision = 1L,
            primary = ProbeAttemptOutcome(ProbeDestination.PRIMARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, false, false, 100L),
            secondary = ProbeAttemptOutcome(ProbeDestination.SECONDARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, false, false, 100L),
            startedElapsedMs = now,
            finishedElapsedMs = now + 100L,
            probe = ActiveProbe.failure(ProbeStage.CONNECT, java.io.IOException("transport")),
            cancelled = false,
        )
        runtime.onMainRoundCompleted(failure, activeKey, now + 100L)
        assertEquals(AdaptivePhase.CONFIRM, runtime.currentState.phase)
        runtime.onMainRoundCompleted(
            failure.copy(roundId = 2L, startedElapsedMs = now + 3_400L, finishedElapsedMs = now + 3_500L),
            activeKey,
            now + 3_500L,
        )
        if (BuildConfig.DEBUG) {
            assertEquals(AdaptivePhase.SEARCH, runtime.currentState.phase)
            withTimeout(5_000L) { trialStarted.await() }
        } else {
            runtime.assertSearchDenied()
            assertFalse(trialStarted.isCompleted)
        }

        // User turns adaptiveRecovery OFF mid-probe.
        runtime.syncEnvironment(
            AdaptiveEnvironmentSnapshot(
                settings = settingsOn.copy(adaptiveRecovery = false),
                linkEligibility = linkElig,
                linkSnapshot = linkSnap,
                dozing = false,
                screenOffOrPowerSave = false,
                libraryStamp = "stamp-1",
            ),
            nowMs = now + 4_000L,
        )
        if (BuildConfig.DEBUG) withTimeout(5_000L) { trialCancelled.await() }
        assertEquals(BuildConfig.DEBUG, trialCancelled.isCompleted)
        assertEquals(AdaptivePhase.OFF, runtime.currentState.phase)
        assertEquals(AdaptiveReason.POLICY_CHANGED, runtime.currentState.reason)
        // Session stays marked adaptive so legacy failover does NOT activate mid-incident (spec 5.2).
        assertTrue(session.isSessionAdaptive)
        runtime.closeOwner()
    }
}
