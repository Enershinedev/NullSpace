package com.mirage.vpn.ui

import com.mirage.vpn.data.ConnectionHealth
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnStatusSnapshot
import org.junit.Assert.assertEquals
import org.junit.Test

class ConnectionLabelTest {
    private val up = VpnStatusSnapshot(state = VpnConnectionState.RUNNING, socksPort = 1080, updatedAtMs = 100)

    @Test fun everyHealthHasATone() {
        for (health in ConnectionHealth.entries) {
            val label = up.copy(health = health).labelAt(101)
            val tone = when (health) {
                ConnectionHealth.LOCAL_ERROR, ConnectionHealth.PATH_UNAVAILABLE, ConnectionHealth.PROBE_ERROR,
                ConnectionHealth.OFFLINE, ConnectionHealth.EXHAUSTED, ConnectionHealth.SERVER_DOWN -> Tone.FAILURE
                ConnectionHealth.CHECKING, ConnectionHealth.SWITCHING, ConnectionHealth.RECONNECTING -> Tone.WAIT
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
}
