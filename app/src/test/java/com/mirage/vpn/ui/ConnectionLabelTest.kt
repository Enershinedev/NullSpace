package com.mirage.vpn.ui

import android.service.quicksettings.Tile
import com.mirage.vpn.core.ActiveProbe
import com.mirage.vpn.core.ProbeStage
import com.mirage.vpn.data.ConnectionHealth
import com.mirage.vpn.data.ConnectionPresentation
import com.mirage.vpn.data.Tone
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.data.labelAt
import com.mirage.vpn.vpn.canStopFromTile
import com.mirage.vpn.vpn.quickSettingsAt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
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
            assertSharedPresentation(blocked, 101, ConnectionPresentation.BLOCKED, Tile.STATE_ACTIVE)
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
