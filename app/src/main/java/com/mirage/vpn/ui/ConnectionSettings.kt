package com.mirage.vpn.ui

import com.mirage.vpn.BuildConfig
import com.mirage.vpn.data.AdaptiveFeatures
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AdaptiveReason
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.ConnectionHealth
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.vpn.MonitorRoundAdmission
import com.mirage.vpn.vpn.adaptive.AdaptiveRuntimeFeatures

internal enum class ConnectionCheckMode(
    val title: String,
    val subtitle: String,
) {
    OFF(
        title = "Без плановых проверок",
        subtitle = "Уведомления о сбоях и восстановлении отключены. Для смены сервера или восстановления VPN проверки возможны.",
    ),
    REGULAR(
        title = "Через равные интервалы",
        subtitle = "Проверять соединение даже без трафика.",
    ),
    ADAPTIVE(
        title = "Реже при стабильной связи",
        subtitle = "При активном обмене данными или выключенном экране интервал может увеличиться.",
    );

    companion object {
        fun fromSettings(settings: AppSettings): ConnectionCheckMode = when {
            !settings.monitorEnabled -> OFF
            settings.adaptiveMonitoring -> ADAPTIVE
            else -> REGULAR
        }
    }
}

/**
 * Notification modes for the (notifyLoss, notifyRecovery) pair in C2 order: 00, 10, 01, 11.
 */
internal enum class ConnectionAlertMode(
    val notifyLoss: Boolean,
    val notifyRecovery: Boolean,
    val title: String,
) {
    OFF(
        notifyLoss = false,
        notifyRecovery = false,
        title = "Без уведомлений",
    ),
    LOSS_ONLY(
        notifyLoss = true,
        notifyRecovery = false,
        title = "Только о сбое",
    ),
    RECOVERY_ONLY(
        notifyLoss = false,
        notifyRecovery = true,
        title = "Только о восстановлении",
    ),
    LOSS_AND_RECOVERY(
        notifyLoss = true,
        notifyRecovery = true,
        title = "О сбое и восстановлении",
    );

    companion object {
        fun fromSettings(settings: AppSettings): ConnectionAlertMode = when {
            !settings.notifyLoss && !settings.notifyRecovery -> OFF
            settings.notifyLoss && !settings.notifyRecovery -> LOSS_ONLY
            !settings.notifyLoss && settings.notifyRecovery -> RECOVERY_ONLY
            else -> LOSS_AND_RECOVERY
        }
    }
}

internal enum class EffectiveProbeSource {
    NONE,
    REGULAR,
    FAILOVER_REQUIRED,
    ADAPTIVE_RECOVERY,
}

internal enum class FailoverSessionRelation {
    NOT_RUNNING,
    ACTIVE_MATCH,
    INACTIVE_MATCH,
    PENDING_ENABLE,
    ACTIVE_PENDING_DISABLE,
    SUPPRESSED_BY_ADAPTIVE_SESSION,
    DISABLED_AFTER_BASE_STOP,
}

data class ConnectionRuntimeState(
    val isRunning: Boolean = false,
    val socksPort: Int = 0,
    val health: ConnectionHealth = ConnectionHealth.HEALTHY,
    val failoverActive: Boolean = false,
    val adaptiveActive: Boolean = false,
    val adaptivePhase: AdaptivePhase = AdaptivePhase.OFF,
    val adaptiveReason: AdaptiveReason = AdaptiveReason.NONE,
    val trafficHeld: Boolean = false,
) {
    val isHeld: Boolean
        get() = isRunning && (trafficHeld || socksPort <= 0)

    val isWaitingNetwork: Boolean
        get() = isRunning && !isHeld && (
            health == ConnectionHealth.OFFLINE ||
                (adaptiveActive && adaptivePhase == AdaptivePhase.WAIT_LINK)
            )

    companion object {
        fun fromSnapshot(snapshot: VpnStatusSnapshot): ConnectionRuntimeState = ConnectionRuntimeState(
            isRunning = snapshot.state == VpnConnectionState.RUNNING,
            socksPort = snapshot.socksPort,
            health = snapshot.health,
            failoverActive = snapshot.failoverActive,
            adaptiveActive = snapshot.adaptiveActive,
            adaptivePhase = snapshot.adaptivePhase,
            adaptiveReason = snapshot.adaptiveReason,
            trafficHeld = snapshot.trafficHeld,
        )
    }
}

internal data class ConnectionSettingsUiState(
    val checkMode: ConnectionCheckMode,
    val alertMode: ConnectionAlertMode,
    val alertsEnabled: Boolean,
    val alertsNote: String,
    val effectiveProbeSource: EffectiveProbeSource,
    val failoverRelation: FailoverSessionRelation,
    val sectionSummary: String,
    val checkModeNote: String?,
    val failoverSubtitle: String,
    val showCheckInterval: Boolean,
    val savedAdaptiveAffectsSchedule: Boolean,
    val intervalNote: String?,
    val showAdaptiveSection: Boolean,
    val adaptiveStateNote: String?,
    val showDebugControls: Boolean,
    val showReleaseExperimentsSetting: Boolean,
)

internal object ConnectionSettingsLogic {
    fun applyCheckMode(settings: AppSettings, mode: ConnectionCheckMode): AppSettings = when (mode) {
        ConnectionCheckMode.OFF -> settings.copy(monitorEnabled = false)
        ConnectionCheckMode.REGULAR -> settings.copy(
            monitorEnabled = true,
            adaptiveMonitoring = false,
        )
        ConnectionCheckMode.ADAPTIVE -> settings.copy(
            monitorEnabled = true,
            adaptiveMonitoring = true,
        )
    }

    fun applyAlertMode(settings: AppSettings, mode: ConnectionAlertMode): AppSettings =
        settings.copy(
            notifyLoss = mode.notifyLoss,
            notifyRecovery = mode.notifyRecovery,
        )

    fun applyAutoFailover(settings: AppSettings, enabled: Boolean): AppSettings =
        settings.copy(autoFailoverEnabled = enabled)

    fun applyCheckInterval(settings: AppSettings, seconds: Int): AppSettings =
        settings.copy(checkIntervalSec = seconds)

    fun buildUiState(
        settings: AppSettings,
        runtime: ConnectionRuntimeState = ConnectionRuntimeState(),
        needsReconnect: Boolean = false,
        isDebugBuild: Boolean = BuildConfig.DEBUG,
        adaptiveFeatureEnabled: Boolean = isDebugBuild && AdaptiveFeatures.enabled,
        showReleaseExperiments: Boolean = AdaptiveFeatures.showExperimentsSetting,
    ): ConnectionSettingsUiState {
        val checkMode = ConnectionCheckMode.fromSettings(settings)
        val alertMode = ConnectionAlertMode.fromSettings(settings)

        val startedAsAdaptive = runtime.isRunning && runtime.adaptiveActive
        val adaptiveRecoveryAllowedInSession = startedAsAdaptive && settings.adaptiveRecovery
        val adaptiveSearchAuthorized = adaptiveRecoveryAllowedInSession &&
            MonitorRoundAdmission.isAdaptivePhaseAllowedForMainRound(runtime.adaptivePhase)

        // Legacy failover is suppressed for the entire lifetime of a session started with BASE.
        val legacyFailoverActiveInSession = runtime.isRunning && !startedAsAdaptive && runtime.failoverActive

        val runsProbesNow = MonitorRoundAdmission.shouldRunRegularProbes(
            settings = settings,
            initialAutoFailoverEnabled = runtime.failoverActive && runtime.isRunning,
            startedAsAdaptive = startedAsAdaptive,
            adaptiveSearchAuthorized = adaptiveSearchAuthorized,
        )

        val effectiveProbeSource = when {
            settings.monitorEnabled -> EffectiveProbeSource.REGULAR
            adaptiveRecoveryAllowedInSession && (adaptiveSearchAuthorized || runtime.isHeld || runtime.isWaitingNetwork) ->
                EffectiveProbeSource.ADAPTIVE_RECOVERY
            legacyFailoverActiveInSession -> EffectiveProbeSource.FAILOVER_REQUIRED
            else -> EffectiveProbeSource.NONE
        }

        val showCheckInterval = settings.monitorEnabled ||
            legacyFailoverActiveInSession ||
            adaptiveRecoveryAllowedInSession

        val savedAdaptiveAffectsSchedule = !settings.monitorEnabled &&
            settings.adaptiveMonitoring &&
            (legacyFailoverActiveInSession || adaptiveRecoveryAllowedInSession)

        val failoverRelation = when {
            !runtime.isRunning -> FailoverSessionRelation.NOT_RUNNING
            startedAsAdaptive && settings.adaptiveRecovery -> FailoverSessionRelation.SUPPRESSED_BY_ADAPTIVE_SESSION
            startedAsAdaptive && !settings.adaptiveRecovery -> FailoverSessionRelation.DISABLED_AFTER_BASE_STOP
            settings.autoFailoverEnabled && runtime.failoverActive -> FailoverSessionRelation.ACTIVE_MATCH
            !settings.autoFailoverEnabled && !runtime.failoverActive -> FailoverSessionRelation.INACTIVE_MATCH
            settings.autoFailoverEnabled && !runtime.failoverActive -> FailoverSessionRelation.PENDING_ENABLE
            else -> FailoverSessionRelation.ACTIVE_PENDING_DISABLE
        }

        val sectionSummary = buildSectionSummary(
            settings = settings,
            runtime = runtime,
            effectiveProbeSource = effectiveProbeSource,
            runsProbesNow = runsProbesNow,
        )

        val checkModeNote = buildCheckModeNote(
            settings = settings,
            runtime = runtime,
            effectiveProbeSource = effectiveProbeSource,
            savedAdaptiveAffectsSchedule = savedAdaptiveAffectsSchedule,
        )

        val failoverSubtitle = buildFailoverSubtitle(
            settings = settings,
            runtime = runtime,
            relation = failoverRelation,
        )

        val intervalNote = if (savedAdaptiveAffectsSchedule) {
            "При стабильной связи интервал всё ещё может увеличиваться."
        } else {
            null
        }

        val alertsEnabled = settings.monitorEnabled
        val alertsNote = if (alertsEnabled) {
            "Системное уведомление VPN настраивается отдельно в Android."
        } else {
            "Включите проверку соединения, чтобы получать уведомления."
        }

        val adaptiveStateNote = when {
            startedAsAdaptive && settings.adaptiveRecovery -> when {
                runtime.isHeld -> "Поиск включён. Ждём восстановления связи."
                runtime.isWaitingNetwork -> "Поиск включён. Ждём подключения к сети."
                else -> "Поиск включён."
            }
            startedAsAdaptive && !settings.adaptiveRecovery ->
                "Поиск остановлен. Обычный режим вернётся после переподключения."
            !startedAsAdaptive && settings.adaptiveRecovery && (needsReconnect || runtime.isRunning) ->
                "Включится после переподключения."
            else -> null
        }

        val showDebugControls = adaptiveFeatureEnabled &&
            AdaptiveRuntimeFeatures.canShowDebugControls(isDebugBuild, settings)
        val showReleaseExperimentsSetting = adaptiveFeatureEnabled &&
            !showDebugControls &&
            showReleaseExperiments

        return ConnectionSettingsUiState(
            checkMode = checkMode,
            alertMode = alertMode,
            alertsEnabled = alertsEnabled,
            alertsNote = alertsNote,
            effectiveProbeSource = effectiveProbeSource,
            failoverRelation = failoverRelation,
            sectionSummary = sectionSummary,
            checkModeNote = checkModeNote,
            failoverSubtitle = failoverSubtitle,
            showCheckInterval = showCheckInterval,
            savedAdaptiveAffectsSchedule = savedAdaptiveAffectsSchedule,
            intervalNote = intervalNote,
            showAdaptiveSection = adaptiveFeatureEnabled,
            adaptiveStateNote = adaptiveStateNote,
            showDebugControls = showDebugControls,
            showReleaseExperimentsSetting = showReleaseExperimentsSetting,
        )
    }

    private fun buildSectionSummary(
        settings: AppSettings,
        runtime: ConnectionRuntimeState,
        effectiveProbeSource: EffectiveProbeSource,
        runsProbesNow: Boolean,
    ): String {
        if (runtime.isHeld) {
            return "Трафик заблокирован"
        }
        if (runtime.isWaitingNetwork) {
            return if (runtime.adaptiveActive && runtime.adaptivePhase == AdaptivePhase.WAIT_LINK) {
                "Ожидание маршрута"
            } else {
                "Ожидание сети"
            }
        }
        return when (effectiveProbeSource) {
            EffectiveProbeSource.ADAPTIVE_RECOVERY ->
                if (runsProbesNow) "Для восстановления VPN" else "Плановые проверки выключены"
            EffectiveProbeSource.FAILOVER_REQUIRED -> "Для смены сервера"
            EffectiveProbeSource.NONE -> "Плановые проверки выключены"
            EffectiveProbeSource.REGULAR -> if (settings.adaptiveMonitoring) {
                "Реже при стабильной связи"
            } else {
                "Каждые ${settings.checkIntervalSec} с"
            }
        }
    }

    private fun buildCheckModeNote(
        settings: AppSettings,
        runtime: ConnectionRuntimeState,
        effectiveProbeSource: EffectiveProbeSource,
        savedAdaptiveAffectsSchedule: Boolean,
    ): String? {
        val parts = mutableListOf<String>()
        when {
            runtime.isHeld -> {
                parts += "VPN блокирует трафик, пока связь не подтверждена."
            }
            runtime.isWaitingNetwork -> {
                val waitingText = if (runtime.adaptiveActive && runtime.adaptivePhase == AdaptivePhase.WAIT_LINK) {
                    "Ждём подключения к сети. Связь пока не подтверждена."
                } else {
                    "Нет подключения к сети. Связь не подтверждена."
                }
                parts += waitingText
            }
        }
        if (!settings.monitorEnabled) {
            when (effectiveProbeSource) {
                EffectiveProbeSource.FAILOVER_REQUIRED -> {
                    parts += "Проверки нужны для автоматической смены сервера."
                }
                EffectiveProbeSource.ADAPTIVE_RECOVERY -> {
                    parts += "NullSpace сможет проверить связь, когда сеть станет доступна."
                }
                else -> Unit
            }
            if (savedAdaptiveAffectsSchedule) {
                parts += "Режим «Реже при стабильной связи» по-прежнему влияет на частоту проверок."
            }
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" ")
    }

    private fun buildFailoverSubtitle(
        settings: AppSettings,
        runtime: ConnectionRuntimeState,
        relation: FailoverSessionRelation,
    ): String {
        val base = "Если повторная проверка подтвердит потерю связи, NullSpace попробует другой сервер."
        val stateNote = when (relation) {
            FailoverSessionRelation.NOT_RUNNING -> null
            FailoverSessionRelation.ACTIVE_MATCH -> null
            FailoverSessionRelation.INACTIVE_MATCH -> null
            FailoverSessionRelation.PENDING_ENABLE -> "Включится после переподключения."
            FailoverSessionRelation.ACTIVE_PENDING_DISABLE -> "Выключится после переподключения."
            FailoverSessionRelation.SUPPRESSED_BY_ADAPTIVE_SESSION ->
                "До переподключения выбором сервера управляет поиск при сбое."
            FailoverSessionRelation.DISABLED_AFTER_BASE_STOP ->
                if (settings.autoFailoverEnabled) "Включится после переподключения." else null
        }
        return listOfNotNull(base, stateNote).joinToString(" ")
    }
}
