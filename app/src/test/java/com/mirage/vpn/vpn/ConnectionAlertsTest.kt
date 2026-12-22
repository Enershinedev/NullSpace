package com.mirage.vpn.vpn

import com.mirage.vpn.data.ConnectionHealth.*
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnStatusSnapshot
import org.junit.Assert.*
import org.junit.Test

class ConnectionAlertsTest {
    @Test fun switchQueuedWhileReadingLibraryExpiresOnNewSessionOrChangedDiagnosis() {
        val down = VpnStatusSnapshot(state = VpnConnectionState.RUNNING, health = PATH_UNAVAILABLE)
        fun canSwitch(state: VpnStatusSnapshot, active: String = "a") =
            state.acceptsAlertAction(ConnectionAlerts.SWITCH, "a", active)
        assertTrue(canSwitch(down))
        assertFalse(canSwitch(down, "b"))
        assertFalse(canSwitch(down.copy(state = VpnConnectionState.STOPPING)))
        for (next in listOf(CHECKING, RESTORED, RECONNECTING, PROBE_ERROR, OFFLINE, LOCAL_ERROR)) {
            assertFalse(canSwitch(down.copy(health = next)))
        }
        assertTrue(LOCAL_ERROR.allowsAlertAction(ConnectionAlerts.RECONNECT))
        assertFalse(OFFLINE.allowsAlertAction(ConnectionAlerts.RECONNECT))
        assertFalse(down.acceptsAlertAction(ConnectionAlerts.RECONNECT, null, null))

        // Held TUN allows RECONNECT with matching session id and rejects mismatched session id.
        val held = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            health = CHECKING,
            trafficHeld = true,
            socksPort = 0,
        )
        assertTrue(held.acceptsAlertAction(ConnectionAlerts.RECONNECT, "s1", "s1"))
        assertFalse(held.acceptsAlertAction(ConnectionAlerts.RECONNECT, "s1", "s2"))

        // Respects notification settings (no alerts when monitor or notify flags disabled).
        val baseSettings = com.mirage.vpn.data.AppSettings(
            monitorEnabled = true,
            notifyLoss = true,
            notifyRecovery = true,
        )
        assertTrue(shouldShowConnectionAlert(PATH_UNAVAILABLE, baseSettings))
        assertTrue(shouldShowConnectionAlert(RESTORED, baseSettings))
        assertFalse(shouldShowConnectionAlert(PATH_UNAVAILABLE, baseSettings.copy(notifyLoss = false)))
        assertFalse(shouldShowConnectionAlert(RESTORED, baseSettings.copy(notifyRecovery = false)))
        assertFalse(shouldShowConnectionAlert(PATH_UNAVAILABLE, baseSettings.copy(monitorEnabled = false)))
    }
}
