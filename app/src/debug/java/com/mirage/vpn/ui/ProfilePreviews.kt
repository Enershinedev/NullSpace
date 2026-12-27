package com.mirage.vpn.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.mirage.vpn.data.*

private val demoGroups = listOf(
    SubscriptionGroup("north", "Север", url = "https://north.invalid", totalBytes = 50L shl 30,
        downloadBytes = 18L shl 30, uploadBytes = 2L shl 30, isFavorite = true,
        expireEpochSec = 1924992000L, lastUpdatedMs = 1850040000000L, updateIntervalHours = 6),
    SubscriptionGroup("west", "Запад", url = "https://west.invalid"),
)

private fun demoProfile(id: String, name: String, group: String, latency: Long?, favorite: Boolean = false) =
    VpnProfile(id, name, if (group == "north") ProfileProtocol.VLESS else ProfileProtocol.HYSTERIA2,
        "$id.invalid", 443, "", "{}", latency, subscriptionId = group, isFavorite = favorite)

private val demoProfiles = listOf(
    demoProfile("hel", "Хельсинки", "north", 28),
    demoProfile("sto", "Стокгольм", "north", 42),
    demoProfile("osl", "Осло", "north", 53),
    demoProfile("ams", "Амстердам", "west", 64),
    demoProfile("fra", "Франкфурт", "west", 89),
    demoProfile("par", "Париж", "west", 72),
)

private val mixedProfiles = demoProfiles.map {
    when (it.id) {
        "hel" -> it.copy(isFavorite = true)
        "osl" -> it.copy(latencyMs = null, pingStatus = PingStatus.INCONCLUSIVE)
        "fra" -> it.copy(name = "Франкфурт-на-Майне · Резервный маршрут для поездок", isFavorite = true)
        else -> it
    }
}

@Composable
internal fun ProfilePreview(
    initial: NullSpaceTab,
    count: Int = demoProfiles.size,
    mixed: Boolean = false,
    amoled: Boolean = false,
    accent: Int = 0,
) {
    var screen by rememberSaveable { mutableStateOf(initial) }
    var fromPicker by rememberSaveable { mutableStateOf(false) }
    var selected by rememberSaveable { mutableStateOf("hel") }
    val profiles = remember(count, mixed) {
        val sample = if (mixed) mixedProfiles else demoProfiles
        sample.take(count) + (sample.size until count).map {
            demoProfile("extra$it", "Профиль $it", "west", 110)
        }
    }
    var collapsed by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var favoritesCollapsed by rememberSaveable { mutableStateOf(true) }
    val groups = demoGroups.filter { group -> profiles.any { it.subscriptionId == group.id } }
        .map { it.copy(isCollapsed = it.id in collapsed) }
    val now = System.currentTimeMillis()
    val snapshot = if (count > 1) VpnStatusSnapshot(
        state = VpnConnectionState.RUNNING, profileId = "sto", profileName = "Стокгольм",
        connectedSinceMs = now - 754000, updatedAtMs = now, socksPort = 1080,
    ) else VpnStatusSnapshot()
    val back = { screen = screen.backTarget(NullSpaceTab.HOME, fromPicker) }
    BackHandler(screen != NullSpaceTab.HOME, back)
    NullSpaceTheme(accent, amoled) {
        Scaffold(bottomBar = {
            if (screen in bottomTabs) OrbitNavigation(screen, false) { if (it != NullSpaceTab.SETTINGS) screen = it }
        }) { padding ->
            Box(Modifier.padding(padding)) {
                HomeScreen(
                    screen = screen, onLogs = {}, onBack = back, onPick = { screen = NullSpaceTab.PICKER },
                    onLibrary = {
                        fromPicker = screen == NullSpaceTab.PICKER
                        screen = NullSpaceTab.LIBRARY
                    },
                    vpnState = snapshot, dns = "", trafficStats = TrafficStatsSnapshot(
                        rxBytesPerSec = 1280000, txBytesPerSec = 42000),
                    needsReconnect = false, subscriptions = groups, profiles = profiles,
                    selectedProfileId = selected, favoritesCollapsed = favoritesCollapsed, isBusy = false,
                    isPinging = false, testingProfileIds = emptySet(), tunnelLatencyText = null,
                    onToggleConnect = {}, onReconnectNow = {}, onAutoSelectFastest = {},
                    onScanQrCamera = {}, onScanQrGallery = {},
                    onSelectProfile = { selected = it.id; screen = NullSpaceTab.HOME },
                    onToggleProfileFavorite = {}, onRenameProfile = { _, _ -> }, onDeleteProfile = {},
                    onPingSingleProfile = {}, hy2ViaXray = false, onDeepProfileTest = {},
                    onToggleSubscriptionCollapsed = {
                        collapsed = if (it.isCollapsed) collapsed - it.id else collapsed + it.id
                    },
                    onToggleSubscriptionFavorite = {},
                    onRenameSubscription = { _, _ -> }, onDeleteSubscription = {},
                    onRefreshSubscription = {}, onPingSubscription = {}, onChangeSubscriptionSort = { _, _ -> },
                    onToggleFavoritesCollapsed = { favoritesCollapsed = !favoritesCollapsed },
                    onImportClipboard = {}, onImportBatch = {},
                    onPingAll = {}, onCancelPing = {}, onActiveTunnelTest = {}, onCopied = {},
                )
            }
        }
    }
}

@Preview(name = "Выбор и туннель", widthDp = 400, heightDp = 840)
@Composable private fun HomePreview() = ProfilePreview(NullSpaceTab.HOME)

@Preview(name = "Выбор профиля", widthDp = 400, heightDp = 840)
@Composable private fun PickerPreview() = ProfilePreview(NullSpaceTab.PICKER)

@Preview(name = "Выбор · 140%", widthDp = 400, heightDp = 840, fontScale = 1.4f)
@Composable private fun LargePickerPreview() = ProfilePreview(NullSpaceTab.PICKER)

@Preview(name = "Выбор · AMOLED", widthDp = 360, heightDp = 840, fontScale = 2f)
@Composable private fun AmoledPickerPreview() = ProfilePreview(NullSpaceTab.PICKER, mixed = true, amoled = true, accent = 2)

@Preview(name = "Подписки", widthDp = 400, heightDp = 840)
@Composable private fun LibraryPreview() = ProfilePreview(NullSpaceTab.LIBRARY)

@Preview(name = "Подписки · крупный шрифт", widthDp = 360, heightDp = 840, fontScale = 2f)
@Composable private fun LargeLibraryPreview() = ProfilePreview(NullSpaceTab.LIBRARY, mixed = true)

@Preview(name = "Без подписок", widthDp = 360, heightDp = 720)
@Composable private fun EmptyPreview() = ProfilePreview(NullSpaceTab.LIBRARY, count = 0)

@Preview(name = "Один профиль", widthDp = 360, heightDp = 720)
@Composable private fun SinglePreview() = ProfilePreview(NullSpaceTab.HOME, count = 1)

@Preview(name = "Альбомная ориентация", widthDp = 800, heightDp = 360)
@Composable private fun LandscapePreview() = ProfilePreview(NullSpaceTab.PICKER, count = 500, mixed = true)
