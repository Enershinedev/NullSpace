package com.mirage.vpn.ui

import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.data.VpnSession
import com.mirage.vpn.data.VpnStartStamp
import com.mirage.vpn.data.VpnStatusSnapshot

// Kept in memory only. A confirmation must never resume a stale connection after STOP.
internal class PendingProfileSwitch(
    private val source: VpnSession,
    target: VpnProfile,
    hy2ViaXray: Boolean,
    val stamp: VpnStartStamp,
) {
    val id = target.id
    val name = target.name
    private val digest = target.connectionConfigDigest(hy2ViaXray)

    fun isCurrent(
        snapshot: VpnStatusSnapshot,
        profiles: List<VpnProfile>,
        hy2ViaXray: Boolean,
        isStampCurrent: (VpnStartStamp) -> Boolean,
    ): Boolean = snapshot.state == VpnConnectionState.RUNNING &&
        snapshot.activeSession() == source &&
        profiles.any { it.id == id && it.name == name && it.connectionConfigDigest(hy2ViaXray) == digest } &&
        isStampCurrent(stamp)
}

internal sealed class ReconnectPlan {
    data class StartExisting(
        val targetProfile: VpnProfile,
        val replacesMissingActiveProfile: Boolean,
    ) : ReconnectPlan()

    data object EmptyLibrary : ReconnectPlan()
}

internal enum class RestoreReconnectReason {
    NONE,
    ACTIVE_PROFILE_MISSING,
    ACTIVE_PROFILE_OR_TUNNEL_CHANGED,
    EMPTY_LIBRARY,
}

/**
 * Единое правило выбора цели для обеих кнопок переподключения (Home и Settings)
 * и определения пояснения после восстановления резервной копии (R05).
 */
internal object ReconnectTargetPolicy {

    fun resolve(
        vpnState: VpnStatusSnapshot,
        profiles: List<VpnProfile>,
        selectedProfileId: String?,
    ): ReconnectPlan {
        if (profiles.isEmpty()) return ReconnectPlan.EmptyLibrary
        val activeId = vpnState.profileId
        val activeProfile = activeId?.let { id -> profiles.firstOrNull { it.id == id } }
        if (activeProfile != null) {
            return ReconnectPlan.StartExisting(
                targetProfile = activeProfile,
                replacesMissingActiveProfile = false,
            )
        }
        val selectedProfile = selectedProfileId?.let { id -> profiles.firstOrNull { it.id == id } }
        val target = selectedProfile ?: profiles.first()
        return ReconnectPlan.StartExisting(
            targetProfile = target,
            replacesMissingActiveProfile = activeId != null,
        )
    }

    fun evaluateRestoreWhileActive(
        vpnState: VpnStatusSnapshot,
        profilesAfterRestore: List<VpnProfile>,
    ): RestoreReconnectReason {
        val active = vpnState.state == com.mirage.vpn.data.VpnConnectionState.RUNNING ||
            vpnState.state == com.mirage.vpn.data.VpnConnectionState.STARTING
        if (!active) return RestoreReconnectReason.NONE
        if (profilesAfterRestore.isEmpty()) return RestoreReconnectReason.EMPTY_LIBRARY
        val activeId = vpnState.profileId
        if (activeId != null && profilesAfterRestore.none { it.id == activeId }) {
            return RestoreReconnectReason.ACTIVE_PROFILE_MISSING
        }
        return RestoreReconnectReason.ACTIVE_PROFILE_OR_TUNNEL_CHANGED
    }

    fun restoreReconnectHint(reason: RestoreReconnectReason): String? = when (reason) {
        RestoreReconnectReason.NONE -> null
        RestoreReconnectReason.ACTIVE_PROFILE_MISSING ->
            "Текущее подключение работает, но сервер удалён из библиотеки. Переподключитесь на доступный сервер."
        RestoreReconnectReason.ACTIVE_PROFILE_OR_TUNNEL_CHANGED ->
            "Переподключите VPN, чтобы применить обновлённую конфигурацию."
        RestoreReconnectReason.EMPTY_LIBRARY ->
            "Список серверов пуст. Добавьте профиль или остановите текущий VPN."
    }

    fun resolveAlertReconnect(
        snapshot: VpnStatusSnapshot,
        expectedSessionId: String?,
        activeSessionId: String?,
        expectedServicePid: Int,
        profiles: List<VpnProfile>,
        selectedProfileId: String?,
    ): ReconnectPlan? {
        if (expectedServicePid <= 0 || snapshot.servicePid != expectedServicePid) return null
        if (expectedSessionId.isNullOrBlank() || expectedSessionId != activeSessionId) return null
        if (snapshot.state != com.mirage.vpn.data.VpnConnectionState.RUNNING) return null
        return resolve(snapshot, profiles, selectedProfileId)
    }
}
