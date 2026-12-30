package com.mirage.vpn.data

internal const val LIVE_STATE_FRESH_MS = 15_000L

internal enum class Tone { IDLE, WAIT, FAILURE, CONNECTED }

internal enum class ConnectionPresentation(val title: String, val tone: Tone) {
    DISCONNECTED("VPN отключён", Tone.IDLE),
    STARTING("Подключение…", Tone.WAIT),
    CHECKING(ConnectionHealth.CHECKING.title, Tone.WAIT),
    CONNECTED("VPN подключён", Tone.CONNECTED),
    UNVERIFIED(ConnectionHealth.UNVERIFIED.title, Tone.WAIT),
    RESTORED(ConnectionHealth.RESTORED.title, Tone.CONNECTED),
    OFFLINE(ConnectionHealth.OFFLINE.title, Tone.FAILURE),
    PROBE_ERROR(ConnectionHealth.PROBE_ERROR.title, Tone.FAILURE),
    PATH_UNAVAILABLE(ConnectionHealth.PATH_UNAVAILABLE.title, Tone.FAILURE),
    SERVER_DOWN(ConnectionHealth.SERVER_DOWN.title, Tone.FAILURE),
    EXHAUSTED(ConnectionHealth.EXHAUSTED.title, Tone.FAILURE),
    LOCAL_ERROR(ConnectionHealth.LOCAL_ERROR.title, Tone.FAILURE),
    RECONNECTING(ConnectionHealth.RECONNECTING.title, Tone.WAIT),
    SWITCHING(ConnectionHealth.SWITCHING.title, Tone.WAIT),
    BLOCKED("Трафик заблокирован", Tone.FAILURE),
    ADAPTIVE_HELD("Трафик заблокирован, ищем подключение", Tone.FAILURE),
    ADAPTIVE_SEARCHING("Проверяем резерв", Tone.WAIT),
    ADAPTIVE_UNVALIDATED("Android не подтвердил сеть, проверяем VPN", Tone.WAIT),
    ADAPTIVE_VERIFYING("Проверяем новое подключение", Tone.WAIT),
    ADAPTIVE_BACKOFF("Нет доступного резерва", Tone.FAILURE),
    ADAPTIVE_PORTAL("Войдите в сеть Wi-Fi", Tone.FAILURE),
    STOPPING("Отключение…", Tone.WAIT),
    START_ERROR("Ошибка подключения", Tone.FAILURE),
    CONNECTION_ERROR("Сбой соединения", Tone.FAILURE);

    val activeProfileCaption: String
        get() = if (tone == Tone.CONNECTED) "В туннеле" else title
}

private val DIRECT_INTERNET_CHECK_LABELS = setOf(
    ConnectionPresentation.UNVERIFIED,
    ConnectionPresentation.PROBE_ERROR,
    ConnectionPresentation.PATH_UNAVAILABLE,
    ConnectionPresentation.SERVER_DOWN,
    ConnectionPresentation.EXHAUSTED,
)

private val WAIT_LINK_NETWORK_REASONS = setOf(
    AdaptiveReason.NO_LINK,
    AdaptiveReason.ROUTE_UNKNOWN,
    AdaptiveReason.IDLE,
)

internal fun formatAdaptiveRetryCountdown(nextRetryAtElapsedMs: Long, nowElapsedMs: Long): String? {
    if (nextRetryAtElapsedMs <= 0L || nowElapsedMs < 0L) return null
    val remainingSec = ((nextRetryAtElapsedMs - nowElapsedMs + 999L) / 1_000L).coerceAtLeast(0L)
    if (remainingSec <= 0L) return null
    return if (remainingSec >= 60L) {
        val min = remainingSec / 60L
        val sec = remainingSec % 60L
        if (sec == 0L) "${min} мин" else "${min} мин ${sec} с"
    } else {
        "${remainingSec} с"
    }
}

internal fun formatApproximateRetryWindow(nextRetryAtElapsedMs: Long, nowElapsedMs: Long): String? {
    if (nextRetryAtElapsedMs <= 0L || nowElapsedMs < 0L) return null
    val remainingSec = ((nextRetryAtElapsedMs - nowElapsedMs + 999L) / 1_000L).coerceAtLeast(0L)
    if (remainingSec <= 0L) return null
    return when {
        remainingSec < 45L -> "меньше минуты"
        remainingSec <= 89L -> "около 1 мин"
        else -> "около ${(remainingSec + 30L) / 60L} мин"
    }
}

internal fun VpnStatusSnapshot.adaptiveStatusSubtitle(@Suppress("UNUSED_PARAMETER") nowElapsedMs: Long): String? {
    if (state != VpnConnectionState.RUNNING || !adaptiveActive) return null
    return when {
        adaptivePhase == AdaptivePhase.WAIT_LINK && adaptiveReason == AdaptiveReason.ROUTE_UNKNOWN ->
            "Поиск резерва ждёт подтверждения маршрута"
        adaptivePhase == AdaptivePhase.WAIT_LINK && adaptiveReason == AdaptiveReason.NO_LINK ->
            "Поиск резерва ждёт доступной сети"
        adaptivePhase == AdaptivePhase.WAIT_LINK && adaptiveReason == AdaptiveReason.IDLE ->
            "Поиск резерва приостановлен в режиме сна"
        else -> null
    }
}

internal fun VpnStatusSnapshot.diagnosticDeferralNotice(nowElapsedMs: Long): String? {
    if (state != VpnConnectionState.RUNNING || !adaptiveActive) return null
    val window = formatApproximateRetryWindow(nextRetryAtElapsedMs, nowElapsedMs)
    val reasonText = when {
        adaptivePhase == AdaptivePhase.WAIT_LINK && adaptiveReason == AdaptiveReason.ROUTE_UNKNOWN ->
            "Ожидание подтверждения маршрута"
        adaptivePhase == AdaptivePhase.WAIT_LINK && adaptiveReason == AdaptiveReason.NO_LINK ->
            "Нет доступной сети"
        adaptivePhase == AdaptivePhase.WAIT_LINK && adaptiveReason == AdaptiveReason.IDLE ->
            "Режим сна"
        adaptivePhase == AdaptivePhase.BACKOFF ->
            "Нет доступного резерва"
        adaptivePhase == AdaptivePhase.HELD && trafficHeld ->
            "Трафик удерживается до проверки резерва"
        adaptiveReason == AdaptiveReason.PORTAL ->
            "Требуется вход в сеть Wi-Fi"
        else -> null
    }
    if (reasonText == null && window == null) return null
    return when {
        reasonText != null && window != null -> "Отсрочка · $reasonText (повтор: $window)"
        reasonText != null -> "Отсрочка · $reasonText"
        else -> "Повторная проверка · $window"
    }
}

internal fun VpnStatusSnapshot.connectionStageNotice(now: Long): String? {
    if (state != VpnConnectionState.RUNNING) return null
    val label = labelAt(now)
    return when {
        isTrafficBlocked() -> "Трафик удерживается"
        label == ConnectionPresentation.OFFLINE ||
            (adaptiveActive && adaptivePhase == AdaptivePhase.WAIT_LINK && adaptiveReason in WAIT_LINK_NETWORK_REASONS) ->
            "Ожидание сети"
        label == ConnectionPresentation.ADAPTIVE_SEARCHING ||
            label == ConnectionPresentation.ADAPTIVE_VERIFYING ||
            label == ConnectionPresentation.SWITCHING ->
            "Проверяем резерв"
        label.tone == Tone.CONNECTED &&
            diagnosticStateName != "PARTIAL" &&
            diagnosticStateName != "DEGRADED" ->
            "Связь подтверждена"
        else -> null
    }
}

internal fun VpnStatusSnapshot.canOfferDirectInternetCheck(now: Long): Boolean =
    state == VpnConnectionState.RUNNING &&
        socksPort > 0 &&
        !isTrafficBlocked() &&
        labelAt(now) in DIRECT_INTERNET_CHECK_LABELS

internal fun VpnStatusSnapshot.isTrafficBlocked(): Boolean =
    state == VpnConnectionState.RUNNING && (trafficHeld || socksPort <= 0)

internal fun VpnStatusSnapshot.labelAt(now: Long): ConnectionPresentation {
    val hasError = !errorMessage.isNullOrBlank()
    return when (state) {
        VpnConnectionState.STOPPED -> if (hasError) ConnectionPresentation.START_ERROR else ConnectionPresentation.DISCONNECTED
        VpnConnectionState.STOPPING -> ConnectionPresentation.STOPPING
        VpnConnectionState.STARTING -> when (health) {
            ConnectionHealth.RECONNECTING -> ConnectionPresentation.RECONNECTING
            ConnectionHealth.SWITCHING -> ConnectionPresentation.SWITCHING
            else -> ConnectionPresentation.STARTING
        }
        VpnConnectionState.RUNNING -> when {
            isTrafficBlocked() -> {
                if (trafficHeld && adaptiveActive && adaptivePhase != AdaptivePhase.BLOCKED_LOCAL) {
                    ConnectionPresentation.ADAPTIVE_HELD
                } else {
                    ConnectionPresentation.BLOCKED
                }
            }
            adaptiveActive && adaptiveReason == AdaptiveReason.PORTAL -> ConnectionPresentation.ADAPTIVE_PORTAL
            adaptiveActive && adaptivePhase == AdaptivePhase.SEARCH -> ConnectionPresentation.ADAPTIVE_SEARCHING
            adaptiveActive && (adaptivePhase == AdaptivePhase.SWITCH || adaptivePhase == AdaptivePhase.VERIFY) ->
                ConnectionPresentation.ADAPTIVE_VERIFYING
            adaptiveActive && adaptivePhase == AdaptivePhase.BACKOFF -> ConnectionPresentation.ADAPTIVE_BACKOFF
            adaptiveActive && adaptiveReason == AdaptiveReason.UNVALIDATED &&
                health != ConnectionHealth.HEALTHY && health != ConnectionHealth.RESTORED ->
                ConnectionPresentation.ADAPTIVE_UNVALIDATED
            else -> when (health) {
                ConnectionHealth.CHECKING -> ConnectionPresentation.CHECKING
                ConnectionHealth.LOCAL_ERROR -> ConnectionPresentation.LOCAL_ERROR
                ConnectionHealth.PROBE_ERROR -> ConnectionPresentation.PROBE_ERROR
                ConnectionHealth.PATH_UNAVAILABLE -> ConnectionPresentation.PATH_UNAVAILABLE
                ConnectionHealth.SERVER_DOWN -> ConnectionPresentation.SERVER_DOWN
                ConnectionHealth.OFFLINE -> ConnectionPresentation.OFFLINE
                ConnectionHealth.RECONNECTING -> ConnectionPresentation.RECONNECTING
                ConnectionHealth.SWITCHING -> ConnectionPresentation.SWITCHING
                ConnectionHealth.EXHAUSTED -> ConnectionPresentation.EXHAUSTED
                ConnectionHealth.HEALTHY, ConnectionHealth.RESTORED, ConnectionHealth.UNVERIFIED -> when {
                    hasError -> ConnectionPresentation.CONNECTION_ERROR
                    now - updatedAtMs > LIVE_STATE_FRESH_MS -> ConnectionPresentation.CHECKING
                    health == ConnectionHealth.RESTORED -> ConnectionPresentation.RESTORED
                    health == ConnectionHealth.UNVERIFIED -> ConnectionPresentation.UNVERIFIED
                    else -> ConnectionPresentation.CONNECTED
                }
            }
        }
    }
}
