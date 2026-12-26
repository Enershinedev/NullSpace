package com.mirage.vpn.vpn

import com.mirage.vpn.core.ProbeVerdict
import com.mirage.vpn.data.*
import com.mirage.vpn.ui.profileRole
import com.mirage.vpn.vpn.adaptive.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class MonitorRouteTest {
    @Test
    fun regularUsesPhysicalRevisionWhileGuardedModesAlsoRequireSameUidEpoch() {
        for (mode in listOf(MonitorRoundMode.REGULAR, MonitorRoundMode.ADAPTIVE, MonitorRoundMode.HEALTH_ONLY)) {
            val monitor = ConnectionMonitor()
            fun fail(epoch: Long) = monitor.sample(1, 1, true, ProbeVerdict.TRANSPORT, mode, epoch)
            assertEquals(ConnectionHealth.CHECKING, fail(10))
            assertEquals(if (mode == MonitorRoundMode.REGULAR) ConnectionHealth.PATH_UNAVAILABLE
                         else ConnectionHealth.CHECKING, fail(11))
            assertEquals(ConnectionHealth.PATH_UNAVAILABLE, fail(11))
        }
    }

    @Test fun ownVpnCallbackWithPhysicalUidRouteEnablesWatchAndDelivers204() = exercise(ownVpn = true)
    @Test fun routeUnknown204ReachesBothLabelsAndTile() = exercise()
    @Test fun unchangedRouteAfterDozeStillChecksExistingTunnel() = exercise(doze = true)
    @Test fun changingModeStartsNewFailureSeries() = exercise(fail = true)
    @Test fun missingWakeDoesNotWaitForever() = exercise(lostWake = true)

    private fun exercise(doze: Boolean = false, fail: Boolean = false, lostWake: Boolean = false, ownVpn: Boolean = false) = runBlocking {
        var now = 10000L
        val coordinator = RecoveryCoordinator { now }
        val gate = MonitorInitialDelayGate(now + 1500)
        coordinator.update(PhysicalLink("wifi", "WIFI", true, "a"))
        val tracker = AdaptiveLinkState { now }
        tracker.onRegistrationReplaced()
        tracker.onAvailable(1L)
        val caps = AdaptiveCapabilitiesSnapshot(true, true, true, false, true, false, true, AdaptiveTransport.WIFI)
        tracker.onCapabilitiesChanged(1L, caps)
        tracker.onLinkPropertiesChanged(1L, AdaptiveLinkPropertiesSnapshot(
            "wlan0", emptySet(), emptySet(), false, null, true, false, 1500,
        ))
        val wifi = checkNotNull(tracker.snapshot().linkProperties)
        if (ownVpn) {
            tracker.onAvailable(2L)
            tracker.onCapabilitiesChanged(2L, caps.copy(notVpn = false, hasVpnTransport = true, ownVpn = true))
            tracker.onLinkPropertiesChanged(2L, wifi.copy(interfaceName = "tun0"))
            tracker.onBlockedStatusChanged(2L, false)
        }
        val settings = AppSettings(adaptiveRecovery = true, monitorEnabled = true, adaptiveMonitoring = true)
        val session = AdaptiveSession()
        val profile = com.mirage.vpn.parser.SubscriptionParser.parse(
            "vless://11111111-1111-1111-1111-111111111111@node.example.org:443?security=tls#A",
        ).first()
        session.startManualSession("A", "g", "A", AdaptiveRuntime.buildActiveCandidateKey(profile, settings),
            settings, false, false, 0, 0, nowElapsedMs = now)
        val commands = TunnelCommands(this)
        val ready = CompletableDeferred<Long>()
        assertTrue(commands.submit { ready.complete(it) })
        val op = ready.await()
        val delivered = LinkedBlockingQueue<VpnStatusSnapshot>()
        val publisher = VpnStatePublisher(VpnStateWriteGate(), { delivered.add(it) }, { _, _ -> true })
        var snap = VpnStatusSnapshot(state = VpnConnectionState.RUNNING, health = ConnectionHealth.CHECKING,
            profileId = "A", socksPort = 1234, adaptiveActive = true, operationId = op)
        val runtime = AdaptiveRuntime(session, session.sessionEpoch, session.ownerEpoch, this, {},
            { error("no library") }, { error("no control") }, { _,_,_,_ -> error("no trial") },
            { snap = snap.copy(adaptivePhase = it.phase, adaptiveReason = it.reason) }, nowElapsedMs = { now })
        fun sync(live: Long, idle: Boolean = false) {
            val link = tracker.snapshot()
            val eligibility = AdaptiveLinkState.evaluateEligibility(link, live, caps, 1L, coordinator.peek())
            runtime.syncEnvironment(AdaptiveEnvironmentSnapshot(settings, eligibility, link, idle, false, "s"), now)
            runtime.drainEvents(now)
        }
        try {
            sync(if (ownVpn) 1 else 2)
            assertEquals(AdaptivePhase.WAIT_LINK, session.state.phase)
            assertEquals(AdaptiveReason.ROUTE_UNKNOWN, session.state.reason)
            assertEquals(MonitorRoundMode.WAIT, MonitorRoundAdmission.planRound(
                settings.copy(monitorEnabled = false), true, session.state, coordinator.peek(), snap.socksPort,
            ))
            assertEquals(MonitorRoundMode.REGULAR, MonitorRoundAdmission.planRound(
                settings.copy(adaptiveRecovery = false), false, session.state, coordinator.peek(), snap.socksPort,
            ))
            if (ownVpn) {
                tracker.onPhysicalRoute(PhysicalRouteObservation(1, caps, wifi, false))
                sync(1)
                assertEquals(AdaptivePhase.WATCH, session.state.phase)
            }
            if (lostWake) assertTrue(runtime.nextWaitMs(now, Long.MAX_VALUE) in 1000L..30000L)
            if (doze) {
                sync(2, true)
                assertFalse(MonitorRoundAdmission.canCheckExistingTunnel(session.state))
                sync(2)
            }
            assertNull(gate.resolveWakeLocked(coordinator, now).first)
            now += 1500
            val monitor = ConnectionMonitor()
            val outage = Outage()
            fun probe(expected: MonitorRoundMode, verdict: ProbeVerdict): MonitorRoundApplyResult.Applied {
                val ticket = checkNotNull(gate.resolveWakeLocked(coordinator, now).first)
                val mode = MonitorRoundAdmission.planRound(settings, session.isSearchAuthorized, session.state, ticket, snap.socksPort)
                assertEquals(expected, mode)
                val ctx = MonitorRoundContext(op, ticket, CoordinatorIdentity(coordinator), 1, session.sessionEpoch,
                    session.ownerEpoch, tracker.snapshot().linkEpoch, session.policy?.effectiveSettingsDigest,
                    mode == MonitorRoundMode.ADAPTIVE, mode == MonitorRoundMode.HEALTH_ONLY)
                return MonitorRoundAdmission.applyLocked(ctx, coordinator, 1, tracker.snapshot().linkEpoch, session,
                    monitor, outage, RecoveryBudget({ now }, { 0 }), commands, verdict, ticket.revision,
                    true, true, "B", "A", true, false, false, { true }, { snap.health },
                    onPublishHealth = {
                        snap = publisher.normalizeForMemory(snap.copy(health = it), 1, 10, now, snap.updatedAtMs)
                        publisher.enqueue(snap)
                    }) as MonitorRoundApplyResult.Applied
            }
            if (fail) {
                assertEquals(ConnectionHealth.CHECKING, probe(MonitorRoundMode.HEALTH_ONLY, ProbeVerdict.TRANSPORT).sample)
                now += 3000
                sync(1)
                assertEquals(AdaptivePhase.WATCH, session.state.phase)
                assertEquals(ConnectionHealth.CHECKING, probe(MonitorRoundMode.ADAPTIVE, ProbeVerdict.TRANSPORT).sample)
            } else {
                val expected = if (ownVpn) MonitorRoundMode.ADAPTIVE else MonitorRoundMode.HEALTH_ONLY
                val result = probe(expected, ProbeVerdict.SUCCESS)
                assertEquals(ownVpn, result.adaptiveFollowUpAllowed)
                assertFalse(result.promoteSelectedProfile)
                assertNull(result.failover)
                val sent = checkNotNull(delivered.poll(2, TimeUnit.SECONDS))
                val parsed = checkNotNull(VpnIpc.parseSnapshotFields(VpnIpc.RawVpnSnapshotFields(
                    stateName = sent.state.name, profileId = sent.profileId, socksPort = sent.socksPort,
                    healthName = sent.health.name, updatedAtMs = sent.updatedAtMs, operationId = sent.operationId,
                    adaptiveActive = sent.adaptiveActive, adaptivePhaseName = sent.adaptivePhase.name,
                    adaptiveReasonName = sent.adaptiveReason.name,
                )))
                assertFalse(parsed.requiresRefresh)
                val ui = VpnStateConsumer().onBroadcast(parsed).snapshot
                assertEquals(ConnectionPresentation.CONNECTED, ui.labelAt(now))
                assertEquals("В туннеле", ui.profileRole("A", "A", now).caption)
                assertEquals("VPN подключён", ui.quickSettingsAt(now).subtitle)
                assertEquals(ConnectionPresentation.CHECKING, ui.labelAt(now + 15001))
                val consumer = VpnStateConsumer()
                for (elapsed in 0L..40_000L step 10_000L) {
                    val fresh = publisher.normalizeForMemory(sent, 1, 10, now + elapsed, now + elapsed - 1)
                    val received = consumer.onBroadcast(parsed.copy(snapshot = fresh)).snapshot
                    assertEquals(ConnectionPresentation.CONNECTED, received.labelAt(now + elapsed + 9999))
                }
                assertEquals(ConnectionPresentation.CONNECTED,
                    VpnStateConsumer().onBroadcast(parsed).snapshot.labelAt(now))
                sync(1)
                assertEquals(AdaptivePhase.WATCH, session.state.phase)
            }
        } finally {
            publisher.shutdown()
            runtime.closeOwner()
            commands.close()
        }
    }
}
