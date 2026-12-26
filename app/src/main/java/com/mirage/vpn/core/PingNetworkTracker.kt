package com.mirage.vpn.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.mirage.vpn.data.PingNetworkType

enum class PingRouteStability {
    /** Стабильная известная валидированная сеть (WIFI / CELLULAR / ETHERNET). */
    STABLE_KNOWN,

    /** Стабильная сеть, тип которой неизвестен (невалидированная или нестандартный транспорт), без смены маршрута. */
    STABLE_UNKNOWN,

    /** Доказанная смена маршрута (смена сети, ревизии, валидации, типа или поздний callback). */
    ROUTE_CHANGED,
}

data class PingRouteSnapshot(
    val networkKey: Any?,
    val type: PingNetworkType?,
    val validated: Boolean,
    val revision: Long,
    val tracked: Boolean = true,
    val networkHandle: Long? = null,
) {
    fun compareWith(end: PingRouteSnapshot): PingRouteStability {
        if (!tracked || !end.tracked) {
            if (tracked != end.tracked || networkKey != end.networkKey || networkHandle != end.networkHandle) {
                return PingRouteStability.ROUTE_CHANGED
            }
            return when {
                type != null && type == end.type && validated && end.validated ->
                    if (networkKey != null) PingRouteStability.STABLE_KNOWN else PingRouteStability.STABLE_UNKNOWN
                type == null && end.type == null && validated == end.validated -> PingRouteStability.STABLE_UNKNOWN
                else -> PingRouteStability.ROUTE_CHANGED
            }
        }
        if (revision != end.revision ||
            networkKey != end.networkKey ||
            networkHandle != end.networkHandle ||
            validated != end.validated ||
            type != end.type
        ) {
            return PingRouteStability.ROUTE_CHANGED
        }
        return if (type != null && validated) {
            PingRouteStability.STABLE_KNOWN
        } else {
            PingRouteStability.STABLE_UNKNOWN
        }
    }

    fun isSameRouteAs(other: PingRouteSnapshot): Boolean =
        compareWith(other) != PingRouteStability.ROUTE_CHANGED

    /** Эфемерный маркер маршрута в памяти (не сохраняется в библиотеке и не пишется на диск). */
    val ephemeralToken: String
        get() = if (!tracked) {
            "untracked:key=${networkKey?.hashCode() ?: 0}:h=${networkHandle ?: 0L}:${type?.name ?: "UNKNOWN"}:$validated"
        } else {
            "rev=$revision:key=${networkKey?.hashCode() ?: 0}:h=${networkHandle ?: 0L}:type=${type?.name ?: "UNKNOWN"}:v=$validated"
        }
}

internal interface PingRouteObserver {
    fun observe(): PingRouteSnapshot
}

/**
 * Потокобезопасный наблюдатель маршрута без привязки к Android SDK для детерминированного тестирования.
 * Сохраняет наблюдаемую ревизию даже при отсутствии известного типа сети.
 */
internal class PingRouteMonitor(
    private val readActive: () -> RawRouteState?,
    private val isTracked: () -> Boolean = { true },
) : PingRouteObserver {
    data class RawRouteState(
        val networkKey: Any?,
        val type: PingNetworkType?,
        val validated: Boolean,
        val networkHandle: Long? = null,
    )

    private val lock = Any()
    private var revision = 0L
    private var hasLastObserved = false
    private var lastObservedKey: Any? = null
    private var lastObservedHandle: Long? = null
    private var lastObservedType: PingNetworkType? = null
    private var lastObservedValidated = false
    private var initialCallbackPending = true
    private var awaitingInitialCapsKey: Any? = null

    fun onNetworkAvailable(networkKey: Any?, networkHandle: Long? = null) {
        synchronized(lock) {
            if (initialCallbackPending) {
                initialCallbackPending = false
                if (hasLastObserved && lastObservedKey == networkKey && lastObservedHandle == networkHandle) {
                    // Начальная доставка onAvailable для уже прочитанной активной сети не рвёт стабильность.
                    awaitingInitialCapsKey = networkKey
                    return
                }
                awaitingInitialCapsKey = networkKey
                revision++
                hasLastObserved = true
                lastObservedKey = networkKey
                lastObservedHandle = networkHandle
                lastObservedType = null
                lastObservedValidated = false
                return
            }
            awaitingInitialCapsKey = null
            revision++
            hasLastObserved = true
            lastObservedKey = networkKey
            lastObservedHandle = networkHandle
            lastObservedType = null
            lastObservedValidated = false
        }
    }

    fun onNetworkLost(networkKey: Any?) {
        synchronized(lock) {
            initialCallbackPending = false
            awaitingInitialCapsKey = null
            revision++
            if (lastObservedKey == networkKey) {
                lastObservedKey = null
                lastObservedHandle = null
                lastObservedType = null
                lastObservedValidated = false
                hasLastObserved = true
            }
        }
    }

    fun onCapabilitiesChanged(
        networkKey: Any?,
        type: PingNetworkType?,
        validated: Boolean,
        networkHandle: Long? = null,
    ) {
        synchronized(lock) {
            initialCallbackPending = false
            val isInitialCaps = awaitingInitialCapsKey != null && awaitingInitialCapsKey == networkKey
            awaitingInitialCapsKey = null
            if (isInitialCaps &&
                hasLastObserved &&
                lastObservedKey == networkKey &&
                lastObservedHandle == networkHandle &&
                lastObservedType == type &&
                lastObservedValidated == validated
            ) {
                return
            }
            if (!hasLastObserved ||
                lastObservedKey != networkKey ||
                lastObservedHandle != networkHandle ||
                lastObservedType != type ||
                lastObservedValidated != validated
            ) {
                revision++
                hasLastObserved = true
                lastObservedKey = networkKey
                lastObservedHandle = networkHandle
                lastObservedType = type
                lastObservedValidated = validated
            }
        }
    }

    override fun observe(): PingRouteSnapshot {
        val tracked = isTracked()
        if (!tracked) {
            val raw = runCatching { readActive() }.getOrNull()
            val rev = synchronized(lock) { revision }
            return PingRouteSnapshot(
                networkKey = raw?.networkKey,
                type = raw?.type,
                validated = raw?.validated == true,
                revision = rev,
                tracked = false,
                networkHandle = raw?.networkHandle,
            )
        }
        val beforeRev = synchronized(lock) { revision }
        val first = runCatching { readActive() }.getOrNull()
        val second = runCatching { readActive() }.getOrNull()
        synchronized(lock) {
            val currentRev = revision
            val effective = second
            val effectiveValidated = effective?.validated == true
            if (currentRev != beforeRev || first != second) {
                revision++
                hasLastObserved = true
                lastObservedKey = effective?.networkKey
                lastObservedHandle = effective?.networkHandle
                lastObservedType = effective?.type
                lastObservedValidated = effectiveValidated
                return PingRouteSnapshot(
                    networkKey = effective?.networkKey,
                    type = effective?.type,
                    validated = effectiveValidated,
                    revision = revision,
                    tracked = true,
                    networkHandle = effective?.networkHandle,
                )
            }
            if (hasLastObserved && (
                    lastObservedKey != effective?.networkKey ||
                        lastObservedHandle != effective?.networkHandle ||
                        lastObservedType != effective?.type ||
                        lastObservedValidated != effectiveValidated
                    )
            ) {
                revision++
                lastObservedKey = effective?.networkKey
                lastObservedHandle = effective?.networkHandle
                lastObservedType = effective?.type
                lastObservedValidated = effectiveValidated
                return PingRouteSnapshot(
                    networkKey = effective?.networkKey,
                    type = effective?.type,
                    validated = effectiveValidated,
                    revision = revision,
                    tracked = true,
                    networkHandle = effective?.networkHandle,
                )
            }
            hasLastObserved = true
            lastObservedKey = effective?.networkKey
            lastObservedHandle = effective?.networkHandle
            lastObservedType = effective?.type
            lastObservedValidated = effectiveValidated
            return PingRouteSnapshot(
                networkKey = effective?.networkKey,
                type = effective?.type,
                validated = effectiveValidated,
                revision = currentRev,
                tracked = true,
                networkHandle = effective?.networkHandle,
            )
        }
    }
}

private fun NetworkCapabilities.isValidatedDirectRoute(): Boolean =
    !hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
        hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)

private fun NetworkCapabilities.pingNetworkType(): PingNetworkType? {
    if (!isValidatedDirectRoute()) return null
    return listOf(
        NetworkCapabilities.TRANSPORT_WIFI to PingNetworkType.WIFI,
        NetworkCapabilities.TRANSPORT_CELLULAR to PingNetworkType.CELLULAR,
        NetworkCapabilities.TRANSPORT_ETHERNET to PingNetworkType.ETHERNET,
    ).singleOrNull { (transport, _) -> hasTransport(transport) }?.second
}

internal data class CurrentPingNetworkInfo(
    val type: PingNetworkType?,
    val networkHandle: Long?,
    val validated: Boolean,
)

internal fun currentPingNetworkInfo(context: Context): CurrentPingNetworkInfo =
    runCatching {
        val manager = context.getSystemService(ConnectivityManager::class.java)
            ?: return CurrentPingNetworkInfo(null, null, false)
        val network = manager.activeNetwork
            ?: return CurrentPingNetworkInfo(null, null, false)
        val caps = manager.getNetworkCapabilities(network)
        val direct = caps != null && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        val validated = caps?.isValidatedDirectRoute() == true
        CurrentPingNetworkInfo(
            type = caps?.pingNetworkType(),
            networkHandle = if (direct) network.networkHandle else null,
            validated = validated,
        )
    }.getOrElse { CurrentPingNetworkInfo(null, null, false) }

internal fun currentPingNetworkType(context: Context): PingNetworkType? =
    currentPingNetworkInfo(context).type

private fun readActiveRouteState(manager: ConnectivityManager?): PingRouteMonitor.RawRouteState? {
    if (manager == null) return null
    val network = manager.activeNetwork ?: return null
    val caps = manager.getNetworkCapabilities(network)
    val direct = caps != null && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    return PingRouteMonitor.RawRouteState(
        networkKey = network,
        type = caps?.pingNetworkType(),
        validated = caps?.isValidatedDirectRoute() == true,
        networkHandle = if (direct) network.networkHandle else null,
    )
}

/** Watches the route available to URL tests in the UI process without binding their sockets. */
internal class PingNetworkTracker(context: Context) : AutoCloseable, PingRouteObserver {
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    @Volatile
    private var registered = false

    private val monitor = PingRouteMonitor(
        readActive = { readActiveRouteState(manager) },
        isTracked = { registered && manager != null },
    )

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val caps = runCatching { manager?.getNetworkCapabilities(network) }.getOrNull()
            val direct = caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            monitor.onNetworkAvailable(network, if (direct) network.networkHandle else null)
        }

        override fun onLost(network: Network) {
            monitor.onNetworkLost(network)
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            val direct = !networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            monitor.onCapabilitiesChanged(
                networkKey = network,
                type = networkCapabilities.pingNetworkType(),
                validated = networkCapabilities.isValidatedDirectRoute(),
                networkHandle = if (direct) network.networkHandle else null,
            )
        }
    }

    init {
        registered = manager != null &&
            runCatching { manager.registerDefaultNetworkCallback(callback) }.isSuccess
    }

    override fun observe(): PingRouteSnapshot = monitor.observe()

    override fun close() {
        if (registered) runCatching { manager?.unregisterNetworkCallback(callback) }
    }
}
