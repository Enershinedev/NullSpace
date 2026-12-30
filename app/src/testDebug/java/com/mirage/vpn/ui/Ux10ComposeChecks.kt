package com.mirage.vpn.ui

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.mirage.vpn.data.ConnectionHealth
import com.mirage.vpn.data.PingStatus
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.ServerSelectionMode
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.TrafficStatsSnapshot
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.vpn.SelectionReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment

internal class Ux10ComposeChecks(
    private val settle: () -> Unit,
    private val allNodes: () -> List<SemanticsNode>,
    private val click: (String) -> Unit,
    private val clearViews: () -> Unit = {},
) {
    private val sub = SubscriptionGroup(id = "sub1", name = "Европа")
    private val p1 = VpnProfile(
        id = "p1",
        name = "Хельсинки",
        protocol = ProfileProtocol.VLESS,
        address = "203.0.113.10",
        port = 443,
        rawUri = "",
        configJson = "{}",
        latencyMs = 34L,
        pingStatus = PingStatus.REACHABLE,
        subscriptionId = "sub1",
    )
    private val p2 = VpnProfile(
        id = "p2",
        name = "Стокгольм",
        protocol = ProfileProtocol.VLESS,
        address = "203.0.113.11",
        port = 443,
        rawUri = "",
        configJson = "{}",
        latencyMs = 58L,
        pingStatus = PingStatus.REACHABLE,
        subscriptionId = "sub1",
    )

    private fun allTexts(): List<String> = allNodes().flatMap { n ->
        n.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
    }

    private fun allDescriptions(): List<String> = allNodes().flatMap { n ->
        n.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
    }

    private fun allLabels(): List<String> = allTexts() + allDescriptions()

    private fun findByLabel(label: String): SemanticsNode = allNodes().first { n ->
        n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } ||
            n.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == label }
    }

    private fun clickableContaining(text: String): SemanticsNode = allNodes().first { n ->
        n.config.getOrNull(SemanticsActions.OnClick) != null &&
            n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text }
    }

    private fun renderHome(
        screen: NullSpaceTab = NullSpaceTab.HOME,
        vpnState: VpnStatusSnapshot = VpnStatusSnapshot(state = VpnConnectionState.STOPPED),
        profiles: List<VpnProfile> = listOf(p1, p2),
        selectedProfileId: String? = null,
        selectionMode: ServerSelectionMode = ServerSelectionMode.MANUAL,
        autoSelectGroupId: String? = null,
        isAutoSelecting: Boolean = false,
        lastAutoSelectionDetails: AutoSelectionDetails? = null,
        historyEnabled: Boolean = false,
        suggestAutoAfterImport: Boolean = false,
        onToggleConnect: () -> Unit = {},
        onPick: () -> Unit = {},
        onSelectAutoMode: (String?) -> Unit = {},
        onDismissAutoSuggestion: () -> Unit = {},
        onCancelAutoSelection: () -> Unit = {},
        testBlock: (ComponentActivity) -> Unit,
    ) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent {
                NullSpaceTheme(accent = 0, amoled = false, reduceMotion = true) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        HomeScreen(
                            screen = screen,
                            onLogs = {},
                            onBack = {},
                            onPick = onPick,
                            vpnState = vpnState,
                            dns = "1.1.1.1",
                            trafficStats = TrafficStatsSnapshot(),
                            needsReconnect = false,
                            subscriptions = if (profiles.isEmpty()) emptyList() else listOf(sub),
                            profiles = profiles,
                            selectedProfileId = selectedProfileId,
                            isBusy = false,
                            isPinging = isAutoSelecting,
                            testingProfileIds = emptySet(),
                            tunnelLatencyText = null,
                            onToggleConnect = onToggleConnect,
                            onReconnectNow = {},
                            onAutoSelectFastest = {},
                            onScanQrCamera = {},
                            onScanQrGallery = {},
                            onSelectProfile = {},
                            onToggleProfileFavorite = {},
                            onRenameProfile = { _, _ -> },
                            onDeleteProfile = {},
                            onPingSingleProfile = {},
                            hy2ViaXray = false,
                            onDeepProfileTest = {},
                            onToggleSubscriptionCollapsed = {},
                            onToggleSubscriptionFavorite = {},
                            onRenameSubscription = { _, _ -> },
                            onDeleteSubscription = {},
                            onRefreshSubscription = {},
                            onPingSubscription = {},
                            onChangeSubscriptionSort = { _, _ -> },
                            onImportClipboard = {},
                            onImportBatch = {},
                            onPingAll = {},
                            onCancelPing = {},
                            onActiveTunnelTest = {},
                            onCopied = {},
                            selectionMode = selectionMode,
                            autoSelectGroupId = autoSelectGroupId,
                            isAutoSelecting = isAutoSelecting,
                            lastAutoSelectionDetails = lastAutoSelectionDetails,
                            historyEnabled = historyEnabled,
                            suggestAutoAfterImport = suggestAutoAfterImport,
                            onSelectAutoMode = onSelectAutoMode,
                            onDismissAutoSuggestion = onDismissAutoSuggestion,
                            onCancelAutoSelection = onCancelAutoSelection,
                        )
                    }
                }
            }
            settle()
            testBlock(controller.get())
        } finally {
            controller.pause().stop().destroy()
            clearViews()
        }
    }

    private fun renderPanel(
        vpnState: VpnStatusSnapshot,
        selected: VpnProfile? = null,
        active: VpnProfile? = null,
        hasProfiles: Boolean = true,
        selectionMode: ServerSelectionMode = ServerSelectionMode.MANUAL,
        autoSelectGroupId: String? = null,
        isAutoSelecting: Boolean = false,
        lastAutoSelectionDetails: AutoSelectionDetails? = null,
        historyEnabled: Boolean = false,
        onToggle: () -> Unit = {},
        onCancelAutoSelection: () -> Unit = {},
        testBlock: (ComponentActivity) -> Unit,
    ) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent {
                NullSpaceTheme(accent = 0, amoled = false, reduceMotion = true) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            ConnectionPanel(
                                vpnState = vpnState,
                                sessionNowMs = vpnState.updatedAtMs,
                                selected = selected,
                                active = active,
                                traffic = TrafficStatsSnapshot(),
                                dns = "1.1.1.1",
                                needsReconnect = false,
                                latency = null,
                                toggle = onToggle,
                                reconnect = {},
                                test = {},
                                add = {},
                                pickProfile = {},
                                groupNames = mapOf(sub.id to sub.name),
                                ping = {},
                                testing = emptySet(),
                                hasProfiles = hasProfiles,
                                selectionMode = selectionMode,
                                autoSelectGroupId = autoSelectGroupId,
                                isAutoSelecting = isAutoSelecting,
                                lastAutoSelectionDetails = lastAutoSelectionDetails,
                                historyEnabled = historyEnabled,
                                onCancelAutoSelection = onCancelAutoSelection,
                            )
                        }
                    }
                }
            }
            settle()
            testBlock(controller.get())
        } finally {
            controller.pause().stop().destroy()
            clearViews()
        }
    }

    fun runAll() {
        clearViews()
        pickerShowsAutoAboveGroupsAndSelectsWithoutStartingVpn()
        homeDoesNotFallbackToFirstProfileWhenUnselected()
        homeShowsAutoSuggestionAfterImport()
        autoModeIdleShowsGroupOrDefaultAndSupportsOneTapStart()
        autoSelectingShowsStatusAndCancelAction()
        autoPrefixAppearsOnlyWhenConfirmedConnected()
        connectionDetailsShowOrHideSelectionReasonByHistoryFlag()
        narrowViewportLargeFontAndTalkBackSemantics()
    }

    private fun pickerShowsAutoAboveGroupsAndSelectsWithoutStartingVpn() {
        RuntimeEnvironment.setQualifiers("w400dp-h900dp-xhdpi")
        RuntimeEnvironment.setFontScale(1f)
        var selectedGroup: String? = "UNSET"
        var connectCalls = 0
        renderHome(
            screen = NullSpaceTab.PICKER,
            selectedProfileId = "p1",
            selectionMode = ServerSelectionMode.AUTO,
            onToggleConnect = { connectCalls++ },
            onSelectAutoMode = { selectedGroup = it },
        ) {
            val texts = allTexts()
            assertTrue("Авто card must be present in PICKER: $texts", "Авто" in texts)
            assertTrue("Умный выбор при подключении" in texts)
            assertEquals("Only Auto should be marked Выбран in AUTO mode: $texts", 1, texts.count { it == "Выбран" })
            val autoNode = clickableContaining("Авто")
            val groupNode = findByLabel("Европа")
            assertTrue(
                "Auto card must appear above subscription groups",
                autoNode.boundsInRoot.top < groupNode.boundsInRoot.top,
            )
            assertEquals(Role.Button, autoNode.config.getOrNull(SemanticsProperties.Role))
            assertEquals(true, autoNode.config.getOrNull(SemanticsProperties.Selected))
            assertTrue(autoNode.config[SemanticsActions.OnClick].action?.invoke() == true)
            settle()
            assertEquals(null, selectedGroup)
            assertEquals(0, connectCalls)
        }
    }

    private fun homeDoesNotFallbackToFirstProfileWhenUnselected() {
        RuntimeEnvironment.setQualifiers("w400dp-h900dp-xhdpi")
        RuntimeEnvironment.setFontScale(1f)
        var toggleCalls = 0
        renderHome(
            screen = NullSpaceTab.HOME,
            selectedProfileId = null,
            selectionMode = ServerSelectionMode.MANUAL,
            onToggleConnect = { toggleCalls++ },
        ) {
            val labels = allLabels()
            assertTrue("Must prompt to choose server or Auto: $labels", "Выберите сервер или «Авто»" in labels)
            assertTrue("Orbit action must be Выбрать сервер: $labels", "Выбрать сервер" in labels)
            assertFalse("Must not offer empty-library add action on orbit: $labels", "Добавить сервер" in labels)
            click("Выбрать сервер")
            assertEquals(1, toggleCalls)
        }
    }

    private fun homeShowsAutoSuggestionAfterImport() {
        RuntimeEnvironment.setQualifiers("w400dp-h900dp-xhdpi")
        RuntimeEnvironment.setFontScale(1f)
        var autoSelected = false
        var dismissed = false
        var picked = false
        renderHome(
            screen = NullSpaceTab.HOME,
            selectedProfileId = null,
            selectionMode = ServerSelectionMode.MANUAL,
            suggestAutoAfterImport = true,
            onSelectAutoMode = { autoSelected = true },
            onDismissAutoSuggestion = { dismissed = true },
            onPick = { picked = true },
        ) {
            click("Включить «Авто»")
            assertTrue(autoSelected)
            click("Выбрать вручную")
            assertTrue(dismissed)
            assertTrue(picked)
        }
    }

    private fun autoModeIdleShowsGroupOrDefaultAndSupportsOneTapStart() {
        RuntimeEnvironment.setQualifiers("w400dp-h900dp-xhdpi")
        RuntimeEnvironment.setFontScale(1f)
        var toggleCalls = 0
        renderPanel(
            vpnState = VpnStatusSnapshot(state = VpnConnectionState.STOPPED),
            selected = null,
            hasProfiles = true,
            selectionMode = ServerSelectionMode.AUTO,
            autoSelectGroupId = null,
            onToggle = { toggleCalls++ },
        ) {
            val labels = allLabels()
            assertTrue("Авто" in labels)
            assertTrue("Умный выбор при подключении" in labels)
            assertTrue("Подключить" in labels)
            click("Подключить")
            assertEquals(1, toggleCalls)
        }

        renderPanel(
            vpnState = VpnStatusSnapshot(state = VpnConnectionState.STOPPED),
            selected = null,
            hasProfiles = true,
            selectionMode = ServerSelectionMode.AUTO,
            autoSelectGroupId = "sub1",
        ) {
            val texts = allTexts()
            assertTrue("Авто" in texts)
            assertTrue("Must show selected auto group name: $texts", "Европа" in texts)
        }
    }

    private fun autoSelectingShowsStatusAndCancelAction() {
        RuntimeEnvironment.setQualifiers("w400dp-h900dp-xhdpi")
        RuntimeEnvironment.setFontScale(1f)
        var cancelled = 0
        var toggled = 0
        renderPanel(
            vpnState = VpnStatusSnapshot(state = VpnConnectionState.STOPPED),
            selected = null,
            hasProfiles = true,
            selectionMode = ServerSelectionMode.AUTO,
            isAutoSelecting = true,
            onToggle = { toggled++ },
            onCancelAutoSelection = { cancelled++ },
        ) {
            val labels = allLabels()
            assertTrue("Подбор сервера…" in labels)
            assertTrue("Отменить поиска button missing: $labels", "Отменить поиск" in labels)
            assertTrue("Orbit action must be Отменить: $labels", "Отменить" in labels)
            click("Отменить")
            click("Отменить поиск")
            assertEquals(2, cancelled)
            assertEquals(0, toggled)
        }
    }

    private fun autoPrefixAppearsOnlyWhenConfirmedConnected() {
        RuntimeEnvironment.setQualifiers("w400dp-h900dp-xhdpi")
        RuntimeEnvironment.setFontScale(1f)
        val now = System.currentTimeMillis()
        val expectedAutoTitle = "Авто · Хельсинки"

        val connectedSnap = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            profileId = p1.id,
            profileName = p1.name,
            socksPort = 10808,
            health = ConnectionHealth.HEALTHY,
            updatedAtMs = now,
        )
        renderPanel(
            vpnState = connectedSnap,
            active = p1,
            selectionMode = ServerSelectionMode.AUTO,
        ) {
            val texts = allTexts()
            assertTrue("Expected '$expectedAutoTitle' when confirmed CONNECTED: $texts", expectedAutoTitle in texts)
        }

        // Manual mode keeps plain profile name even when CONNECTED.
        renderPanel(
            vpnState = connectedSnap,
            selected = p1,
            active = p1,
            selectionMode = ServerSelectionMode.MANUAL,
        ) {
            val texts = allTexts()
            assertTrue("Хельсинки" in texts)
            assertFalse("Manual mode must not add Auto prefix: $texts", expectedAutoTitle in texts)
        }

        val unconfirmedSnaps = listOf(
            connectedSnap.copy(health = ConnectionHealth.CHECKING),
            connectedSnap.copy(health = ConnectionHealth.UNVERIFIED),
            connectedSnap.copy(health = ConnectionHealth.SERVER_DOWN),
            VpnStatusSnapshot(
                state = VpnConnectionState.STARTING,
                profileId = p1.id,
                profileName = p1.name,
                updatedAtMs = now,
            ),
        )
        unconfirmedSnaps.forEach { snap ->
            renderPanel(
                vpnState = snap,
                active = p1,
                selectionMode = ServerSelectionMode.AUTO,
            ) {
                val texts = allTexts()
                assertFalse(
                    "Unconfirmed state ${snap.state}/${snap.health} must not show '$expectedAutoTitle': $texts",
                    expectedAutoTitle in texts,
                )
                assertTrue("Plain server name must still be visible for ${snap.state}/${snap.health}: $texts", "Хельсинки" in texts)
            }
        }
    }

    private fun connectionDetailsShowOrHideSelectionReasonByHistoryFlag() {
        RuntimeEnvironment.setQualifiers("w400dp-h900dp-xhdpi")
        RuntimeEnvironment.setFontScale(1f)
        val now = System.currentTimeMillis()
        val connectedSnap = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            profileId = p1.id,
            profileName = p1.name,
            socksPort = 10808,
            engineName = "Xray-core",
            health = ConnectionHealth.HEALTHY,
            updatedAtMs = now,
        )
        val stabilityDetails = AutoSelectionDetails(
            profileId = p1.id,
            reason = SelectionReason.STABILITY_OVER_PING,
            hasSufficientHistory = true,
            checkedCount = 3,
            totalCount = 4,
            partialSearch = false,
            operationId = 1L,
        )
        val expectedStability = "Причина выбора · Выбран за стабильность по истории"

        renderPanel(
            vpnState = connectedSnap,
            active = p1,
            selectionMode = ServerSelectionMode.AUTO,
            lastAutoSelectionDetails = stabilityDetails,
            historyEnabled = true,
        ) {
            click("Детали подключения")
            val texts = allTexts()
            assertTrue("Expected '$expectedStability' in $texts", texts.any { expectedStability in it })
        }

        renderPanel(
            vpnState = connectedSnap,
            active = p1,
            selectionMode = ServerSelectionMode.AUTO,
            lastAutoSelectionDetails = stabilityDetails,
            historyEnabled = false,
        ) {
            click("Детали подключения")
            assertFalse("History-dependent reason must be hidden when historyEnabled=false", allTexts().any { expectedStability in it })
        }

        // Fresh ping reason remains visible when historyEnabled=false and when stopped.
        val freshDetails = stabilityDetails.copy(reason = SelectionReason.LOWEST_PING_NO_HISTORY, operationId = null)
        renderPanel(
            vpnState = VpnStatusSnapshot(state = VpnConnectionState.STOPPED),
            selected = p1,
            selectionMode = ServerSelectionMode.AUTO,
            lastAutoSelectionDetails = freshDetails,
            historyEnabled = false,
        ) {
            click("Детали подключения")
            assertTrue(allTexts().any { "Причина выбора · Самый быстрый по свежей проверке" in it })
        }

        // Mismatched profileId while connected hides stale reason.
        renderPanel(
            vpnState = connectedSnap.copy(profileId = p2.id, profileName = p2.name),
            active = p2,
            selectionMode = ServerSelectionMode.AUTO,
            lastAutoSelectionDetails = freshDetails,
            historyEnabled = true,
        ) {
            click("Детали подключения")
            assertFalse(allTexts().any { "Причина выбора ·" in it })
        }
    }

    private fun narrowViewportLargeFontAndTalkBackSemantics() {
        RuntimeEnvironment.setQualifiers("w320dp-h640dp-xhdpi")
        RuntimeEnvironment.setFontScale(2.0f)
        renderHome(
            screen = NullSpaceTab.HOME,
            selectedProfileId = null,
            selectionMode = ServerSelectionMode.MANUAL,
            suggestAutoAfterImport = true,
        ) {
            val scroll = allNodes().firstNotNullOfOrNull { it.config.getOrNull(SemanticsActions.ScrollToIndex)?.action }
            scroll?.invoke(2)
            settle()
            val enableBtn = clickableContaining("Включить «Авто»")
            val manualBtn = clickableContaining("Выбрать вручную")
            assertFalse("Enable Auto button must have non-empty bounds at 320dp/200%", enableBtn.boundsInRoot.isEmpty)
            assertFalse("Manual button must have non-empty bounds at 320dp/200%", manualBtn.boundsInRoot.isEmpty)
            val widthPx = it.resources.displayMetrics.widthPixels.toFloat()
            assertTrue("Enable Auto button must fit 320dp width", enableBtn.boundsInRoot.right <= widthPx + 2f)
            assertTrue("Manual button must fit 320dp width", manualBtn.boundsInRoot.right <= widthPx + 2f)
        }

        renderHome(
            screen = NullSpaceTab.PICKER,
            selectedProfileId = null,
            selectionMode = ServerSelectionMode.AUTO,
        ) {
            val autoNode = clickableContaining("Авто")
            assertFalse("Auto card must have non-empty bounds at 320dp/200%", autoNode.boundsInRoot.isEmpty)
            assertEquals(Role.Button, autoNode.config.getOrNull(SemanticsProperties.Role))
            assertEquals(true, autoNode.config.getOrNull(SemanticsProperties.Selected))
        }
        RuntimeEnvironment.setFontScale(1f)
        RuntimeEnvironment.setQualifiers("w400dp-h900dp-xhdpi")
    }
}
