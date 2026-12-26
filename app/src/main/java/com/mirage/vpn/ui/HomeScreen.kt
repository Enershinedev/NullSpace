package com.mirage.vpn.ui

import android.content.ClipboardManager
import android.content.ClipData
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Modifier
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
import com.mirage.vpn.data.*
import com.mirage.vpn.R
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
fun HomeScreen(
    screen: NullSpaceTab,
    onLogs: () -> Unit,
    onBack: () -> Unit,
    onPick: () -> Unit,
    onLibrary: () -> Unit,
    vpnState: VpnStatusSnapshot,
    dns: String,
    trafficStats: TrafficStatsSnapshot,
    needsReconnect: Boolean,
    needsBaseReturn: Boolean = false,
    subscriptions: List<SubscriptionGroup>,
    profiles: List<VpnProfile>,
    selectedProfileId: String?,
    favoritesCollapsed: Boolean,
    isBusy: Boolean,
    isPinging: Boolean,
    testingProfileIds: Set<String>,
    tunnelLatencyText: String?,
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
    onToggleFavoritesCollapsed: () -> Unit,
    onImportClipboard: () -> Unit,
    onImportBatch: (String) -> Unit,
    onPingAll: () -> Unit,
    onCancelPing: () -> Unit,
    onActiveTunnelTest: () -> Unit,
    onCopied: () -> Unit,
) {
    val home = screen == NullSpaceTab.HOME
    val picking = screen == NullSpaceTab.PICKER
    val library = !home && !picking
    // Keep drafts and QR data in memory across rotation, never in the saved state Bundle.
    var showImportDialog by retain { mutableStateOf(false) }
    var importInput by retain { mutableStateOf("") }
    var renameTarget by retain { mutableStateOf<RenameTarget?>(null) }
    var renameInput by retain { mutableStateOf("") }
    var deleteProfileTarget by retain { mutableStateOf<VpnProfile?>(null) }
    var deleteGroupTarget by retain { mutableStateOf<SubscriptionGroup?>(null) }
    var qrShareTarget by retain { mutableStateOf<QrShareTarget?>(null) }

    val pickerSearch = rememberProfileSearch()
    val librarySearch = rememberProfileSearch()
    val search = if (picking) pickerSearch else librarySearch
    val filtering = !home && search.filtering
    val selected = profiles.firstOrNull { it.id == selectedProfileId } ?: profiles.firstOrNull()
    val running = vpnState.state == VpnConnectionState.RUNNING
    var sessionNowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, running, vpnState.connectedSinceMs) {
        if (!running) return@LaunchedEffect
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
    val pinned = remember(profiles) {
        ProfileSorter.sort(profiles.filter { it.isFavorite }, ServerSortMode.PING_ASC)
    }
    val focus = LocalFocusManager.current
    var collapsedMatches by rememberSaveable(search.query, search.protocol, search.favorites, search.reachable) {
        mutableStateOf(emptyList<String>())
    }

    @Composable
    fun Profile(profile: VpnProfile, pinnedRow: Boolean = false) {
        val activeCaption = vpnState.profileCaption(profile.id, sessionNowMs)
        val select = {
            focus.clearFocus()
            onSelectProfile(profile)
        }
        if (picking) {
            PickerRow(profile, selected?.id == profile.id, activeCaption, select)
            return
        }
        ProfileItem(
            profile = profile,
            subtitlePrefix = if (pinnedRow) names[profile.subscriptionId] else null,
            isSelected = selected?.id == profile.id,
            activeCaption = activeCaption,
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

    val largeText = LocalDensity.current.fontScale >= 1.3f
    val homeList = rememberLazyListState()
    val pickerList = rememberLazyListState()
    val libraryList = rememberLazyListState()
    val listState = when {
        home -> homeList
        picking -> pickerList
        else -> libraryList
    }
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        item("header") {
            val separateTitle = largeText || library
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (home) {
                    Image(painterResource(R.drawable.ic_brand), null, Modifier.padding(end = 8.dp).size(32.dp))
                } else {
                    IconButton(onBack) {
                        Icon(painterResource(R.drawable.ic_chevron_right), "Назад", Modifier.rotate(180f))
                    }
                }
                if (separateTitle) Spacer(Modifier.weight(1f))
                else ScreenTitle(screen, Modifier.weight(1f))
                if (picking) {
                    IconButton(onLibrary) { Icon(painterResource(R.drawable.ic_layers), "Открыть библиотеку") }
                } else {
                    IconButton(onLogs) { Icon(painterResource(R.drawable.ic_tab_logs), "Логи") }
                }
                if (library) {
                    FilledTonalIconButton({ showImportDialog = true }, enabled = !isBusy) {
                        Icon(painterResource(R.drawable.ic_add), "Добавить подписку или профиль")
                    }
                    Actions("Действия библиотеки") {
                        Action("Подключить самый быстрый", !isBusy && !isPinging && profiles.isNotEmpty(), onAutoSelectFastest)
                        Action("URL-тест всех профилей", !isPinging && profiles.isNotEmpty(), onPingAll)
                        Action("Вставить из буфера", !isBusy, onImportClipboard)
                        Action("Сканировать QR-код", !isBusy, onScanQrCamera)
                    }
                }
            }
            if (separateTitle) ScreenTitle(screen)
        }
        if (home) item("connection") {
            ConnectionPanel(
                vpnState, sessionNowMs, selected, profiles.firstOrNull { it.id == vpnState.profileId },
                trafficStats, dns, needsReconnect, needsBaseReturn, tunnelLatencyText,
                onToggleConnect, onReconnectNow, onActiveTunnelTest, { showImportDialog = true },
                onPick, names, onPingSingleProfile, testingProfileIds,
            )
        }
        if (isBusy || isPinging) {
            item("progress") {
                if (isPinging) TextButton(onCancelPing) { Text("Остановить проверку") }
                else Text("Обработка данных…", Modifier.padding(8.dp), color = NullSpacePalette.Connecting)
            }
        }
        if (home || (picking && profiles.isEmpty())) item("library") {
            Surface(onClick = onLibrary, color = MaterialTheme.colorScheme.surface, shape = MaterialTheme.shapes.medium) {
                Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Icon(painterResource(R.drawable.ic_layers), null, tint = MaterialTheme.colorScheme.primary)
                    Column(Modifier.weight(1f)) {
                        Text("Библиотека", style = MaterialTheme.typography.titleMedium)
                        Text("Профили, группы и подписки", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Icon(painterResource(R.drawable.ic_chevron_right), null)
                }
            }
        }
        if (picking && profiles.isNotEmpty()) item("hint") {
            Text(if (running) "При выборе профиля VPN переподключится." else "Выберите профиль для подключения.",
                Modifier.padding(vertical = 6.dp), style = MaterialTheme.typography.bodyMedium)
        }
        if (!home && (profiles.size > 1 || (library && profiles.isNotEmpty()) || filtering)) {
            item("search") { ProfileSearchField(search, profiles, visible.isEmpty()) }
        }
        if (library && !filtering && pinned.isNotEmpty()) {
            item("pinned") {
                Disclosure("Избранные профили", !favoritesCollapsed, onToggleFavoritesCollapsed)
            }
            if (!favoritesCollapsed) items(pinned, key = { "pin_${it.id}" }) { Profile(it, true) }
        }
        if (!home) groups.forEach { group ->
            val matches = visible[group.id].orEmpty()
            if ((filtering || picking) && matches.isEmpty()) return@forEach
            val collapsed = when {
                picking -> false
                filtering -> group.id in collapsedMatches
                else -> group.isCollapsed
            }
            item("group_${group.id}") {
                if (picking) {
                    Text(group.name, Modifier.padding(top = 10.dp, bottom = 4.dp).semantics { heading() },
                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.titleSmall)
                } else SubscriptionGroupHeader(
                    group = group,
                    collapsed = collapsed,
                    allProfiles = byGroup[group.id].orEmpty(),
                    isBusy = isBusy,
                    isPinging = isPinging,
                    onToggleCollapse = {
                        if (filtering) {
                            collapsedMatches = if (collapsed) collapsedMatches - group.id else collapsedMatches + group.id
                        } else onToggleSubscriptionCollapsed(group)
                    },
                    onToggleFavorite = { onToggleSubscriptionFavorite(group) },
                    onRefresh = { onRefreshSubscription(group) },
                    onPingGroup = { onPingSubscription(group) },
                    onCancelPing = onCancelPing,
                    onChangeSort = { onChangeSubscriptionSort(group, it) },
                    onRename = {
                        renameTarget = RenameTarget.Group(group)
                        renameInput = group.name
                    },
                    onShareQr = if (!group.isManual && group.url.isNotBlank()) {
                        { qrShareTarget = QrShareTarget(group.name, group.url) }
                    } else null,
                    onDelete = { deleteGroupTarget = group },
                )
            }
            if (!collapsed) {
                if (matches.isEmpty()) item {
                    Text(if (group.isManual) "Добавьте ключ через «+»" else "Обновите подписку через меню группы")
                }
                items(ProfileSorter.sort(matches, group.sortMode), key = { "server_${it.id}" }) { Profile(it) }
            }
        }
        if (library && profiles.isEmpty()) item("empty") {
            Text("В библиотеке пока нет профилей", Modifier.padding(top = 16.dp),
                style = MaterialTheme.typography.titleMedium)
            Button({ showImportDialog = true }, enabled = !isBusy) { Text("Добавить подписку или ключ") }
        }
        if (picking && profiles.isEmpty()) item("empty") {
            Text("Добавьте подписку или ключ в библиотеке.")
        }
    }

    if (showImportDialog) {
        AlertDialog(
            onDismissRequest = { showImportDialog = false },
            title = { Text("Импорт подписок и ключей") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton({ showImportDialog = false; onImportClipboard() }) { Text("Вставить из буфера") }
                    TextButton({ showImportDialog = false; onScanQrCamera() }) { Text("Сканировать QR-код") }
                    TextButton({ showImportDialog = false; onScanQrGallery() }) { Text("Выбрать QR из фото") }
                    OutlinedTextField(
                        value = importInput,
                        onValueChange = { importInput = it },
                        label = { Text("URL, ключи или их смесь построчно") },
                        placeholder = { Text("https://...\nvless://...\nhy2://...") },
                        minLines = 3,
                        maxLines = 6,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = importInput.isNotBlank(),
                    onClick = {
                        val raw = importInput.trim()
                        showImportDialog = false
                        importInput = ""
                        if (raw.isNotEmpty()) {
                            onImportBatch(raw)
                        }
                    },
                ) {
                    Text("Добавить")
                }
            },
            dismissButton = {
                TextButton(onClick = { showImportDialog = false }) {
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
                OutlinedTextField(
                    value = renameInput,
                    onValueChange = { renameInput = it },
                    singleLine = true,
                    label = { Text("Название") },
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                Button(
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
            Text(message + if (disconnectsVpn) " После успешного удаления VPN отключится." else "")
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
    IconButton({ open = true }) { Icon(painterResource(R.drawable.ic_more_vert), description) }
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
            tint = if (active) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SubscriptionGroupHeader(
    collapsed: Boolean,
    group: SubscriptionGroup,
    allProfiles: List<VpnProfile>,
    isBusy: Boolean,
    isPinging: Boolean,
    onToggleCollapse: () -> Unit,
    onToggleFavorite: () -> Unit,
    onRefresh: () -> Unit,
    onPingGroup: () -> Unit,
    onCancelPing: () -> Unit,
    onChangeSort: (ServerSortMode) -> Unit,
    onRename: () -> Unit,
    onShareQr: (() -> Unit)? = null,
    onDelete: () -> Unit,
) {
    var sort by rememberSaveable { mutableStateOf(false) }
    val summary = remember(group, allProfiles) {
        buildList {
            val tested = allProfiles.count { it.pingStatus != PingStatus.UNTESTED }
            val passed = allProfiles.count { it.pingStatus == PingStatus.REACHABLE }
            add(if (tested > 0) "Доступно $passed из $tested проверенных" else "Профилей: ${allProfiles.size}")
            if (!group.isManual && group.totalBytes > 0) {
                add(TrafficStatsFormatter.formatBytes(group.uploadBytes + group.downloadBytes) +
                    " из " + TrafficStatsFormatter.formatBytes(group.totalBytes))
            }
            if (!group.isManual && group.expireEpochSec > 0) {
                val date = java.util.Date(group.expireEpochSec * 1000)
                add("до " + java.text.SimpleDateFormat("dd.MM.yyyy", java.util.Locale.getDefault()).format(date))
            }
        }.joinToString(" · ")
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(MaterialTheme.shapes.medium)
        .background(MaterialTheme.colorScheme.surfaceContainer).padding(horizontal = 12.dp).padding(bottom = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(R.drawable.ic_layers), null, Modifier.padding(end = 8.dp).size(20.dp),
                tint = MaterialTheme.colorScheme.primary)
            Disclosure(group.name, !collapsed, onToggleCollapse, Modifier.weight(1f))
            Favorite(group.isFavorite, group.name, onToggleFavorite)
            Box {
                Actions(if (group.isManual) "Меню группы ${group.name}" else "Меню подписки ${group.name}") {
                    Action(if (isPinging) "Остановить тест" else "URL-тест группы",
                        isPinging || allProfiles.isNotEmpty(), if (isPinging) onCancelPing else onPingGroup)
                    Action("Сортировка · ${group.sortMode.displayName}") { sort = true }
                    if (!group.isManual) Action("Обновить подписку", !isBusy, onRefresh)
                    if (onShareQr != null) Action("Показать QR-код", run = onShareQr)
                    Action("Переименовать", run = onRename)
                    Action("Удалить группу", run = onDelete)
                }
                if (sort) LibraryMenu("Сортировка · ${group.name}", { sort = false }) {
                    ServerSortMode.entries.forEach { mode ->
                        DropdownMenuItem(
                            text = { Text(mode.displayName, color = if (mode == group.sortMode)
                                MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface) },
                            onClick = {
                                sort = false
                                onChangeSort(mode)
                            },
                        )
                    }
                }
            }
        }
        if (!group.isManual && group.totalBytes > 0) {
            val used = group.uploadBytes.toDouble() + group.downloadBytes
            LinearProgressIndicator(
                progress = { (used / group.totalBytes).toFloat().coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            )
        }
        Text(summary, Modifier.padding(bottom = 4.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            maxItemsInEachRow = if (LocalDensity.current.fontScale >= 1.3f) 1 else 2) {
            FilledTonalButton(if (isPinging) onCancelPing else onPingGroup, Modifier.weight(1f),
                enabled = isPinging || allProfiles.isNotEmpty(), contentPadding = PaddingValues(8.dp)) {
                Icon(painterResource(R.drawable.ic_pulse), null, Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text(if (isPinging) "Стоп" else "Пинг всех")
            }
            if (!group.isManual) FilledTonalButton(onRefresh, Modifier.weight(1f),
                enabled = !isBusy, contentPadding = PaddingValues(8.dp)) {
                Icon(painterResource(R.drawable.ic_refresh), null, Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text("Обновить")
            }
        }
    }
}

@Composable
private fun ProfileItem(
    profile: VpnProfile,
    subtitlePrefix: String?,
    isSelected: Boolean,
    activeCaption: String?,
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
    val latency = when {
        isTesting -> "Тест…"
        profile.pingStatus == PingStatus.REACHABLE && profile.latencyMs != null -> "${profile.latencyMs} мс"
        else -> "Пинг"
    }
    val pingNote = if (isTesting) null else profile.pingStatus.failureLabel()
    val caption = listOfNotNull(
        profile.protocol.displayName,
        activeCaption,
        if (isSelected) "Выбран" else null,
        subtitlePrefix,
    ).joinToString(" · ")
    val stacked = LocalDensity.current.fontScale >= 1.3f
    FlowRow(
        Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium)
            .background(if (isSelected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface)
            .clickable(onClickLabel = "Выбрать профиль", onClick = onSelect)
            .semantics { selected = isSelected }
            .padding(start = 12.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.End,
    ) {
        val infoWidth = if (stacked) Modifier.fillMaxWidth() else Modifier.weight(1f)
        Column(infoWidth.padding(vertical = 12.dp, horizontal = 4.dp)) {
            Text(profile.name, style = MaterialTheme.typography.titleSmall)
            Text(caption, style = MaterialTheme.typography.bodySmall,
                color = if (isSelected || activeCaption != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
            if (pingNote != null) Text(pingNote, style = MaterialTheme.typography.bodySmall,
                color = if (profile.pingStatus == PingStatus.CONFIG_ERROR) NullSpacePalette.Error else MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Box(Modifier.sizeIn(minWidth = 48.dp, maxWidth = 88.dp, minHeight = 48.dp)
            .clickable(onClickLabel = "URL-тест профиля", onClick = onPingSingle),
            contentAlignment = Alignment.Center) {
            Text(latency, style = MaterialTheme.typography.labelMedium,
                color = when {
                    isTesting -> NullSpacePalette.Connecting
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                })
        }
        Favorite(profile.isFavorite, profile.name, onToggleFavorite)
        Actions("Меню профиля ${profile.name}") {
            if (profile.pingStatus != PingStatus.UNTESTED) {
                Text(profile.pingMeasurement.details(), Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Action("Проверить (URL-тест)", run = onPingSingle)
            if (onDeepProbe != null) Action("Глубоко проверить", enabled = enableDeepProbe, run = onDeepProbe)
            Action("Показать QR / Копировать", run = onShareQr)
            Action("Переименовать", run = onRename)
            Action("Удалить профиль", run = onDelete)
        }
    }
}

@Composable
private fun QrShareDialog(
    title: String,
    payload: String,
    onCopied: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val qrBitmap by produceState<android.graphics.Bitmap?>(initialValue = null, payload) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            QrCodeHelper.generateQrBitmap(payload, sizePx = 640)
        }
    }
    val loading = qrBitmap == null && payload.isNotBlank() && payload.length <= 2950

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val bmp = qrBitmap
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
                                .size(220.dp),
                        )
                    }
                } else {
                    Text(
                        text = if (loading) "Генерация QR-кода…" else "Слишком длинные данные для QR-кода",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val cm = context.getSystemService(ClipboardManager::class.java)
                    cm?.setPrimaryClip(ClipData.newPlainText(title, payload))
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
