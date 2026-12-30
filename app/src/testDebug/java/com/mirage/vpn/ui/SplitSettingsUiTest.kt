package com.mirage.vpn.ui

import android.app.Application
import android.content.res.Configuration
import android.os.Bundle
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import androidx.core.view.drawToBitmap
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.BackupPayload
import com.mirage.vpn.data.BackupRestorePreview
import com.mirage.vpn.data.SplitTunnelMode
import org.junit.After
import org.junit.Assert.assertEquals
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

class SplitSettingsHostActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            NullSpaceTheme(accent = 0, amoled = false) {
                SettingsScreen(
                    accent = 0,
                    amoled = false,
                    onAppearance = { _, _ -> },
                    onLogs = {},
                    settings = currentSettings,
                    onUpdateSettings = { updated ->
                        saveCalls.add(updated)
                        if (!failNextWrite) {
                            currentSettings = updated
                        }
                    },
                    splitAppCatalogLoader = currentLoader,
                    filterDispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
                )
            }
        }
    }

    companion object {
        var currentSettings by mutableStateOf(AppSettings())
        var saveCalls: MutableList<AppSettings> = mutableListOf()
        var failNextWrite: Boolean = false
        var currentLoader: SplitAppCatalogLoader by mutableStateOf(FakeSplitCatalogLoader())

        fun reset(
            settings: AppSettings,
            loader: SplitAppCatalogLoader = FakeSplitCatalogLoader(),
        ) {
            currentSettings = settings
            saveCalls = mutableListOf()
            failNextWrite = false
            currentLoader = loader
        }
    }
}

class FakeSplitCatalogLoader(
    private val selfPackage: String = "com.mirage.vpn",
    private val ownUid: Int = 10000,
    private val launcherApps: List<SplitAppEntry> = defaultApps,
    private val nonLauncherApps: Map<String, SplitAppEntry> = emptyMap(),
) : SplitAppCatalogLoader {

    override suspend fun hasAvailableExternalUid(packages: Set<String>): Boolean {
        val all = (launcherApps + nonLauncherApps.values).associateBy { it.packageName }
        return packages.any { pkg ->
            val trimmed = pkg.trim()
            val entry = all[trimmed]
            entry != null && !SplitSelection.isOwnPackage(trimmed, entry.uid, selfPackage, ownUid)
        }
    }

    override suspend fun loadCatalog(initialSelected: Set<String>): SplitAppCatalog =
        SplitSelection.buildCatalog(
            selfPackage = selfPackage,
            ownUid = ownUid,
            launcherApps = launcherApps,
            initialSelected = initialSelected,
            resolvePackage = { nonLauncherApps[it] },
        )

    companion object {
        val alpha = SplitAppEntry("com.example.alpha", "Alpha", uid = 10001, hasLauncher = true)
        val beta = SplitAppEntry("com.example.beta", "Beta", uid = 10002, hasLauncher = true)
        val sharedOne = SplitAppEntry("com.shared.one", "Shared One", uid = 10050, hasLauncher = true)
        val sharedTwo = SplitAppEntry("com.shared.two", "Shared Two", uid = 10050, hasLauncher = true)
        val noLauncher = SplitAppEntry("com.bg.daemon", "Bg Daemon", uid = 10060, hasLauncher = false)
        val selfApp = SplitAppEntry("com.mirage.vpn", "NullSpace", uid = 10000, hasLauncher = true)

        val defaultApps = listOf(alpha, beta, sharedOne, sharedTwo, selfApp)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h900dp-xhdpi", application = Application::class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class SplitSettingsUiTest {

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
        repeat(20) {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(24))
            views.filter { it.view.isAttachedToWindow }.forEach { it.measureAndLayoutForTest() }
        }
    }

    private fun allNodes(): List<SemanticsNode> {
        fun walk(n: SemanticsNode): List<SemanticsNode> = listOf(n) + n.children.flatMap { walk(it) }
        return views
            .filter { it.view.isAttachedToWindow }
            .flatMap { walk(it.semanticsOwner.rootSemanticsNode) }
    }

    private fun allTexts(): List<String> = allNodes().flatMap { n ->
        n.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
            n.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
    }

    private fun findClickable(text: String): SemanticsNode {
        val matches = allNodes().filter { n ->
            n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text } ||
                n.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == text }
        }
        check(matches.isNotEmpty()) { "Missing '$text' in UI texts (views=${views.size}): ${allTexts()}" }
        return matches.firstOrNull { it.config.getOrNull(SemanticsActions.OnClick) != null }
            ?: matches.first()
    }

    private fun click(text: String) {
        val target = findClickable(text)
        assertTrue(
            "Node '$text' is disabled",
            target.config.getOrNull(SemanticsProperties.Disabled) == null,
        )
        assertTrue(target.config[SemanticsActions.OnClick].action?.invoke() == true)
        settle()
    }

    private fun clickSplitSwitch() {
        val toggle = allNodes().first {
            it.config.getOrNull(SemanticsProperties.Role) == Role.Switch &&
                it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { t -> t.text == "Применять выбранный список" }
        }
        assertTrue(toggle.config[SemanticsActions.OnClick].action?.invoke() == true)
        settle()
    }

    private fun setQuery(query: String) {
        val field = allNodes().first { it.config.getOrNull(SemanticsActions.SetText) != null }
        assertTrue(field.config[SemanticsActions.SetText].action?.invoke(AnnotatedString(query)) == true)
        settle()
    }

    private fun isButtonDisabled(label: String): Boolean =
        findClickable(label).config.getOrNull(SemanticsProperties.Disabled) != null

    private fun saveChecksLivePackagesAndIgnoresCancelledOrRestoredSelection() {
        var present = true
        var gate = kotlinx.coroutines.CompletableDeferred<Boolean>()
        var checks = 0
        val loader = object : SplitAppCatalogLoader {
            override suspend fun hasAvailableExternalUid(packages: Set<String>): Boolean {
                checks++
                return gate.await()
            }

            override suspend fun loadCatalog(initialSelected: Set<String>): SplitAppCatalog =
                FakeSplitCatalogLoader(launcherApps = if (present) FakeSplitCatalogLoader.defaultApps else emptyList())
                    .loadCatalog(initialSelected)
        }
        val original = AppSettings(splitTunnelEnabled = true)
        SplitSettingsHostActivity.reset(original, loader)
        val ctrl = Robolectric.buildActivity(SplitSettingsHostActivity::class.java).setup()
        try {
            settle()
            click("Раздельное туннелирование")
            click("Только выбранные приложения")
            setQuery("does.not.exist")
            assertTrue(allTexts().toString(), "Ничего не найдено" in allTexts())
            setQuery("")
            click("Alpha")
            click("Сохранить")
            assertTrue(isButtonDisabled("Сохранить"))
            click("Отмена")
            gate.complete(true)
            settle()
            assertTrue(SplitSettingsHostActivity.saveCalls.isEmpty())
            gate = kotlinx.coroutines.CompletableDeferred()
            click("Только выбранные приложения")
            click("Alpha")
            click("Сохранить")
            present = false
            gate.complete(false)
            settle()
            assertTrue(isButtonDisabled("Сохранить"))
            assertTrue("Выбрано · 0. Недоступно · 1." in allTexts())
            assertTrue(SplitSettingsHostActivity.saveCalls.isEmpty())
            click("Отмена")
            present = true
            gate = kotlinx.coroutines.CompletableDeferred()
            click("Только выбранные приложения")
            click("Alpha")
            click("Сохранить")
            gate.completeExceptionally(SecurityException("PackageManager failure"))
            settle()
            assertTrue("Не удалось загрузить приложения." in allTexts())
            assertTrue(SplitSettingsHostActivity.saveCalls.isEmpty())
            click("Повторить")
            assertFalse(isButtonDisabled("Сохранить"))
            gate = kotlinx.coroutines.CompletableDeferred()
            click("Снять все отметки")
            click("Beta")
            click("Сохранить")
            SplitSettingsHostActivity.currentSettings = original.copy(adaptiveResetGeneration = 9L)
            settle()
            gate.complete(true)
            settle()
            assertEquals(4, checks)
            assertTrue(SplitSettingsHostActivity.saveCalls.isEmpty())
        } finally {
            ctrl.pause().stop().destroy()
        }
    }

    private fun customDnsAndExactMtuDoNotWriteOnOpen() {
        SplitSettingsHostActivity.reset(AppSettings(mtu = 1247, dnsServer = "9.9.9.9", dnsCustomSet = true))
        val ctrl = Robolectric.buildActivity(SplitSettingsHostActivity::class.java).setup()
        try {
            settle()
            click("DNS и параметры сети")
            assertFalse(allTexts().any { it.contains("Основные —") || it.contains("До переподключения") })
            assertTrue(allTexts().toString(), "Сохранено — 9.9.9.9." in allTexts())
            click("Hysteria 2, IPv6 и MTU")
            assertTrue("MTU туннеля · 1247 байт" in allTexts())
            assertFalse(allNodes().any { it.config.getOrNull(SemanticsActions.SetProgress) != null })
            click("Задать MTU вручную")
            assertTrue(allNodes().any { it.config.getOrNull(SemanticsActions.SetProgress) != null })
            val original = SplitSettingsHostActivity.currentSettings
            SplitSettingsHostActivity.currentSettings = original.copy(ipv6Enabled = true)
            settle()
            assertTrue("MTU туннеля · 1280 байт" in allTexts())
            assertFalse("1220" in allTexts())
            assertTrue(allNodes().any {
                it.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo)?.range == 1280f..1500f
            })
            SplitSettingsHostActivity.currentSettings = original
            settle()
            assertTrue("MTU туннеля · 1247 байт" in allTexts())
            assertTrue(SplitSettingsHostActivity.saveCalls.isEmpty())
        } finally {
            ctrl.pause().stop().destroy()
        }
    }

    private fun backupActionsUseSeparateRowsAndDoNotWriteOnOpen() {
        SplitSettingsHostActivity.reset(AppSettings(autoUpdateEnabled = false))
        val ctrl = Robolectric.buildActivity(SplitSettingsHostActivity::class.java).setup()
        try {
            settle()
            click("Подписки и резервная копия")
            click("Резервная копия")
            val create = findClickable("Создать резервную копию").boundsInRoot
            val restore = findClickable("Восстановить из копии").boundsInRoot
            assertFalse(create.isEmpty || restore.isEmpty)
            assertTrue(create.bottom <= restore.top)
            assertTrue(SplitSettingsHostActivity.saveCalls.isEmpty())
        } finally {
            ctrl.pause().stop().destroy()
        }
    }

    private fun emptyBackupWarningCanBeReadBeforeReplacingProfiles() {
        RuntimeEnvironment.setQualifiers("w320dp-h540dp-mdpi")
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
            val scroll = allNodes()
                .first { it.config.contains(SemanticsActions.ScrollBy) }
            val range = scroll.config[SemanticsProperties.VerticalScrollAxisRange]
            assertTrue(range.maxValue() > 0f)
            assertTrue(scroll.config[SemanticsActions.ScrollBy].action?.invoke(0f, 5000f) == true)
            repeat(3) { settle() }
            root.drawToBitmap().recycle()
            assertTrue("Scroll ${range.value()}/${range.maxValue()}", range.value() == range.maxValue())
            val message = allNodes().first { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == warning }
            }
            assertFalse("Warning is clipped", message.boundsInRoot.isEmpty)
            assertFalse(findClickable(preview.confirmButtonLabel()).boundsInRoot.isEmpty)
        } finally {
            ctrl.pause().stop().destroy()
            RuntimeEnvironment.setFontScale(1f)
        }
    }

    private fun verifyPickerBounds(scale: Float) {
        RuntimeEnvironment.setFontScale(scale)
        SplitSettingsHostActivity.reset(AppSettings(splitTunnelEnabled = true))
        val ctrl = Robolectric.buildActivity(SplitSettingsHostActivity::class.java).setup()
        try {
            settle()
            click("Раздельное туннелирование")
            click("Только выбранные приложения")
            click("Alpha")
            listOf("Системные приложения", "Снять все отметки", "Alpha", "Beta", "Отмена", "Сохранить").forEach {
                val node = findClickable(it)
                assertTrue("$it has no visible bounds at $scale", !node.boundsInRoot.isEmpty)
                assertTrue("$it is too narrow", node.boundsInRoot.width >= 80f)
            }
            click("Beta")
            click("Alpha")
            click("Сохранить")
            assertEquals(setOf(FakeSplitCatalogLoader.beta.packageName), SplitSettingsHostActivity.saveCalls.single().allowedApps)
        } finally {
            ctrl.pause().stop().destroy()
            RuntimeEnvironment.setFontScale(1f)
        }
    }

    private fun verifyLargeCatalogScroll() {
        val apps = List(1000) {
            SplitAppEntry("example.app$it", "App ${it.toString().padStart(4, '0')}", uid = 11000 + it)
        }
        SplitSettingsHostActivity.reset(AppSettings(splitTunnelEnabled = true), FakeSplitCatalogLoader(launcherApps = apps))
        val ctrl = Robolectric.buildActivity(SplitSettingsHostActivity::class.java).setup()
        try {
            settle()
            click("Раздельное туннелирование")
            click("Только выбранные приложения")
            assertTrue("App 0000" in allTexts())
            assertFalse("App 0999" in allTexts())
            val list = allNodes().last { it.config.getOrNull(SemanticsActions.ScrollToIndex) != null }
            assertTrue(list.config[SemanticsActions.ScrollToIndex].action?.invoke(1000) == true)
            settle()
            assertFalse(findClickable("App 0999").boundsInRoot.isEmpty)
            click("App 0999")
            click("Сохранить")
            assertEquals(setOf("example.app999"), SplitSettingsHostActivity.saveCalls.single().allowedApps)
        } finally {
            ctrl.pause().stop().destroy()
        }
    }

    // Keep a single Compose frame clock for the native graphics matrix.
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun pickerVisibleBoundsAcrossScreenSizes() {
        for ((size, scale) in listOf("320dp-h640" to 1.5f, "320dp-h640" to 1f, "360dp-h800" to 1.5f, "400dp-h900" to 1f)) {
            RuntimeEnvironment.setQualifiers("w${size}dp-xhdpi")
            verifyPickerBounds(scale)
        }
        verifyLargeCatalogScroll()
        backupActionsUseSeparateRowsAndDoNotWriteOnOpen()
        // The API 35 native sandbox shares Compose's frame clock across activities.
        OrbitMotionChecks(::settle, ::allNodes, ::click).checkTransitions()
        ProviderCardChecks(::settle, ::allNodes, ::click).providerActionsAcrossScreenSizes()
        emptyBackupWarningCanBeReadBeforeReplacingProfiles()
        UiAccessibilityChecks(::settle, ::allNodes, ::click).runAll()
        Ux10ComposeChecks(::settle, ::allNodes, ::click, { views.clear() }).runAll()
    }

    @Test
    fun splitSettingsFullInteractiveFlowDraftPauseSharedUidRotationRestoreAndWriteFailure() {
        customDnsAndExactMtuDoNotWriteOnOpen()
        saveChecksLivePackagesAndIgnoresCancelledOrRestoredSelection()
        val removedPkg = "com.deleted.old"
        val initial = AppSettings(
            splitTunnelEnabled = true,
            splitTunnelMode = SplitTunnelMode.EXCLUDE,
            excludedApps = setOf(FakeSplitCatalogLoader.beta.packageName),
            allowedApps = emptySet(),
            adaptiveResetGeneration = 1L,
        )
        val loader = FakeSplitCatalogLoader(
            nonLauncherApps = mapOf(FakeSplitCatalogLoader.noLauncher.packageName to FakeSplitCatalogLoader.noLauncher),
        )
        SplitSettingsHostActivity.reset(initial, loader = loader)
        val ctrl = Robolectric.buildActivity(SplitSettingsHostActivity::class.java).setup()
        try {
            settle()
            // Open Split Tunneling section.
            click("Раздельное туннелирование")

            // 1. Switch from active EXCLUDE to empty INCLUDE -> opens draft without mutating settings (0 saves).
            click("Только выбранные приложения")
            assertEquals(0, SplitSettingsHostActivity.saveCalls.size)
            assertEquals(SplitTunnelMode.EXCLUDE, SplitSettingsHostActivity.currentSettings.splitTunnelMode)
            assertTrue("Save must be disabled for empty active INCLUDE", isButtonDisabled("Сохранить"))
            assertFalse("Self package must not be selectable", "NullSpace" in allTexts())

            // Cancel leaves settings untouched (0 saves).
            click("Отмена")
            assertEquals(0, SplitSettingsHostActivity.saveCalls.size)
            assertEquals(initial, SplitSettingsHostActivity.currentSettings)

            // 2. Open INCLUDE draft again, verify single Checkbox semantics and double-tap (off -> on -> off).
            click("Только выбранные приложения")
            val alphaRow = findClickable("Alpha")
            assertEquals(Role.Checkbox, alphaRow.config.getOrNull(SemanticsProperties.Role))
            assertEquals(ToggleableState.Off, alphaRow.config.getOrNull(SemanticsProperties.ToggleableState))
            click("Alpha")
            assertEquals(ToggleableState.On, findClickable("Alpha").config.getOrNull(SemanticsProperties.ToggleableState))
            assertFalse(isButtonDisabled("Сохранить"))
            click("Alpha")
            assertEquals(ToggleableState.Off, findClickable("Alpha").config.getOrNull(SemanticsProperties.ToggleableState))
            assertTrue(isButtonDisabled("Сохранить"))

            // Select Alpha and save -> 1 save call, second list (excludedApps) untouched.
            click("Alpha")
            click("Сохранить")
            assertEquals(1, SplitSettingsHostActivity.saveCalls.size)
            val savedInclude = SplitSettingsHostActivity.saveCalls.last()
            assertTrue(savedInclude.splitTunnelEnabled)
            assertEquals(SplitTunnelMode.INCLUDE, savedInclude.splitTunnelMode)
            assertEquals(setOf(FakeSplitCatalogLoader.alpha.packageName), savedInclude.allowedApps)
            assertEquals(setOf(FakeSplitCatalogLoader.beta.packageName), savedInclude.excludedApps)

            // 3. Reset all in active INCLUDE disables Save; write failure keeps confirmed settings.
            click("Выбрать приложения")
            click("Снять все отметки")
            assertTrue("Save must be disabled after Reset All in active INCLUDE", isButtonDisabled("Сохранить"))
            SplitSettingsHostActivity.failNextWrite = true
            click("Beta")
            assertFalse(isButtonDisabled("Сохранить"))
            click("Сохранить")
            assertEquals(2, SplitSettingsHostActivity.saveCalls.size)
            assertEquals(savedInclude, SplitSettingsHostActivity.currentSettings)
            SplitSettingsHostActivity.failNextWrite = false

            // 4. Pause (OFF) preserves previous mode and both lists; edit mixed list while paused without enabling.
            SplitSettingsHostActivity.currentSettings = savedInclude.copy(
                splitTunnelEnabled = false,
                allowedApps = setOf(FakeSplitCatalogLoader.noLauncher.packageName, removedPkg),
            )
            settle()
            assertTrue("Все приложения, кроме NullSpace" in allTexts())
            assertTrue("Изменить список заранее" in allTexts())

            click("Изменить список заранее")
            assertTrue("Bg Daemon" in allTexts())
            assertTrue("Без ярлыка" in allTexts())
            assertTrue("Недоступные приложения (1)" in allTexts())
            assertTrue(removedPkg in allTexts())
            assertTrue("Выбрано · 1. Недоступно · 1." in allTexts())

            // Filter by "Shared One": available counter stays 1, toggling Shared One warns about Shared Two without adding Shared Two to persisted set.
            setQuery("Shared One")
            assertTrue("Выбрано · 1. Недоступно · 1." in allTexts())
            click("Shared One")
            assertTrue(allTexts().any { it.contains("Общее правило с") && it.contains("Shared Two") })
            assertTrue("Выбрано · 3. Недоступно · 1." in allTexts())

            // Clear filter, remove unavailable package one by one, uncheck non-launcher package, save while paused.
            setQuery("")
            click("Снять отметку с $removedPkg")
            assertFalse(removedPkg in allTexts())
            click("Bg Daemon")
            assertEquals(ToggleableState.Off, findClickable("Bg Daemon").config.getOrNull(SemanticsProperties.ToggleableState))

            val callsBeforePausedSave = SplitSettingsHostActivity.saveCalls.size
            click("Сохранить")
            assertEquals(callsBeforePausedSave + 1, SplitSettingsHostActivity.saveCalls.size)
            val savedPaused = SplitSettingsHostActivity.saveCalls.last()
            assertFalse(savedPaused.splitTunnelEnabled)
            assertEquals(SplitTunnelMode.INCLUDE, savedPaused.splitTunnelMode)
            assertEquals(setOf(FakeSplitCatalogLoader.sharedOne.packageName), savedPaused.allowedApps)
            assertEquals(setOf(FakeSplitCatalogLoader.beta.packageName), savedPaused.excludedApps)

            // 5. OFF -> ON with valid INCLUDE saves directly and preserves both lists.
            clickSplitSwitch()
            assertEquals(callsBeforePausedSave + 2, SplitSettingsHostActivity.saveCalls.size)
            val resumed = SplitSettingsHostActivity.saveCalls.last()
            assertTrue(resumed.splitTunnelEnabled)
            assertEquals(setOf(FakeSplitCatalogLoader.sharedOne.packageName), resumed.allowedApps)
            assertEquals(setOf(FakeSplitCatalogLoader.beta.packageName), resumed.excludedApps)

            // 6. Enabling previously empty INCLUDE opens draft; rotation preserves draft; restore rejects stale save.
            val pausedEmpty = resumed.copy(
                splitTunnelEnabled = false,
                splitTunnelMode = SplitTunnelMode.INCLUDE,
                allowedApps = emptySet(),
                adaptiveResetGeneration = 10L,
            )
            SplitSettingsHostActivity.currentSettings = pausedEmpty
            settle()
            val callsBeforeDraft = SplitSettingsHostActivity.saveCalls.size
            clickSplitSwitch()
            assertEquals(callsBeforeDraft, SplitSettingsHostActivity.saveCalls.size)
            click("Alpha")
            assertTrue("Выбрано · 1. Недоступно · 0." in allTexts())

            // Rotate Activity via configurationChange -> draft and selection survive.
            val beforeRotate = ctrl.get()
            ctrl.configurationChange(
                Configuration(beforeRotate.resources.configuration).apply {
                    orientation = Configuration.ORIENTATION_LANDSCAPE
                    screenWidthDp = 900
                    screenHeightDp = 400
                },
            )
            assertTrue(beforeRotate !== ctrl.get())
            ctrl.visible()
            settle()
            assertTrue("Draft dialog must survive rotation", "Выбранные через VPN" in allTexts())
            assertTrue("Draft selection count must survive rotation", "Выбрано · 1. Недоступно · 0." in allTexts())
            assertEquals(ToggleableState.On, findClickable("Alpha").config.getOrNull(SemanticsProperties.ToggleableState))

            // Restore another library (adaptiveResetGeneration 10 -> 11) over open draft -> Save rejected (0 new saves).
            val restoredLibrary = pausedEmpty.copy(
                adaptiveResetGeneration = 11L,
                splitTunnelEnabled = true,
                splitTunnelMode = SplitTunnelMode.EXCLUDE,
                excludedApps = setOf(FakeSplitCatalogLoader.alpha.packageName),
                allowedApps = setOf(FakeSplitCatalogLoader.beta.packageName),
            )
            SplitSettingsHostActivity.currentSettings = restoredLibrary
            settle()
            click("Сохранить")
            assertEquals(callsBeforeDraft, SplitSettingsHostActivity.saveCalls.size)
            assertEquals(restoredLibrary, SplitSettingsHostActivity.currentSettings)
        } finally {
            ctrl.pause().stop().destroy()
        }
    }
}
