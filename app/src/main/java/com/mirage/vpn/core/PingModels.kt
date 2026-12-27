package com.mirage.vpn.core

import com.mirage.vpn.data.PingNetworkType

/**
 * Режим массового URL-тестирования серверов.
 * [FAST] — быстрый режим по умолчанию (укороченный таймаут, отдельная очередь повторов).
 * [DEEP] — глубокий режим с увеличенным бюджетом ожидания и обязательным повтором через альтернативную цель.
 */
enum class PingScanMode {
    FAST,
    DEEP,
}

/**
 * Детализированный исход проверки одного профиля.
 * Не подменяет короткий таймаут подтверждённой недоступностью сервера.
 */
enum class PingOutcomeKind {
    REACHABLE,
    UNREACHABLE,
    TIMEOUT,
    CONFIG_ERROR,
    INCONCLUSIVE,
    CANCELLED,
    ROUTE_CHANGED,
    NO_INTERNET,
}

/**
 * Фаза выполнения пакетной проверки.
 */
enum class PingBatchPhase {
    PREPARING,
    RUNNING,
    RETRYING,
    WAITING_NETWORK,
    COMPLETED,
    CANCELLED,
}

/**
 * Область частичной или полной проверки серверов.
 */
sealed interface PingScope {
    data object All : PingScope
    data class Subscription(val groupId: String, val groupName: String) : PingScope
    data class Single(val profileId: String, val profileName: String) : PingScope
    data object UnreachableOnly : PingScope
    data object InconclusiveOnly : PingScope
    data object Favorites : PingScope
}

/**
 * Конфигурация планировщика пакетного URL-теста.
 * Разделяет размер пакета [xrayBatchSize] (1..5 согласно libXray v26.11.9) и число параллельных вызовов ядра (всегда 1).
 */
data class PingScanConfig(
    val mode: PingScanMode = PingScanMode.FAST,
    val primaryTimeoutSec: Int = 2,
    val retryTimeoutSec: Int = 2,
    val retryOnAlternate: Boolean = true,
    val xrayBatchSize: Int = XRAY_PING_BATCH_SIZE,
    val minXrayBatchSize: Int = 3,
    val nativeWorkerCount: Int = 2,
    val coalesceWindowMs: Long = 60L,
    val maxWaitForNetworkMs: Long = 8_000L,
    val maxRetryRatio: Double = 0.5,
) {
    val safeXrayBatchSize: Int get() = xrayBatchSize.coerceIn(1, XRAY_PING_BATCH_SIZE)
    val safeMinXrayBatchSize: Int get() = minXrayBatchSize.coerceIn(1, safeXrayBatchSize)
    val safeNativeWorkerCount: Int get() = nativeWorkerCount.coerceIn(1, 3)

    companion object {
        fun forMode(mode: PingScanMode, requestedNativeConcurrency: Int = 2): PingScanConfig = when (mode) {
            PingScanMode.FAST -> PingScanConfig(
                mode = PingScanMode.FAST,
                primaryTimeoutSec = 2,
                retryTimeoutSec = 2,
                retryOnAlternate = true,
                xrayBatchSize = XRAY_PING_BATCH_SIZE,
                minXrayBatchSize = 3,
                nativeWorkerCount = requestedNativeConcurrency.coerceIn(1, 2),
                coalesceWindowMs = 60L,
                maxWaitForNetworkMs = 6_000L,
                maxRetryRatio = 0.5,
            )
            PingScanMode.DEEP -> PingScanConfig(
                mode = PingScanMode.DEEP,
                primaryTimeoutSec = 4,
                retryTimeoutSec = 4,
                retryOnAlternate = true,
                xrayBatchSize = XRAY_PING_BATCH_SIZE,
                minXrayBatchSize = 3,
                nativeWorkerCount = requestedNativeConcurrency.coerceIn(1, 3),
                coalesceWindowMs = 80L,
                maxWaitForNetworkMs = 8_000L,
                maxRetryRatio = 1.0,
            )
        }
    }
}

/**
 * Классифицирует текстовую ошибку libXray/транспорта без смешивания таймаутов и явных отказов.
 */
internal fun classifyPingError(
    error: String?,
    failure: PingFailure,
    routeStability: PingRouteStability? = null,
): PingOutcomeKind {
    if (failure == PingFailure.CONFIG_ERROR) return PingOutcomeKind.CONFIG_ERROR
    if (routeStability == PingRouteStability.ROUTE_CHANGED) return PingOutcomeKind.ROUTE_CHANGED
    val normalized = error.orEmpty().lowercase()
    return when {
        normalized.contains("cancel") -> PingOutcomeKind.CANCELLED
        normalized.contains("network is unreachable") ||
            normalized.contains("no internet") ||
            normalized.contains("нет сети") -> PingOutcomeKind.NO_INTERNET
        normalized.contains("timeout") ||
            normalized.contains("timed out") ||
            normalized.contains("deadline exceeded") ||
            normalized.contains("таймаут") -> PingOutcomeKind.TIMEOUT
        normalized.contains("connection refused") ||
            normalized.contains("unreachable") ||
            normalized.contains("reset by peer") ||
            normalized.contains("eof") ||
            normalized.contains("tls") ||
            normalized.contains("handshake") ||
            normalized.contains("no such host") ||
            normalized.contains("nxdomain") -> PingOutcomeKind.UNREACHABLE
        else -> PingOutcomeKind.INCONCLUSIVE
    }
}

internal fun PingProbeResult.resolvedOutcomeKind(): PingOutcomeKind {
    if (routeStability == PingRouteStability.ROUTE_CHANGED) return PingOutcomeKind.ROUTE_CHANGED
    outcomeKind?.let { return it }
    if (delayMs != null && delayMs >= 0L) return PingOutcomeKind.REACHABLE
    if (timedOut) return PingOutcomeKind.TIMEOUT
    return classifyPingError(error, failure, routeStability)
}

internal fun PingScope.displayLabel(): String = when (this) {
    PingScope.All -> "Все серверы"
    is PingScope.Subscription -> groupName
    is PingScope.Single -> profileName
    PingScope.UnreachableOnly -> "Недоступные"
    PingScope.InconclusiveOnly -> "Неопределённые"
    PingScope.Favorites -> "Избранные"
}

internal fun PingNetworkType?.shortRuLabel(): String = when (this) {
    PingNetworkType.WIFI -> "Wi-Fi"
    PingNetworkType.CELLULAR -> "Мобильная сеть"
    PingNetworkType.ETHERNET -> "Ethernet"
    null -> "Сеть неизвестна"
}
