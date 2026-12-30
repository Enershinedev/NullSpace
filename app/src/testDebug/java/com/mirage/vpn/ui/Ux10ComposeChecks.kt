package com.mirage.vpn.ui

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AdaptiveReason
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
        isImporting: Boolean = false,
        onImportBatchWithOutcome: ((String, (ManualImportOutcome) -> Unit) -> Unit)? = null,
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
                            isImporting = isImporting,
                            onImportBatchWithOutcome = onImportBatchWithOutcome,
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
        onTest: () -> Unit = {},
        onCancelAutoSelection: () -> Unit = {},
        isTestingActiveTunnel: Boolean = false,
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
                                test = onTest,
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
                                isTestingActiveTunnel = isTestingActiveTunnel,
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
        favoritesToggleOneTapFiltersAndRestoresViaAllToggleAndBack()
        emptyFavoritesAndEmptySearchShowDistinctStates()
        subscriptionsHeaderFitsFourButtonsAt320dpAnd200Percent()
        importDialogHintSourcesAndSubmitLifecycle()
        importDialogRetainsDraftAcrossRotationAndClearsOnCancel()
        importDialogFitsAt320dpAnd200Percent()
        ux10d_fourConnectionStageNoticesVisibleOnPanel()
        ux10d_directInternetCheckButtonVisibilityAndTestingState()
        ux10d_detailsShowApproximateDeferralWithoutSeconds()
        ux10d_profileMenuUsesPlainRussianCheckLabels()
        ux10d_directInternetCheckAndOutageFitAt320dpAnd200Percent()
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

    private fun headerFavoritesButton(): SemanticsNode = allNodes().first { n ->
        n.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == "Избранные" } &&
            n.config.getOrNull(SemanticsProperties.ToggleableState) != null
    }

    private fun scrollToIndex(index: Int) {
        val scroll = allNodes().firstNotNullOfOrNull { it.config.getOrNull(SemanticsActions.ScrollToIndex)?.action }
        scroll?.invoke(index)
        settle()
    }

    private fun favoritesToggleOneTapFiltersAndRestoresViaAllToggleAndBack() {
        RuntimeEnvironment.setQualifiers("w400dp-h900dp-xhdpi")
        RuntimeEnvironment.setFontScale(1f)
        val fav = p1.copy(isFavorite = true)
        val regular = p2.copy(isFavorite = false)
        renderHome(screen = NullSpaceTab.HOME, profiles = listOf(fav, regular)) { activity ->
            scrollToIndex(2)
            val initialFavBtn = headerFavoritesButton()
            assertEquals(ToggleableState.Off, initialFavBtn.config.getOrNull(SemanticsProperties.ToggleableState))
            assertEquals("Выключено", initialFavBtn.config.getOrNull(SemanticsProperties.StateDescription))
            assertEquals(1, allTexts().count { it == "Хельсинки" })
            assertEquals(1, allTexts().count { it == "Стокгольм" })

            // One-tap enable without opening search.
            assertTrue(initialFavBtn.config[SemanticsActions.OnClick].action?.invoke() == true)
            settle()
            val activeFavBtn = headerFavoritesButton()
            assertEquals(ToggleableState.On, activeFavBtn.config.getOrNull(SemanticsProperties.ToggleableState))
            assertEquals("Включено", activeFavBtn.config.getOrNull(SemanticsProperties.StateDescription))
            assertFalse(
                "Search input must stay hidden in pure favorites mode",
                allDescriptions().any { it == "Профиль, адрес или подписка" },
            )
            assertTrue("Все" in allTexts())
            assertTrue("Доступные" in allTexts())
            assertEquals("No list duplication in favorites mode", 1, allTexts().count { it == "Хельсинки" })
            assertFalse("Non-favorite must be filtered out", "Стокгольм" in allTexts())

            // Return via "Все" category.
            click("Все")
            assertEquals(ToggleableState.Off, headerFavoritesButton().config.getOrNull(SemanticsProperties.ToggleableState))
            assertEquals(1, allTexts().count { it == "Хельсинки" })
            assertEquals(1, allTexts().count { it == "Стокгольм" })

            // Return via second tap on header "Избранные".
            assertTrue(headerFavoritesButton().config[SemanticsActions.OnClick].action?.invoke() == true)
            settle()
            assertEquals(ToggleableState.On, headerFavoritesButton().config.getOrNull(SemanticsProperties.ToggleableState))
            assertFalse("Стокгольм" in allTexts())
            assertTrue(headerFavoritesButton().config[SemanticsActions.OnClick].action?.invoke() == true)
            settle()
            assertEquals(ToggleableState.Off, headerFavoritesButton().config.getOrNull(SemanticsProperties.ToggleableState))
            assertEquals(1, allTexts().count { it == "Стокгольм" })

            // Return via system Back when favorites filter is active without search input.
            assertTrue(headerFavoritesButton().config[SemanticsActions.OnClick].action?.invoke() == true)
            settle()
            assertEquals(ToggleableState.On, headerFavoritesButton().config.getOrNull(SemanticsProperties.ToggleableState))
            assertFalse("Стокгольм" in allTexts())
            activity.onBackPressedDispatcher.onBackPressed()
            settle()
            assertEquals(ToggleableState.Off, headerFavoritesButton().config.getOrNull(SemanticsProperties.ToggleableState))
            assertEquals(1, allTexts().count { it == "Хельсинки" })
            assertEquals(1, allTexts().count { it == "Стокгольм" })
        }
    }

    private fun emptyFavoritesAndEmptySearchShowDistinctStates() {
        RuntimeEnvironment.setQualifiers("w400dp-h900dp-xhdpi")
        RuntimeEnvironment.setFontScale(1f)
        renderHome(screen = NullSpaceTab.HOME, profiles = listOf(p1, p2)) {
            scrollToIndex(2)
            assertTrue(headerFavoritesButton().config[SemanticsActions.OnClick].action?.invoke() == true)
            settle()
            assertFalse(
                "Search input must stay hidden when showing empty favorites state",
                allDescriptions().any { it == "Профиль, адрес или подписка" },
            )
            val emptyFavTexts = allTexts()
            assertTrue("В избранном пока нет серверов" in emptyFavTexts)
            assertTrue("Отметьте сервер звёздочкой" in emptyFavTexts)
            assertTrue("Показать все" in emptyFavTexts)
            assertFalse("Профили не найдены" in emptyFavTexts)
            assertFalse("Сбросить поиск и фильтры" in emptyFavTexts)

            click("Показать все")
            assertEquals(ToggleableState.Off, headerFavoritesButton().config.getOrNull(SemanticsProperties.ToggleableState))
            assertEquals(1, allTexts().count { it == "Хельсинки" })
            assertEquals(1, allTexts().count { it == "Стокгольм" })

            // Open search and enter query with no matches.
            click("Найти профиль")
            val inputNode = allNodes().first { n ->
                n.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                    .any { it == "Профиль, адрес или подписка" }
            }
            assertTrue(inputNode.config[SemanticsActions.SetText].action?.invoke(AnnotatedString("несуществующий")) == true)
            settle()
            val emptySearchTexts = allTexts()
            assertTrue("Профили не найдены" in emptySearchTexts)
            assertTrue("Сбросить поиск и фильтры" in emptySearchTexts)
            assertFalse("В избранном пока нет серверов" in emptySearchTexts)
            assertFalse("Отметьте сервер звёздочкой" in emptySearchTexts)

            click("Сбросить поиск и фильтры")
            assertFalse("Профили не найдены" in allTexts())
            scrollToIndex(4)
            assertEquals(1, allTexts().count { it == "Хельсинки" })
            assertEquals(1, allTexts().count { it == "Стокгольм" })
        }
    }

    private fun subscriptionsHeaderFitsFourButtonsAt320dpAnd200Percent() {
        RuntimeEnvironment.setQualifiers("w320dp-h640dp-xhdpi")
        RuntimeEnvironment.setFontScale(2.0f)
        renderHome(screen = NullSpaceTab.HOME, profiles = listOf(p1.copy(isFavorite = true), p2)) { activity ->
            scrollToIndex(2)
            val widthPx = activity.resources.displayMetrics.widthPixels.toFloat()
            val favBtn = headerFavoritesButton()
            val searchBtn = findByLabel("Найти профиль")
            val addBtn = findByLabel("Добавить подписку или профиль")
            val menuBtn = findByLabel("Действия с подписками")
            listOf(
                "Избранные" to favBtn,
                "Найти профиль" to searchBtn,
                "Добавить подписку или профиль" to addBtn,
                "Действия с подписками" to menuBtn,
            ).forEach { (name, node) ->
                assertFalse("Header button '$name' must have non-empty bounds at 320dp/200%", node.boundsInRoot.isEmpty)
                assertTrue("Header button '$name' left edge clipped at 320dp/200%: ${node.boundsInRoot}", node.boundsInRoot.left >= -2f)
                assertTrue(
                    "Header button '$name' right edge exceeds 320dp width ($widthPx): ${node.boundsInRoot}",
                    node.boundsInRoot.right <= widthPx + 2f,
                )
            }
            assertTrue(favBtn.config[SemanticsActions.OnClick].action?.invoke() == true)
            settle()
            assertEquals(ToggleableState.On, headerFavoritesButton().config.getOrNull(SemanticsProperties.ToggleableState))
        }
        RuntimeEnvironment.setFontScale(1f)
        RuntimeEnvironment.setQualifiers("w400dp-h900dp-xhdpi")
    }

    private fun importFieldNode(): SemanticsNode = allNodes().first { n ->
        n.config.getOrNull(SemanticsProperties.EditableText) != null
    }

    private fun importDialogHintSourcesAndSubmitLifecycle() {
        RuntimeEnvironment.setQualifiers("w400dp-h900dp-xhdpi")
        RuntimeEnvironment.setFontScale(1f)
        var importing by mutableStateOf(false)
        var submitCount = 0
        var lastRaw = ""
        var pendingOutcome: ((ManualImportOutcome) -> Unit)? = null

        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent {
                NullSpaceTheme(accent = 0, amoled = false, reduceMotion = true) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        HomeScreen(
                            screen = NullSpaceTab.HOME,
                            onLogs = {},
                            onBack = {},
                            onPick = {},
                            vpnState = VpnStatusSnapshot(state = VpnConnectionState.STOPPED),
                            dns = "1.1.1.1",
                            trafficStats = TrafficStatsSnapshot(),
                            needsReconnect = false,
                            subscriptions = listOf(sub),
                            profiles = listOf(p1, p2),
                            selectedProfileId = null,
                            isBusy = importing,
                            isPinging = false,
                            testingProfileIds = emptySet(),
                            tunnelLatencyText = null,
                            onToggleConnect = {},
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
                            isImporting = importing,
                            onImportBatchWithOutcome = { raw, cb ->
                                submitCount++
                                lastRaw = raw
                                importing = true
                                pendingOutcome = cb
                            },
                            onPingAll = {},
                            onCancelPing = {},
                            onActiveTunnelTest = {},
                            onCopied = {},
                        )
                    }
                }
            }
            settle()
            scrollToIndex(2)
            click("Добавить подписку или профиль")
            settle()

            val texts = allTexts()
            assertTrue("Можно вставить ссылку подписки или ключ, по одному на строку" in texts)
            assertTrue("Вставить из буфера" in texts)
            assertTrue("Сканировать QR-код" in texts)
            assertTrue("Выбрать QR из фото" in texts)

            val initialRaw = "vless://ok\nbad-line-1"
            assertTrue(importFieldNode().config[SemanticsActions.SetText].action?.invoke(AnnotatedString(initialRaw)) == true)
            settle()

            // Click submit: dialog must stay open, input preserved, button disabled with "Импорт…".
            click("Добавить")
            settle()
            assertEquals(1, submitCount)
            assertEquals(initialRaw, lastRaw)
            assertTrue("Импорт подписок и ключей" in allTexts())
            assertEquals(initialRaw, importFieldNode().config.getOrNull(SemanticsProperties.EditableText)?.text)
            val progressBtn = clickableContaining("Импорт…")
            assertTrue(progressBtn.config.getOrNull(SemanticsProperties.Disabled) != null)
            assertTrue(clickableContaining("Отмена").config.getOrNull(SemanticsProperties.Disabled) != null)
            assertEquals(1, submitCount)

            // Error outcome: dialog stays open, input preserved, error text shown.
            importing = false
            pendingOutcome?.invoke(
                ManualImportOutcome(
                    closeDialog = false,
                    remainingInput = initialRaw,
                    feedbackMessage = "ошибок: 1",
                    isError = true,
                ),
            )
            settle()
            assertTrue("Импорт подписок и ключей" in allTexts())
            assertEquals(initialRaw, importFieldNode().config.getOrNull(SemanticsProperties.EditableText)?.text)
            assertTrue("ошибок: 1" in allTexts())

            // Partial success: dialog stays open, shows added count, keeps only failed lines.
            pendingOutcome?.invoke(
                ManualImportOutcome(
                    closeDialog = false,
                    remainingInput = "bad-line-1",
                    feedbackMessage = "Добавлено: 1. Исправьте оставшиеся строки и повторите. ключей +1 • ошибок: 1",
                    isError = false,
                ),
            )
            settle()
            assertTrue("Импорт подписок и ключей" in allTexts())
            assertEquals("bad-line-1", importFieldNode().config.getOrNull(SemanticsProperties.EditableText)?.text)
            assertTrue(allTexts().any { it.contains("Добавлено: 1") })

            // Full success: draft cleared and dialog closed.
            pendingOutcome?.invoke(
                ManualImportOutcome(
                    closeDialog = true,
                    remainingInput = "",
                    feedbackMessage = null,
                    isError = false,
                ),
            )
            settle()
            assertFalse("Импорт подписок и ключей" in allTexts())

            // Re-open dialog: input must be cleared.
            click("Добавить подписку или профиль")
            settle()
            assertEquals("", importFieldNode().config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty())
        } finally {
            controller.pause().stop().destroy()
            clearViews()
        }
    }

    private fun importDialogRetainsDraftAcrossRotationAndClearsOnCancel() {
        RuntimeEnvironment.setQualifiers("w400dp-h900dp-xhdpi")
        RuntimeEnvironment.setFontScale(1f)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        fun mount(activity: ComponentActivity) {
            activity.setContent {
                NullSpaceTheme(accent = 0, amoled = false, reduceMotion = true) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        HomeScreen(
                            screen = NullSpaceTab.HOME,
                            onLogs = {},
                            onBack = {},
                            onPick = {},
                            vpnState = VpnStatusSnapshot(state = VpnConnectionState.STOPPED),
                            dns = "1.1.1.1",
                            trafficStats = TrafficStatsSnapshot(),
                            needsReconnect = false,
                            subscriptions = listOf(sub),
                            profiles = listOf(p1, p2),
                            selectedProfileId = null,
                            isBusy = false,
                            isPinging = false,
                            testingProfileIds = emptySet(),
                            tunnelLatencyText = null,
                            onToggleConnect = {},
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
                            isImporting = false,
                            onImportBatchWithOutcome = { _, _ -> },
                            onPingAll = {},
                            onCancelPing = {},
                            onActiveTunnelTest = {},
                            onCopied = {},
                        )
                    }
                }
            }
        }
        try {
            mount(controller.get())
            settle()
            scrollToIndex(2)
            click("Добавить подписку или профиль")
            settle()
            val draft = "https://draft.example/sub"
            assertTrue(importFieldNode().config[SemanticsActions.SetText].action?.invoke(AnnotatedString(draft)) == true)
            settle()

            // Verify Bundle does not contain import draft, and retain keeps it across configuration change.
            val savedBundle = android.os.Bundle()
            controller.saveInstanceState(savedBundle)
            assertFalse("Bundle must not contain import draft", savedBundle.toString().contains(draft))

            controller.configurationChange()
            mount(controller.get())
            settle()
            assertTrue("Dialog must remain open across configuration change", "Импорт подписок и ключей" in allTexts())
            assertEquals(draft, importFieldNode().config.getOrNull(SemanticsProperties.EditableText)?.text)

            // Explicit Cancel clears draft and closes dialog.
            click("Отмена")
            settle()
            assertFalse("Импорт подписок и ключей" in allTexts())
            click("Добавить подписку или профиль")
            settle()
            assertEquals("", importFieldNode().config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty())
        } finally {
            controller.pause().stop().destroy()
            clearViews()
        }
    }

    private fun importDialogFitsAt320dpAnd200Percent() {
        RuntimeEnvironment.setQualifiers("w320dp-h640dp-xhdpi")
        RuntimeEnvironment.setFontScale(2.0f)
        renderHome(screen = NullSpaceTab.HOME, profiles = listOf(p1, p2), onImportBatchWithOutcome = { _, _ -> }) { activity ->
            scrollToIndex(2)
            click("Добавить подписку или профиль")
            settle()
            val widthPx = activity.resources.displayMetrics.widthPixels.toFloat()
            val cancelBtn = clickableContaining("Отмена")
            val addBtn = clickableContaining("Добавить")
            listOf("Отмена" to cancelBtn, "Добавить" to addBtn).forEach { (name, node) ->
                assertFalse("Import dialog button '$name' must have non-empty bounds at 320dp/200%", node.boundsInRoot.isEmpty)
                assertTrue("Import dialog button '$name' left edge clipped: ${node.boundsInRoot}", node.boundsInRoot.left >= -2f)
                assertTrue(
                    "Import dialog button '$name' right edge exceeds 320dp ($widthPx): ${node.boundsInRoot}",
                    node.boundsInRoot.right <= widthPx + 2f,
                )
            }
        }
        RuntimeEnvironment.setFontScale(1f)
        RuntimeEnvironment.setQualifiers("w400dp-h900dp-xhdpi")
    }

    private fun ux10d_fourConnectionStageNoticesVisibleOnPanel() {
        RuntimeEnvironment.setQualifiers("w400dp-h900dp-xhdpi")
        RuntimeEnvironment.setFontScale(1f)
        val now = System.currentTimeMillis()
        val base = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            profileId = p1.id,
            profileName = p1.name,
            socksPort = 10808,
            updatedAtMs = now,
        )

        renderPanel(
            vpnState = base.copy(health = ConnectionHealth.OFFLINE),
            active = p1,
        ) {
            val texts = allTexts()
            assertTrue("Expected Ожидание сети: $texts", "Ожидание сети" in texts)
            assertTrue("Expected Wi-Fi/mobile hint: $texts", "Проверьте Wi-Fi или мобильную связь" in texts)
        }

        renderPanel(
            vpnState = base.copy(adaptiveActive = true, adaptivePhase = AdaptivePhase.VERIFY),
            active = p1,
        ) {
            val texts = allTexts()
            assertTrue("Expected Проверяем резерв: $texts", "Проверяем резерв" in texts)
        }

        renderPanel(
            vpnState = base.copy(
                adaptiveActive = true,
                adaptivePhase = AdaptivePhase.HELD,
                trafficHeld = true,
                socksPort = 0,
            ),
            active = p1,
        ) {
            val texts = allTexts()
            assertTrue("Expected Трафик удерживается: $texts", "Трафик удерживается" in texts)
        }

        renderPanel(
            vpnState = base.copy(health = ConnectionHealth.HEALTHY, diagnosticStateName = "HEALTHY"),
            active = p1,
        ) {
            val texts = allTexts()
            assertTrue("Expected Связь подтверждена: $texts", "Связь подтверждена" in texts)
        }
    }

    private fun ux10d_directInternetCheckButtonVisibilityAndTestingState() {
        RuntimeEnvironment.setQualifiers("w400dp-h900dp-xhdpi")
        RuntimeEnvironment.setFontScale(1f)
        val now = System.currentTimeMillis()
        val base = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            profileId = p1.id,
            profileName = p1.name,
            socksPort = 10808,
            updatedAtMs = now,
        )

        var testCalls = 0
        renderPanel(
            vpnState = base.copy(health = ConnectionHealth.UNVERIFIED),
            active = p1,
            onTest = { testCalls++ },
        ) {
            val texts = allTexts()
            assertTrue("Button must be visible without expanding details: $texts", "Проверить интернет" in texts)
            assertFalse("Old hint must be removed: $texts", texts.any { it.contains("в деталях подключения") })
            click("Проверить интернет")
            assertEquals(1, testCalls)
        }

        renderPanel(
            vpnState = base.copy(health = ConnectionHealth.PROBE_ERROR),
            active = p1,
        ) {
            val texts = allTexts()
            assertTrue("Button must be visible for PROBE_ERROR without details: $texts", "Проверить интернет" in texts)
            assertFalse("Old hint must be removed: $texts", texts.any { it.contains("в деталях подключения") })
        }

        renderPanel(
            vpnState = base.copy(health = ConnectionHealth.PROBE_ERROR),
            active = p1,
            isTestingActiveTunnel = true,
            onTest = { testCalls++ },
        ) {
            val progressBtn = clickableContaining("Проверяем интернет…")
            assertTrue("Button must be disabled while testing", progressBtn.config.getOrNull(SemanticsProperties.Disabled) != null)
        }

        val hiddenStates = listOf(
            base.copy(health = ConnectionHealth.PROBE_ERROR, trafficHeld = true),
            base.copy(health = ConnectionHealth.PROBE_ERROR, socksPort = 0),
            base.copy(health = ConnectionHealth.OFFLINE),
        )
        hiddenStates.forEach { snap ->
            renderPanel(vpnState = snap, active = p1) {
                assertFalse("Button must be hidden for $snap", "Проверить интернет" in allTexts())
            }
        }
    }

    private fun ux10d_detailsShowApproximateDeferralWithoutSeconds() {
        RuntimeEnvironment.setQualifiers("w400dp-h900dp-xhdpi")
        RuntimeEnvironment.setFontScale(1f)
        val now = System.currentTimeMillis()
        val snap = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            profileId = p1.id,
            profileName = p1.name,
            engineName = "Xray-core",
            socksPort = 10808,
            health = ConnectionHealth.SERVER_DOWN,
            adaptiveActive = true,
            adaptivePhase = AdaptivePhase.BACKOFF,
            nextRetryAtElapsedMs = android.os.SystemClock.elapsedRealtime() + 170_000L,
            updatedAtMs = now,
        )
        renderPanel(vpnState = snap, active = p1) {
            assertFalse("No per-second countdown outside details", allTexts().any { it.contains("Повтор через ") })
            click("Детали подключения")
            val detailTexts = allTexts()
            assertTrue(
                "Expected approximate deferral notice in details: $detailTexts",
                detailTexts.any { it.contains("Отсрочка · Нет доступного резерва (повтор: около 3 мин)") },
            )
            assertFalse("Details must not show seconds countdown: $detailTexts", detailTexts.any { it.contains("2 мин ") })
        }
    }

    private fun ux10d_profileMenuUsesPlainRussianCheckLabels() {
        RuntimeEnvironment.setQualifiers("w400dp-h900dp-xhdpi")
        RuntimeEnvironment.setFontScale(1f)
        val inconclusive = p1.copy(pingStatus = PingStatus.INCONCLUSIVE, latencyMs = null)
        renderHome(screen = NullSpaceTab.HOME, profiles = listOf(inconclusive)) {
            scrollToIndex(3)
            click("Меню профиля Хельсинки")
            val texts = allTexts()
            assertTrue("Expected Проверить задержку: $texts", "Проверить задержку" in texts)
            assertTrue("Expected Проверить подключение: $texts", "Проверить подключение" in texts)
            assertFalse("Old label must be removed: $texts", "Проверить (URL-тест)" in texts)
            assertFalse("Old label must be removed: $texts", "Глубоко проверить" in texts)
        }
    }

    private fun ux10d_directInternetCheckAndOutageFitAt320dpAnd200Percent() {
        RuntimeEnvironment.setQualifiers("w320dp-h640dp-xhdpi")
        RuntimeEnvironment.setFontScale(2.0f)
        val now = System.currentTimeMillis()
        val outage = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            profileId = p1.id,
            profileName = p1.name,
            socksPort = 10808,
            health = ConnectionHealth.PROBE_ERROR,
            updatedAtMs = now,
        )
        renderPanel(vpnState = outage, active = p1) { activity ->
            val widthPx = activity.resources.displayMetrics.widthPixels.toFloat()
            val scrollBy = allNodes().firstNotNullOfOrNull { it.config.getOrNull(SemanticsActions.ScrollBy)?.action }
            scrollBy?.invoke(0f, 1200f)
            settle()
            val checkBtn = clickableContaining("Проверить интернет")
            val reconnectBtn = clickableContaining("Переподключить")
            listOf("Проверить интернет" to checkBtn, "Переподключить" to reconnectBtn).forEach { (name, node) ->
                assertFalse("$name must have non-empty bounds at 320dp/200%", node.boundsInRoot.isEmpty)
                assertTrue("$name left edge clipped: ${node.boundsInRoot}", node.boundsInRoot.left >= -2f)
                assertTrue("$name right edge exceeds 320dp ($widthPx): ${node.boundsInRoot}", node.boundsInRoot.right <= widthPx + 2f)
            }
            assertEquals(Role.Button, checkBtn.config.getOrNull(SemanticsProperties.Role))
            val stateDescs = allNodes().mapNotNull { it.config.getOrNull(SemanticsProperties.StateDescription) }
            assertTrue("OrbitPower stateDescription missing: $stateDescs", ConnectionHealth.PROBE_ERROR.title in stateDescs)
        }
        RuntimeEnvironment.setFontScale(1f)
        RuntimeEnvironment.setQualifiers("w400dp-h900dp-xhdpi")
    }
}
