package com.mirage.vpn.ui

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.mirage.vpn.R
import com.mirage.vpn.data.*
import kotlinx.coroutines.delay

private sealed interface RenameTarget {
    data class Group(val group: SubscriptionGroup) : RenameTarget
    data class Profile(val profile: VpnProfile) : RenameTarget
}

private data class QrShareTarget(
    val title: String,
    val payload: String,
)

@Composable
internal fun HomeScreen(
    screen: NullSpaceTab,
    onLogs: () -> Unit,
    onBack: () -> Unit,
    onPick: () -> Unit,
    homeList: androidx.compose.foundation.lazy.LazyListState = rememberLazyListState(),
    vpnState: VpnStatusSnapshot,
    dns: String,
    trafficStats: TrafficStatsSnapshot,
    needsReconnect: Boolean,
    needsBaseReturn: Boolean = false,
    tunReplacement: com.mirage.vpn.vpn.TunReplacementKind = com.mirage.vpn.vpn.TunReplacementKind.NONE,
    invalidSplitTunnelMessage: String? = null,
    onFixSplitTunnel: () -> Unit = {},
    subscriptions: List<SubscriptionGroup>,
    profiles: List<VpnProfile>,
    selectedProfileId: String?,
    isBusy: Boolean,
    isPinging: Boolean,
    testingProfileIds: Set<String>,
    tunnelLatencyText: String?,
    isTestingActiveTunnel: Boolean = false,
    onToggleConnect: () -> Unit,
    onReconnectNow: () -> Unit,
    onAutoSelectFastest: () -> Unit,
    onScanQrCamera: () -> Unit,
    onScanQrGallery: () -> Unit,
    onSelectProfile: (VpnProfile) -> Unit,
    onToggleProfileFavorite: (VpnProfile) -> Unit,
    onRenameProfile: (VpnProfile, String) -> Unit,
    onDeleteProfile: (VpnProfile) -> Unit,
    onPingSingleProfile: (VpnProfile) -> Unit,
    hy2ViaXray: Boolean,
    onDeepProfileTest: (VpnProfile) -> Unit,
    onToggleSubscriptionCollapsed: (SubscriptionGroup) -> Unit,
    onToggleSubscriptionFavorite: (SubscriptionGroup) -> Unit,
    onRenameSubscription: (SubscriptionGroup, String) -> Unit,
    onDeleteSubscription: (SubscriptionGroup) -> Unit,
    onRefreshSubscription: (SubscriptionGroup) -> Unit,
    onPingSubscription: (SubscriptionGroup) -> Unit,
    onChangeSubscriptionSort: (SubscriptionGroup, ServerSortMode) -> Unit,
    onImportClipboard: () -> Unit,
    onImportBatch: (String) -> Unit = {},
    isImporting: Boolean = false,
    onImportBatchWithOutcome: ((String, (ManualImportOutcome) -> Unit) -> Unit)? = null,
    onPingAll: () -> Unit,
    onCancelPing: () -> Unit,
    onActiveTunnelTest: () -> Unit,
    onCopied: () -> Unit,
    onPingDeepAll: () -> Unit = {},
    onPingUnreachable: () -> Unit = {},
    onPingFavorites: () -> Unit = {},
    selectionMode: ServerSelectionMode = ServerSelectionMode.MANUAL,
    autoSelectGroupId: String? = null,
    isAutoSelecting: Boolean = false,
    lastAutoSelectionDetails: AutoSelectionDetails? = null,
    historyEnabled: Boolean = false,
    suggestAutoAfterImport: Boolean = false,
    onSelectAutoMode: (String?) -> Unit = {},
    onDismissAutoSuggestion: () -> Unit = {},
    onCancelAutoSelection: () -> Unit = {},
) {
    val picking = screen == NullSpaceTab.PICKER
    val home = !picking
    var showSearch by rememberSaveable { mutableStateOf(false) }
    // Keep drafts and QR data in memory across rotation, never in the saved state Bundle.
    var showImportDialog by retain { mutableStateOf(false) }
    var importInput by retain { mutableStateOf("") }
    var importFeedback by retain { mutableStateOf<String?>(null) }
    var importFeedbackError by retain { mutableStateOf(false) }
    var renameTarget by retain { mutableStateOf<RenameTarget?>(null) }
    var renameInput by retain { mutableStateOf("") }
    var deleteProfileTarget by retain { mutableStateOf<VpnProfile?>(null) }
    var deleteGroupTarget by retain { mutableStateOf<SubscriptionGroup?>(null) }
    var qrShareTarget by retain { mutableStateOf<QrShareTarget?>(null) }

    val pickerSearch = rememberProfileSearch()
    val homeSearch = rememberProfileSearch()
    val search = if (picking) pickerSearch else homeSearch
    val filtering = search.filtering
    val selected = remember(profiles, selectedProfileId) {
        profiles.firstOrNull { it.id == selectedProfileId }
    }
    val activeProfile = remember(profiles, vpnState.profileId) {
        profiles.firstOrNull { it.id == vpnState.profileId }
    }
    val running = vpnState.state == VpnConnectionState.RUNNING
    // One-shot freshness tick for profile rows: avoids recomposing the entire LazyColumn every second.
    var freshnessNowMs by remember(vpnState.updatedAtMs, vpnState.state) {
        mutableLongStateOf(System.currentTimeMillis())
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, vpnState.updatedAtMs, vpnState.state) {
        if (vpnState.state == VpnConnectionState.STOPPED || vpnState.updatedAtMs <= 0L) return@LaunchedEffect
        val expiresAt = vpnState.updatedAtMs + LIVE_STATE_FRESH_MS
        val remaining = expiresAt - System.currentTimeMillis()
        if (remaining > 0L) {
            delay(remaining + 50L)
            freshnessNowMs = System.currentTimeMillis()
        }
    }
    var sessionNowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(lifecycle, home, running, vpnState.connectedSinceMs) {
        if (!home || !running) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                sessionNowMs = System.currentTimeMillis()
                delay(1_000L)
            }
        }
    }
    val groups = remember(subscriptions) { SubscriptionManager.orderedSubscriptions(subscriptions) }
    val names = remember(groups) { groups.associate { it.id to it.name } }
    val byGroup = remember(profiles) { profiles.groupBy { it.subscriptionId } }
    val visible = if (!filtering) byGroup else remember(profiles, names, search.query, search.protocol,
        search.favorites, search.reachable) {
        profiles.matchingProfiles(names, search.query, search.protocol, search.favorites, search.reachable)
    }
    val sorted = remember(visible, groups, filtering, picking) {
        val temporary = picking || filtering
        groups.associate { group ->
            val raw = visible[group.id].orEmpty()
            // Skip sorting collapsed groups when not filtering/picking; their rows are not composed (PERF-04).
            group.id to if (!temporary && group.isCollapsed) raw else ProfileSorter.sort(raw, group.sortMode)
        }
    }
    val reduced = LocalReduceMotion.current
    val focus = LocalFocusManager.current
    fun closeSearch() {
        focus.clearFocus()
        homeSearch.clear()
        showSearch = false
    }
    BackHandler(enabled = home && (showSearch || homeSearch.filtering)) { closeSearch() }
    val pickerCollapsed = rememberCollapsedGroups(pickerSearch)
    val filteredCollapsed = rememberCollapsedGroups(homeSearch)
    val collapsedMatches = if (picking) pickerCollapsed else filteredCollapsed
    val effectiveSelectedId = if (selectionMode == ServerSelectionMode.AUTO) null else selected?.id
    fun role(profile: VpnProfile) = vpnState.profileRole(profile.id, effectiveSelectedId, freshnessNowMs)

    fun LazyListScope.profileRows(rows: List<VpnProfile>) {
        itemsIndexed(rows, key = { _, profile -> "server_${profile.id}" }, contentType = { _, _ -> "profile" }) { i, profile ->
            val state = role(profile)
            val gap = state.highlighted || (i > 0 && role(rows[i - 1]).highlighted)
            // Keep each subscription's rows attached to the header as its details expand.
            val motion = if (reduced) Modifier else if (home) Modifier.animateItem(placementSpec = null) else Modifier.animateItem()
            ProfileSlice(i == 0, i == rows.lastIndex, gap, motion, joined = home) {
                val select = {
                    focus.clearFocus()
                    onSelectProfile(profile)
                }
                if (picking) {
                    ProfileEntry(profile, state, profile.id in testingProfileIds, onSelect = select)
                } else ProfileItem(
                    profile = profile,
                    role = state,
                    isTesting = profile.id in testingProfileIds,
                    onSelect = select,
                    onToggleFavorite = { onToggleProfileFavorite(profile) },
                    onPingSingle = { onPingSingleProfile(profile) },
                    onDeepProbe = if (profile.pingStatus == PingStatus.INCONCLUSIVE &&
                        (profile.protocol != ProfileProtocol.HYSTERIA2 || hy2ViaXray)
                    ) ({ onDeepProfileTest(profile) }) else null,
                    enableDeepProbe = !isPinging,
                    onRename = {
                        renameTarget = RenameTarget.Profile(profile)
                        renameInput = profile.name
                    },
                    onShareQr = {
                        qrShareTarget = QrShareTarget(profile.name, profile.rawUri.ifBlank { profile.configJson })
                    },
                    onDelete = { deleteProfileTarget = profile },
                )
            }
        }
    }

    val largeText = LocalDensity.current.fontScale >= 1.3f
    val pickerList = rememberLazyListState()
    val listState = if (picking) pickerList else homeList
    val background = if (MaterialTheme.colorScheme.background == Color.Black)
        MaterialTheme.colorScheme.background else ProfileStyle.background
    val entrance = remember(screen) { Animatable(if (reduced) 1f else .7f) }
    val duration = ProfileStyle.motion
    LaunchedEffect(screen, reduced) {
        if (reduced) entrance.snapTo(1f) else entrance.animateTo(1f, tween(duration))
    }
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize().background(background).graphicsLayer { alpha = entrance.value },
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            bottom = 16.dp,
        ),
    ) {
        item("header") {
            if (home) {
                val compact = LocalWindowInfo.current.containerDpSize.height < 500.dp
                Row(Modifier.heightIn(min = if (compact) 48.dp else 68.dp), verticalAlignment = Alignment.CenterVertically) {
                    Image(painterResource(R.drawable.ic_brand), null, Modifier.padding(end = 9.dp).size(32.dp))
                    if (largeText) Spacer(Modifier.weight(1f)) else ScreenTitle(screen, Modifier.weight(1f))
                    IconButton(onLogs, Modifier.offset(x = 7.dp)) {
                        Icon(painterResource(R.drawable.ic_tab_logs), "Логи", Modifier.size(23.dp), tint = ProfileStyle.dim)
                    }
                }
                if (largeText) ScreenTitle(screen)
            } else ProfileHeader(onBack)
        }
        if (home) item("connection") {
            ConnectionPanel(
                vpnState, sessionNowMs, selected, activeProfile,
                trafficStats, dns, needsReconnect, needsBaseReturn, tunReplacement, tunnelLatencyText,
                onToggleConnect, onReconnectNow, onActiveTunnelTest, { showImportDialog = true },
                onPick, names, onPingSingleProfile, testingProfileIds,
                invalidSplitTunnelMessage = invalidSplitTunnelMessage,
                onFixSplitTunnel = onFixSplitTunnel,
                hasProfiles = profiles.isNotEmpty(),
                selectionMode = selectionMode,
                autoSelectGroupId = autoSelectGroupId,
                isAutoSelecting = isAutoSelecting,
                lastAutoSelectionDetails = lastAutoSelectionDetails,
                historyEnabled = historyEnabled,
                onCancelAutoSelection = onCancelAutoSelection,
                isTestingActiveTunnel = isTestingActiveTunnel,
            )
        }
        if (home && suggestAutoAfterImport && vpnState.state == VpnConnectionState.STOPPED &&
            profiles.isNotEmpty() && selected == null && selectionMode == ServerSelectionMode.MANUAL
        ) {
            item("auto_suggestion") {
                Surface(
                    shape = RoundedCornerShape(ProfileStyle.radius),
                    color = ProfileStyle.surface,
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                ) {
                    Column(
                        Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        ProfileText("Включить режим «Авто»?", 16, bold = true)
                        ProfileText(
                            "Приложение само выберет подходящий сервер при подключении.",
                            14,
                            ProfileStyle.dim,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Button(onClick = { onSelectAutoMode(null) }) {
                                Text("Включить «Авто»")
                            }
                            TextButton(onClick = {
                                onDismissAutoSuggestion()
                                onPick()
                            }) {
                                Text("Выбрать вручную")
                            }
                        }
                    }
                }
            }
        }
        if (isBusy) {
            item("progress") {
                Text("Обработка данных…", Modifier.padding(8.dp), color = NullSpacePalette.Connecting)
            }
        }
        if (home && (groups.isNotEmpty() || filtering)) item("subscriptions") {
            BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                val stackedHeader = maxWidth < 230.dp * LocalDensity.current.fontScale
                @Composable
                fun HeaderTitle(modifier: Modifier = Modifier) {
                    Column(modifier.padding(start = 5.dp)) {
                        ProfileText("Подписки", 18, bold = true, modifier = Modifier.semantics { heading() })
                        ProfileText(subscriptionSummary(profiles.size, groups.count { !it.isManual }), 12, ProfileStyle.dim)
                    }
                }
                @Composable
                fun HeaderButtons() {
                    val favoritesActive = homeSearch.favorites
                    IconToggleButton(
                        checked = favoritesActive,
                        onCheckedChange = { homeSearch.favorites = it },
                        modifier = Modifier.semantics {
                            stateDescription = if (favoritesActive) "Включено" else "Выключено"
                        },
                    ) {
                        Icon(
                            painterResource(if (favoritesActive) R.drawable.ic_star_filled else R.drawable.ic_star_outline),
                            "Избранные",
                            tint = if (favoritesActive) MaterialTheme.colorScheme.tertiary else ProfileStyle.dim,
                        )
                    }
                    IconButton({
                        if (showSearch) closeSearch() else showSearch = true
                    }) {
                        Icon(painterResource(if (showSearch) R.drawable.ic_close else R.drawable.ic_search),
                            if (showSearch) "Закрыть поиск" else "Найти профиль", tint = ProfileStyle.dim)
                    }
                    FilledTonalIconButton({ showImportDialog = true }, enabled = !isBusy) {
                        Icon(painterResource(R.drawable.ic_add), "Добавить подписку или профиль")
                    }
                    Actions("Действия с подписками") {
                        Action("Подключить самый быстрый", !isBusy && !isPinging && profiles.isNotEmpty(), onAutoSelectFastest)
                        Action("Быстрая проверка всех", !isPinging && profiles.isNotEmpty(), onPingAll)
                        Action("Глубокая проверка всех", !isPinging && profiles.isNotEmpty(), onPingDeepAll)
                        Action(
                            "Проверить без подтверждения доступа",
                            !isPinging && profiles.any { it.pingStatus == PingStatus.INCONCLUSIVE },
                            onPingUnreachable,
                        )
                        Action(
                            "Проверить избранные",
                            !isPinging && profiles.any { it.isFavorite },
                            onPingFavorites,
                        )
                        Action("Вставить из буфера", !isBusy, onImportClipboard)
                        Action("Сканировать QR-код", !isBusy, onScanQrCamera)
                    }
                }
                if (stackedHeader) {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        HeaderTitle(Modifier.fillMaxWidth())
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                            HeaderButtons()
                        }
                    }
                } else {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        HeaderTitle(Modifier.weight(1f))
                        HeaderButtons()
                    }
                }
            }
        }
        if (filtering || (picking && profiles.size > 1) || (home && showSearch && groups.isNotEmpty())) {
            item("search") {
                ProfileSearchField(
                    search = search,
                    profiles = profiles,
                    empty = visible.isEmpty(),
                    showSearchInput = picking || showSearch || !homeSearch.isFavoritesOnly,
                )
            }
        }
        if (picking && profiles.isNotEmpty()) item("hint") { SelectionHint(running) }
        if (picking && profiles.isNotEmpty()) item("auto_mode_choice") {
            val isAutoSelected = selectionMode == ServerSelectionMode.AUTO
            val accent = ProfileStyle.accent
            val rowShape = ProfileStyle.rowShape
            Surface(
                shape = RoundedCornerShape(ProfileStyle.radius),
                color = ProfileStyle.surface,
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 10.dp),
            ) {
                Box(
                    Modifier.fillMaxWidth()
                        .padding(ProfileStyle.inset)
                        .heightIn(min = 70.dp)
                        .clip(rowShape)
                        .then(
                            if (isAutoSelected) {
                                Modifier.background(accent.copy(alpha = 0.055f))
                                    .border(1.dp, accent.copy(alpha = 0.72f), rowShape)
                            } else {
                                Modifier
                            },
                        )
                        .clickable(role = Role.Button, onClickLabel = "Выбрать режим Авто") {
                            focus.clearFocus()
                            onSelectAutoMode(null)
                        }
                        .semantics { this.selected = isAutoSelected }
                        .padding(horizontal = 14.dp, vertical = 11.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        ProfileText("Авто", 17, bold = true)
                        ProfileText("Умный выбор при подключении", 13, ProfileStyle.dim)
                        if (isAutoSelected) {
                            ProfileText("Выбран", 13, accent, bold = true)
                        }
                    }
                }
            }
        }
        var firstGroup = picking
        groups.forEach { group ->
            val matches = sorted[group.id].orEmpty()
            if ((filtering || picking) && matches.isEmpty()) return@forEach
            val temporary = picking || filtering
            val collapsed = if (temporary) group.id in collapsedMatches.value else group.isCollapsed
            val toggle = {
                if (temporary) {
                    collapsedMatches.value = if (collapsed) collapsedMatches.value - group.id
                        else collapsedMatches.value + group.id
                } else onToggleSubscriptionCollapsed(group)
            }
            val space = if (firstGroup) 0.dp else if (picking) 8.dp else 16.dp
            firstGroup = false
            item("group_${group.id}") {
                if (picking) {
                    ProfileGroupTitle(group.name, matches.size, collapsed, toggle, (if (reduced) Modifier else Modifier.animateItem()).padding(top = space))
                } else SubscriptionCard(
                    modifier = (if (reduced) Modifier else Modifier.animateItem(placementSpec = null)).padding(top = space),
                    count = matches.size,
                    group = group,
                    collapsed = collapsed,
                    allProfiles = byGroup[group.id].orEmpty(),
                    isBusy = isBusy,
                    isPinging = isPinging,
                    onToggleCollapse = toggle,
                    onRefresh = { onRefreshSubscription(group) },
                    onPingGroup = { onPingSubscription(group) },
                    onCancelPing = onCancelPing,
                    onChangeSort = { onChangeSubscriptionSort(group, it) },
                ) {
                    Favorite(group.isFavorite, group.name) { onToggleSubscriptionFavorite(group) }
                    Actions(if (group.isManual) "Меню группы ${group.name}" else "Меню подписки ${group.name}") {
                        if (!group.isManual && group.url.isNotBlank()) Action("Показать QR-код") {
                            qrShareTarget = QrShareTarget(group.name, group.url)
                        }
                        Action("Переименовать") {
                            renameTarget = RenameTarget.Group(group)
                            renameInput = group.name
                        }
                        Action(if (group.isManual) "Удалить группу" else "Удалить подписку") { deleteGroupTarget = group }
                    }
                }
            }
            if (!collapsed) {
                if (matches.isEmpty()) item("empty_${group.id}") {
                    ProfileText(
                        text = if (group.isManual) "Добавьте ключ через «+»" else "Нажмите «Обновить», чтобы загрузить профили",
                        size = 14,
                        color = ProfileStyle.dim,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    )
                }
                profileRows(matches)
            }
        }
        if (picking && profiles.isEmpty() && !filtering) item("empty") {
            Column(Modifier.fillMaxWidth().padding(top = 24.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(painterResource(R.drawable.ic_layers), null, Modifier.size(36.dp), tint = ProfileStyle.accent)
                ProfileText("Пока нет профилей", 18, bold = true)
                Button({ showImportDialog = true }, enabled = !isBusy) { Text("Добавить подписку или ключ") }
            }
        }
    }

    if (showImportDialog) {
        AlertDialog(
            onDismissRequest = { if (!isImporting) showImportDialog = false },
            title = { Text("Импорт подписок и ключей") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Можно вставить ссылку подписки или ключ, по одному на строку",
                        style = MaterialTheme.typography.bodySmall,
                        color = ProfileStyle.dim,
                    )
                    TextButton(
                        enabled = !isBusy && !isImporting,
                        onClick = { showImportDialog = false; onImportClipboard() },
                    ) { Text("Вставить из буфера") }
                    TextButton(
                        enabled = !isBusy && !isImporting,
                        onClick = { showImportDialog = false; onScanQrCamera() },
                    ) { Text("Сканировать QR-код") }
                    TextButton(
                        enabled = !isBusy && !isImporting,
                        onClick = { showImportDialog = false; onScanQrGallery() },
                    ) { Text("Выбрать QR из фото") }
                    OutlinedTextField(
                        value = importInput,
                        onValueChange = { if (!isImporting) importInput = it },
                        enabled = !isImporting,
                        isError = importFeedbackError && importFeedback != null,
                        label = { Text("URL, ключи или их смесь построчно") },
                        placeholder = { Text("https://...\nvless://...\nhy2://...") },
                        minLines = 3,
                        maxLines = 6,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    importFeedback?.let { msg ->
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (importFeedbackError) NullSpacePalette.Error else NullSpacePalette.Connecting,
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = importInput.isNotBlank() && !isImporting && !isBusy,
                    onClick = {
                        val raw = importInput.trim()
                        if (raw.isNotEmpty() && !isImporting && !isBusy) {
                            val handler = onImportBatchWithOutcome
                            if (handler != null) {
                                handler(raw) { outcome ->
                                    if (outcome.closeDialog) {
                                        importInput = ""
                                        importFeedback = null
                                        importFeedbackError = false
                                        showImportDialog = false
                                    } else {
                                        importInput = outcome.remainingInput
                                        importFeedback = outcome.feedbackMessage
                                        importFeedbackError = outcome.isError
                                    }
                                }
                            } else {
                                onImportBatch(raw)
                                importInput = ""
                                importFeedback = null
                                importFeedbackError = false
                                showImportDialog = false
                            }
                        }
                    },
                ) {
                    Text(if (isImporting) "Импорт…" else "Добавить")
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !isImporting,
                    onClick = {
                        importInput = ""
                        importFeedback = null
                        importFeedbackError = false
                        showImportDialog = false
                    },
                ) {
                    Text("Отмена")
                }
            },
        )
    }

    qrShareTarget?.let { target ->
        QrShareDialog(
            title = target.title,
            payload = target.payload,
            onCopied = onCopied,
            onDismiss = { qrShareTarget = null },
        )
    }

    renameTarget?.let { target ->
        val titleText = when (target) {
            is RenameTarget.Group -> if (target.group.isManual) "Переименовать группу" else "Переименовать подписку"
            is RenameTarget.Profile -> "Переименовать профиль"
        }
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text(titleText) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    OutlinedTextField(
                        value = renameInput,
                        onValueChange = { renameInput = it },
                        isError = renameInput.isBlank(),
                        singleLine = true,
                        label = { Text("Название") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = renameInput.isNotBlank(),
                    onClick = {
                        val newName = renameInput.trim()
                        if (newName.isNotEmpty()) {
                            when (target) {
                                is RenameTarget.Group -> onRenameSubscription(target.group, newName)
                                is RenameTarget.Profile -> onRenameProfile(target.profile, newName)
                            }
                        }
                        renameTarget = null
                    },
                ) {
                    Text("Сохранить")
                }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) {
                    Text("Отмена")
                }
            },
        )
    }

    val activeProfileId = vpnState.activeSession()?.profileId
    deleteProfileTarget?.let { profile ->
        DeleteLibraryDialog(
            title = "Удалить профиль?",
            message = "«${profile.name}» будет удалён.",
            disconnectsVpn = activeProfileId == profile.id,
            onDismiss = { deleteProfileTarget = null },
            onConfirm = {
                deleteProfileTarget = null
                onDeleteProfile(profile)
            },
        )
    }

    deleteGroupTarget?.let { group ->
        val groupProfiles = byGroup[group.id].orEmpty()
        DeleteLibraryDialog(
            title = if (group.isManual) "Удалить группу?" else "Удалить подписку?",
            message = "«${group.name}» и все её профили (${groupProfiles.size}) будут удалены.",
            disconnectsVpn = groupProfiles.any { it.id == activeProfileId },
            onDismiss = { deleteGroupTarget = null },
            onConfirm = {
                deleteGroupTarget = null
                onDeleteSubscription(group)
            },
        )
    }
}

@Composable
private fun ScreenTitle(screen: NullSpaceTab, modifier: Modifier = Modifier) {
    Text(if (screen == NullSpaceTab.HOME) "NullSpace" else screen.title, modifier.semantics { heading() },
        style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
}

@Composable
private fun DeleteLibraryDialog(
    title: String,
    message: String,
    disconnectsVpn: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Text(
                (if (disconnectsVpn) "После успешного удаления VPN отключится. " else "") + message,
                Modifier.verticalScroll(rememberScrollState()),
            )
        },
        confirmButton = { Button(onClick = onConfirm) { Text("Удалить") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
    )
}

private class ActionMenu(val close: () -> Unit) {
    @Composable
    fun Action(label: String, enabled: Boolean = true, run: () -> Unit) {
        DropdownMenuItem(
            text = { Text(label) },
            enabled = enabled,
            onClick = {
                close()
                run()
            },
        )
    }
}

@Composable
private fun LibraryMenu(title: String, dismiss: () -> Unit, content: @Composable () -> Unit) {
    AlertDialog(
        onDismissRequest = dismiss,
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                Text(title, Modifier.padding(bottom = 8.dp).semantics { heading() },
                    style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                content()
            }
        },
        confirmButton = { TextButton(dismiss) { Text("Закрыть") } },
    )
}

@Composable
private fun Actions(description: String, content: @Composable ActionMenu.() -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    IconButton({ open = true }) { Icon(painterResource(R.drawable.ic_more_vert), description, Modifier.size(20.dp), tint = ProfileStyle.dim) }
    if (open) LibraryMenu(description, { open = false }) {
        ActionMenu { open = false }.content()
    }
}

@Composable
private fun Favorite(active: Boolean, label: String, toggle: () -> Unit) {
    IconToggleButton(active, { toggle() }) {
        Icon(
            painterResource(if (active) R.drawable.ic_star_filled else R.drawable.ic_star_outline),
            "Избранное, $label", Modifier.size(20.dp),
            tint = if (active) MaterialTheme.colorScheme.tertiary else ProfileStyle.subtle,
        )
    }
}

@Composable
private fun ProfileItem(
    profile: VpnProfile,
    role: ProfileRole,
    isTesting: Boolean,
    onSelect: () -> Unit,
    onToggleFavorite: () -> Unit,
    onPingSingle: () -> Unit,
    onDeepProbe: (() -> Unit)?,
    enableDeepProbe: Boolean,
    onRename: () -> Unit,
    onShareQr: () -> Unit,
    onDelete: () -> Unit,
) {
    ProfileEntry(profile, role, isTesting, onSelect = onSelect, onPing = onPingSingle) {
        Favorite(profile.isFavorite, profile.name, onToggleFavorite)
        Actions("Меню профиля ${profile.name}") {
            if (profile.pingStatus != PingStatus.UNTESTED) {
                Text(profile.pingMeasurement.details(), Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Action("Проверить задержку", enabled = !isTesting, run = onPingSingle)
            if (onDeepProbe != null) Action("Проверить подключение", enabled = enableDeepProbe, run = onDeepProbe)
            Action("Показать QR / Копировать", run = onShareQr)
            Action("Переименовать", run = onRename)
            Action("Удалить профиль", run = onDelete)
        }
    }
}

private sealed interface QrPreview {
    data object Loading : QrPreview
    data object Failed : QrPreview
    data class Ready(val bitmap: android.graphics.Bitmap) : QrPreview
}

@Composable
internal fun QrShareDialog(
    title: String,
    payload: String,
    onCopied: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val preview by key(payload) {
        produceState<QrPreview>(QrPreview.Loading) {
            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                QrCodeHelper.generateQrBitmap(payload, sizePx = 640)?.let { QrPreview.Ready(it) }
                    ?: QrPreview.Failed
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = title,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val bmp = (preview as? QrPreview.Ready)?.bitmap
                if (bmp != null) {
                    Surface(
                        color = Color.White,
                        shape = MaterialTheme.shapes.medium,
                    ) {
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = "QR-код",
                            modifier = Modifier
                                .padding(12.dp)
                                .sizeIn(maxWidth = 220.dp, maxHeight = 220.dp)
                                .aspectRatio(1f),
                        )
                    }
                } else {
                    Text(
                        text = if (preview == QrPreview.Loading) "Генерация QR-кода…" else "Не удалось создать QR-код",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                enabled = payload.isNotBlank(),
                onClick = {
                    val cm = context.getSystemService(ClipboardManager::class.java) ?: return@Button
                    val clip = ClipData.newPlainText("NullSpace", payload)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        clip.description.extras = PersistableBundle().apply {
                            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                        }
                    }
                    cm.setPrimaryClip(clip)
                    onCopied()
                    onDismiss()
                },
            ) {
                Text("Копировать")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Закрыть")
            }
        },
    )
}
