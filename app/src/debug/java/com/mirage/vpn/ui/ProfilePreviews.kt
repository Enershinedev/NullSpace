package com.mirage.vpn.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.tooling.preview.Preview
import com.mirage.vpn.data.*

private val demoGroups = listOf(
    SubscriptionGroup("north", "Север", url = "https://north.invalid", totalBytes = 50L shl 30,
        downloadBytes = 18L shl 30, isFavorite = true),
    SubscriptionGroup("west", "Запад", url = "https://west.invalid", isCollapsed = true),
)

private fun demoProfile(id: String, name: String, group: String, latency: Long?, favorite: Boolean = false) =
    VpnProfile(id, name, if (group == "north") ProfileProtocol.VLESS else ProfileProtocol.HYSTERIA2,
        "$id.invalid", 443, "", "{}", latency, subscriptionId = group, isFavorite = favorite)

private val demoProfiles = listOf(
    demoProfile("hel", "Хельсинки", "north", 28, true),
    demoProfile("sto", "Стокгольм", "north", 42),
    demoProfile("osl", "Осло", "north", null).copy(pingStatus = PingStatus.INCONCLUSIVE),
    demoProfile("ams", "Амстердам", "west", 64),
    demoProfile("fra", "Франкфурт-на-Майне · Резервный маршрут для поездок", "west", 89, true),
)

// Light surfaces are a design study. Production keeps the user's accent and AMOLED setting.
private val lightStudy = lightColorScheme(
    primary = Color(0xFF005F89), onPrimary = Color.White,
    secondaryContainer = Color(0xFFCFEBFF), onSecondaryContainer = Color(0xFF004567),
    tertiary = Color(0xFF885400), background = Color(0xFFF1F5FA), onBackground = Color(0xFF101D2A),
    surface = Color.White, surfaceContainer = Color.White, onSurface = Color(0xFF101D2A),
    onSurfaceVariant = Color(0xFF40536B), outline = Color(0xFF6B7A90),
)

@Composable
internal fun ProfilePreview(
    initial: NullSpaceTab,
    count: Int = demoProfiles.size,
    light: Boolean = false,
) {
    var screen by rememberSaveable { mutableStateOf(initial) }
    var fromPicker by rememberSaveable { mutableStateOf(false) }
    var selected by rememberSaveable { mutableStateOf("hel") }
    val profiles = demoProfiles.take(count)
    val groups = demoGroups.filter { group -> profiles.any { it.subscriptionId == group.id } }
    val now = System.currentTimeMillis()
    val snapshot = if (count > 1) VpnStatusSnapshot(
        state = VpnConnectionState.RUNNING, profileId = "sto", profileName = "Стокгольм",
        connectedSinceMs = now - 754000, updatedAtMs = now, socksPort = 1080,
    ) else VpnStatusSnapshot()
    val back = { screen = screen.backTarget(NullSpaceTab.HOME, fromPicker) }
    BackHandler(screen != NullSpaceTab.HOME, back)
    NullSpaceTheme {
        MaterialTheme(colorScheme = if (light) lightStudy else MaterialTheme.colorScheme) {
            Scaffold(bottomBar = {
                if (screen == NullSpaceTab.HOME) OrbitNavigation(screen, false) {}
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
                        selectedProfileId = selected, favoritesCollapsed = true, isBusy = false,
                        isPinging = false, testingProfileIds = emptySet(), tunnelLatencyText = null,
                        onToggleConnect = {}, onReconnectNow = {}, onAutoSelectFastest = {},
                        onScanQrCamera = {}, onScanQrGallery = {},
                        onSelectProfile = { selected = it.id; screen = NullSpaceTab.HOME },
                        onToggleProfileFavorite = {}, onRenameProfile = { _, _ -> }, onDeleteProfile = {},
                        onPingSingleProfile = {}, hy2ViaXray = false, onDeepProfileTest = {},
                        onToggleSubscriptionCollapsed = {}, onToggleSubscriptionFavorite = {},
                        onRenameSubscription = { _, _ -> }, onDeleteSubscription = {},
                        onRefreshSubscription = {}, onPingSubscription = {}, onChangeSubscriptionSort = { _, _ -> },
                        onToggleFavoritesCollapsed = {}, onImportClipboard = {}, onImportBatch = {},
                        onPingAll = {}, onCancelPing = {}, onActiveTunnelTest = {}, onCopied = {},
                    )
                }
            }
        }
    }
}

@Preview(name = "Выбор и туннель", widthDp = 400, heightDp = 850)
@Composable private fun HomePreview() = ProfilePreview(NullSpaceTab.HOME)

@Preview(name = "Выбор профиля", widthDp = 400, heightDp = 850)
@Composable private fun PickerPreview() = ProfilePreview(NullSpaceTab.PICKER)

@Preview(name = "Выбор · светлая тема", widthDp = 400, heightDp = 850)
@Composable private fun LightPickerPreview() = ProfilePreview(NullSpaceTab.PICKER, light = true)

@Preview(name = "Библиотека", widthDp = 400, heightDp = 850)
@Composable private fun LibraryPreview() = ProfilePreview(NullSpaceTab.LIBRARY)

@Preview(name = "Библиотека · крупный шрифт", widthDp = 360, heightDp = 840, fontScale = 1.5f)
@Composable private fun LargeLibraryPreview() = ProfilePreview(NullSpaceTab.LIBRARY, light = true)

@Preview(name = "Пустая библиотека", widthDp = 360, heightDp = 720)
@Composable private fun EmptyPreview() = ProfilePreview(NullSpaceTab.LIBRARY, count = 0)

@Preview(name = "Один профиль", widthDp = 360, heightDp = 720)
@Composable private fun SinglePreview() = ProfilePreview(NullSpaceTab.HOME, count = 1)

@Preview(name = "Альбомная ориентация", widthDp = 800, heightDp = 360)
@Composable private fun LandscapePreview() = ProfilePreview(NullSpaceTab.PICKER)
