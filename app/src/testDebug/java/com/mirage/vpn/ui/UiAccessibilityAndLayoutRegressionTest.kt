package com.mirage.vpn.ui

import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AdaptiveReason
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.ConnectionHealth
import com.mirage.vpn.data.PingStatus
import com.mirage.vpn.data.TrafficStatsSnapshot
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.parser.ShareLinkParsers
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment

/**
 * Shared-clock UI accessibility and layout regressions (UI-01, UI-06, UI-07).
 * Executed inside SplitSettingsUiTest's API 35 NATIVE sandbox to avoid Compose
 * AndroidUiFrameClock collisions across separate API 36 test classes.
 */
internal class UiAccessibilityChecks(
    private val settle: () -> Unit,
    private val allNodes: () -> List<SemanticsNode>,
    private val click: (String) -> Unit,
) {
    private fun allTexts(): List<String> = allNodes().flatMap { n ->
        n.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
    }

    fun runAll() {
        ui01_qrShareDialogInLandscape200KeepsCopyAndCloseActionsVisible()
        ui06_ui07_connectionPanelBackoffDeduplicatesTitleAndExposesStateDescriptions()
        ui06_settingsAccentPickerExposesRadioButtonSemantics()
    }

    private fun ui01_qrShareDialogInLandscape200KeepsCopyAndCloseActionsVisible() {
        RuntimeEnvironment.setQualifiers("w640dp-h320dp-xhdpi")
        RuntimeEnvironment.setFontScale(2.0f)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent {
                NullSpaceTheme(accent = 0, amoled = false, reduceMotion = true) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        QrShareDialog(
                            title = "Очень длинное название подписки для проверки landscape",
                            payload = "vless://11111111-2222-3333-4444-555555555555@198.51.100.1:443?security=tls#Test",
                            onCopied = {},
                            onDismiss = {},
                        )
                    }
                }
            }
            settle()
            val nodes = allNodes()
            val copyNode = nodes.first { n -> n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Копировать" } }
            val closeNode = nodes.first { n -> n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Закрыть" } }
            assertFalse("Copy button must have non-empty bounds", copyNode.boundsInRoot.isEmpty)
            assertFalse("Close button must have non-empty bounds", closeNode.boundsInRoot.isEmpty)
            val heightPx = controller.get().resources.displayMetrics.heightPixels.toFloat()
            assertTrue(
                "Copy button must remain inside landscape viewport (bottom=${copyNode.boundsInWindow.bottom}, h=$heightPx)",
                copyNode.boundsInWindow.bottom <= heightPx + 2f,
            )
            assertTrue(
                "Close button must remain inside landscape viewport (bottom=${closeNode.boundsInWindow.bottom}, h=$heightPx)",
                closeNode.boundsInWindow.bottom <= heightPx + 2f,
            )
        } finally {
            controller.pause().stop().destroy()
            RuntimeEnvironment.setFontScale(1f)
        }
    }

    private fun ui06_ui07_connectionPanelBackoffDeduplicatesTitleAndExposesStateDescriptions() {
        RuntimeEnvironment.setQualifiers("w360dp-h800dp-xhdpi")
        RuntimeEnvironment.setFontScale(1f)
        val now = System.currentTimeMillis()
        val profile = ShareLinkParsers.parseUri(
            "vless://11111111-2222-3333-4444-555555555555@198.51.100.1:443?security=reality&pbk=abc#Node-A",
            0,
        )!!.copy(id = "p1", subscriptionId = "sub1", latencyMs = 42L, pingStatus = PingStatus.REACHABLE)
        val backoff = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            profileId = "p1",
            profileName = "Node-A",
            engineName = "Xray-core",
            socksPort = 10808,
            health = ConnectionHealth.SERVER_DOWN,
            adaptiveActive = true,
            adaptivePhase = AdaptivePhase.BACKOFF,
            adaptiveReason = AdaptiveReason.NONE,
            nextRetryAtElapsedMs = SystemClock.elapsedRealtime() + 45_000L,
            updatedAtMs = now,
        )

        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent {
                NullSpaceTheme(accent = 0, amoled = false, reduceMotion = true) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        Column {
                            ConnectionPanel(
                                vpnState = backoff,
                                sessionNowMs = now,
                                selected = profile,
                                active = profile,
                                traffic = TrafficStatsSnapshot(),
                                dns = "1.1.1.1",
                                needsReconnect = false,
                                latency = null,
                                toggle = {},
                                reconnect = {},
                                test = {},
                                add = {},
                                pickProfile = {},
                                groupNames = mapOf("sub1" to "Sub"),
                                ping = {},
                                testing = emptySet(),
                            )
                        }
                    }
                }
            }
            settle()
            val nodes = allNodes()
            val texts = allTexts()
            assertFalse(
                "BACKOFF subtitle must not repeat title prefix 'Нет доступного резерва.': $texts",
                texts.any { it.startsWith("Нет доступного резерва. Повтор") },
            )
            assertFalse(
                "BACKOFF must not show per-second countdown outside details: $texts",
                texts.any { it.startsWith("Повтор через ") },
            )
            assertTrue(
                "BACKOFF helper text must remain visible: $texts",
                "Поиск резерва продолжится автоматически" in texts,
            )
            val stateDescs = nodes.mapNotNull { it.config.getOrNull(SemanticsProperties.StateDescription) }
            assertTrue("OrbitPower must expose stateDescription: $stateDescs", "Нет доступного резерва" in stateDescs)
            assertTrue("Latency button must expose stateDescription: $stateDescs", "42 миллисекунд" in stateDescs)
            click("Детали подключения")
            settle()
            val detailTexts = allTexts()
            assertTrue(
                "Connection details must show approximate deferral window without seconds: $detailTexts",
                detailTexts.any { it.contains("Отсрочка · Нет доступного резерва (повтор: около 1 мин)") },
            )
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun ui06_settingsAccentPickerExposesRadioButtonSemantics() {
        RuntimeEnvironment.setQualifiers("w400dp-h900dp-xhdpi")
        RuntimeEnvironment.setFontScale(1f)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent {
                NullSpaceTheme(accent = 1, amoled = false, reduceMotion = true) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        SettingsScreen(
                            accent = 1,
                            amoled = false,
                            onAppearance = { _, _ -> },
                            onLogs = {},
                            settings = AppSettings(),
                            onUpdateSettings = {},
                        )
                    }
                }
            }
            settle()
            click("Оформление приложения")
            settle()
            val radios = allNodes().filter { it.config.getOrNull(SemanticsProperties.Role) == Role.RadioButton }
            assertTrue("Accent picker must expose 4 RadioButton roles (found ${radios.size}, texts=${allTexts()})", radios.size >= 4)
            assertTrue(
                "Selected accent radio must report Selected=true",
                radios.any { it.config.getOrNull(SemanticsProperties.Selected) == true },
            )
            assertTrue("Appearance sheet must expose 'Чёрный фон'", "Чёрный фон" in allTexts())
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
