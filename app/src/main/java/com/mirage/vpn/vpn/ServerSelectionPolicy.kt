package com.mirage.vpn.vpn

import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.ServerSelectionMode
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnProfile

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
