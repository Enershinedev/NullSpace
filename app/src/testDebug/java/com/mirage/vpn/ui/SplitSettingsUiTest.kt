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
import com.mirage.vpn.data.AppSettings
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
                it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { t -> t.text == "Использовать список" }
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

    @Test
    fun splitSettingsFullInteractiveFlowDraftPauseSharedUidRotationRestoreAndWriteFailure() {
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
            click("VPN по приложениям")

            // 1. Switch from active EXCLUDE to empty INCLUDE -> opens draft without mutating settings (0 saves).
            click("VPN только для выбранных")
            assertEquals(0, SplitSettingsHostActivity.saveCalls.size)
            assertEquals(SplitTunnelMode.EXCLUDE, SplitSettingsHostActivity.currentSettings.splitTunnelMode)
            assertTrue("Save must be disabled for empty active INCLUDE", isButtonDisabled("Сохранить"))
            assertFalse("Self package must not be selectable", "NullSpace" in allTexts())

            // Cancel leaves settings untouched (0 saves).
            click("Отмена")
            assertEquals(0, SplitSettingsHostActivity.saveCalls.size)
            assertEquals(initial, SplitSettingsHostActivity.currentSettings)

            // 2. Open INCLUDE draft again, verify single Checkbox semantics and double-tap (off -> on -> off).
            click("VPN только для выбранных")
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
            click("Выбрать приложения (1)")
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
            assertTrue("Выключено · Только выбранные (2)" in allTexts())
            assertTrue("Изменить сохранённый список (2)" in allTexts())

            click("Изменить сохранённый список (2)")
            assertTrue("Bg Daemon" in allTexts())
            assertTrue("Без ярлыка" in allTexts())
            assertTrue("Недоступные приложения (1)" in allTexts())
            assertTrue(removedPkg in allTexts())
            assertTrue("Выбрано · 2. Недоступно · 1." in allTexts())

            // Filter by "Shared One": counter stays 2, toggling Shared One warns about Shared Two without adding Shared Two to persisted set.
            setQuery("Shared One")
            assertTrue("Выбрано · 2. Недоступно · 1." in allTexts())
            click("Shared One")
            assertTrue(allTexts().any { it.contains("Связанные приложения") && it.contains("Shared Two") })
            assertTrue("Выбрано · 4. Недоступно · 1." in allTexts())

            // Clear filter, remove unavailable package one by one, uncheck non-launcher package, save while paused.
            setQuery("")
            click("Удалить $removedPkg")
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
            assertTrue("Draft dialog must survive rotation", "Через VPN" in allTexts())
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
