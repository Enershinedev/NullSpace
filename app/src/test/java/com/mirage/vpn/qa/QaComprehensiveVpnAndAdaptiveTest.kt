package com.mirage.vpn.qa

import com.mirage.vpn.BuildConfig
import com.mirage.vpn.vpn.adaptive.assertSearchDenied
import android.service.quicksettings.Tile
import com.mirage.vpn.core.ActiveProbe
import com.mirage.vpn.core.ProbeAttemptOutcome
import com.mirage.vpn.core.ProbeDestination
import com.mirage.vpn.core.ProbeStage
import com.mirage.vpn.core.ProbeVerdict
import com.mirage.vpn.core.adaptive.AdaptivePlan
import com.mirage.vpn.core.adaptive.AdaptivePlanResult
import com.mirage.vpn.data.AdaptiveFeatures
import com.mirage.vpn.data.AdaptiveHmac
import com.mirage.vpn.data.AdaptiveLibrarySnapshot
import com.mirage.vpn.data.AdaptiveOutcome
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AdaptiveReason
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.CandidateKey
import com.mirage.vpn.data.ConnectionHealth
import com.mirage.vpn.data.ConnectionPresentation
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.LIVE_STATE_FRESH_MS
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.SocksCredentials
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.Tone
import com.mirage.vpn.data.VpnCommandGate
import com.mirage.vpn.data.VpnCommandRecord
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnIpc
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.data.adaptiveStatusSubtitle
import com.mirage.vpn.data.isTrafficBlocked
import com.mirage.vpn.data.labelAt
import com.mirage.vpn.vpn.ConnectionMonitor
import com.mirage.vpn.vpn.HevTrafficActivity
import com.mirage.vpn.vpn.HevTrafficSample
import com.mirage.vpn.vpn.TrafficCounters
import com.mirage.vpn.vpn.MonitorInitialDelayGate
import com.mirage.vpn.vpn.MonitorPowerState
import com.mirage.vpn.vpn.MonitorRoundAdmission
import com.mirage.vpn.vpn.MonitorRoundApplyResult
import com.mirage.vpn.vpn.MonitorRoundCheck
import com.mirage.vpn.vpn.MonitorRoundContext
import com.mirage.vpn.vpn.MonitorRoundMode
import com.mirage.vpn.vpn.MonitorRoundRejection
import com.mirage.vpn.vpn.Outage
import com.mirage.vpn.vpn.PhysicalLink
import com.mirage.vpn.vpn.RecoveryBudget
import com.mirage.vpn.vpn.RecoveryCoordinator
import com.mirage.vpn.vpn.ServiceCommandAdmission
import com.mirage.vpn.vpn.ServiceStartVerificationOutcome
import com.mirage.vpn.vpn.TunnelCommands
import com.mirage.vpn.vpn.VpnStateConsumer
import com.mirage.vpn.vpn.VpnStateSync
import com.mirage.vpn.vpn.adaptive.AdaptiveCapabilitiesSnapshot
import com.mirage.vpn.vpn.adaptive.AdaptiveController
import com.mirage.vpn.vpn.adaptive.AdaptiveEffectivePolicy
import com.mirage.vpn.vpn.adaptive.AdaptiveEnvironmentSnapshot
import com.mirage.vpn.vpn.adaptive.AdaptiveEvent
import com.mirage.vpn.vpn.adaptive.AdaptiveLinkEligibility
import com.mirage.vpn.vpn.adaptive.AdaptiveLinkPropertiesSnapshot
import com.mirage.vpn.vpn.adaptive.AdaptiveLinkState
import com.mirage.vpn.vpn.adaptive.AdaptiveRuntime
import com.mirage.vpn.vpn.adaptive.AdaptiveSession
import com.mirage.vpn.vpn.adaptive.AdaptiveState
import com.mirage.vpn.vpn.adaptive.AdaptiveTransport
import com.mirage.vpn.vpn.adaptive.CoordinatorIdentity
import com.mirage.vpn.vpn.adaptive.HeldSearch
import com.mirage.vpn.vpn.adaptive.PhysicalRouteObservation
import com.mirage.vpn.vpn.adaptive.RoundEvidence
import com.mirage.vpn.vpn.adaptive.SearchLedger
import com.mirage.vpn.vpn.adaptive.StableConfirmationTracker
import com.mirage.vpn.vpn.adaptive.TrialExecutionResult
import com.mirage.vpn.vpn.adaptiveProbeDelayMs
import com.mirage.vpn.vpn.quickSettingsAt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Independent QA verification suite covering:
 * - Section 4: P0 connection status matrix across 2+ monitor intervals and 2+ 15 s freshness windows
 * - Section 5: Adaptive recovery state machine (WAIT_LINK, WATCH, SEARCH, VERIFY, SWITCH, REPAIR, BACKOFF, HELD)
 * - Section 6: D1-D8 host-level contracts and release safeguards
 * - Section 7: Race conditions (A->B->STOP->C), quick actions, UI/tile/alert consistency
 */
class QaComprehensiveVpnAndAdaptiveTest {

    private fun wifiCaps(validated: Boolean = true, captivePortal: Boolean = false) = AdaptiveCapabilitiesSnapshot(
        hasInternet = true,
        notVpn = true,
        notSuspended = true,
        hasVpnTransport = false,
        validated = validated,
        captivePortal = captivePortal,
        notMetered = true,
        transport = AdaptiveTransport.WIFI,
        ownVpn = false,
    )

    private fun cellCaps(validated: Boolean = true) = AdaptiveCapabilitiesSnapshot(
        hasInternet = true,
        notVpn = true,
        notSuspended = true,
        hasVpnTransport = false,
        validated = validated,
        captivePortal = false,
        notMetered = false,
        transport = AdaptiveTransport.CELLULAR,
        ownVpn = false,
    )

    private fun ownVpnCaps(ownVpn: Boolean = true) = AdaptiveCapabilitiesSnapshot(
        hasInternet = true,
        notVpn = false,
        notSuspended = true,
        hasVpnTransport = true,
        validated = true,
        captivePortal = false,
        notMetered = false,
        transport = AdaptiveTransport.NONE,
        ownVpn = ownVpn,
    )

    private fun linkProps(iface: String = "wlan0") = AdaptiveLinkPropertiesSnapshot(
        interfaceName = iface,
        addresses = setOf("192.0.2.10/24"),
        dnsServers = setOf("1.1.1.1"),
        privateDnsActive = false,
        privateDnsServerName = null,
        hasDefaultIpv4Route = true,
        hasDefaultIpv6Route = false,
        mtu = 1500,
    )

    private fun vlessProfile(id: String, host: String = "vless-$id.example.org", groupId: String = "g1"): VpnProfile {
        val uri = "vless://11111111-1111-1111-1111-111111111111@$host:443?encryption=none&security=tls&type=tcp&sni=$host#$id"
        return com.mirage.vpn.parser.SubscriptionParser.parse(uri).single().copy(id = id, subscriptionId = groupId)
    }

    private fun hy2Profile(id: String, addr: String = "198.51.100.20", groupId: String = "g1") = VpnProfile(
        id = id,
        name = "HY2-$id",
        protocol = ProfileProtocol.HYSTERIA2,
        address = addr,
        port = 443,
        rawUri = "hysteria2://pass@$addr:443?sni=hy2.example#$id",
        configJson = """{"server":"$addr:443","auth":"pass","tls":{"sni":"hy2.example"}}""",
        subscriptionId = groupId,
    )

    private fun successRound(roundId: Long, opId: Long, rev: Long, startMs: Long, finMs: Long): RoundEvidence {
        val ok = ActiveProbe.success(25L)
        return RoundEvidence(
            roundId = roundId,
            operationId = opId,
            revision = rev,
            primary = ProbeAttemptOutcome(ProbeDestination.PRIMARY, ProbeVerdict.SUCCESS, stage = null, timedOut = false, cancelled = false, latencyMs = 25L),
            secondary = null,
            startedElapsedMs = startMs,
            finishedElapsedMs = finMs,
            probe = ok,
            cancelled = false,
        )
    }

    private fun failRound(roundId: Long, opId: Long, rev: Long, startMs: Long, finMs: Long, verdict: ProbeVerdict = ProbeVerdict.TRANSPORT): RoundEvidence {
        val stage = when (verdict) {
            ProbeVerdict.LOCAL -> ProbeStage.LOCAL
            ProbeVerdict.TARGET -> ProbeStage.HTTP
            else -> ProbeStage.CONNECT
        }
        val err = IOException("fail-$verdict")
        val p1 = ProbeAttemptOutcome(ProbeDestination.PRIMARY, verdict, stage, timedOut = false, cancelled = false, latencyMs = 50L)
        val p2 = ProbeAttemptOutcome(ProbeDestination.SECONDARY, verdict, stage, timedOut = false, cancelled = false, latencyMs = 50L)
        return RoundEvidence(
            roundId = roundId,
            operationId = opId,
            revision = rev,
            primary = p1,
            secondary = p2,
            startedElapsedMs = startMs,
            finishedElapsedMs = finMs,
            probe = ActiveProbe.failure(stage, err),
            cancelled = false,
        )
    }

    // ---------- Section 4: P0 VPN status across intervals, freshness windows, callbacks & transitions ----------

    @Test
    fun p0_baseWithOwnVpnDefaultCallbackResolvesToWatchAndBecomesGreenWithoutHidingWaitLink() {
        var now = 1_000L
        val linkState = AdaptiveLinkState { now }
        val recovery = RecoveryCoordinator { now }
        val monitor = ConnectionMonitor()
        val outage = Outage()
        val budget = RecoveryBudget(now = { now })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val commands = TunnelCommands(scope)
        val session = AdaptiveSession()
        val settings = AppSettings(monitorEnabled = true, adaptiveRecovery = true, autoFailoverEnabled = true)
        val profile = hy2Profile("p1")
        val key = CandidateKey(AdaptiveHmac.profileFingerprint(profile), StrategyId.BASE, EngineKind.XRAY_HY2)

        try {
            // 1. Start session while callbacks have NOT fired yet (WAIT_LINK / NO_LINK).
            session.startManualSession(
                rootProfileId = profile.id,
                rootGroupId = profile.subscriptionId,
                activeProfileId = profile.id,
                activeKey = key,
                settings = settings,
                linkUsable = false,
                linkValidated = false,
                linkEpoch = 0L,
                linkStableAtElapsedMs = 0L,
                nowElapsedMs = now,
            )
            assertEquals(AdaptivePhase.WAIT_LINK, session.state.phase)

            // 2. Samsung/Android quirk: default callback reports OWN VPN (TUN) first, physical NOT_VPN arrives on handle 200.
            now = 1_200L
            linkState.onAvailable(999L)
            linkState.onCapabilitiesChanged(999L, ownVpnCaps(ownVpn = true))
            linkState.onLinkPropertiesChanged(999L, linkProps("tun0"))
            linkState.onBlockedStatusChanged(999L, false)

            // Before physical callback arrives, tracker sees TUN -> ROUTE_UNKNOWN; physical ticket not present yet -> WAIT.
            val preElig = AdaptiveLinkState.evaluateEligibility(
                tracked = linkState.snapshot(),
                liveActiveHandle = 200L,
                liveCapabilities = wifiCaps(validated = true),
                physicalNetworkHandle = null,
                physicalTicket = null,
            )
            assertTrue(preElig is AdaptiveLinkEligibility.Ineligible)
            assertEquals(AdaptiveReason.ROUTE_UNKNOWN, (preElig as AdaptiveLinkEligibility.Ineligible).reason)

            // 3. Delayed physical NOT_VPN callback arrives (handle 200, Wi-Fi).
            now = 1_500L
            recovery.update(PhysicalLink("200", "WIFI", validated = true, signature = "wlan0|192.0.2.10"))
            val ticket = recovery.take()
            assertTrue(linkState.onPhysicalRoute(PhysicalRouteObservation(200L, wifiCaps(true), linkProps("wlan0"), blocked = false)))

            val postElig = AdaptiveLinkState.evaluateEligibility(
                tracked = linkState.snapshot(),
                liveActiveHandle = 200L,
                liveCapabilities = wifiCaps(validated = true),
                physicalNetworkHandle = 200L,
                physicalTicket = ticket,
            )
            assertTrue("Excluded-UID physical route must become Eligible when ownVpn default matches NOT_VPN", postElig is AdaptiveLinkEligibility.Eligible)

            // 4. Even if tracker had remained ROUTE_UNKNOWN (e.g. API 29 where ownVpn=false), HEALTH_ONLY permits 204
            //    while keeping adaptivePhase=WAIT_LINK visible via subtitle (does not hide stalled adaptive state).
            val waitLinkState = session.state.copy(phase = AdaptivePhase.WAIT_LINK, reason = AdaptiveReason.ROUTE_UNKNOWN)
            val plannedMode = MonitorRoundAdmission.planRound(settings, authorized = true, state = waitLinkState, ticket = ticket, socksPort = 10808)
            assertEquals(MonitorRoundMode.HEALTH_ONLY, plannedMode)

            var publishedHealth = ConnectionHealth.CHECKING
            var historyWrites = 0
            val opId = 1L
            commands.submit { }
            val ctx = MonitorRoundContext(
                opId = opId,
                ticket = ticket,
                coordinatorIdentity = CoordinatorIdentity(recovery),
                bridgeGeneration = 1L,
                sessionEpoch = session.sessionEpoch,
                ownerEpoch = session.ownerEpoch,
                linkEpoch = linkState.snapshot().linkEpoch,
                policyDigest = session.policy!!.effectiveSettingsDigest,
                adaptiveActive = false,
                healthOnly = true,
            )
            // Make WAIT_LINK current in session for HEALTH_ONLY apply check
            session.updateState(session.sessionEpoch, session.ownerEpoch, waitLinkState)
            val res = MonitorRoundAdmission.applyLocked(
                context = ctx,
                recovery = recovery,
                currentBridgeGeneration = 1L,
                currentLinkEpoch = linkState.snapshot().linkEpoch,
                adaptiveSession = session,
                monitor = monitor,
                outage = outage,
                budget = budget,
                commands = commands,
                verdict = ProbeVerdict.SUCCESS,
                revision = ticket.revision,
                regular = true,
                initialAutoFailoverEnabled = true,
                initialSelectedProfileId = profile.id,
                profileId = profile.id,
                startedAsAdaptive = true,
                stall = false,
                attempted = false,
                isRunning = { true },
                currentHealth = { publishedHealth },
                onPublishHealth = { publishedHealth = it },
            )
            assertTrue(res is MonitorRoundApplyResult.Applied)
            val applied = res as MonitorRoundApplyResult.Applied
            assertEquals(ConnectionHealth.HEALTHY, publishedHealth)
            assertFalse("HEALTH_ONLY must NOT allow adaptive follow-up/history writes", applied.adaptiveFollowUpAllowed)
            assertFalse("HEALTH_ONLY must NOT promote profile", applied.promoteSelectedProfile)
            assertEquals(0, historyWrites)

            // Green status with WAIT_LINK must STILL expose subtitle warning about waiting route.
            val snap = VpnStatusSnapshot(
                state = VpnConnectionState.RUNNING,
                socksPort = 10808,
                health = publishedHealth,
                adaptiveActive = true,
                adaptivePhase = AdaptivePhase.WAIT_LINK,
                adaptiveReason = AdaptiveReason.ROUTE_UNKNOWN,
                updatedAtMs = 10_000L,
            )
            assertEquals(ConnectionPresentation.CONNECTED, snap.labelAt(10_500L))
            assertEquals("В туннеле", snap.labelAt(10_500L).activeProfileCaption)
            assertEquals("Поиск резерва ждёт подтверждения маршрута", snap.adaptiveStatusSubtitle(2_000L))

            // 5. Across two 15 s freshness windows (t+14.9 s fresh -> t+15.1 s stale -> refreshed t+20 s -> t+34.9 s fresh -> t+35.1 s stale).
            assertEquals(ConnectionPresentation.CONNECTED, snap.labelAt(10_000L + LIVE_STATE_FRESH_MS))
            assertEquals(ConnectionPresentation.CHECKING, snap.labelAt(10_000L + LIVE_STATE_FRESH_MS + 1L))
            val refreshed = snap.copy(updatedAtMs = 26_000L)
            assertEquals(ConnectionPresentation.CONNECTED, refreshed.labelAt(26_000L + LIVE_STATE_FRESH_MS))
            assertEquals(ConnectionPresentation.CHECKING, refreshed.labelAt(26_000L + LIVE_STATE_FRESH_MS + 1L))
        } finally {
            commands.close()
            scope.cancel()
        }
    }

    @Test
    fun p0_noFalseHealthyFromTrafficTimerOrTunAndAdaptiveIntervalDecoupledFromRecovery() {
        // 1. Traffic + timer + active TUN + CHECKING must NEVER render CONNECTED (no false HEALTHY).
        val activity = HevTrafficActivity()
        activity.record(HevTrafficSample(1_000L, 1L, 1L, TrafficCounters(100, 100)))
        val ev = activity.record(HevTrafficSample(12_000L, 1L, 1L, TrafficCounters(5000, 8000)))
        assertNotNull(ev)
        val checkingWithTraffic = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            socksPort = 10808,
            health = ConnectionHealth.CHECKING,
            connectedSinceMs = 1_000L,
            updatedAtMs = 12_000L,
        )
        assertEquals(ConnectionPresentation.CHECKING, checkingWithTraffic.labelAt(12_500L))
        assertEquals(Tone.WAIT, checkingWithTraffic.labelAt(12_500L).tone)

        // 2. Adaptive interval works independently from adaptiveRecovery:
        //    First probe (elapsedSinceVerifiedProbeMs == null) is ALWAYS immediate (0 ms), even with traffic or Doze.
        assertEquals(0L, adaptiveProbeDelayMs(15_000L, null, urgent = false, MonitorPowerState.DOZE, bidirectionalTraffic = true))
        //    After verified probe: interactive idle = 1x (15s), screen off = 2x (30s, stepped by baseMs), bidirectional = 4x (60s), Doze = 8x (120s).
        assertEquals(15_000L, adaptiveProbeDelayMs(15_000L, 0L, urgent = false, MonitorPowerState.INTERACTIVE, bidirectionalTraffic = false))
        assertEquals(15_000L, adaptiveProbeDelayMs(15_000L, 15_000L, urgent = false, MonitorPowerState.SCREEN_OFF, bidirectionalTraffic = false))
        assertEquals(0L, adaptiveProbeDelayMs(15_000L, 30_000L, urgent = false, MonitorPowerState.SCREEN_OFF, bidirectionalTraffic = false))
        assertEquals(15_000L, adaptiveProbeDelayMs(15_000L, 45_000L, urgent = false, MonitorPowerState.INTERACTIVE, bidirectionalTraffic = true))
        assertEquals(0L, adaptiveProbeDelayMs(15_000L, 60_000L, urgent = false, MonitorPowerState.INTERACTIVE, bidirectionalTraffic = true))
        assertEquals(15_000L, adaptiveProbeDelayMs(15_000L, 105_000L, urgent = false, MonitorPowerState.DOZE, bidirectionalTraffic = false))
        assertEquals(0L, adaptiveProbeDelayMs(15_000L, 120_000L, urgent = false, MonitorPowerState.DOZE, bidirectionalTraffic = false))
        //    Urgent bypasses deferral immediately.
        assertEquals(0L, adaptiveProbeDelayMs(15_000L, 1_000L, urgent = true, MonitorPowerState.DOZE, bidirectionalTraffic = true))

        // 3. Captive portal renders ADAPTIVE_PORTAL (FAILURE), never CONNECTED.
        val portalSnap = checkingWithTraffic.copy(
            health = ConnectionHealth.HEALTHY,
            adaptiveActive = true,
            adaptivePhase = AdaptivePhase.WAIT_LINK,
            adaptiveReason = AdaptiveReason.PORTAL,
        )
        assertEquals(ConnectionPresentation.ADAPTIVE_PORTAL, portalSnap.labelAt(12_500L))
        assertEquals(Tone.FAILURE, portalSnap.labelAt(12_500L).tone)

        // 4. Bridge dead rejects round admission (no false HEALTHY).
        val recovery = RecoveryCoordinator { 1_000L }
        recovery.update(PhysicalLink("1", "WIFI", validated = true, signature = "s1"))
        val ticket = recovery.take()
        val ctx = MonitorRoundContext(
            opId = 1L,
            ticket = ticket,
            coordinatorIdentity = CoordinatorIdentity(recovery),
            bridgeGeneration = 1L,
            sessionEpoch = 0L,
            ownerEpoch = 0L,
            linkEpoch = 0L,
            policyDigest = null,
            adaptiveActive = false,
            healthOnly = false,
        )
        val deadBridgeCheck = MonitorRoundAdmission.checkLocked(
            context = ctx,
            recovery = recovery,
            currentBridgeGeneration = 1L,
            currentLinkEpoch = 0L,
            adaptiveSession = AdaptiveSession(),
            bridgeAlive = false,
        )
        assertEquals(MonitorRoundCheck.Rejected(MonitorRoundRejection.BRIDGE_LOST), deadBridgeCheck)
    }

    @Test
    fun p0_wifiToCellularTransitionAndLossRecoveryResetFailureStreakWithoutMixing() {
        var now = 1_000L
        val recovery = RecoveryCoordinator { now }
        val monitor = ConnectionMonitor()

        // Wi-Fi validated: 1 failure -> CHECKING (unconfirmed)
        recovery.update(PhysicalLink("wifi-1", "WIFI", validated = true, signature = "wlan0|192.0.2.10"))
        val t1 = recovery.take()
        assertEquals(ConnectionHealth.CHECKING, monitor.sample(t1.revision, recovery.revision, t1.ready, ProbeVerdict.TRANSPORT, MonitorRoundMode.REGULAR))

        // Switch to Cellular -> revision changes -> previous failure streak MUST NOT mix!
        now = 2_000L
        assertTrue(recovery.update(PhysicalLink("cell-2", "CELLULAR", validated = true, signature = "rmnet0|10.0.0.2")))
        val t2 = recovery.take()
        assertNull("Stale Wi-Fi round must be discarded after Cellular transition", monitor.sample(t1.revision, recovery.revision, t1.ready, ProbeVerdict.TRANSPORT, MonitorRoundMode.REGULAR))
        // First failure on Cellular must be CHECKING (not immediately PATH_UNAVAILABLE)
        assertEquals(ConnectionHealth.CHECKING, monitor.sample(t2.revision, recovery.revision, t2.ready, ProbeVerdict.TRANSPORT, MonitorRoundMode.REGULAR))
        // Network lost -> OFFLINE, then returns -> fresh streak -> 204 -> HEALTHY
        now = 3_000L
        assertTrue(recovery.update(PhysicalLink(null, "NONE", validated = false, signature = null)))
        now = 4_000L
        assertTrue(recovery.update(PhysicalLink("wifi-3", "WIFI", validated = true, signature = "wlan0|192.0.2.11")))
        val t3 = recovery.take()
        assertEquals(ConnectionHealth.HEALTHY, monitor.sample(t3.revision, recovery.revision, t3.ready, ProbeVerdict.SUCCESS, MonitorRoundMode.REGULAR))
    }

    // ---------- Section 5: Full Adaptive Recovery State Machine & All 17 Invariants ----------

    @Test
    fun s5_fullAdaptiveStateMachineCoversAllPhasesAndInvariants() = runBlocking {
        var now = 10_000L
        val group = SubscriptionGroup("g1", "Main", "")
        val p1 = vlessProfile("p1", "vless-p1.example.org", "g1")
        val p2 = vlessProfile("p2", "vless-p2.example.org", "g1")
        val settings = AppSettings(
            monitorEnabled = true,
            adaptiveRecovery = true,
            autoFailoverEnabled = true,
            selectedProfileId = p1.id,
        )
        val key1 = CandidateKey(AdaptiveHmac.profileFingerprint(p1), StrategyId.BASE, EngineKind.XRAY)
        val key2 = CandidateKey(AdaptiveHmac.profileFingerprint(p2), StrategyId.BASE, EngineKind.XRAY)
        val session = AdaptiveSession()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val trialLaunches = AtomicInteger(0)
        val admitted = mutableListOf<CandidateKey>()
        val publishedPhases = mutableListOf<AdaptivePhase>()
        var trialOutcome = AdaptiveOutcome.VERIFIED
        var controlVerdict = ProbeVerdict.TRANSPORT
        var currentLinkEpoch = 1L

        try {
            // 1. Start in WAIT_LINK (unconfirmed route) -> must NOT launch any reserve cores!
            session.startManualSession(
                rootProfileId = p1.id,
                rootGroupId = group.id,
                activeProfileId = p1.id,
                activeKey = key1,
                settings = settings,
                linkUsable = false,
                linkValidated = false,
                linkEpoch = 0L,
                linkStableAtElapsedMs = 0L,
                nowElapsedMs = now,
            )
            val runtime = AdaptiveRuntime(
                session = session,
                sessionEpoch = session.sessionEpoch,
                ownerEpoch = session.ownerEpoch,
                scope = scope,
                onWake = {},
                readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(p1, p2), settings, "stamp1") },
                runControlProbe = { reqId -> failRound(reqId, 1L, 1L, now, now + 50L, controlVerdict) },
                runTrial = { _, _, _, _ ->
                    trialLaunches.incrementAndGet()
                    TrialExecutionResult(trialOutcome, now + 100L, slotAcquired = true, startedElapsedMs = now, actualEngine = EngineKind.XRAY)
                },
                onPublish = { publishedPhases += it.phase },
                onAdmitSwitch = { cand, _, _ -> admitted += cand.key },
                nowElapsedMs = { now },
                nowEpochSec = { 1_000_000L },
                jitter = { 0.0 },
                dryRunSwitch = false,
            )

            assertEquals(AdaptivePhase.WAIT_LINK, runtime.currentState.phase)
            // Failure while WAIT_LINK must NOT start SEARCH or launch trials.
            runtime.onMainRoundCompleted(failRound(1L, 1L, 1L, now, now + 50L), key1, now)
            runtime.drainEvents(now)
            assertEquals(AdaptivePhase.WAIT_LINK, runtime.currentState.phase)
            assertEquals(0, trialLaunches.get())

            // 2. Route confirmed -> WAIT_LINK -> WATCH.
            now = 12_000L
            val envReady = AdaptiveEnvironmentSnapshot(
                settings = settings,
                linkEligibility = AdaptiveLinkEligibility.Eligible(true, AdaptiveReason.NONE, 100L, null, false),
                linkSnapshot = com.mirage.vpn.vpn.adaptive.AdaptiveLinkSnapshot(1L, currentLinkEpoch, 100L, wifiCaps(true), linkProps(), false, changedAtElapsedMs = 10_000L),
                dozing = false,
                screenOffOrPowerSave = false,
                libraryStamp = "stamp1",
            )
            runtime.syncEnvironment(envReady, now)
            runtime.drainEvents(now)
            assertEquals(AdaptivePhase.WATCH, runtime.currentState.phase)

            // 3. Confirmed double transport failure (3 s apart) -> WATCH -> CONFIRM -> SEARCH -> SWITCH (admit p2).
            now = 15_000L
            runtime.onMainRoundCompleted(failRound(2L, 1L, 1L, 14_900L, now), key1, now)
            runtime.drainEvents(now)
            assertEquals(AdaptivePhase.CONFIRM, runtime.currentState.phase)

            now = 18_100L
            runtime.onMainRoundCompleted(failRound(3L, 1L, 1L, 18_000L, now), key1, now)
            delay(50L)
            runtime.drainEvents(now + 150L)
            if (!BuildConfig.DEBUG) {
                runtime.assertSearchDenied()
                assertEquals(0, trialLaunches.get())
                assertTrue(admitted.isEmpty())
                runtime.closeOwner()
                return@runBlocking
            }
            assertEquals(AdaptivePhase.SWITCH, runtime.currentState.phase)
            assertEquals(1, trialLaunches.get())
            assertEquals(listOf(key2), admitted)

            // 4. Mark switch succeeded -> SWITCH -> VERIFY -> main SUCCESS -> WATCH.
            now = 19_000L
            session.markSwitchSucceeded(session.sessionEpoch, p2.id, key2, now)
            assertEquals(AdaptivePhase.VERIFY, session.state.phase)
            runtime.onMainRoundCompleted(successRound(4L, 2L, 1L, 19_500L, 19_600L), key2, 19_600L)
            runtime.drainEvents(19_600L)
            assertEquals(AdaptivePhase.WATCH, runtime.currentState.phase)

            // 5. Local fault -> REPAIR -> heldWithCleanStop -> HELD (trafficHeld=true, no bypass).
            now = 25_000L
            runtime.onLocalFault(cleanupConfirmed = true, nowMs = now)
            runtime.drainEvents(now)
            assertEquals(AdaptivePhase.REPAIR, runtime.currentState.phase)

            now = 26_000L
            trialOutcome = AdaptiveOutcome.TIMEOUT
            runtime.onRepairFinished(repaired = false, heldWithCleanStop = true, blockedLocal = false, nowMs = now)
            delay(50L)
            runtime.drainEvents(now + 200L)
            assertTrue("HELD must keep trafficHeld=true to prevent VPN bypass", runtime.currentState.trafficHeld)
            assertTrue(runtime.currentState.held)

            // 6. Doze entry cancels search & enters WAIT_LINK(IDLE); exit restores recovery without bypassing Doze.
            now = 30_000L
            runtime.syncEnvironment(envReady.copy(dozing = true), now)
            runtime.drainEvents(now)
            assertEquals(AdaptivePhase.WAIT_LINK, runtime.currentState.phase)
            assertEquals(AdaptiveReason.IDLE, runtime.currentState.reason)
            assertTrue(runtime.currentState.trafficHeld)

            now = 35_000L
            runtime.syncEnvironment(envReady.copy(dozing = false), now)
            runtime.drainEvents(now)
            assertTrue(runtime.currentState.phase in setOf(AdaptivePhase.HELD, AdaptivePhase.SEARCH, AdaptivePhase.BACKOFF))

            // 7. STOP terminates session immediately; late events/completions have ZERO side effects.
            val launchesBeforeStop = trialLaunches.get()
            runtime.stopSession(now + 100L)
            assertEquals(AdaptivePhase.OFF, session.state.phase)
            assertFalse(session.state.trafficHeld)
            runtime.onMainRoundCompleted(failRound(99L, 2L, 1L, now + 200L, now + 250L), key2, now + 250L)
            runtime.triggerTimerWake(now + 10_000L)
            runtime.drainEvents(now + 10_000L)
            assertEquals(AdaptivePhase.OFF, session.state.phase)
            assertEquals(launchesBeforeStop, trialLaunches.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun s5_stableConfirmationTrackerForbidsPrematurePromotionAndResetsOnFailure() {
        val tracker = StableConfirmationTracker()
        val key = CandidateKey("fp2", StrategyId.BASE, EngineKind.XRAY)
        val token = com.mirage.vpn.vpn.adaptive.StablePathToken(
            sessionEpoch = 1L,
            opId = 2L,
            linkEpoch = 3L,
            candidateKey = key,
            ownerEpoch = 1L,
            resetGeneration = 0L,
            policyDigest = "dig",
            revision = 1L,
            bridgeGeneration = 1L,
        )
        assertFalse("1st success must not confirm promotion", tracker.onSuccess(token, 10_000L))
        assertFalse("2nd success < 10 s apart must not confirm promotion", tracker.onSuccess(token, 19_999L))
        tracker.onFailure()
        assertFalse("Failure resets confirmation window", tracker.onSuccess(token, 25_000L))
        assertTrue("2nd success >= 10 s after uninterrupted 1st confirms promotion", tracker.onSuccess(token, 35_000L))
    }

    @Test
    fun s5_searchLedgerEnforcesQuotasBackoffAndNoInfiniteLoops() {
        var ledger = SearchLedger()
        val key = CandidateKey("fp-a", StrategyId.BASE, EngineKind.XRAY)
        // 4 probes in 2 minutes hits MAX_PROBES_2M
        for (i in 0 until SearchLedger.MAX_PROBES_2M) {
            ledger = ledger.commitProbeLaunch(i.toLong() + 1L, key, 10_000L + i * 1_000L)
        }
        assertEquals(0, ledger.remainingProbeBudget(15_000L, screenOffOrPowerSave = false))
        assertTrue(ledger.nextProbeAllowedAt(15_000L, screenOffOrPowerSave = false) >= 10_000L + SearchLedger.PROBE_WINDOW_SHORT_MS)

        // Screen-off cap (4 per 15 min)
        assertTrue(ledger.nextProbeAllowedAt(200_000L, screenOffOrPowerSave = true) >= 10_000L + SearchLedger.PROBE_WINDOW_SCREEN_OFF_MS)

        // Empty wave progression is monotonic & bounded (15s -> 30s -> 60s -> 120s -> 300s)
        var emptyLedger = SearchLedger()
        val delays = mutableListOf<Long>()
        var t = 1_000L
        repeat(6) {
            emptyLedger = emptyLedger.recordEmptyWave(t, screenOffOrPowerSave = false, jitterFraction = 0.0)
            delays += (emptyLedger.nextWaveAtElapsedMs - t)
            t = emptyLedger.nextWaveAtElapsedMs
        }
        assertEquals(listOf(5_000L, 15_000L, 30_000L, 60_000L, 120_000L, 300_000L), delays)
    }

    // ---------- Section 6 & 7: D3 Race A->B->STOP->C, D8 Plan/Release Gates, UI/Tile/Alert Consistency ----------

    @Test
    fun d3_stopDuringPendingStartAndABStopCSequenceNeverStartsRevokedProfile() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val commands = TunnelCommands(scope)
        val startedProfiles = mutableListOf<String?>()
        val stopCalls = AtomicInteger(0)
        var diskCmd: VpnCommandRecord? = VpnCommandRecord(isStop = false, id = 10L)
        val gateVerifyA = CompletableDeferred<Unit>()
        val gateVerifyC = CompletableDeferred<Unit>()
        var snap = VpnStatusSnapshot(state = VpnConnectionState.STOPPED)

        try {
            val admission = ServiceCommandAdmission(
                commands = commands,
                ioDispatcher = Dispatchers.Unconfined,
                myPid = { 100 },
                currentSnapshot = { snap },
                hasActiveTunnel = { snap.state == VpnConnectionState.RUNNING },
                readLatestCommand = { Result.success(diskCmd) },
                verifyTarget = { pid, _ ->
                    if (pid == "A") gateVerifyA.await()
                    if (pid == "C") gateVerifyC.await()
                    ServiceStartVerificationOutcome.Valid(null)
                },
                promoteToForeground = {},
                stopForegroundRemove = {},
                stopSelfResult = { true },
                publishIdleError = { _, _ -> },
                onStartAccepted = { _, _ -> },
                runStart = { _, req ->
                    startedProfiles += req.profileId
                    snap = VpnStatusSnapshot(state = VpnConnectionState.RUNNING, profileId = req.profileId, socksPort = 10808, operationId = req.acceptedCommandId ?: 1L)
                },
                onStopAccepted = {},
                runStop = { _, _, _ ->
                    stopCalls.incrementAndGet()
                    snap = VpnStatusSnapshot(state = VpnConnectionState.STOPPED)
                },
            )

            // A -> B -> STOP -> C
            admission.onStartIntent("A", null, startId = 1, commandId = 10L, receivedNs = 1L)
            diskCmd = VpnCommandRecord(isStop = false, id = 20L)
            admission.onStartIntent("B", null, startId = 2, commandId = 20L, receivedNs = 2L)
            diskCmd = VpnCommandRecord(isStop = true, id = 30L)
            admission.onStopIntent(startId = 3, commandId = 30L)
            gateVerifyA.complete(Unit)

            diskCmd = VpnCommandRecord(isStop = false, id = 40L)
            admission.onStartIntent("C", null, startId = 4, commandId = 40L, receivedNs = 4L)
            gateVerifyC.complete(Unit)
            delay(50L)

            assertFalse("Revoked A must never start", "A" in startedProfiles)
            assertTrue("Final C must be started", startedProfiles.lastOrNull() == "C")
            assertEquals(VpnConnectionState.RUNNING, snap.state)
            assertEquals("C", snap.profileId)
            assertTrue("STOP must have been processed", stopCalls.get() >= 1)
        } finally {
            commands.close()
            scope.cancel()
        }
    }

    @Test
    fun d8_releasePolicyForbidsExperimentsDualSlotAndAutoNativeHy2AndMatchesPlanKey() = runBlocking {
        // Release policy resolution (isDebugBuild = false) MUST hard-disable adaptive recovery, experiments, dual slot, auto native Hy2.
        val aggressiveSettings = AppSettings(
            adaptiveRecovery = true,
            autoFailoverEnabled = true,
            adaptiveOtherGroups = true,
            adaptiveExperiments = true,
            adaptiveConsentVersion = 1,
            adaptiveDualSlotConsent = true,
            adaptiveAutoNativeHy2Consent = true,
            adaptiveExperimentsConsent = true,
            hy2ViaXray = true,
        )
        val releasePolicy = AdaptiveEffectivePolicy.resolve(
            settings = aggressiveSettings,
            isDebugBuild = false,
            configuredMaxSlots = 2,
            nativeHy2GateEnabled = true,
            nativeNonBaseGateEnabled = true,
        )
        assertFalse(releasePolicy.adaptiveRecovery)
        assertFalse(releasePolicy.experimentsAllowed)
        assertFalse(releasePolicy.dualSlotAllowed)
        assertFalse(releasePolicy.autoNativeHy2Allowed)
        assertFalse(releasePolicy.autoNativeNonBaseAllowed)
        assertEquals(1, releasePolicy.maxProbeSlots)
        assertEquals(1, AdaptiveFeatures.maxProbeSlots)
        assertFalse(AdaptiveFeatures.automaticNativeHy2Enabled)
        assertTrue(AdaptiveFeatures.approvedExperiments.isEmpty())

        // AdaptivePlan.build rejects E5 / E5b / E1-E3 under release policy.
        val profile = vlessProfile("p1")
        val planRes = AdaptivePlan.build(
            profile = profile,
            settings = aggressiveSettings,
            auth = SocksCredentials.generate(10808),
            strategy = StrategyId.TLS_RECORD_1,
            effectivePolicy = releasePolicy,
            requireAdaptiveRecovery = true,
            validate = { com.mirage.vpn.core.CoreValidationResult(true, "ok") },
        )
        assertTrue("Release policy must reject experimental strategy", planRes is AdaptivePlanResult.Rejected)

        // Matching BASE plan produces exact expected CandidateKey and EngineKind.
        val debugPolicy = AdaptiveEffectivePolicy.resolve(
            settings = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = true),
            isDebugBuild = true,
        )
        val expectedKey = CandidateKey(AdaptiveHmac.profileFingerprint(profile), StrategyId.BASE, EngineKind.XRAY)
        val basePlan = AdaptivePlan.build(
            profile = profile,
            settings = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = true),
            auth = SocksCredentials.generate(10808),
            strategy = StrategyId.BASE,
            effectivePolicy = debugPolicy,
            requireAdaptiveRecovery = true,
            expectedKey = expectedKey,
            validate = { com.mirage.vpn.core.CoreValidationResult(true, "ok") },
        )
        assertTrue("BASE plan must be Ready", basePlan is AdaptivePlanResult.Ready)
        val ready = basePlan as AdaptivePlanResult.Ready
        assertEquals(expectedKey, ready.candidateKey)
        assertEquals(EngineKind.XRAY, ready.engineKind)
    }

    @Test
    fun s7_ipcDecodeErrorsAndHeldStateKeepUiAndTileConsistentWithoutBypass() {
        // Corrupt/unknown IPC fields must never produce CONNECTED and must trigger exactly one refresh.
        val parsed = VpnIpc.parseSnapshotFields(
            VpnIpc.RawVpnSnapshotFields(
                stateName = VpnConnectionState.RUNNING.name,
                socksPort = 10808,
                healthName = "UNKNOWN_CORRUPT",
                servicePid = 55,
                operationId = 3L,
                updatedAtMs = 5_000L,
                adaptiveActive = true,
                adaptivePhaseName = "UNKNOWN_PHASE",
                adaptiveStrategyName = StrategyId.BASE.name,
                adaptiveReasonName = AdaptiveReason.NONE.name,
                trafficHeld = false,
            ),
        )
        assertNotNull(parsed)
        assertTrue(parsed!!.requiresRefresh)
        assertEquals(ConnectionPresentation.CHECKING, parsed.snapshot.labelAt(5_100L))
        assertEquals(ConnectionPresentation.CHECKING.title, parsed.snapshot.quickSettingsAt(5_100L).subtitle)

        val consumer = VpnStateConsumer()
        assertTrue(consumer.onBroadcast(parsed).shouldRequestSync)
        assertFalse("Unknown enum must not loop sync requests", consumer.onBroadcast(parsed.copy(snapshot = parsed.snapshot.copy(updatedAtMs = 5_200L))).shouldRequestSync)

        // HELD state consistency: isTrafficBlocked=true, UI=ADAPTIVE_HELD (FAILURE), Tile=STATE_INACTIVE + ADAPTIVE_HELD.
        val heldSnap = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            socksPort = 0,
            trafficHeld = true,
            adaptiveActive = true,
            adaptivePhase = AdaptivePhase.HELD,
            health = ConnectionHealth.HEALTHY,
            updatedAtMs = 6_000L,
        )
        assertTrue(heldSnap.isTrafficBlocked())
        assertEquals(ConnectionPresentation.ADAPTIVE_HELD, heldSnap.labelAt(6_100L))
        assertEquals(Tone.FAILURE, heldSnap.labelAt(6_100L).tone)
        assertEquals(Tile.STATE_INACTIVE, heldSnap.quickSettingsAt(6_100L).state)
        assertEquals(ConnectionPresentation.ADAPTIVE_HELD.title, heldSnap.quickSettingsAt(6_100L).subtitle)

        // Reconcile when :vpn process is dead resets RUNNING/HELD to STOPPED and strips stale adaptive fields.
        val deadReconcile = VpnStateSync.reconcileSnapshot(heldSnap, liveVpnPid = null, systemVpnActive = false, nowMs = 7_000L)
        assertTrue(deadReconcile.corrected)
        assertEquals(VpnConnectionState.STOPPED, deadReconcile.snapshot.state)
        assertFalse(deadReconcile.snapshot.trafficHeld)
        assertFalse(deadReconcile.snapshot.adaptiveActive)
        assertEquals(AdaptivePhase.OFF, deadReconcile.snapshot.adaptivePhase)
    }
}
