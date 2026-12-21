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
    STOPPING("Отключение…", Tone.WAIT),
    START_ERROR("Ошибка подключения", Tone.FAILURE),
    CONNECTION_ERROR("Сбой соединения", Tone.FAILURE);

    val activeProfileCaption: String
        get() = if (tone == Tone.CONNECTED) "В туннеле" else title
}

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
        VpnConnectionState.RUNNING -> if (socksPort == 0) ConnectionPresentation.BLOCKED else when (health) {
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
