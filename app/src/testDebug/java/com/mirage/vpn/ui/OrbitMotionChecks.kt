package com.mirage.vpn.ui

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import com.mirage.vpn.data.*
import org.junit.Assert.*
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment

internal class OrbitMotionChecks(
    private val settle: () -> Unit,
    private val nodes: () -> List<SemanticsNode>,
    private val click: (String) -> Unit,
) {
    fun checkTransitions() {
        RuntimeEnvironment.setQualifiers("w320dp-h540dp-xhdpi")
        verify(1.8f, true)
        RuntimeEnvironment.setQualifiers("w420dp-h900dp-xhdpi")
        verify(1f, false)
    }

    private fun verify(scale: Float, amoled: Boolean) {
        RuntimeEnvironment.setFontScale(scale)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        var reduced by mutableStateOf(false)
        var status by mutableStateOf(VpnStatusSnapshot())
        val profile = VpnProfile("p", "Test", ProfileProtocol.VLESS, "example.org", 443, "", "{}")
        lateinit var clock: OrbitClock
        fun geometry(action: String) = nodes().single {
            action in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        }.let { it.positionInRoot to it.size }
        try {
            controller.get().setContent {
                NullSpaceTheme(0, amoled, reduced) {
                    clock = rememberOrbitClock(true, rememberUpdatedState(12f))
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        ConnectionPanel(status, 1000, profile, profile, TrafficStatsSnapshot(), "", false,
                            latency = null, toggle = {}, reconnect = {}, test = {}, add = {}, pickProfile = {},
                            groupNames = emptyMap(), ping = {}, testing = emptySet())
                        MotionPreference(reduced) { reduced = it }
                    }
                }
            }
            settle()
            val initial = geometry("Подключить")
            assertTrue(initial.second.width > 0)
            for (mode in listOf(false, true)) {
                if (mode) click("Уменьшить анимацию")
                assertEquals(mode, reduced)
                val before = clock.angle
                for ((state, label) in listOf(
                    VpnConnectionState.STARTING to "Отменить",
                    VpnConnectionState.RUNNING to "Отключить",
                    VpnConnectionState.STOPPING to "Отключение…",
                    VpnConnectionState.STOPPED to "Подключить",
                )) {
                    status = VpnStatusSnapshot(state, profile.id, connectedSinceMs = 1)
                    settle()
                    assertEquals(label, initial, geometry(label))
                }
                assertEquals(mode, before == clock.angle)
            }
            click("Уменьшить анимацию")
            assertFalse(reduced)
            repeat(3) {
                controller.pause()
                settle()
                val paused = clock.angle
                settle()
                assertEquals(paused, clock.angle, 0f)
                controller.resume()
                settle()
                val start = clock.angle
                settle()
                // 480 ms at 12 degrees/s. A duplicate frame loop would advance twice as far.
                assertEquals(5.76f, clock.angle - start, 1.2f)
            }
        } finally {
            controller.pause().stop().destroy()
            RuntimeEnvironment.setFontScale(1f)
        }
    }
}
