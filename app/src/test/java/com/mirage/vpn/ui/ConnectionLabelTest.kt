package com.mirage.vpn.ui

import android.service.quicksettings.Tile
import com.mirage.vpn.core.ActiveProbe
import com.mirage.vpn.core.ProbeStage
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AdaptiveReason
import com.mirage.vpn.data.ConnectionHealth
import com.mirage.vpn.data.ConnectionPresentation
import com.mirage.vpn.data.Tone
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.data.adaptiveStatusSubtitle
import com.mirage.vpn.data.diagnosticDeferralNotice
import com.mirage.vpn.data.formatAdaptiveRetryCountdown
import com.mirage.vpn.data.formatApproximateRetryWindow
import com.mirage.vpn.data.labelAt
import com.mirage.vpn.vpn.canStopFromTile
import com.mirage.vpn.vpn.quickSettingsAt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

class ConnectionLabelTest {
    private val up = VpnStatusSnapshot(state = VpnConnectionState.RUNNING, socksPort = 1080, updatedAtMs = 100)

    @Test fun everyHealthHasATone() {
        for (health in ConnectionHealth.entries) {
            val label = up.copy(health = health).labelAt(101)
            val tone = when (health) {
                ConnectionHealth.LOCAL_ERROR, ConnectionHealth.PATH_UNAVAILABLE, ConnectionHealth.PROBE_ERROR,
                ConnectionHealth.OFFLINE, ConnectionHealth.EXHAUSTED, ConnectionHealth.SERVER_DOWN -> Tone.FAILURE
                ConnectionHealth.CHECKING, ConnectionHealth.SWITCHING, ConnectionHealth.RECONNECTING,
                ConnectionHealth.UNVERIFIED -> Tone.WAIT
                ConnectionHealth.HEALTHY, ConnectionHealth.RESTORED -> Tone.CONNECTED
            }
            assertEquals(health.name, tone, label.tone)
            if (health.failed) assertEquals(health.title, label.title)
        }
    }

    @Test fun blockedAndStaleTunnelsAreNotHealthy() {
        assertEquals(Tone.FAILURE, up.copy(socksPort = 0).labelAt(101).tone)
        assertEquals(Tone.FAILURE, up.copy(errorMessage = "Сбой").labelAt(101).tone)
        assertEquals(Tone.WAIT, up.labelAt(15_101).tone)
    }

    @Test fun lifecycleOverridesOldHealth() {
        assertEquals(Tone.IDLE, up.copy(state = VpnConnectionState.STOPPED).labelAt(101).tone)
        assertEquals(Tone.WAIT, up.copy(state = VpnConnectionState.STARTING).labelAt(101).tone)
        assertEquals(Tone.WAIT, up.copy(state = VpnConnectionState.STOPPING).labelAt(101).tone)
        assertEquals(Tone.FAILURE, VpnStatusSnapshot(errorMessage = "Сбой").labelAt(101).tone)
    }

    @Test fun heldTunTakesPriorityAndCanBeStoppedFromQuickSettings() {
        for (health in ConnectionHealth.entries) {
            val blocked = up.copy(socksPort = 0, health = health, errorMessage = "Локальный туннель недоступен")
            assertSharedPresentation(blocked, 101, ConnectionPresentation.BLOCKED, Tile.STATE_INACTIVE)
            assertTrue(blocked.state.canStopFromTile())
        }
    }

    @Test fun dashboardAndQuickSettingsShowTheSameFailureAndLifecycle() {
        val localError = up.copy(health = ConnectionHealth.LOCAL_ERROR)
        assertSharedPresentation(localError, 101, ConnectionPresentation.LOCAL_ERROR, Tile.STATE_ACTIVE)
        assertSharedPresentation(localError.copy(state = VpnConnectionState.STOPPING, socksPort = 0,
            errorMessage = "Предыдущая ошибка"), 101, ConnectionPresentation.STOPPING, Tile.STATE_INACTIVE)
        assertSharedPresentation(up, 15_101, ConnectionPresentation.CHECKING, Tile.STATE_ACTIVE)
        assertSharedPresentation(up.copy(health = ConnectionHealth.RESTORED), 15_101,
            ConnectionPresentation.CHECKING, Tile.STATE_ACTIVE)
        assertSharedPresentation(up.copy(health = ConnectionHealth.UNVERIFIED), 101,
            ConnectionPresentation.UNVERIFIED, Tile.STATE_ACTIVE)
        assertEquals("В туннеле", up.labelAt(101).activeProfileCaption)
    }

    @Test fun tunnelTestUsesSafeFailureCategories() {
        assertEquals("Локальный туннель недоступен",
            ActiveProbe.failure(ProbeStage.LOCAL, IOException()).tunnelTestFailureLabel())
        assertEquals("Время ожидания истекло",
            ActiveProbe.failure(ProbeStage.CONNECT, SocketTimeoutException()).tunnelTestFailureLabel())
        assertEquals("Ошибка DNS",
            ActiveProbe.failure(ProbeStage.CONNECT, UnknownHostException("example.org")).tunnelTestFailureLabel())
        assertEquals("Ошибка TLS",
            ActiveProbe.failure(ProbeStage.TLS, SSLException("example.org")).tunnelTestFailureLabel())
        assertEquals("Не удалось связаться с сервером",
            ActiveProbe.failure(ProbeStage.CONNECT, IOException()).tunnelTestFailureLabel())
        assertEquals("Не получен ожидаемый HTTPS-ответ",
            ActiveProbe.failure(ProbeStage.HTTP, IOException()).tunnelTestFailureLabel())
    }

    @Test fun adaptiveStatesAndHeldTilePresentation() {
        val searching = up.copy(adaptiveActive = true, adaptivePhase = AdaptivePhase.SEARCH)
        assertEquals(ConnectionPresentation.ADAPTIVE_SEARCHING, searching.labelAt(101))
        assertEquals("Проверяем резерв", searching.labelAt(101).title)

        val unvalidated = up.copy(
            health = ConnectionHealth.CHECKING,
            adaptiveActive = true,
            adaptivePhase = AdaptivePhase.WATCH,
            adaptiveReason = AdaptiveReason.UNVALIDATED,
        )
        assertEquals(ConnectionPresentation.ADAPTIVE_UNVALIDATED, unvalidated.labelAt(101))
        assertEquals("Android не подтвердил сеть, проверяем VPN", unvalidated.labelAt(101).title)

        val verifying = up.copy(adaptiveActive = true, adaptivePhase = AdaptivePhase.VERIFY)
        assertEquals(ConnectionPresentation.ADAPTIVE_VERIFYING, verifying.labelAt(101))
        assertEquals("Проверяем новое подключение", verifying.labelAt(101).title)

        val backoff = up.copy(
            adaptiveActive = true,
            adaptivePhase = AdaptivePhase.BACKOFF,
            nextRetryAtElapsedMs = 45_000L,
        )
        assertEquals(ConnectionPresentation.ADAPTIVE_BACKOFF, backoff.labelAt(101))
        assertNull(backoff.adaptiveStatusSubtitle(10_000L))
        assertEquals(
            "Отсрочка · Нет доступного резерва (повтор: меньше минуты)",
            backoff.diagnosticDeferralNotice(10_000L),
        )
        assertEquals("около 2 мин", formatApproximateRetryWindow(135_000L, 10_000L))
        assertEquals("2 мин 5 с", formatAdaptiveRetryCountdown(135_000L, 10_000L))

        val portal = up.copy(adaptiveActive = true, adaptivePhase = AdaptivePhase.WAIT_LINK, adaptiveReason = AdaptiveReason.PORTAL)
        assertEquals(ConnectionPresentation.ADAPTIVE_PORTAL, portal.labelAt(101))
        assertEquals("Войдите в сеть Wi-Fi", portal.labelAt(101).title)

        // trafficHeld takes priority over RUNNING and tile must NOT show success (Tile.STATE_INACTIVE), while STOP stays allowed.
        val held = up.copy(
            health = ConnectionHealth.HEALTHY,
            adaptiveActive = true,
            adaptivePhase = AdaptivePhase.HELD,
            trafficHeld = true,
            socksPort = 0,
        )
        assertSharedPresentation(held, 101, ConnectionPresentation.ADAPTIVE_HELD, Tile.STATE_INACTIVE)
        assertEquals("Трафик заблокирован, ищем подключение", held.labelAt(101).title)
        assertTrue(held.state.canStopFromTile())

        // Live bridge with failed 204 must NOT show traffic blocked.
        val liveBridgeFailedProbe = up.copy(
            health = ConnectionHealth.PROBE_ERROR,
            socksPort = 10808,
            trafficHeld = false,
        )
        assertEquals(ConnectionPresentation.PROBE_ERROR, liveBridgeFailedProbe.labelAt(101))

        // Stopped VPN with stale trafficHeld must NOT show protection/blocked.
        val stopped = held.copy(state = VpnConnectionState.STOPPED)
        assertEquals(ConnectionPresentation.DISCONNECTED, stopped.labelAt(101))
    }

    private fun assertSharedPresentation(
        snapshot: VpnStatusSnapshot,
        now: Long,
        expected: ConnectionPresentation,
        tileState: Int,
    ) {
        val dashboard = snapshot.labelAt(now)
        val tile = snapshot.quickSettingsAt(now)
        assertEquals(expected, dashboard)
        assertEquals(dashboard.title, tile.subtitle)
        assertEquals(tileState, tile.state)
        assertNotEquals("В туннеле", dashboard.activeProfileCaption)
    }
}
