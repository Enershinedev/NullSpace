package com.mirage.vpn.ui

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mirage.vpn.R
import com.mirage.vpn.data.PingStatus
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.ProfileSorter
import com.mirage.vpn.data.ServerSortMode
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.SubscriptionManager
import com.mirage.vpn.data.TrafficStatsFormatter
import com.mirage.vpn.data.TrafficStatsSnapshot
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.data.ConnectionHealth
import com.mirage.vpn.data.VpnStatusSnapshot
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class ProtocolFilter(val label: String) {
    ALL("Все"),
    VLESS("VLESS"),
    HY2("Hysteria 2"),
    OTHER("Другие"),
}

private sealed interface RenameTarget {
    data class Group(val group: SubscriptionGroup) : RenameTarget
    data class Profile(val profile: VpnProfile) : RenameTarget
}

private data class QrShareTarget(
    val title: String,
    val payload: String,
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun HomeScreen(
    vpnState: VpnStatusSnapshot,
    trafficStats: TrafficStatsSnapshot,
    needsReconnect: Boolean,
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
    var deleteGroupTarget by remember { mutableStateOf<SubscriptionGroup?>(null) }
    var qrShareTarget by remember { mutableStateOf<QrShareTarget?>(null) }

    var searchQuery by remember { mutableStateOf("") }
    var searchExpanded by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf(ProtocolFilter.ALL) }
    var onlyReachable by remember { mutableStateOf(false) }

    val selectedProfile = profiles.firstOrNull { it.id == selectedProfileId } ?: profiles.firstOrNull()
    val isConnected = vpnState.state == VpnConnectionState.RUNNING
    val orderedGroups = remember(subscriptions) {
        SubscriptionManager.orderedSubscriptions(subscriptions)
    }
    val subNameById = remember(subscriptions) {
        subscriptions.associate { it.id to it.name }
    }

    val filteredProfiles = remember(profiles, searchQuery, filter, onlyReachable) {
        profiles.filter { p ->
            val matchesQuery = searchQuery.isBlank() ||
                p.name.contains(searchQuery, ignoreCase = true) ||
                p.address.contains(searchQuery, ignoreCase = true)
            val matchesFilter = when (filter) {
                ProtocolFilter.ALL -> true
                ProtocolFilter.VLESS -> p.protocol == ProfileProtocol.VLESS
                ProtocolFilter.HY2 -> p.protocol == ProfileProtocol.HYSTERIA2
                ProtocolFilter.OTHER -> p.protocol != ProfileProtocol.VLESS && p.protocol != ProfileProtocol.HYSTERIA2
            }
            val matchesReachable = !onlyReachable || p.pingStatus == PingStatus.REACHABLE
            matchesQuery && matchesFilter && matchesReachable
        }
    }

    val favoriteProfiles = remember(filteredProfiles) {
        ProfileSorter.sort(filteredProfiles.filter { it.isFavorite }, ServerSortMode.PING_ASC)
    }
    val profilesBySub = remember(profiles) {
        profiles.groupBy { it.subscriptionId }
    }
    val filteredBySub = remember(filteredProfiles) {
        filteredProfiles.groupBy { it.subscriptionId }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MiragePalette.Background),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        item(key = "brand_header") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 2.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "NullSpace",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = MiragePalette.TextPrimary,
                    maxLines = 1,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Surface(
                        color = MiragePalette.CardSurface,
                        shape = MaterialTheme.shapes.small,
                        border = BorderStroke(1.dp, MiragePalette.BorderSubtle),
                    ) {
                        Text(
                            text = if (subscriptions.isEmpty()) "нет подписок" else "подписок: ${subscriptions.size}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MiragePalette.TextSecondary,
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                    Surface(
                        color = MiragePalette.CardSurface,
                        shape = MaterialTheme.shapes.small,
                        border = BorderStroke(1.dp, MiragePalette.BorderSubtle),
                        modifier = Modifier
                            .clip(MaterialTheme.shapes.small)
                            .clickable(enabled = !isBusy) { showImportDialog = true },
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_add),
                            contentDescription = "Импорт подписок и ключей",
                            tint = MiragePalette.Primary,
                            modifier = Modifier
                                .padding(6.dp)
                                .size(18.dp),
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
        }

        if (needsReconnect) {
            item(key = "reconnect_banner") {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium,
                    colors = CardDefaults.cardColors(containerColor = MiragePalette.CardSurface),
                    border = BorderStroke(1.dp, MiragePalette.Connecting),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Настройки изменены. Переподключите VPN.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MiragePalette.Connecting,
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 8.dp),
                        )
                        OutlinedButton(
                            onClick = onReconnectNow,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        ) {
                            Text("Применить", maxLines = 1)
                        }
                    }
                }
            }
        }

        item(key = "hero") {
            ConnectionHeroCard(
                vpnState = vpnState,
                trafficStats = trafficStats,
                selectedProfile = selectedProfile,
                tunnelLatencyText = tunnelLatencyText,
                onToggleConnect = onToggleConnect,
                onActiveTunnelTest = onActiveTunnelTest,
            )
            Spacer(modifier = Modifier.height(6.dp))
        }

        if (isBusy || isPinging) {
            item(key = "progress") {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small),
                )
            }
        }

        item(key = "actions") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedButton(
                    onClick = onAutoSelectFastest,
                    enabled = !isBusy && !isPinging && profiles.isNotEmpty(),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 9.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_bolt),
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Авто", style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                OutlinedButton(
                    onClick = onImportClipboard,
                    enabled = !isBusy,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 9.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_clipboard),
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Буфер", style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                OutlinedButton(
                    onClick = onScanQrCamera,
                    enabled = !isBusy,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 9.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_qr),
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("QR", style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                OutlinedButton(
                    onClick = if (isPinging) onCancelPing else onPingAll,
                    enabled = isPinging || (!isBusy && profiles.isNotEmpty()),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 9.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_speed),
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = if (isPinging) "Стоп" else "Пинг",
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
        }

        item(key = "search_and_filter") {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        items(ProtocolFilter.entries, key = { it.name }) { item ->
                            FilterChip(
                                selected = filter == item,
                                onClick = { filter = item },
                                label = { Text(item.label, maxLines = 1) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                ),
                            )
                        }
                        item(key = "only_reachable") {
                            FilterChip(
                                selected = onlyReachable,
                                onClick = { onlyReachable = !onlyReachable },
                                label = { Text("Рабочие", maxLines = 1) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MiragePalette.Connected.copy(alpha = 0.18f),
                                    selectedLabelColor = MiragePalette.Connected,
                                ),
                            )
                        }
                    }
                    IconButton(
                        onClick = {
                            if (searchExpanded && searchQuery.isNotEmpty()) {
                                searchQuery = ""
                            } else {
                                searchExpanded = !searchExpanded
                            }
                        },
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(
                            painter = painterResource(if (searchExpanded || searchQuery.isNotEmpty()) R.drawable.ic_close else R.drawable.ic_search),
                            contentDescription = "Поиск",
                            tint = if (searchExpanded || searchQuery.isNotEmpty()) MiragePalette.Primary else MiragePalette.TextSecondary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                if (searchExpanded || searchQuery.isNotEmpty()) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        placeholder = { Text("Поиск сервера (${profiles.size})", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        singleLine = true,
                        shape = MaterialTheme.shapes.medium,
                        trailingIcon = if (searchQuery.isNotEmpty()) {
                            {
                                IconButton(onClick = { searchQuery = "" }) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_close),
                                        contentDescription = "Очистить",
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }
                        } else null,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }

        if (favoriteProfiles.isNotEmpty()) {
            item(key = "fav_spacer") {
                Spacer(modifier = Modifier.height(10.dp))
            }
            item(key = "fav_header") {
                FavoritesHeaderCard(
                    collapsed = favoritesCollapsed,
                    onToggleCollapse = onToggleFavoritesCollapsed,
                )
            }
            if (!favoritesCollapsed) {
                items(favoriteProfiles, key = { "fav_${it.id}" }) { profile ->
                    ProfileItem(
                        profile = profile,
                        subtitlePrefix = subNameById[profile.subscriptionId],
                        isSelected = profile.id == selectedProfile?.id,
                        isActivelyConnected = isConnected && profile.id == vpnState.profileId,
                        isTesting = profile.id in testingProfileIds,
                        modifier = Modifier
                            .padding(start = 6.dp)
                            .animateItem(),
                        onSelect = { onSelectProfile(profile) },
                        onToggleFavorite = { onToggleProfileFavorite(profile) },
                        onPingSingle = { onPingSingleProfile(profile) },
                        onRename = {
                            renameTarget = RenameTarget.Profile(profile)
                            renameInput = profile.name
                        },
                        onShareQr = {
                            val payload = profile.rawUri.ifBlank { profile.configJson }
                            qrShareTarget = QrShareTarget(profile.name, payload)
                        },
                        onDelete = { onDeleteProfile(profile) },
                    )
                }
            }
        }

        if (orderedGroups.isEmpty()) {
            item(key = "empty") {
                Spacer(modifier = Modifier.height(10.dp))
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MiragePalette.CardSurface),
                    border = BorderStroke(1.dp, MiragePalette.CardBorder),
                ) {
                    Text(
                        text = "Нет подписок и серверов. Нажмите «Буфер» или «Импорт» и вставьте ссылку на подписку или ключи.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MiragePalette.TextSecondary,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        } else {
            orderedGroups.forEach { group ->
                val allGroupProfiles = profilesBySub[group.id].orEmpty()
                val rawFiltered = filteredBySub[group.id].orEmpty()
                val sortedGroupProfiles = ProfileSorter.sort(rawFiltered, group.sortMode)

                item(key = "sub_gap_${group.id}") {
                    Spacer(modifier = Modifier.height(12.dp))
                }

                if (group.isCollapsed) {
                    item(key = "sub_hdr_${group.id}") {
                        SubscriptionGroupHeader(
                            group = group,
                            allProfiles = allGroupProfiles,
                            isBusy = isBusy,
                            isPinging = isPinging,
                            onToggleCollapse = { onToggleSubscriptionCollapsed(group) },
                            onToggleFavorite = { onToggleSubscriptionFavorite(group) },
                            onRefresh = { onRefreshSubscription(group) },
                            onPingGroup = { onPingSubscription(group) },
                            onCancelPing = onCancelPing,
                            onChangeSort = { mode -> onChangeSubscriptionSort(group, mode) },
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
                } else {
                    stickyHeader(key = "sub_hdr_${group.id}") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(MiragePalette.Background)
                                .padding(bottom = 2.dp),
                        ) {
                            SubscriptionGroupHeader(
                                group = group,
                                allProfiles = allGroupProfiles,
                                isBusy = isBusy,
                                isPinging = isPinging,
                                onToggleCollapse = { onToggleSubscriptionCollapsed(group) },
                                onToggleFavorite = { onToggleSubscriptionFavorite(group) },
                                onRefresh = { onRefreshSubscription(group) },
                                onPingGroup = { onPingSubscription(group) },
                                onCancelPing = onCancelPing,
                                onChangeSort = { mode -> onChangeSubscriptionSort(group, mode) },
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
                    }

                    if (sortedGroupProfiles.isEmpty()) {
                        item(key = "sub_empty_${group.id}") {
                            Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 6.dp),
                                shape = MaterialTheme.shapes.medium,
                                color = MiragePalette.ServerSurface,
                                border = BorderStroke(1.dp, MiragePalette.ServerBorder),
                            ) {
                                Text(
                                    text = if (allGroupProfiles.isEmpty()) {
                                        "В этой группе пока нет серверов."
                                    } else {
                                        "Нет серверов по текущему фильтру."
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MiragePalette.TextSecondary,
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                )
                            }
                        }
                    } else {
                        items(sortedGroupProfiles, key = { "grp_${group.id}_${it.id}" }) { profile ->
                            ProfileItem(
                                profile = profile,
                                subtitlePrefix = null,
                                isSelected = profile.id == selectedProfile?.id,
                                isActivelyConnected = isConnected && profile.id == vpnState.profileId,
                                isTesting = profile.id in testingProfileIds,
                                modifier = Modifier
                                    .padding(start = 6.dp)
                                    .animateItem(),
                                onSelect = { onSelectProfile(profile) },
                                onToggleFavorite = { onToggleProfileFavorite(profile) },
                                onPingSingle = { onPingSingleProfile(profile) },
                                onRename = {
                                    renameTarget = RenameTarget.Profile(profile)
                                    renameInput = profile.name
                                },
                                onShareQr = {
                                    val payload = profile.rawUri.ifBlank { profile.configJson }
                                    qrShareTarget = QrShareTarget(profile.name, payload)
                                },
                                onDelete = { onDeleteProfile(profile) },
                            )
                        }
                    }
                }
            }
        }
    }

    if (showImportDialog) {
        AlertDialog(
            onDismissRequest = { showImportDialog = false },
            title = { Text("Импорт подписок и ключей") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = {
                                showImportDialog = false
                                onScanQrCamera()
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_qr),
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Камера QR", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        OutlinedButton(
                            onClick = {
                                showImportDialog = false
                                onScanQrGallery()
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("QR из фото", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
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

    deleteGroupTarget?.let { group ->
        val count = profilesBySub[group.id]?.size ?: 0
        AlertDialog(
            onDismissRequest = { deleteGroupTarget = null },
            title = { Text("Удалить подписку?") },
            text = {
                Text("«${group.name}» и все её серверы ($count) будут удалены.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        onDeleteSubscription(group)
                        deleteGroupTarget = null
                    },
                ) {
                    Text("Удалить")
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteGroupTarget = null }) {
                    Text("Отмена")
                }
            },
        )
    }
}

@Composable
private fun ConnectionHeroCard(
    vpnState: VpnStatusSnapshot,
    trafficStats: TrafficStatsSnapshot,
    selectedProfile: VpnProfile?,
    tunnelLatencyText: String?,
    onToggleConnect: () -> Unit,
    onActiveTunnelTest: () -> Unit,
) {
    val isConnected = vpnState.state == VpnConnectionState.RUNNING
    val isStarting = vpnState.state == VpnConnectionState.STARTING
    val isStopping = vpnState.state == VpnConnectionState.STOPPING
    val hasError = !vpnState.errorMessage.isNullOrBlank() && vpnState.state == VpnConnectionState.STOPPED

    var sessionNowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(isConnected, vpnState.connectedSinceMs) {
        if (!isConnected || vpnState.connectedSinceMs <= 0L) return@LaunchedEffect
        while (true) {
            sessionNowMs = System.currentTimeMillis()
            delay(1_000L)
        }
    }
    val sessionDurationText = if (isConnected && vpnState.connectedSinceMs > 0L) {
        TrafficStatsFormatter.formatDuration(sessionNowMs - vpnState.connectedSinceMs)
    } else {
        null
    }

    val health = vpnState.health
    val hasStatus = (isConnected || isStarting) && health != ConnectionHealth.HEALTHY
    val awaitingConfirmation = !hasStatus && isConnected && sessionNowMs - vpnState.updatedAtMs > 15_000L
    val targetAccentColor = when {
        hasStatus && health.failed -> MiragePalette.Error
        hasStatus && health != ConnectionHealth.RESTORED -> MiragePalette.Connecting
        awaitingConfirmation -> MiragePalette.Connecting
        isConnected -> MiragePalette.Connected
        isStarting || isStopping -> MiragePalette.Connecting
        hasError -> MiragePalette.Error
        else -> MiragePalette.Primary
    }
    val accentColor by animateColorAsState(
        targetValue = targetAccentColor,
        animationSpec = tween(durationMillis = 280),
        label = "hero_accent",
    )

    val buttonEnabled = !isStopping && (isConnected || isStarting || selectedProfile != null)
    val actionLabel = when (vpnState.state) {
        VpnConnectionState.RUNNING -> "Отключить"
        VpnConnectionState.STARTING -> "Отменить"
        VpnConnectionState.STOPPING -> "Отключение…"
        VpnConnectionState.STOPPED -> "Подключить"
    }
    val statusTitle = when {
        hasStatus -> health.title
        awaitingConfirmation -> "Проверяем соединение…"
        isConnected -> "Туннель активен"
        isStarting -> "Подключение…"
        isStopping -> "Отключение…"
        hasError -> "Ошибка подключения"
        else -> "Отключено"
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MiragePalette.CardSurface),
        border = BorderStroke(1.dp, accentColor.copy(alpha = if (isConnected) 0.55f else 0.25f)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f),
                ) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(accentColor),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (!hasStatus && sessionDurationText != null) "$statusTitle • $sessionDurationText" else statusTitle,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = if (hasStatus) 3 else 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (isConnected) {
                    Surface(
                        color = accentColor.copy(alpha = 0.14f),
                        shape = MaterialTheme.shapes.small,
                    ) {
                        Text(
                            text = "${vpnState.engineName} • MTU ${vpnState.mtu}",
                            style = MaterialTheme.typography.labelSmall,
                            color = accentColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }
            }

            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(108.dp)
                    .clip(CircleShape)
                    .background(accentColor.copy(alpha = if (isConnected) 0.10f else 0.04f)),
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(96.dp)
                        .clip(CircleShape)
                        .background(accentColor.copy(alpha = if (buttonEnabled) 0.14f else 0.05f))
                        .border(2.dp, accentColor.copy(alpha = if (buttonEnabled) 0.78f else 0.22f), CircleShape)
                        .clickable(
                            enabled = buttonEnabled,
                            role = Role.Button,
                            onClick = onToggleConnect,
                        )
                        .semantics { contentDescription = actionLabel },
                ) {
                    if (isStarting || isStopping) {
                        CircularProgressIndicator(
                            color = accentColor,
                            strokeWidth = 3.dp,
                            modifier = Modifier.size(84.dp),
                        )
                    }
                    Icon(
                        painter = painterResource(R.drawable.ic_power),
                        contentDescription = null,
                        tint = if (buttonEnabled) accentColor else MiragePalette.Disconnected,
                        modifier = Modifier.size(36.dp),
                    )
                }
            }

            Text(
                text = actionLabel,
                style = MaterialTheme.typography.labelLarge,
                color = if (buttonEnabled) accentColor else MiragePalette.Disconnected,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )

            if (isConnected) {
                Surface(
                    color = MiragePalette.ServerSurface,
                    shape = MaterialTheme.shapes.medium,
                    border = BorderStroke(1.dp, MiragePalette.ServerBorder),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "↓ ${TrafficStatsFormatter.formatRate(trafficStats.rxBytesPerSec)}",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = MiragePalette.Connected,
                                maxLines = 1,
                            )
                            Text(
                                text = "Всего: ${TrafficStatsFormatter.formatBytes(trafficStats.rxBytes)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MiragePalette.TextSecondary,
                                maxLines = 1,
                            )
                        }
                        Column(
                            horizontalAlignment = Alignment.End,
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = "↑ ${TrafficStatsFormatter.formatRate(trafficStats.txBytesPerSec)}",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = MiragePalette.Primary,
                                maxLines = 1,
                            )
                            Text(
                                text = "Всего: ${TrafficStatsFormatter.formatBytes(trafficStats.txBytes)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MiragePalette.TextSecondary,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }

            Surface(
                color = MiragePalette.ServerSurface,
                shape = MaterialTheme.shapes.medium,
                border = BorderStroke(1.dp, MiragePalette.ServerBorder),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = when {
                                isConnected -> vpnState.profileName.ifBlank { selectedProfile?.name.orEmpty() }
                                selectedProfile != null -> selectedProfile.name
                                else -> "Профиль не выбран"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val meta = when {
                            isConnected && vpnState.socksPort == 0 -> "Трафик заблокирован"
                            isConnected -> "SOCKS5 127.0.0.1:${vpnState.socksPort}"
                            selectedProfile != null -> "${selectedProfile.protocol.displayName} • ${selectedProfile.address}:${selectedProfile.port}"
                            else -> "Импортируйте подписку или ключ"
                        }
                        Text(
                            text = meta,
                            style = MaterialTheme.typography.bodySmall,
                            color = MiragePalette.TextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (isConnected && vpnState.socksPort > 0) {
                        Spacer(modifier = Modifier.width(8.dp))
                        OutlinedButton(
                            onClick = onActiveTunnelTest,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            Text(
                                text = tunnelLatencyText ?: "URL-тест",
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }

            if (isConnected) {
                val alwaysOn = if (vpnState.alwaysOn) "вкл." else "выкл."
                val lockdown = if (vpnState.lockdown) "вкл." else "выкл."
                Text(
                    text = listOf("Постоянная VPN $alwaysOn • Блокировка без VPN $lockdown", vpnState.networkNotice)
                        .filter { it.isNotBlank() }.joinToString("\n"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MiragePalette.TextSecondary,
                )
            }
            if (!vpnState.errorMessage.isNullOrBlank()) {
                Surface(
                    color = MiragePalette.ErrorContainer,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = vpnState.errorMessage,
                        color = MiragePalette.OnErrorContainer,
                        style = MaterialTheme.typography.bodySmall,
                        softWrap = true,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun FavoritesHeaderCard(
    collapsed: Boolean,
    onToggleCollapse: () -> Unit,
) {
    val chevronRotation by animateFloatAsState(
        targetValue = if (collapsed) -90f else 0f,
        animationSpec = tween(durationMillis = 200),
        label = "fav_chevron",
    )
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggleCollapse),
        shape = MaterialTheme.shapes.medium,
        color = MiragePalette.CardSurface,
        border = BorderStroke(1.dp, MiragePalette.FavoriteGold.copy(alpha = 0.45f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .fillMaxHeight()
                    .background(MiragePalette.FavoriteGold),
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_star_filled),
                    contentDescription = null,
                    tint = MiragePalette.FavoriteGold,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Избранное",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    painter = painterResource(R.drawable.ic_chevron_down),
                    contentDescription = if (collapsed) "Развернуть" else "Свернуть",
                    tint = MiragePalette.TextSecondary,
                    modifier = Modifier
                        .size(20.dp)
                        .rotate(chevronRotation),
                )
            }
        }
    }
}

@Composable
private fun SubscriptionGroupHeader(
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
    val groupAccent = when {
        group.isFavorite -> MiragePalette.FavoriteGold
        group.isManual -> MiragePalette.AccentViolet
        else -> MiragePalette.Primary
    }
    val chevronRotation by animateFloatAsState(
        targetValue = if (group.isCollapsed) -90f else 0f,
        animationSpec = tween(durationMillis = 200),
        label = "sub_chevron_${group.id}",
    )

    if (group.isCollapsed) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggleCollapse),
            shape = MaterialTheme.shapes.medium,
            color = MiragePalette.SubscriptionCollapsed,
            border = BorderStroke(
                1.dp,
                if (group.isFavorite) MiragePalette.FavoriteGold.copy(alpha = 0.45f) else MiragePalette.CardBorder,
            ),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .width(3.dp)
                        .fillMaxHeight()
                        .background(groupAccent),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 13.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = group.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MiragePalette.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    val testedCollapsed = allProfiles.count { it.pingStatus != PingStatus.UNTESTED }
                    val reachableCollapsed = allProfiles.count { it.pingStatus == PingStatus.REACHABLE }
                    val badgeText = if (testedCollapsed > 0) "$reachableCollapsed/${allProfiles.size}" else "${allProfiles.size}"
                    Surface(
                        color = MiragePalette.SurfaceElevated,
                        shape = MaterialTheme.shapes.small,
                    ) {
                        Text(
                            text = badgeText,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (testedCollapsed > 0 && reachableCollapsed > 0) MiragePalette.Connected else MiragePalette.TextSecondary,
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Icon(
                        painter = painterResource(R.drawable.ic_chevron_down),
                        contentDescription = "Развернуть",
                        tint = MiragePalette.TextSecondary,
                        modifier = Modifier
                            .size(20.dp)
                            .rotate(chevronRotation),
                    )
                }
            }
        }
        return
    }

    val dateFormatter = remember { SimpleDateFormat("dd.MM.yyyy", Locale.getDefault()) }
    var showMenu by remember { mutableStateOf(false) }
    var showSortMenu by remember { mutableStateOf(false) }

    val testedCount = allProfiles.count { it.pingStatus != PingStatus.UNTESTED }
    val reachableCount = allProfiles.count { it.pingStatus == PingStatus.REACHABLE }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MiragePalette.CardSurface),
        border = BorderStroke(
            width = 1.dp,
            color = if (group.isFavorite) MiragePalette.FavoriteGold.copy(alpha = 0.5f) else MiragePalette.CardBorder,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min),
        ) {
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .fillMaxHeight()
                    .background(groupAccent),
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 10.dp, end = 6.dp, top = 8.dp, bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .clip(MaterialTheme.shapes.small)
                            .clickable(onClick = onToggleCollapse)
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_chevron_down),
                            contentDescription = "Свернуть",
                            tint = MiragePalette.TextSecondary,
                            modifier = Modifier
                                .size(20.dp)
                                .rotate(chevronRotation),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = group.name,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MiragePalette.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    IconButton(
                        onClick = onToggleFavorite,
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(
                            painter = painterResource(if (group.isFavorite) R.drawable.ic_star_filled else R.drawable.ic_star_outline),
                            contentDescription = "Избранная подписка",
                            tint = if (group.isFavorite) MiragePalette.FavoriteGold else MiragePalette.TextSecondary,
                            modifier = Modifier.size(18.dp),
                        )
                    }

                    Box {
                        IconButton(
                            onClick = { showMenu = true },
                            modifier = Modifier.size(36.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_more_vert),
                                contentDescription = "Действия с подпиской",
                                tint = MiragePalette.TextSecondary,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        DropdownMenu(
                            expanded = showMenu,
                            onDismissRequest = { showMenu = false },
                        ) {
                            if (!group.isManual && group.url.isNotBlank()) {
                                DropdownMenuItem(
                                    text = { Text("Обновить") },
                                    enabled = !isBusy,
                                    onClick = {
                                        showMenu = false
                                        onRefresh()
                                    },
                                )
                            }
                            if (onShareQr != null) {
                                DropdownMenuItem(
                                    text = { Text("Показать QR") },
                                    onClick = {
                                        showMenu = false
                                        onShareQr()
                                    },
                                )
                            }
                            DropdownMenuItem(
                                text = { Text("Переименовать") },
                                onClick = {
                                    showMenu = false
                                    onRename()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Удалить", color = MiragePalette.Error) },
                                onClick = {
                                    showMenu = false
                                    onDelete()
                                },
                            )
                        }
                    }
                }

                val trafficText = if (!group.isManual && group.totalBytes > 0L) {
                    val usedGb = (group.uploadBytes + group.downloadBytes) / (1024.0 * 1024.0 * 1024.0)
                    val totalGb = group.totalBytes / (1024.0 * 1024.0 * 1024.0)
                    String.format(Locale.US, "%.1f / %.0f ГБ", usedGb, totalGb)
                } else {
                    ""
                }
                val expireText = if (!group.isManual && group.expireEpochSec > 0L) {
                    "до ${dateFormatter.format(Date(group.expireEpochSec * 1000L))}"
                } else {
                    ""
                }
                val healthText = when {
                    testedCount == 0 -> ""
                    reachableCount == 0 -> "нет рабочих серверов"
                    else -> "рабочих: $reachableCount из ${allProfiles.size}"
                }
                val metaLine = listOf(trafficText, expireText, healthText).filter { it.isNotEmpty() }.joinToString(" • ")
                if (metaLine.isNotEmpty()) {
                    val metaColor = if (testedCount > 0 && reachableCount == 0) {
                        MiragePalette.Error
                    } else if (testedCount > 0 && reachableCount > 0) {
                        MiragePalette.Connected
                    } else {
                        MiragePalette.TextSecondary
                    }
                    Text(
                        text = metaLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = metaColor,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(end = 6.dp),
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(end = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (!group.isManual && group.url.isNotBlank()) {
                        FilterChip(
                            selected = false,
                            onClick = onRefresh,
                            enabled = !isBusy,
                            label = { Text("Обновить", maxLines = 1) },
                            leadingIcon = {
                                Icon(
                                    painter = painterResource(R.drawable.ic_refresh),
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp),
                                )
                            },
                        )
                    }
                    FilterChip(
                        selected = false,
                        onClick = if (isPinging) onCancelPing else onPingGroup,
                        enabled = isPinging || (!isBusy && allProfiles.isNotEmpty()),
                        label = { Text(if (isPinging) "Стоп" else "URL-тест", maxLines = 1) },
                        leadingIcon = {
                            Icon(
                                painter = painterResource(R.drawable.ic_speed),
                                contentDescription = null,
                                modifier = Modifier.size(15.dp),
                            )
                        },
                    )
                    Box {
                        FilterChip(
                            selected = group.sortMode != ServerSortMode.DEFAULT,
                            onClick = { showSortMenu = true },
                            label = { Text(group.sortMode.displayName, maxLines = 1) },
                            leadingIcon = {
                                Icon(
                                    painter = painterResource(R.drawable.ic_sort),
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp),
                                )
                            },
                        )
                        DropdownMenu(
                            expanded = showSortMenu,
                            onDismissRequest = { showSortMenu = false },
                        ) {
                            ServerSortMode.entries.forEach { mode ->
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = mode.displayName,
                                            color = if (mode == group.sortMode) MiragePalette.Primary else MiragePalette.TextPrimary,
                                        )
                                    },
                                    onClick = {
                                        showSortMenu = false
                                        onChangeSort(mode)
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ProfileItem(
    profile: VpnProfile,
    subtitlePrefix: String?,
    isSelected: Boolean,
    isActivelyConnected: Boolean,
    isTesting: Boolean,
    modifier: Modifier = Modifier,
    onSelect: () -> Unit,
    onToggleFavorite: () -> Unit,
    onPingSingle: () -> Unit,
    onRename: () -> Unit,
    onShareQr: () -> Unit,
    onDelete: () -> Unit,
) {
    var showMenu by remember { mutableStateOf(false) }

    val targetContainer = when {
        isActivelyConnected -> MiragePalette.ServerSelectedSurface
        isSelected -> MiragePalette.ServerSelectedSurface
        else -> MiragePalette.ServerSurface
    }
    val containerColor by animateColorAsState(
        targetValue = targetContainer,
        animationSpec = tween(durationMillis = 180),
        label = "srv_bg_${profile.id}",
    )
    val borderColor = when {
        isActivelyConnected -> MiragePalette.Connected
        isSelected -> MiragePalette.Primary
        else -> MiragePalette.ServerBorder
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClick = onSelect),
        shape = MaterialTheme.shapes.medium,
        color = containerColor,
        border = BorderStroke(
            width = if (isSelected || isActivelyConnected) 1.5.dp else 1.dp,
            color = borderColor,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isSelected || isActivelyConnected) {
                Box(
                    modifier = Modifier
                        .width(3.dp)
                        .fillMaxHeight()
                        .background(if (isActivelyConnected) MiragePalette.Connected else MiragePalette.Primary),
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = if (isSelected || isActivelyConnected) 9.dp else 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = profile.name,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = if (isSelected || isActivelyConnected) FontWeight.SemiBold else FontWeight.Normal,
                        color = MiragePalette.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Surface(
                            color = MiragePalette.SurfaceElevated,
                            shape = MaterialTheme.shapes.small,
                        ) {
                            Text(
                                text = profile.protocol.displayName,
                                style = MaterialTheme.typography.labelSmall,
                                color = MiragePalette.TextSecondary,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                            )
                        }
                        val endpoint = if (subtitlePrefix.isNullOrBlank()) {
                            "${profile.address}:${profile.port}"
                        } else {
                            "$subtitlePrefix • ${profile.address}:${profile.port}"
                        }
                        Text(
                            text = endpoint,
                            style = MaterialTheme.typography.bodySmall,
                            color = MiragePalette.TextMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                Spacer(modifier = Modifier.width(6.dp))

                when {
                    isTesting -> {
                        CircularProgressIndicator(
                            strokeWidth = 2.dp,
                            color = MiragePalette.Primary,
                            modifier = Modifier
                                .padding(horizontal = 6.dp)
                                .size(16.dp),
                        )
                    }
                    profile.pingStatus == PingStatus.REACHABLE && profile.latencyMs != null -> {
                        val latencyColor: Color = when {
                            profile.latencyMs < 150L -> MiragePalette.Connected
                            profile.latencyMs < 400L -> MiragePalette.Connecting
                            else -> MiragePalette.WarningOrange
                        }
                        Surface(
                            color = latencyColor.copy(alpha = 0.14f),
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier
                                .clip(MaterialTheme.shapes.small)
                                .clickable(onClick = onPingSingle),
                        ) {
                            Text(
                                text = "${profile.latencyMs} ms",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = latencyColor,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                            )
                        }
                    }
                    profile.pingStatus == PingStatus.UNREACHABLE -> {
                        Surface(
                            color = MiragePalette.Error.copy(alpha = 0.14f),
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier
                                .clip(MaterialTheme.shapes.small)
                                .clickable(onClick = onPingSingle),
                        ) {
                            Text(
                                text = "Недоступен",
                                style = MaterialTheme.typography.labelSmall,
                                color = MiragePalette.Error,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                            )
                        }
                    }
                }

                IconButton(
                    onClick = onToggleFavorite,
                    modifier = Modifier.size(34.dp),
                ) {
                    Icon(
                        painter = painterResource(if (profile.isFavorite) R.drawable.ic_star_filled else R.drawable.ic_star_outline),
                        contentDescription = "Избранное",
                        tint = if (profile.isFavorite) MiragePalette.FavoriteGold else MiragePalette.TextMuted,
                        modifier = Modifier.size(16.dp),
                    )
                }

                Box {
                    IconButton(
                        onClick = { showMenu = true },
                        modifier = Modifier.size(34.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_more_vert),
                            contentDescription = "Действия с сервером",
                            tint = MiragePalette.TextMuted,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    DropdownMenu(
                        expanded = showMenu,
                        onDismissRequest = { showMenu = false },
                    ) {
                        DropdownMenuItem(
                            text = { Text("Проверить (URL-тест)") },
                            onClick = {
                                showMenu = false
                                onPingSingle()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Показать QR / Копировать") },
                            onClick = {
                                showMenu = false
                                onShareQr()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Переименовать") },
                            onClick = {
                                showMenu = false
                                onRename()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Удалить", color = MiragePalette.Error) },
                            onClick = {
                                showMenu = false
                                onDelete()
                            },
                        )
                    }
                }
            }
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
    val qrBitmap = remember(payload) { QrCodeHelper.generateQrBitmap(payload, sizePx = 640) }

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
                if (qrBitmap != null) {
                    Surface(
                        color = Color.White,
                        shape = MaterialTheme.shapes.medium,
                    ) {
                        Image(
                            bitmap = qrBitmap.asImageBitmap(),
                            contentDescription = "QR-код",
                            modifier = Modifier
                                .padding(12.dp)
                                .size(220.dp),
                        )
                    }
                } else {
                    Text(
                        text = "Слишком длинные данные для QR-кода",
                        style = MaterialTheme.typography.bodySmall,
                        color = MiragePalette.TextSecondary,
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
