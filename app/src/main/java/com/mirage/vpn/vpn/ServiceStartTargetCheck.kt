package com.mirage.vpn.vpn

import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.VpnProfile

internal sealed class StartTargetCheckResult {
    data class Valid(
        val profile: VpnProfile,
        val settings: AppSettings,
    ) : StartTargetCheckResult()

    data class MissingTarget(val message: String) : StartTargetCheckResult()

    data class RejectedAutomatic(val reason: CandidateRejectionReason) : StartTargetCheckResult()
}

internal enum class MissingTargetAction {
    /** Прежнее исправное ядро уже работает — не останавливаем и не переводим в блокировку. */
    KEEP_RUNNING_TUNNEL,

    /** VPN выключен — публикуем явную ошибку / STOPPED и завершаем startId. */
    STOP_IDLE_SERVICE,
}

/**
 * Проверка существования и допустимости целевого профиля в `:vpn` до разрушительной фазы
 * (до отмены reloads, остановки текущего ядра и перевода в HELD/STOPPED).
 */
internal object ServiceStartTargetCheck {

    fun verifyTarget(
        profiles: List<VpnProfile>,
        settings: AppSettings,
        requestedProfileId: String?,
        expectedConfigDigest: String? = null,
    ): StartTargetCheckResult {
        val targetId = requestedProfileId ?: settings.selectedProfileId
        if (expectedConfigDigest != null) {
            return when (
                val automatic = AutomaticStartVerification.verifyForServiceStart(
                    profiles = profiles,
                    settings = settings,
                    profileId = targetId,
                    expectedConfigDigest = expectedConfigDigest,
                )
            ) {
                is CandidateVerificationResult.Valid -> StartTargetCheckResult.Valid(automatic.profile, settings)
                is CandidateVerificationResult.Rejected -> StartTargetCheckResult.RejectedAutomatic(automatic.reason)
            }
        }
        val profile = when {
            profiles.isEmpty() -> return StartTargetCheckResult.MissingTarget("Нет профиля для подключения")
            targetId == null -> profiles.first()
            else -> profiles.firstOrNull { it.id == targetId }
                ?: return StartTargetCheckResult.MissingTarget("Выбранный профиль больше недоступен")
        }
        return StartTargetCheckResult.Valid(profile, settings)
    }

    fun decideMissingTargetAction(
        hasActiveOrAllocatedTunnel: Boolean,
    ): MissingTargetAction = if (hasActiveOrAllocatedTunnel) {
        MissingTargetAction.KEEP_RUNNING_TUNNEL
    } else {
        MissingTargetAction.STOP_IDLE_SERVICE
    }
}
