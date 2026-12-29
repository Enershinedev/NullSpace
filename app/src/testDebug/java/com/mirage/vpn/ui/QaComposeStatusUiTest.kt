package com.mirage.vpn.ui

import android.app.Application
import android.content.BroadcastReceiver
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.view.drawToBitmap
import com.mirage.vpn.MainActivity
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AdaptiveReason
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.BackupPayload
import com.mirage.vpn.data.BackupRestorePreview
import com.mirage.vpn.data.ConnectionHealth
import com.mirage.vpn.data.LIVE_STATE_FRESH_MS
import com.mirage.vpn.data.NullSpaceStorage
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnIpc
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.parser.SubscriptionParser
import org.junit.After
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
@Config(sdk = [36], qualifiers = "w400dp-h900dp-xhdpi", application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class QaComposeStatusUiTest {

    private val views = mutableListOf<ViewRootForTest>()

    @Before
    fun setup() {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        ViewRootForTest.onViewCreatedCallback = { views.add(it) }
    }

    @After
    fun teardown() {
        ViewRootForTest.onViewCreatedCallback = null
    }

    private fun settle() {
        repeat(18) {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(24))
        }
    }

    private fun tree(n: SemanticsNode): List<SemanticsNode> = listOf(n) + n.children.flatMap { tree(it) }
    private fun allLabels(): List<String> = views
        .filter { it.view.isAttachedToWindow }
        .flatMap { tree(it.semanticsOwner.rootSemanticsNode) }
        .flatMap { n ->
            n.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
                n.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        }

    private fun requireLabel(expected: String) {
        val current = allLabels()
        assertTrue("Missing '$expected' in UI labels: $current", expected in current)
    }

    private fun requireAbsent(unexpected: String) {
        val current = allLabels()
        assertTrue("Unexpected '$unexpected' present in UI labels: $current", unexpected !in current)
    }

    private fun node(label: String) = views.filter { it.view.isAttachedToWindow }
        .flatMap { tree(it.semanticsOwner.rootSemanticsNode) }
        .first { n ->
            n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } ||
                n.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == label }
        }

    private fun click(label: String) {
        requireLabel(label)
        assertTrue(node(label).config[SemanticsActions.OnClick].action?.invoke() == true)
        settle()
        // Flush pending lazy-list layout before inspecting the semantics bounds.
        views.filter { it.view.isAttachedToWindow }.forEach { it.measureAndLayoutForTest() }
    }

    // Disk reads use Dispatchers.IO, which does not advance with the simulated frame clock.
    private fun awaitProfile(name: String) {
        repeat(100) {
            settle()
            if (name in allLabels()) return
            Thread.sleep(10)
        }
        requireLabel(name)
    }

    @Test
    @Config(qualifiers = "w320dp-h540dp-xhdpi")
    fun narrowProgressKeepsCancelVisibleAboveListAtLargeFontScale() {
        val ctrl = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            var cancelled = false
            val compact = mutableStateOf(false)
            ctrl.get().setContent {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.8f)) {
                    Column(if (compact.value) Modifier.height(220.dp) else Modifier) {
                        PingProgressCard(
                            progress = PingProgressSnapshot(
                                phase = PingUiPhase.RUNNING, totalCount = 500, completedCount = 115,
                                reachableCount = 90, unreachableCount = 10, inconclusiveCount = 15,
                                percent = 23, scopeLabel = "Очень длинное название подписки", etaSeconds = 120,
                            ),
                            onCancel = { cancelled = true }, onRetryInconclusive = {}, onDismiss = {},
                        )
                        Text("Начало списка")
                    }
                }
            }
            settle()
            val cancel = node("Остановить проверку").boundsInRoot
            val list = node("Начало списка").boundsInRoot
            assertTrue(cancel.width > 0 && cancel.height > 0 && list.height > 0)
            assertTrue(cancel.bottom <= list.top)
            // Insets and the keyboard can leave much less room than the screen height.
            compact.value = true
            settle()
            val compactList = node("Начало списка").boundsInRoot
            val compactCancel = node("Остановить проверку").boundsInRoot
            assertTrue("List must still be visible in a short viewport", compactList.height > 0)
            assertTrue(compactCancel.height > 0 && compactCancel.bottom <= compactList.top)
            click("Остановить проверку")
            assertTrue(cancelled)
        } finally {
            ctrl.pause().stop().destroy()
        }
    }

    // Use a separate graphics sandbox so each Activity gets a fresh Compose frame clock.
    @GraphicsMode(GraphicsMode.Mode.LEGACY)
    @Test
    fun subscriptionsExpandSortAndSettingsSwitch() {
        val app = RuntimeEnvironment.getApplication()
        val group = SubscriptionGroup("north", "Север", url = "https://north.invalid/private",
            totalBytes = 50L shl 30, downloadBytes = 18L shl 30, uploadBytes = 2L shl 30,
            expireEpochSec = 1924992000, lastUpdatedMs = 1798358400000L, updateIntervalHours = 6)
        val cities = listOf("Хельсинки", "Стокгольм", "Осло") + (4..10).map { "Профиль $it" }
        val profiles = cities.mapIndexed { i, city ->
            com.mirage.vpn.data.VpnProfile("p$i", city, com.mirage.vpn.data.ProfileProtocol.VLESS,
                "example.invalid", 443, "", "{}", 28L + i * 7L, subscriptionId = group.id, isFavorite = i == 2)
        }
        NullSpaceStorage.saveSettings(app, AppSettings(selectedProfileId = "p0"))
        NullSpaceStorage.saveSubscriptions(app, listOf(group))
        NullSpaceStorage.saveProfiles(app, profiles)
        val ctrl = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            awaitProfile("Хельсинки")
            requireAbsent("Библиотека")
            requireLabel("Подписки")
            requireLabel("Подключить")
            assertTrue(node("Подписки").config.getOrNull(SemanticsProperties.Role) != Role.Tab)
            val scroll = views.filter { it.view.isAttachedToWindow }
                .flatMap { tree(it.semanticsOwner.rootSemanticsNode) }
                .firstNotNullOf { it.config.getOrNull(SemanticsActions.ScrollToIndex)?.action }
            assertTrue(scroll(2))
            settle()
            views.filter { it.view.isAttachedToWindow }.forEach { it.measureAndLayoutForTest() }
            requireAbsent("Избранные профили")
            assertTrue(node("Осло").boundsInRoot.top < node("Хельсинки").boundsInRoot.top)
            org.junit.Assert.assertEquals(1, allLabels().count { it == "Осло" })
            requireLabel("20 ГБ из 50 ГБ")
            requireLabel("Пинг")
            requireLabel("Обновить")
            val collapsedTop = node("Сортировка").boundsInRoot.top
            click("Подробнее")
            requireLabel("30 ГБ")
            requireLabel("6 ч")
            assertTrue(node("Сортировка").boundsInRoot.top > collapsedTop)
            assertTrue(allLabels().none { group.url in it })
            assertTrue(node("Хельсинки").boundsInRoot.top >= node("Сортировка").boundsInRoot.bottom)
            click("Скрыть")
            requireAbsent("Остаток")
            org.junit.Assert.assertEquals(collapsedTop, node("Сортировка").boundsInRoot.top, 1f)
            assertTrue(node("Хельсинки").boundsInRoot.top >= node("Сортировка").boundsInRoot.bottom)
            click("Сортировка")
            requireLabel("По пингу")
            click("По названию")
            click("Главная")
            requireLabel("Подключить")
            click("Найти профиль")
            requireLabel("Закрыть поиск")
            ctrl.get().onBackPressedDispatcher.onBackPressed()
            settle()
            requireLabel("Найти профиль")
            requireAbsent("Закрыть поиск")
            click("Настройки")
            click("Проверка соединения")
            val beforeSettings = NullSpaceStorage.readSettings(app)
            val label = "Реже при стабильной связи"
            fun radioNode() = views.filter { it.view.isAttachedToWindow }
                .flatMap { tree(it.semanticsOwner.rootSemanticsNode) }
                .first {
                    it.config.getOrNull(SemanticsProperties.Role) == Role.RadioButton &&
                        it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { t -> t.text == label }
                }
            assertTrue(radioNode().config[SemanticsProperties.Selected] == false)
            click(label)
            assertTrue(radioNode().config[SemanticsProperties.Selected] == true)
            click("Закрыть")
            click("Проверка соединения")
            assertTrue(radioNode().config[SemanticsProperties.Selected] == true)
            repeat(50) {
                if (NullSpaceStorage.readSettings(app).adaptiveMonitoring) return@repeat
                settle()
                Thread.sleep(10)
            }
            val afterSettings = NullSpaceStorage.readSettings(app)
            assertTrue(afterSettings.monitorEnabled)
            assertTrue(afterSettings.adaptiveMonitoring)
            org.junit.Assert.assertEquals(
                beforeSettings.copy(monitorEnabled = true, adaptiveMonitoring = true),
                afterSettings,
            )
        } finally {
            ctrl.pause().stop().destroy()
        }
        // Keep interactive checks in the same Robolectric sandbox with a live Compose frame clock.
        RuntimeEnvironment.setQualifiers("w320dp-h540dp-xhdpi")
        val narrow = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            checkLogFilters(narrow.get())
            checkQrFailure(narrow.get())
        } finally {
            narrow.pause().stop().destroy()
        }
    }

    @Test
    fun p0_composeUiTimelineAcrossTwoFreshnessWindowsBackgroundRotationHeldAndDroppedSync() {
        val app = RuntimeEnvironment.getApplication()
        val profile = SubscriptionParser.parse(
            "vless://11111111-1111-1111-1111-111111111111@203.0.113.10:443?security=tls#QaNode",
        ).single().copy(id = "qa1", subscriptionId = "g1")
        NullSpaceStorage.saveSettings(app, AppSettings(selectedProfileId = "qa1", adaptiveRecovery = true))
        NullSpaceStorage.saveSubscriptions(app, listOf(SubscriptionGroup("g1", "QA")))
        NullSpaceStorage.saveProfiles(app, listOf(profile))

        var snap = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            profileId = "qa1",
            profileName = "QaNode",
            socksPort = 10808,
            servicePid = 77,
            operationId = 2L,
            commandId = 1L,
            connectedSinceMs = System.currentTimeMillis(),
            health = ConnectionHealth.CHECKING,
            adaptiveActive = true,
            adaptivePhase = AdaptivePhase.WAIT_LINK,
            adaptiveReason = AdaptiveReason.ROUTE_UNKNOWN,
        )
        var dropStateSyncReplies = false
        var syncRequestCount = 0

        fun publishCurrent() {
            snap = snap.copy(updatedAtMs = maxOf(System.currentTimeMillis(), snap.updatedAtMs + 1L))
            VpnIpc.notifyStateChanged(app, snap)
        }

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                syncRequestCount++
                if (!dropStateSyncReplies) {
                    publishCurrent()
                }
            }
        }
        VpnIpc.registerInternalReceiver(app, receiver, VpnIpc.ACTION_REQUEST_STATE)
        val ctrl = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            settle()
            publishCurrent()
            settle()

            // 1. Before 204: CHECKING, NOT green, button active ("Отключить").
            requireLabel("Проверка соединения")
            requireLabel("Отключить")
            requireAbsent("В туннеле")

            // 2. First valid 204 while still in WAIT_LINK / ROUTE_UNKNOWN:
            //    Green "VPN подключён" + "В туннеле", AND subtitle still exposes waiting adaptive route!
            snap = snap.copy(health = ConnectionHealth.HEALTHY)
            publishCurrent()
            settle()
            requireLabel("VPN подключён")
            requireLabel("В туннеле")
            awaitProfile("VLESS\u00a0· TCP\u00a0· TLS")
            requireLabel("Поиск резерва ждёт подтверждения маршрута")

            // 3. Route resolves to WATCH -> subtitle clears, stays green across 2+ 15 s freshness windows (32 s wall-clock).
            snap = snap.copy(adaptivePhase = AdaptivePhase.WATCH, adaptiveReason = AdaptiveReason.NONE)
            publishCurrent()
            settle()
            val pollsBefore = syncRequestCount
            repeat(6) {
                Thread.sleep(5_400L)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
                settle()
                requireLabel("VPN подключён")
                requireLabel("В туннеле")
            }
            assertTrue(
                "Expected >= 2 live polls across 32 s (>2 freshness windows), got ${syncRequestCount - pollsBefore}",
                syncRequestCount - pollsBefore >= 2,
            )

            // 4. Background -> Foreground resume preserves green and triggers live state sync.
            val beforeResume = syncRequestCount
            ctrl.pause().stop()
            ctrl.restart().start().resume().visible()
            settle()
            assertTrue(syncRequestCount > beforeResume)
            requireLabel("VPN подключён")
            requireLabel("В туннеле")

            // 5. Activity recreation + rotation preserves state.
            val original = ctrl.get()
            val beforeRotate = syncRequestCount
            ctrl.configurationChange(
                Configuration(original.resources.configuration).apply {
                    orientation = Configuration.ORIENTATION_LANDSCAPE
                    screenWidthDp = 900
                    screenHeightDp = 400
                },
            )
            assertTrue(original !== ctrl.get())
            ctrl.visible()
            settle()
            assertTrue(syncRequestCount > beforeRotate)
            requireLabel("VPN подключён")
            requireLabel("Отключить")

            // 6. QA-05 observation in live MainActivity UI:
            //    If ACTION_REQUEST_STATE replies are dropped (as on stateMutex.tryLock()==false) for >15 s,
            //    even a steady HEALTHY tunnel falls back to yellow "Проверка соединения"!
            dropStateSyncReplies = true
            repeat(3) {
                Thread.sleep(5_500L)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
                settle()
            }
            requireLabel("Проверка соединения")
            requireAbsent("VPN подключён")

            // Restore replies -> recovers back to green.
            dropStateSyncReplies = false
            publishCurrent()
            settle()
            requireLabel("VPN подключён")

            // 7. HELD state blocks traffic and never renders green.
            snap = snap.copy(
                health = ConnectionHealth.PATH_UNAVAILABLE,
                adaptivePhase = AdaptivePhase.HELD,
                trafficHeld = true,
                socksPort = 0,
            )
            publishCurrent()
            settle()
            requireLabel("Трафик заблокирован, ищем подключение")
            requireAbsent("VPN подключён")
            requireAbsent("В туннеле")
        } finally {
            ctrl.pause().stop().destroy()
            app.unregisterReceiver(receiver)
        }
    }

    private fun checkLogFilters(activity: ComponentActivity) {
        activity.setContent {
            NullSpaceTheme(reduceMotion = true) {
                LogsScreen(listOf("[12:00] [INFO ] Проверка"), {}, {}, {}, {})
            }
        }
        settle()
        requireLabel("Сохранить журнал в TXT")
        click("Все события")
        click("Только ошибки")
        requireLabel("Нет записей по этому фильтру")
        click("Показать все")
        requireLabel("Проверка")
    }

    @Test
    @Config(sdk = [35], qualifiers = "w320dp-h540dp-mdpi")
    fun emptyBackupWarningCanBeReadBeforeReplacingProfiles() {
        RuntimeEnvironment.setFontScale(2f)
        val ctrl = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val preview = BackupRestorePreview(BackupPayload(AppSettings(), emptyList(), emptyList(), 1L))
            ctrl.get().setContent {
                NullSpaceTheme(reduceMotion = true) { BackupRestoreDialog(preview, 5000, 10, {}, {}) }
            }
            settle()
            val warning = requireNotNull(preview.warningText())
            val dialog = views.last { it.view.isAttachedToWindow }
            val root = dialog.view.rootView
            // Flush the dialog layer before reading clipped bounds in Robolectric.
            root.drawToBitmap().recycle()
            val scroll = tree(dialog.semanticsOwner.rootSemanticsNode)
                .first { it.config.contains(SemanticsActions.ScrollBy) }
            val range = scroll.config[SemanticsProperties.VerticalScrollAxisRange]
            assertTrue(range.maxValue() > 0f)
            assertTrue(scroll.config[SemanticsActions.ScrollBy].action?.invoke(0f, 5000f) == true)
            repeat(3) { settle() }
            root.drawToBitmap().recycle()
            assertTrue("Scroll ${range.value()}/${range.maxValue()}", range.value() == range.maxValue())
            assertTrue("Warning is clipped", node(warning).boundsInRoot.height > 0f)
            requireLabel(preview.confirmButtonLabel())
        } finally {
            ctrl.pause().stop().destroy()
            RuntimeEnvironment.setFontScale(1f)
        }
    }

    @Test
    fun copyProfileMarksTheClipSensitive() {
        val ctrl = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val payload = "hy2://demo@example.invalid:443"
            val open = mutableStateOf(true)
            ctrl.get().setContent {
                NullSpaceTheme(reduceMotion = true) {
                    if (open.value) QrShareDialog("Профиль", payload, {}, { open.value = false })
                }
            }
            settle()
            click("Копировать")
            val clip = requireNotNull(ctrl.get().getSystemService(ClipboardManager::class.java).primaryClip)
            assertTrue(clip.getItemAt(0).text.toString() == payload)
            assertTrue(clip.description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)
        } finally {
            ctrl.pause().stop().destroy()
        }
    }

    private fun checkQrFailure(activity: ComponentActivity) {
        var dismissed = false
        activity.setContent {
            NullSpaceTheme(reduceMotion = true) {
                QrShareDialog("Профиль", "я".repeat(2000), {}, { dismissed = true })
            }
        }
        settle()
        val error = "Не удалось создать QR-код"
        val deadline = System.nanoTime() + 5_000_000_000L
        while (error !in allLabels() && System.nanoTime() < deadline) {
            Thread.sleep(10)
            settle()
        }
        requireLabel(error)
        requireAbsent("Генерация QR-кода…")
        requireLabel("Копировать")
        click("Закрыть")
        assertTrue(dismissed)
    }
}
