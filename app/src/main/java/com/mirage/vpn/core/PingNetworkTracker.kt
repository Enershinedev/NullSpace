package com.mirage.vpn.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.mirage.vpn.data.PingNetworkType
import java.util.concurrent.atomic.AtomicLong

private fun NetworkCapabilities.pingNetworkType(): PingNetworkType? {
    if (hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
        !hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    ) return null
    return listOf(
        NetworkCapabilities.TRANSPORT_WIFI to PingNetworkType.WIFI,
        NetworkCapabilities.TRANSPORT_CELLULAR to PingNetworkType.CELLULAR,
        NetworkCapabilities.TRANSPORT_ETHERNET to PingNetworkType.ETHERNET,
    ).singleOrNull { (transport, _) -> hasTransport(transport) }?.second
}

internal fun currentPingNetworkType(context: Context): PingNetworkType? =
    runCatching {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val network = manager.activeNetwork ?: return null
        manager.getNetworkCapabilities(network)?.pingNetworkType()
    }.getOrNull()

/** Watches the route available to URL tests in the UI process without binding their sockets. */
internal class PingNetworkTracker(context: Context) : AutoCloseable {
    data class Observation(val network: Network, val type: PingNetworkType, val revision: Long)

    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private val revision = AtomicLong()
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            revision.incrementAndGet()
        }

        override fun onLost(network: Network) {
            revision.incrementAndGet()
        }
    }
    private val registered = manager != null &&
        runCatching { manager.registerDefaultNetworkCallback(callback) }.isSuccess

    fun observe(): Observation? = runCatching {
        if (!registered || manager == null) return null
        val before = revision.get()
        val network = manager.activeNetwork ?: return null
        val type = manager.getNetworkCapabilities(network)?.pingNetworkType() ?: return null
        if (before == revision.get() && network == manager.activeNetwork) Observation(network, type, before) else null
    }.getOrNull()

    override fun close() {
        if (registered) runCatching { manager?.unregisterNetworkCallback(callback) }
    }
}
