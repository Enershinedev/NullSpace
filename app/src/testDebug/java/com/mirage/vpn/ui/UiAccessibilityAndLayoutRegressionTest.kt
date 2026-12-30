package com.mirage.vpn.ui

import android.app.Application
import android.os.Looper
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AdaptiveReason
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.ConnectionHealth
import com.mirage.vpn.data.PingStatus
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.TrafficStatsSnapshot
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.parser.ShareLinkParsers
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-xhdpi", application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UiAccessibilityAndLayoutRegressionTest {

    private val views = mutableListOf<ViewRootForTest>()

    @Before
    fun setup() {
        views.clear()
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        ViewRootForTest.onViewCreatedCallback = { views.add(it) }
    }

    @After
    fun teardown() {
        ViewRootForTest.onViewCreatedCallback = null
    }

    private fun settle() {
        repeat(20) {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(24))
        }
    }

    private fun allNodes(): List<SemanticsNode> {
        fun walk(n: SemanticsNode): List<SemanticsNode> = listOf(n) + n.children.flatMap(::walk)
        return views.filter { it.view.isAttachedToWindow }.flatMap { walk(it.semanticsOwner.rootSemanticsNode) }
    }

    private fun allTexts(): List<String> = allNodes().flatMap { n ->
        n.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
    }

    @Test
    fun ui01_qrShareDialogInLandscape200KeepsCopyAndCloseActionsScrollableAndPresent() {
        RuntimeEnvironment.setQualifiers("w640dp-h320dp-xhdpi")
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent {
                val base = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 2.0f)) {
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
            }
            settle()
            val texts = allTexts()
            assertTrue("Copy button must stay present: $texts", "Копировать" in texts)
            assertTrue("Close button must stay present: $texts", "Закрыть" in texts)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun ui06_ui07_connectionPanelBackoffDeduplicatesTitleAndExposesOrbitAndLatencyStateDescriptions() {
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
            assertTrue(
                "BACKOFF countdown must still be shown: $texts",
                texts.any { it.startsWith("Повтор через ") },
            )
            val stateDescs = nodes.mapNotNull { it.config.getOrNull(SemanticsProperties.StateDescription) }
            assertTrue("OrbitPower must expose stateDescription: $stateDescs", "Нет доступного резерва" in stateDescs)
            assertTrue("Latency button must expose stateDescription: $stateDescs", "42 миллисекунд" in stateDescs)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @GraphicsMode(GraphicsMode.Mode.LEGACY)
    @Test
    fun ui06_settingsAccentPickerExposesRadioButtonSemantics() {
        val controller = Robolectric.buildActivity(com.mirage.vpn.MainActivity::class.java).setup()
        try {
            settle()
            fun clickByLabel(label: String) {
                val target = allNodes().first { n ->
                    (n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } ||
                        n.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == label }) &&
                        n.config.getOrNull(androidx.compose.ui.semantics.SemanticsActions.OnClick) != null
                }
                assertTrue(target.config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action?.invoke() == true)
                settle()
                views.filter { it.view.isAttachedToWindow }.forEach { it.measureAndLayoutForTest() }
            }
            clickByLabel("Настройки")
            clickByLabel("Оформление приложения")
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
