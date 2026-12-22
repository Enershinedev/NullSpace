package com.mirage.vpn.ui

import android.content.ClipboardManager
import android.content.ClipData
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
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
    home: Boolean,
    onLogs: () -> Unit,
    onServers: () -> Unit,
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
    var showImportDialog by remember { mutableStateOf(false) }
    var importInput by remember { mutableStateOf("") }
    var renameTarget by remember { mutableStateOf<RenameTarget?>(null) }
    var renameInput by remember { mutableStateOf("") }
    var deleteProfileTarget by remember { mutableStateOf<VpnProfile?>(null) }
    var deleteGroupTarget by remember { mutableStateOf<SubscriptionGroup?>(null) }
    var qrShareTarget by remember { mutableStateOf<QrShareTarget?>(null) }

    var query by rememberSaveable { mutableStateOf("") }
    var protocol by rememberSaveable { mutableStateOf<ProfileProtocol?>(null) }
    var favorites by rememberSaveable { mutableStateOf(false) }
    var reachable by rememberSaveable { mutableStateOf(false) }
    val filtering = !home && (query.isNotBlank() || protocol != null || favorites || reachable)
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
    val visible = if (home) byGroup else remember(profiles, names, query, protocol, favorites, reachable) {
        val term = query.trim()
        profiles.filter {
            (protocol == null || it.protocol == protocol) &&
                (!favorites || it.isFavorite) &&
                (!reachable || it.pingStatus == PingStatus.REACHABLE) &&
                (it.name.contains(term, true) || it.address.contains(term, true) ||
                    names[it.subscriptionId].orEmpty().contains(term, true))
        }.groupBy { it.subscriptionId }
    }
    val pinned = remember(profiles) {
        ProfileSorter.sort(profiles.filter { it.isFavorite }, ServerSortMode.PING_ASC)
    }
    val focus = LocalFocusManager.current
    val localCollapse = remember(query, protocol, favorites, reachable) { mutableStateMapOf<String, Boolean>() }

    @Composable
    fun Server(profile: VpnProfile, pinnedRow: Boolean = false) {
        ProfileItem(
            profile = profile,
            subtitlePrefix = if (pinnedRow) names[profile.subscriptionId] else null,
            isSelected = selected?.id == profile.id,
            activeCaption = if (running && vpnState.profileId == profile.id) {
                vpnState.labelAt(sessionNowMs).activeProfileCaption
            } else null,
            isTesting = profile.id in testingProfileIds,
            onSelect = {
                focus.clearFocus()
                onSelectProfile(profile)
            },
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

    val homeExpanded = remember { mutableStateMapOf<String, Boolean>() }
    val currentGroup = profiles.firstOrNull { it.id == vpnState.profileId && running }?.subscriptionId
        ?: selected?.subscriptionId
    val homeList = rememberLazyListState()
    val serverList = rememberLazyListState()
    LazyColumn(
        state = if (home) homeList else serverList,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        item("header") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (home) Image(painterResource(R.drawable.ic_brand), null,
                    Modifier.padding(end = 8.dp).size(32.dp))
                Text(if (home) "NullSpace" else "Серверы", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold)
                IconButton(onLogs) { Icon(painterResource(R.drawable.ic_tab_logs), "Логи") }
                FilledTonalIconButton({ showImportDialog = true }, enabled = !isBusy) {
                    Icon(painterResource(R.drawable.ic_add), "Добавить подписку или профиль")
                }
                Actions("Действия с серверами") {
                    Action("Подключить самый быстрый", !isBusy && !isPinging && profiles.isNotEmpty(), onAutoSelectFastest)
                    Action("URL-тест всех серверов", !isPinging && profiles.isNotEmpty(), onPingAll)
                    Action("Вставить из буфера", !isBusy, onImportClipboard)
                    Action("Сканировать QR-код", !isBusy, onScanQrCamera)
                }
            }
        }
        if (home) item("connection") {
            ConnectionPanel(
                vpnState, sessionNowMs, selected, profiles.firstOrNull { it.id == vpnState.profileId },
                trafficStats, dns, needsReconnect, needsBaseReturn, tunnelLatencyText,
                onToggleConnect, onReconnectNow, onActiveTunnelTest, { showImportDialog = true },
                onServers, onPingSingleProfile, testingProfileIds,
            )
        }
        if (isBusy || isPinging) {
            item("progress") {
                if (isPinging) TextButton(onCancelPing) { Text("Остановить проверку") }
                else Text("Обработка данных…", Modifier.padding(8.dp), color = NullSpacePalette.Connecting)
            }
        }
        if (!home && profiles.isNotEmpty()) {
            item("search") {
                TextField(
                    query, { query = it }, Modifier.fillMaxWidth().padding(top = 8.dp),
                    placeholder = { Text("Найти сервер или группу") },
                    singleLine = true,
                    leadingIcon = { Icon(painterResource(R.drawable.ic_search), null) },
                    trailingIcon = {
                        if (query.isNotEmpty()) IconButton({ query = "" }) {
                            Icon(painterResource(R.drawable.ic_close), "Очистить поиск")
                        }
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
                    shape = MaterialTheme.shapes.medium,
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = NullSpacePalette.CardSurface,
                        unfocusedContainerColor = NullSpacePalette.CardSurface,
                        focusedIndicatorColor = Color.Transparent,
                        unfocusedIndicatorColor = Color.Transparent,
                    ),
                )
                Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
                    FilterChip(favorites, { favorites = !favorites }, {
                        Icon(painterResource(if (favorites) R.drawable.ic_star_filled else R.drawable.ic_star_outline),
                            "Только избранные", Modifier.size(20.dp))
                    })
                    ProfileProtocol.entries.filter { type -> profiles.any { it.protocol == type } }.forEach { type ->
                        FilterChip(protocol == type, { protocol = type.takeUnless { protocol == it } },
                            { Text(type.displayName) })
                    }
                    FilterChip(reachable, { reachable = !reachable }, { Text("Доступные") })
                }
                if (visible.isEmpty()) {
                    Text("Серверы не найдены", style = MaterialTheme.typography.titleMedium)
                    TextButton({
                        query = ""
                        favorites = false
                        reachable = false
                        protocol = null
                        focus.clearFocus()
                    }) { Text("Сбросить поиск и фильтры") }
                }
            }
        }
        if (!home && !filtering && pinned.isNotEmpty()) {
            item("pinned") {
                Disclosure("Избранное", !favoritesCollapsed, onToggleFavoritesCollapsed)
            }
            if (!favoritesCollapsed) items(pinned, key = { "pin_${it.id}" }) { Server(it, true) }
        }
        groups.forEach { group ->
            if (home && group.id != currentGroup) return@forEach
            val matches = visible[group.id].orEmpty()
            if (filtering && matches.isEmpty()) return@forEach
            val collapsed = when {
                home -> homeExpanded[group.id] != true
                filtering -> localCollapse[group.id] == true
                else -> group.isCollapsed
            }
            item("group_${group.id}") {
                SubscriptionGroupHeader(
                    group = group,
                    collapsed = collapsed,
                    allProfiles = byGroup[group.id].orEmpty(),
                    isBusy = isBusy,
                    isPinging = isPinging,
                    onToggleCollapse = {
                        when {
                            home -> homeExpanded[group.id] = collapsed
                            filtering -> localCollapse[group.id] = !collapsed
                            else -> onToggleSubscriptionCollapsed(group)
                        }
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
                items(ProfileSorter.sort(matches, group.sortMode), key = { "server_${it.id}" }) { Server(it) }
            }
        }
        if (home) item("quick_import") {
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                FilledTonalButton({ showImportDialog = true }, Modifier.weight(1f), enabled = !isBusy,
                    contentPadding = PaddingValues(8.dp)) {
                    Icon(painterResource(R.drawable.ic_add), null, Modifier.size(18.dp))
                    Text("Добавить")
                }
                TextButton(onImportClipboard, Modifier.weight(1f), enabled = !isBusy,
                    contentPadding = PaddingValues(4.dp)) {
                    Icon(painterResource(R.drawable.ic_clipboard), null, Modifier.size(18.dp))
                    Text("Из буфера")
                }
                FilledTonalIconButton(onScanQrCamera, enabled = !isBusy) {
                    Icon(painterResource(R.drawable.ic_qr), "Сканировать QR-код")
                }
            }
        }
        if (!home && groups.isEmpty()) item {
            Text("Нет серверов. Добавьте подписку или ключ через «+».")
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
            is RenameTarget.Group -> "Переименовать подписку"
            is RenameTarget.Profile -> "Переименовать сервер"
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
            title = "Удалить сервер?",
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
            title = "Удалить подписку?",
            message = "«${group.name}» и все её серверы (${groupProfiles.size}) будут удалены.",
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
private fun Actions(description: String, content: @Composable ActionMenu.() -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton({ open = true }) { Icon(painterResource(R.drawable.ic_more_vert), description) }
        DropdownMenu(open, { open = false }) {
            ActionMenu { open = false }.content()
        }
    }
}

@Composable
private fun Favorite(active: Boolean, label: String, toggle: () -> Unit) {
    IconToggleButton(active, { toggle() }) {
        Icon(
            painterResource(if (active) R.drawable.ic_star_filled else R.drawable.ic_star_outline),
            "Избранное, $label", Modifier.size(20.dp),
            tint = if (active) NullSpacePalette.FavoriteGold else NullSpacePalette.TextMuted,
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
    var sort by remember { mutableStateOf(false) }
    val summary = remember(group, allProfiles) {
        buildList {
            val tested = allProfiles.count { it.pingStatus != PingStatus.UNTESTED }
            val passed = allProfiles.count { it.pingStatus == PingStatus.REACHABLE }
            add(if (tested > 0) "Доступно $passed из $tested проверенных" else "Серверов: ${allProfiles.size}")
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
        .background(NullSpacePalette.CardSurface).padding(horizontal = 12.dp).padding(bottom = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(R.drawable.ic_layers), null, Modifier.padding(end = 8.dp).size(20.dp),
                tint = MaterialTheme.colorScheme.primary)
            Disclosure(group.name, !collapsed, onToggleCollapse, Modifier.weight(1f), compact = true)
            Favorite(group.isFavorite, group.name, onToggleFavorite)
            Box {
                Actions("Меню подписки ${group.name}") {
                    Action(if (isPinging) "Остановить тест" else "URL-тест группы",
                        isPinging || allProfiles.isNotEmpty(), if (isPinging) onCancelPing else onPingGroup)
                    Action("Сортировка · ${group.sortMode.displayName}") { sort = true }
                    if (!group.isManual) Action("Обновить подписку", !isBusy, onRefresh)
                    if (onShareQr != null) Action("Показать QR-код", run = onShareQr)
                    Action("Переименовать", run = onRename)
                    Action("Удалить группу", run = onDelete)
                }
                DropdownMenu(sort, { sort = false }) {
                    ServerSortMode.entries.forEach { mode ->
                        DropdownMenuItem(
                            text = { Text(mode.displayName, color = if (mode == group.sortMode)
                                MaterialTheme.colorScheme.primary else NullSpacePalette.TextPrimary) },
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
            color = NullSpacePalette.TextSecondary, style = MaterialTheme.typography.bodySmall)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
    Row(
        Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium)
            .background(if (isSelected) NullSpacePalette.ServerSelectedSurface else NullSpacePalette.ServerSurface)
            .clickable(onClickLabel = "Выбрать сервер", onClick = onSelect)
            .semantics { selected = isSelected }
            .padding(start = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(vertical = 12.dp, horizontal = 4.dp)) {
            Text(profile.name, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleSmall)
            Text(caption, style = MaterialTheme.typography.bodySmall,
                color = if (isSelected || activeCaption != null) MaterialTheme.colorScheme.primary else NullSpacePalette.TextSecondary,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (pingNote != null) Text(pingNote, style = MaterialTheme.typography.bodySmall,
                color = if (profile.pingStatus == PingStatus.CONFIG_ERROR) NullSpacePalette.Error else NullSpacePalette.TextSecondary)
        }
        Box(Modifier.sizeIn(minWidth = 48.dp, maxWidth = 88.dp, minHeight = 48.dp)
            .clickable(onClickLabel = "URL-тест сервера", onClick = onPingSingle),
            contentAlignment = Alignment.Center) {
            Text(latency, style = MaterialTheme.typography.labelMedium,
                color = when {
                    isTesting -> NullSpacePalette.Connecting
                    else -> NullSpacePalette.TextSecondary
                })
        }
        Favorite(profile.isFavorite, profile.name, onToggleFavorite)
        Actions("Меню сервера ${profile.name}") {
            if (profile.pingStatus != PingStatus.UNTESTED) {
                Text(profile.pingMeasurement.details(), Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.bodySmall, color = NullSpacePalette.TextSecondary)
            }
            Action("Проверить (URL-тест)", run = onPingSingle)
            if (onDeepProbe != null) Action("Глубоко проверить", enabled = enableDeepProbe, run = onDeepProbe)
            Action("Показать QR / Копировать", run = onShareQr)
            Action("Переименовать", run = onRename)
            Action("Удалить сервер", run = onDelete)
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
                        color = NullSpacePalette.TextSecondary,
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
