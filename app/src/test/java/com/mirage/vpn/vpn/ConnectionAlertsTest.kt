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
    }
}
