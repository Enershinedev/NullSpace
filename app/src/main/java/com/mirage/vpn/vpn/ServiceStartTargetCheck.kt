package com.mirage.vpn.vpn

import com.mirage.vpn.core.CoreValidationResult
import com.mirage.vpn.core.planEngine
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.SocksCredentials
import com.mirage.vpn.data.VpnProfile

/**
 * Происхождение запуска VPN: разделяет внешний ручной/автовыбор и внутреннее восстановление.
 */
internal enum class StartOrigin {
    /** Ручной запуск, переключение профиля, кнопка RECONNECT, Always-on, автозапуск после загрузки. */
    USER_MANUAL,

    /** Пользовательский «Подключить самый быстрый» с expectedConfigDigest. */
    USER_AUTO_SELECT,

    /** Внутреннее восстановление живой сессии (reconnect / failover / HeldTunRecovery). */
    INTERNAL_RECOVERY,

    /** Адаптивное переключение кандидата в живой сессии. */
    ADAPTIVE_SWITCH,
    ;

    val requiresObservedNetworkReady: Boolean
        get() = this == INTERNAL_RECOVERY

    val preservesNetworkObserverOnReplace: Boolean
        get() = this == INTERNAL_RECOVERY || this == ADAPTIVE_SWITCH

    val allowsHeldTunRecoveryOnFailure: Boolean
        get() = this == INTERNAL_RECOVERY

    val resetsExternalSession: Boolean
        get() = this == USER_MANUAL || this == USER_AUTO_SELECT
}

internal data class VerifiedStartTarget(
    val profile: VpnProfile,
    val settings: AppSettings,
    val tunPolicy: TunPolicy,
    val libraryStamp: String? = null,
    val profiles: List<VpnProfile>? = null,
)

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
        automaticExpectation: AutomaticStartExpectation? = null,
        currentNetworkType: com.mirage.vpn.data.PingNetworkType? = null,
        checkCurrentNetwork: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
        currentNetworkHandle: Long? = null,
    ): StartTargetCheckResult {
        val targetId = requestedProfileId ?: settings.selectedProfileId.takeIf {
            settings.selectionMode == com.mirage.vpn.data.ServerSelectionMode.MANUAL
        }
        val digest = automaticExpectation?.expectedConfigDigest ?: expectedConfigDigest
        if (digest != null || automaticExpectation != null) {
            if (targetId == null) return StartTargetCheckResult.RejectedAutomatic(CandidateRejectionReason.PROFILE_MISSING)
            return when (
                val automatic = AutomaticStartVerification.verifyForServiceStart(
                    profiles = profiles,
                    settings = settings,
                    profileId = targetId,
                    expectedConfigDigest = digest.orEmpty(),
                    expectation = automaticExpectation,
                    currentNetworkType = currentNetworkType,
                    checkCurrentNetwork = checkCurrentNetwork,
                    nowMs = nowMs,
                    currentNetworkHandle = currentNetworkHandle,
                )
            ) {
                is CandidateVerificationResult.Valid -> StartTargetCheckResult.Valid(automatic.profile, settings)
                is CandidateVerificationResult.Rejected -> StartTargetCheckResult.RejectedAutomatic(automatic.reason)
            }
        }
        val profile = when {
            profiles.isEmpty() -> return StartTargetCheckResult.MissingTarget("Нет профиля для подключения")
            targetId == null -> return StartTargetCheckResult.MissingTarget("Выберите профиль или режим «Авто»")
            else -> profiles.firstOrNull { it.id == targetId }
                ?: return StartTargetCheckResult.MissingTarget("Выбранный профиль больше недоступен")
        }
        return StartTargetCheckResult.Valid(profile, settings)
    }

    /**
     * Полная предпроверка целевого профиля до отзыва работающего A:
     * наличие и digest, применимость конфигурации и Hy2 через [planEngine], и [TunPolicy].
     */
    suspend fun verifyForAdmission(
        profiles: List<VpnProfile>,
        settings: AppSettings,
        requestedProfileId: String?,
        expectedConfigDigest: String?,
        libraryStamp: String? = null,
        automaticExpectation: AutomaticStartExpectation? = null,
        currentNetworkType: com.mirage.vpn.data.PingNetworkType? = null,
        checkCurrentNetwork: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
        currentNetworkHandle: Long? = null,
        resolveTunPolicy: (AppSettings) -> TunPolicy,
    ): ServiceStartVerificationOutcome {
        val target = when (
            val basic = verifyTarget(
                profiles = profiles,
                settings = settings,
                requestedProfileId = requestedProfileId,
                expectedConfigDigest = expectedConfigDigest,
                automaticExpectation = automaticExpectation,
                currentNetworkType = currentNetworkType,
                checkCurrentNetwork = checkCurrentNetwork,
                nowMs = nowMs,
                currentNetworkHandle = currentNetworkHandle,
            )
        ) {
            is StartTargetCheckResult.Valid -> basic
            is StartTargetCheckResult.MissingTarget ->
                return ServiceStartVerificationOutcome.MissingTarget(basic.message)
            is StartTargetCheckResult.RejectedAutomatic ->
                return ServiceStartVerificationOutcome.RejectedAutomatic(basic.reason)
        }

        val configCheck = runCatching {
            planEngine(
                profile = target.profile,
                settings = target.settings,
                auth = SocksCredentials(port = 10808, username = "v", password = "v"),
                validate = { CoreValidationResult(ok = true, message = "") },
            )
        }
        if (configCheck.isFailure) {
            val err = configCheck.exceptionOrNull() ?: IllegalStateException("Некорректная конфигурация профиля")
            return ServiceStartVerificationOutcome.InvalidConfig(
                message = err.message?.ifBlank { null } ?: "Некорректная конфигурация профиля",
                error = err,
            )
        }

        val policyCheck = runCatching { resolveTunPolicy(target.settings) }
        if (policyCheck.isFailure) {
            val err = policyCheck.exceptionOrNull() ?: IllegalStateException("Проверьте список приложений")
            return ServiceStartVerificationOutcome.InvalidTunPolicy(
                message = TunPolicy.userErrorMessage(err),
                error = err,
            )
        }

        return ServiceStartVerificationOutcome.Valid(
            VerifiedStartTarget(
                profile = target.profile,
                settings = target.settings,
                tunPolicy = policyCheck.getOrThrow(),
                libraryStamp = libraryStamp,
                profiles = profiles,
            ),
        )
    }

    /**
     * Повторное разрешение [TunPolicy] после ожидания блокировки `stateMutex`, когда версия
     * библиотеки не изменилась (установка/удаление пакетов не меняет stamp).
     * Для OFF спящий список не валидируется; для активных EXCLUDE и INCLUDE политика
     * пересчитывается заново.
     */
    fun reverifyTunPolicy(
        initial: VerifiedStartTarget,
        resolveTunPolicy: (AppSettings) -> TunPolicy,
    ): ServiceStartVerificationOutcome {
        if (TunPolicy.effectiveMode(initial.settings) == EffectiveSplitTunnelMode.OFF) {
            return ServiceStartVerificationOutcome.Valid(initial)
        }
        val policyCheck = runCatching { resolveTunPolicy(initial.settings) }
        if (policyCheck.isFailure) {
            val err = policyCheck.exceptionOrNull() ?: IllegalStateException("Проверьте список приложений")
            return ServiceStartVerificationOutcome.InvalidTunPolicy(
                message = TunPolicy.userErrorMessage(err),
                error = err,
            )
        }
        return ServiceStartVerificationOutcome.Valid(initial.copy(tunPolicy = policyCheck.getOrThrow()))
    }

    fun decideMissingTargetAction(
        hasActiveOrAllocatedTunnel: Boolean,
    ): MissingTargetAction = if (hasActiveOrAllocatedTunnel) {
        MissingTargetAction.KEEP_RUNNING_TUNNEL
    } else {
        MissingTargetAction.STOP_IDLE_SERVICE
    }
}
