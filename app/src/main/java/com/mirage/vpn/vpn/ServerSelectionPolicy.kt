package com.mirage.vpn.vpn

import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.ServerSelectionMode
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnProfile

/** Captured once at session start. Re-reading settings during recovery must not move this boundary. */
internal data class SelectionScope(
    val mode: ServerSelectionMode = ServerSelectionMode.MANUAL,
    val groupId: String? = null,
) {
    constructor(settings: AppSettings) : this(settings.selectionMode, settings.autoSelectGroupId)

    fun allowsPromotion(current: AppSettings, profileGroup: String): Boolean =
        current.selectionMode == mode && current.autoSelectGroupId == groupId &&
            (mode != ServerSelectionMode.AUTO || groupId == null || groupId == profileGroup)
}

internal sealed interface ConnectIntent {
    data object EmptyLibrary : ConnectIntent
    data class ManualProfile(val profile: VpnProfile) : ConnectIntent
    data class AutoSelect(val candidates: List<VpnProfile>, val groupId: String?) : ConnectIntent
    data class SelectionUnavailable(val groupMissing: Boolean) : ConnectIntent
    data object NeedsSelectionOrAuto : ConnectIntent
}

/**
 * Единая чистая политика выбора цели при подключении (из приложения или плитки).
 * - Не подменяет отсутствие ручного выбора первым элементом списка.
 * - При удалённом профиле или группе не делает скрытую смену группы.
 * - Режим [ServerSelectionMode.AUTO] влияет только на выбор при старте.
 */
internal object ServerSelectionPolicy {

    fun fastestCandidates(
        profiles: List<VpnProfile>,
        subscriptions: List<SubscriptionGroup>,
        settings: AppSettings,
    ): List<VpnProfile> = when (val intent = resolveConnectIntent(profiles, subscriptions, settings)) {
        is ConnectIntent.AutoSelect -> intent.candidates
        is ConnectIntent.ManualProfile -> FailoverSelector.inSelectedGroup(profiles, intent.profile.id)
        ConnectIntent.NeedsSelectionOrAuto -> profiles
        ConnectIntent.EmptyLibrary, is ConnectIntent.SelectionUnavailable -> emptyList()
    }

    fun resolveConnectIntent(
        profiles: List<VpnProfile>,
        subscriptions: List<SubscriptionGroup>,
        settings: AppSettings,
    ): ConnectIntent {
        if (profiles.isEmpty()) return ConnectIntent.EmptyLibrary
        if (settings.selectionMode == ServerSelectionMode.AUTO) {
            val groupId = settings.autoSelectGroupId
            return if (groupId != null) {
                val groupExists = subscriptions.isEmpty() || subscriptions.any { it.id == groupId }
                val scoped = if (groupExists) profiles.filter { it.subscriptionId == groupId } else emptyList()
                if (scoped.isEmpty()) {
                    ConnectIntent.SelectionUnavailable(groupMissing = true)
                } else {
                    ConnectIntent.AutoSelect(scoped, groupId)
                }
            } else {
                ConnectIntent.AutoSelect(profiles, groupId = null)
            }
        }
        val selectedId = settings.selectedProfileId ?: return ConnectIntent.NeedsSelectionOrAuto
        val selected = profiles.firstOrNull { it.id == selectedId }
            ?: return ConnectIntent.SelectionUnavailable(groupMissing = false)
        return ConnectIntent.ManualProfile(selected)
    }

    /** Boot, Always-on and tile starts may use cached measurements but must not start a scan. */
    fun backgroundProfileId(
        profiles: List<VpnProfile>,
        subscriptions: List<SubscriptionGroup>,
        settings: AppSettings,
        networkType: () -> PingNetworkType?,
        qualityScorer: () -> ServerQualityScorer?,
    ): String? {
        val auto = settings.selectionMode == ServerSelectionMode.AUTO
        val network = if (auto) runCatching(networkType).getOrNull() ?: return null else null
        return resolveTileStartProfileId(
            profiles, subscriptions, settings, FailoverPingContext(network, settings.hy2ViaXray),
            if (auto && settings.qualityDiagnosticsEnabled) runCatching(qualityScorer).getOrNull() else null,
        )
    }

    fun resolveTileStartProfileId(
        profiles: List<VpnProfile>,
        subscriptions: List<SubscriptionGroup>,
        settings: AppSettings,
        pingContext: FailoverPingContext,
        qualityScorer: ServerQualityScorer? = null,
    ): String? = when (val intent = resolveConnectIntent(profiles, subscriptions, settings)) {
        is ConnectIntent.ManualProfile -> intent.profile.id
        is ConnectIntent.AutoSelect -> FailoverSelector.pickFastestReachable(
            profiles = intent.candidates,
            context = pingContext,
            qualityScorer = qualityScorer,
        )?.id
        ConnectIntent.EmptyLibrary,
        ConnectIntent.NeedsSelectionOrAuto,
        is ConnectIntent.SelectionUnavailable,
        -> null
    }
}
