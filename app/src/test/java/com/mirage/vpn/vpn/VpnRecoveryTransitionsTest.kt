package com.mirage.vpn.vpn

import com.mirage.vpn.core.ActiveProbe
import com.mirage.vpn.core.ProbeStage
import com.mirage.vpn.core.ProbeVerdict
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AdaptiveReason
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.ConnectionHealth
import com.mirage.vpn.vpn.adaptive.AdaptiveCapabilitiesSnapshot
import com.mirage.vpn.vpn.adaptive.AdaptiveLinkEligibility
import com.mirage.vpn.vpn.adaptive.AdaptiveLinkPropertiesSnapshot
import com.mirage.vpn.vpn.adaptive.AdaptiveLinkState
import com.mirage.vpn.vpn.adaptive.AdaptiveState
import com.mirage.vpn.vpn.adaptive.AdaptiveTransport
import com.mirage.vpn.vpn.adaptive.PhysicalRouteObservation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Тесты переходов восстановления, удержания, выбора физической сети и защиты от ложных переходов (Этап 04 · VPN-REC).
 */
class VpnRecoveryTransitionsTest {

    @Test
    fun defect04_1_heldBudgetResetsOnNetworkSwitchAfterThreeWifiFailures() {
        var now = 0L
        val backoff = ReconnectBackoffPolicy(
            baseDelayMs = 1_000L,
            jitterFraction = 0.0,
            maxAttemptsInWindow = 5,
        )
        val held = HeldTunRecovery(
            failedValidatedNetwork = "wifi-1",
            maxAttemptsPerNetwork = 3,
            allowRetryOnNewNetwork = true,
            backoff = backoff,
            nowMs = { now },
        )
        val budget = RecoveryBudget(now = { now }, maxHeldAttempts = 3)

        // 3 неуспешные попытки на wifi-1 исчерпывают бюджет wifi-1.
        assertEquals(1_000L, held.retryDelayMs("wifi-1", true))
        now = 1_000L
        assertTrue(budget.canClaimHeld("wifi-1"))
        assertTrue(held.claim("wifi-1", true))
        assertTrue(budget.claimHeld("wifi-1"))
        now += 2_000L
        assertTrue(budget.canClaimHeld("wifi-1"))
        assertTrue(held.claim("wifi-1", true))
        assertTrue(budget.claimHeld("wifi-1"))
        now += 4_000L
        assertTrue(budget.canClaimHeld("wifi-1"))
        assertTrue(held.claim("wifi-1", true))
        assertTrue(budget.claimHeld("wifi-1"))
        assertFalse(budget.canClaimHeld("wifi-1"))
        assertFalse(held.claim("wifi-1", true))

        // Переход на новую валидированную сеть lte-1: бюджет обновляется,
        // а проверка canClaimHeld до recovery.claim не списывает попытку зря.
        assertEquals(0L, held.retryDelayMs("lte-1", true))
        assertTrue(budget.canClaimHeld("lte-1"))
        assertTrue(held.claim("lte-1", true))
        assertTrue(budget.claimHeld("lte-1"))

        // Проверка порядка: при исчерпанном budget.canClaimHeld на lte-1 после 3 попыток
        // повтор на lte-1 блокируется до смены сети или verified().
        now += 1_000L
        assertTrue(budget.canClaimHeld("lte-1"))
        assertTrue(budget.claimHeld("lte-1"))
        assertTrue(budget.canClaimHeld("lte-1"))
        assertTrue(budget.claimHeld("lte-1"))
        assertFalse(budget.canClaimHeld("lte-1"))

        budget.verified()
        assertTrue(budget.canClaimHeld("lte-1"))
    }

    @Test
    fun defect04_2_physicalLinkSelectorPrefersNonPortalCellularOverCaptivePortalWifi() {
        val candidates = listOf(
            PhysicalLinkCandidate(
                id = "wifi-portal",
                usable = true,
                validated = true, // даже если Android прислал оба флага
                captivePortal = true,
                blocked = false,
                transport = "WIFI",
                signature = "wlan0|192.0.2.2",
            ),
            PhysicalLinkCandidate(
                id = "lte-clean",
                usable = true,
                validated = false,
                captivePortal = false,
                blocked = false,
                transport = "CELLULAR",
                signature = "rmnet0|198.51.100.2",
            ),
        )
        val (picked, link) = PhysicalLinkSelector.select(candidates)
        assertEquals("lte-clean", picked?.id)
        assertEquals("CELLULAR", link.transport)
        assertFalse(link.captivePortal)
        assertFalse(link.ready)

        // Если доступен только портал-Wi-Fi, ready должен оставаться false, а диагностика указывает на портал.
        val (_, portalOnly) = PhysicalLinkSelector.select(listOf(candidates.first()))
        assertTrue(portalOnly.captivePortal)
        assertFalse(portalOnly.validated)
        assertFalse(portalOnly.ready)
        val diag = ConnectionDiagnostics.evaluate(
            DiagnosticInputs(health = ConnectionHealth.PROBE_ERROR, link = portalOnly),
        )
        assertEquals(DiagnosticCheckStatus.FAILED, diag.physicalNetwork)
        assertEquals("Сеть требует авторизации (портал)", diag.summary)
    }

    @Test
    fun callbackPermutationsYieldConsistentPhysicalLinkWithoutDuplicateRevisions() {
        val wifi = PhysicalLinkCandidate("wifi", usable = true, validated = true, captivePortal = false, blocked = false, transport = "WIFI", signature = "wlan0|1")
        val lte = PhysicalLinkCandidate("lte", usable = true, validated = false, captivePortal = false, blocked = false, transport = "CELLULAR", signature = "rmnet0|2")
        val portal = PhysicalLinkCandidate("portal", usable = true, validated = false, captivePortal = true, blocked = false, transport = "WIFI", signature = "wlan1|3")
        val blocked = PhysicalLinkCandidate("eth", usable = true, validated = true, captivePortal = false, blocked = true, transport = "ETHERNET", signature = "eth0|4")

        val all = listOf(wifi, lte, portal, blocked)
        val perms = listOf(
            listOf(0, 1, 2, 3),
            listOf(1, 0, 3, 2),
            listOf(2, 3, 0, 1),
            listOf(3, 2, 1, 0),
            listOf(0, 3, 1, 2),
            listOf(2, 1, 3, 0),
        )
        for (p in perms) {
            val ordered = p.map { all[it] }
            val (picked, link) = PhysicalLinkSelector.select(ordered)
            assertEquals("wifi", picked?.id)
            assertTrue(link.ready)
            assertEquals("WIFI", link.transport)
        }
    }

    @Test
    fun wifiToLteToWifiOfflineVerifyLossAndDozeExitMaintainCleanState() {
        var now = 0L
        val rc = RecoveryCoordinator { now }
        val monitor = ConnectionMonitor()

        // Wi-Fi подключён и подтверждён.
        assertTrue(rc.update(PhysicalLink("wifi-1", "WIFI", validated = true, signature = "w1")))
        val wifiRev = rc.revision
        assertEquals(ConnectionHealth.HEALTHY, monitor.sample(wifiRev, rc.revision, true, ProbeVerdict.SUCCESS))

        // Переход Wi-Fi -> LTE -> обе сети недоступны.
        now += 5_000L
        assertTrue(rc.update(PhysicalLink("lte-1", "CELLULAR", validated = true, signature = "l1")))
        val lteRev = rc.revision
        assertTrue(lteRev > wifiRev)
        val verifyTicket = rc.take()
        assertTrue(verifyTicket.ready && verifyTicket.roaming)

        // Потеря сети во время VERIFY инвалидирует старый тикет.
        now += 500L
        assertTrue(rc.update(PhysicalLink()))
        assertFalse(rc.valid(verifyTicket))
        assertFalse(rc.link.ready)

        // Возвращение Wi-Fi после выхода из Doze (новая ревизия, прежние ошибки не переносятся).
        now += 30_000L
        assertTrue(rc.update(PhysicalLink("wifi-2", "WIFI", validated = true, signature = "w2")))
        val afterDozeRev = rc.revision
        assertNull(monitor.sample(lteRev, afterDozeRev, true, ProbeVerdict.TRANSPORT))
        assertEquals(ConnectionHealth.CHECKING, monitor.sample(afterDozeRev, afterDozeRev, true, ProbeVerdict.TRANSPORT))
        assertEquals(ConnectionHealth.PATH_UNAVAILABLE, monitor.sample(afterDozeRev, afterDozeRev, true, ProbeVerdict.TRANSPORT))
    }

    @Test
    fun api29OwnTunAllowsHealthOnlyWhileAdaptiveWaitsForVerifiedPhysicalRoute() {
        var now = 100L
        val state = AdaptiveLinkState(nowElapsedMs = { now }, sdkInt = 29)
        state.onAvailable(10L)
        state.onCapabilitiesChanged(
            10L,
            AdaptiveCapabilitiesSnapshot(
                hasInternet = true,
                notVpn = false,
                notSuspended = true,
                hasVpnTransport = true,
                validated = true,
                captivePortal = false,
                notMetered = true,
                transport = AdaptiveTransport.OTHER,
                ownVpn = false, // API 29 не знает ownerUid
            ),
        )
        state.onLinkPropertiesChanged(
            10L,
            AdaptiveLinkPropertiesSnapshot(
                interfaceName = "tun0",
                addresses = setOf("198.18.0.1"),
                dnsServers = setOf("1.1.1.1"),
                privateDnsActive = false,
                privateDnsServerName = null,
                hasDefaultIpv4Route = true,
                hasDefaultIpv6Route = false,
                mtu = 1400,
            ),
        )
        state.onBlockedStatusChanged(10L, false)

        val physicalObs = PhysicalRouteObservation(
            handle = 20L,
            capabilities = AdaptiveCapabilitiesSnapshot(
                hasInternet = true,
                notVpn = true,
                notSuspended = true,
                hasVpnTransport = false,
                validated = true,
                captivePortal = false,
                notMetered = true,
                transport = AdaptiveTransport.WIFI,
                ownVpn = false,
            ),
            properties = AdaptiveLinkPropertiesSnapshot(
                interfaceName = "wlan0",
                addresses = setOf("192.0.2.10"),
                dnsServers = setOf("1.1.1.1"),
                privateDnsActive = false,
                privateDnsServerName = null,
                hasDefaultIpv4Route = true,
                hasDefaultIpv6Route = false,
                mtu = 1500,
            ),
            blocked = false,
        )
        val epochBefore = state.snapshot().linkEpoch
        assertTrue(state.onPhysicalRoute(physicalObs))
        assertTrue(state.snapshot().linkEpoch > epochBefore)

        // Без подтверждённого физического маршрута от ConnectivityManager adaptive ineligible,
        // но MonitorRoundAdmission разрешает HEALTH_ONLY на существующем SOCKS.
        val ineligible = AdaptiveLinkState.evaluateEligibility(
            tracked = state.snapshot(),
            liveActiveHandle = 10L,
            liveCapabilities = state.snapshot().capabilities,
            physicalNetworkHandle = null,
            physicalTicket = null,
        )
        assertTrue(ineligible is AdaptiveLinkEligibility.Ineligible)

        val adaptiveWaitState = AdaptiveState(
            phase = AdaptivePhase.WAIT_LINK,
            reason = AdaptiveReason.ROUTE_UNKNOWN,
        )
        val mode = MonitorRoundAdmission.planRound(
            settings = AppSettings(monitorEnabled = true),
            authorized = true,
            state = adaptiveWaitState,
            ticket = RecoveryCoordinator.Ticket(revision = 1L, ready = false, roaming = false, local = false, present = true),
            socksPort = 10808,
        )
        assertEquals(MonitorRoundMode.HEALTH_ONLY, mode)
    }

    @Test
    fun confirmationPause3SecondsNotShortenedByRepeatedSignals() {
        var now = 1_000L
        val rc = RecoveryCoordinator { now }
        rc.update(PhysicalLink("wifi", "WIFI", validated = true))
        val ticket = rc.take()
        assertEquals(3_000L, rc.scheduleConfirmation(ticket, roundFinishedMs = 1_000L))
        now = 2_200L
        // Повторная установка подтверждения не сокращает оставшиеся 1800 мс.
        assertEquals(1_800L, rc.scheduleConfirmation(ticket, roundFinishedMs = 1_000L))
        assertFalse(rc.localSignal() && rc.delayMs() > 0L)
    }

    @Test
    fun localFaultSelectsMinimalRepairComponent() {
        assertEquals(Repair.BRIDGE, RecoveryCoordinator.action(Fault.HEV, ready = true, reusable = true))
        assertEquals(Repair.ENGINE, RecoveryCoordinator.action(Fault.SOCKS, ready = true, reusable = true))
        assertEquals(Repair.ENGINE, RecoveryCoordinator.action(Fault.XRAY, ready = true, reusable = true))
        assertEquals(Repair.PROFILE, RecoveryCoordinator.action(Fault.TUN, ready = true, reusable = true))
        assertEquals(Repair.PROFILE, RecoveryCoordinator.action(Fault.HEV, ready = true, reusable = false))
        assertEquals(Repair.WAIT, RecoveryCoordinator.action(Fault.HEV, ready = false, reusable = true))
    }

    @Test
    fun falseTransitionsZeroIn100EpisodesPerType() {
        val episodes = 100
        var falseSwitches = 0

        // 1. Потеря одной цели (одиночный TRANSPORT с последующим SUCCESS) — 100 эпизодов
        for (i in 1..episodes) {
            val monitor = ConnectionMonitor()
            val first = monitor.sample(1L, 1L, validated = true, verdict = ProbeVerdict.TRANSPORT)
            val second = monitor.sample(1L, 1L, validated = true, verdict = ProbeVerdict.SUCCESS)
            if (first == ConnectionHealth.PATH_UNAVAILABLE || second == ConnectionHealth.PATH_UNAVAILABLE) {
                falseSwitches++
            }
        }
        assertEquals("0 ложных смен при потере одной цели", 0, falseSwitches)

        // 2. HTTP 5xx / TARGET — 100 эпизодов (даже 2 подряд не дают PATH_UNAVAILABLE)
        for (i in 1..episodes) {
            val monitor = ConnectionMonitor()
            val r1 = monitor.sample(1L, 1L, validated = true, verdict = ProbeVerdict.TARGET)
            val r2 = monitor.sample(1L, 1L, validated = true, verdict = ProbeVerdict.TARGET)
            val ticket = RecoveryCoordinator.Ticket(1L, ready = true, roaming = false, local = false, present = true)
            val fault = RecoveryCoordinator.transportFault(ticket, ProbeVerdict.TARGET, stall = false, confirmed = true)
            if (r1 == ConnectionHealth.PATH_UNAVAILABLE || r2 == ConnectionHealth.PATH_UNAVAILABLE || fault != null) {
                falseSwitches++
            }
        }
        assertEquals("0 ложных смен при HTTP 5xx / TARGET", 0, falseSwitches)

        // 3. Редирект (классифицируется как TARGET / non-204) — 100 эпизодов
        for (i in 1..episodes) {
            val diag = ConnectionDiagnostics.evaluate(
                DiagnosticInputs(
                    health = ConnectionHealth.PROBE_ERROR,
                    link = PhysicalLink("wifi", "WIFI", validated = true),
                    lastProbe = ActiveProbe.failure(ProbeStage.HTTP, IllegalStateException("redirect")),
                ),
            )
            val ticket = RecoveryCoordinator.Ticket(1L, ready = true, roaming = false, local = false, present = true)
            val fault = RecoveryCoordinator.transportFault(ticket, ProbeVerdict.TARGET, stall = false, confirmed = false)
            if (fault != null || diag.state == ConnectionDiagnosticState.UNREACHABLE) falseSwitches++
        }
        assertEquals("0 ложных смен при редиректе", 0, falseSwitches)

        // 4. Локальная ошибка LOCAL — 100 эпизодов (ремонтирует локально, не вызывает failover)
        for (i in 1..episodes) {
            val monitor = ConnectionMonitor()
            val r1 = monitor.sample(1L, 1L, validated = true, verdict = ProbeVerdict.LOCAL)
            val r2 = monitor.sample(1L, 1L, validated = true, verdict = ProbeVerdict.LOCAL)
            val ticket = RecoveryCoordinator.Ticket(1L, ready = true, roaming = false, local = false, present = true)
            val fault = RecoveryCoordinator.transportFault(ticket, ProbeVerdict.LOCAL, stall = false, confirmed = true)
            if (r1 == ConnectionHealth.PATH_UNAVAILABLE || r2 == ConnectionHealth.PATH_UNAVAILABLE || fault != null) {
                falseSwitches++
            }
        }
        assertEquals("0 ложных смен при локальной ошибке", 0, falseSwitches)

        // 5. Дрожание сети (смена ревизии между 1-м и 2-м TRANSPORT) — 100 эпизодов
        for (i in 1..episodes) {
            val monitor = ConnectionMonitor()
            val rev1 = i.toLong() * 2
            val rev2 = rev1 + 1
            val r1 = monitor.sample(rev1, rev1, validated = true, verdict = ProbeVerdict.TRANSPORT)
            val r2 = monitor.sample(rev1, rev2, validated = true, verdict = ProbeVerdict.TRANSPORT)
            val r3 = monitor.sample(rev2, rev2, validated = true, verdict = ProbeVerdict.TRANSPORT)
            if (r1 == ConnectionHealth.PATH_UNAVAILABLE || r2 != null || r3 == ConnectionHealth.PATH_UNAVAILABLE) {
                falseSwitches++
            }
        }
        assertEquals("0 ложных смен при дрожании сети", 0, falseSwitches)
    }

    @Test
    fun baseAndRegularRepairNeverDoubleChargeOneEvent() {
        var now = 0L
        val outage = Outage()
        val budget = RecoveryBudget(now = { now }, jitter = { 0L }, maxHeldAttempts = 3)
        // Первое событие локального ремонта списывает 1 слот в budget и помечает outage.
        assertTrue(budget.claim(Fault.HEV, Repair.BRIDGE, outage))
        // Повторное списание того же локального события отклоняется.
        assertFalse(budget.claim(Fault.HEV, Repair.BRIDGE, outage))
        assertNotNull(outage)
    }
}
