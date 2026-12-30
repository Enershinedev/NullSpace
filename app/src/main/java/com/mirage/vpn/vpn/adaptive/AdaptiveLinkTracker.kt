package com.mirage.vpn.vpn.adaptive

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Process
import android.os.Looper
import android.os.SystemClock
import com.mirage.vpn.data.AdaptiveReason
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.vpn.RecoveryCoordinator
import java.net.Inet4Address
import java.net.Inet6Address
import java.util.concurrent.atomic.AtomicInteger

internal enum class AdaptiveTransport {
    WIFI,
    CELLULAR,
    ETHERNET,
    OTHER,
    NONE;

    fun toPingNetworkType(): PingNetworkType? = when (this) {
        WIFI -> PingNetworkType.WIFI
        CELLULAR -> PingNetworkType.CELLULAR
        ETHERNET -> PingNetworkType.ETHERNET
        OTHER, NONE -> null
    }
}

internal data class AdaptiveCapabilitiesSnapshot(
    val hasInternet: Boolean,
    val notVpn: Boolean,
    val notSuspended: Boolean,
    val hasVpnTransport: Boolean,
    val validated: Boolean,
    val captivePortal: Boolean,
    val notMetered: Boolean,
    val transport: AdaptiveTransport,
    val ownVpn: Boolean = false,
) {
    val isDirectlyUsable: Boolean
        get() = hasInternet && notVpn && notSuspended && !hasVpnTransport && !captivePortal &&
            transport != AdaptiveTransport.NONE && transport != AdaptiveTransport.OTHER
}

internal data class AdaptiveLinkPropertiesSnapshot(
    val interfaceName: String,
    val addresses: Set<String>,
    val dnsServers: Set<String>,
    val privateDnsActive: Boolean,
    val privateDnsServerName: String?,
    val hasDefaultIpv4Route: Boolean,
    val hasDefaultIpv6Route: Boolean,
    val mtu: Int,
) {
    override fun toString(): String =
        "AdaptiveLinkPropertiesSnapshot(iface=$interfaceName, addrs=${addresses.size}, " +
            "dns=${dnsServers.size}, privDns=$privateDnsActive, v4=$hasDefaultIpv4Route, " +
            "v6=$hasDefaultIpv6Route, mtu=$mtu)"
}

/** Complete observation from the NOT_VPN callback, including UID access. */
internal data class PhysicalRouteObservation(
    val handle: Long,
    val capabilities: AdaptiveCapabilitiesSnapshot,
    val properties: AdaptiveLinkPropertiesSnapshot,
    val blocked: Boolean,
)

internal data class AdaptiveLinkSnapshot(
    val registrationEpoch: Long = 0L,
    val linkEpoch: Long = 0L,
    val networkHandle: Long? = null,
    val capabilities: AdaptiveCapabilitiesSnapshot? = null,
    val linkProperties: AdaptiveLinkPropertiesSnapshot? = null,
    val uidBlocked: Boolean = false,
    val changedAtElapsedMs: Long = 0L,
) {
    val isComplete: Boolean
        get() = networkHandle != null && capabilities != null && linkProperties != null

    val stableAtElapsedMs: Long
        get() = if (changedAtElapsedMs > 0L) changedAtElapsedMs + MIN_STABLE_MS else 0L

    val actualPingNetworkType: PingNetworkType?
        get() = if (isComplete && !uidBlocked && capabilities?.isDirectlyUsable == true) {
            capabilities.transport.toPingNetworkType()
        } else {
            null
        }

    val isWeakNetworkHint: Boolean
        get() = capabilities?.validated != true

    companion object {
        const val MIN_STABLE_MS = 1_000L
    }
}

internal sealed class AdaptiveLinkEligibility {
    data class Eligible(
        val validated: Boolean,
        val reason: AdaptiveReason,
        val networkHandle: Long,
        val pingNetworkType: PingNetworkType?,
        val weakNetworkHint: Boolean,
    ) : AdaptiveLinkEligibility()

    data class Ineligible(val reason: AdaptiveReason) : AdaptiveLinkEligibility()
}

/**
 * Pure-Kotlin state machine tracking the excluded-UID default network.
 * Serializes updates and increments `registrationEpoch` / `linkEpoch` on normalized changes only.
 */
internal class AdaptiveLinkState(
    private val sdkInt: Int = Build.VERSION.SDK_INT,
    private val nowElapsedMs: () -> Long,
) {
    private val lock = Any()
    private var registrationEpoch: Long = 0L
    private var linkEpoch: Long = 0L
    private var activeHandle: Long? = null
    private var capabilities: AdaptiveCapabilitiesSnapshot? = null
    private var linkProperties: AdaptiveLinkPropertiesSnapshot? = null
    private var uidBlocked: Boolean? = null
    private var physical: PhysicalRouteObservation? = null
    private var changedAtElapsedMs: Long = 0L

    fun snapshot(): AdaptiveLinkSnapshot = synchronized(lock) { snapshotLocked() }

    private fun isOwnVpnLocked(sdkInt: Int = this.sdkInt): Boolean {
        val caps = capabilities ?: return false
        if (!caps.hasVpnTransport) return false
        if (caps.ownVpn) return true
        val lp = linkProperties
        return sdkInt < Build.VERSION_CODES.R && lp != null && "198.18.0.1" in lp.addresses
    }

    fun onPhysicalRoute(next: PhysicalRouteObservation?, sdkInt: Int = this.sdkInt): Boolean = synchronized(lock) {
        if (physical == next) return false
        physical = next
        if (!isOwnVpnLocked(sdkInt)) return false
        linkEpoch++
        changedAtElapsedMs = nowElapsedMs()
        true
    }

    fun onRegistrationReplaced(): AdaptiveLinkSnapshot = synchronized(lock) {
        registrationEpoch++
        val hadState = activeHandle != null || capabilities != null || linkProperties != null || uidBlocked == true
        physical = null
        activeHandle = null
        capabilities = null
        linkProperties = null
        uidBlocked = null
        if (hadState) {
            linkEpoch++
            changedAtElapsedMs = nowElapsedMs()
        }
        snapshotLocked()
    }

    fun onAvailable(networkHandle: Long): Boolean = synchronized(lock) {
        if (activeHandle == networkHandle) return false
        activeHandle = networkHandle
        capabilities = null
        linkProperties = null
        uidBlocked = null
        linkEpoch++
        changedAtElapsedMs = nowElapsedMs()
        true
    }

    fun onCapabilitiesChanged(networkHandle: Long, next: AdaptiveCapabilitiesSnapshot): Boolean = synchronized(lock) {
        if (activeHandle != networkHandle) return false
        if (capabilities == next) return false
        capabilities = next
        linkEpoch++
        changedAtElapsedMs = nowElapsedMs()
        true
    }

    fun onLinkPropertiesChanged(networkHandle: Long, next: AdaptiveLinkPropertiesSnapshot): Boolean = synchronized(lock) {
        if (activeHandle != networkHandle) return false
        if (linkProperties == next) return false
        linkProperties = next
        linkEpoch++
        changedAtElapsedMs = nowElapsedMs()
        true
    }

    fun onBlockedStatusChanged(networkHandle: Long, blocked: Boolean): Boolean = synchronized(lock) {
        if (activeHandle != networkHandle) return false
        if (uidBlocked == blocked) return false
        uidBlocked = blocked
        linkEpoch++
        changedAtElapsedMs = nowElapsedMs()
        true
    }

    fun onLost(networkHandle: Long): Boolean = synchronized(lock) {
        if (activeHandle != networkHandle) return false
        activeHandle = null
        capabilities = null
        linkProperties = null
        uidBlocked = null
        linkEpoch++
        changedAtElapsedMs = nowElapsedMs()
        true
    }

    private fun snapshotLocked(): AdaptiveLinkSnapshot {
        // Some systems report our TUN to the default callback even though the
        // excluded UID's activeNetwork is physical. Never use the TUN as a route.
        // evaluateEligibility still requires the live UID network, capabilities
        // and recovery ticket to independently match the observed physical link.
        val caps = capabilities
        val lp = linkProperties
        val isOwnVpn = isOwnVpnLocked()
        val direct = physical?.takeIf {
            isOwnVpn && caps != null && !caps.captivePortal && lp != null && uidBlocked == false
        }
        return AdaptiveLinkSnapshot(
            registrationEpoch = registrationEpoch,
            linkEpoch = linkEpoch,
            networkHandle = direct?.handle ?: activeHandle,
            capabilities = direct?.capabilities ?: caps,
            linkProperties = direct?.properties ?: linkProperties,
            uidBlocked = direct?.blocked ?: (uidBlocked == true),
            changedAtElapsedMs = changedAtElapsedMs,
        )
    }

    companion object {
        /**
         * Evaluates whether adaptive search/probe is permitted on the current excluded-UID route.
         * Must be invoked outside NetworkCallback and locks, passing live ConnectivityManager data.
         */
        fun evaluateEligibility(
            tracked: AdaptiveLinkSnapshot,
            liveActiveHandle: Long?,
            liveCapabilities: AdaptiveCapabilitiesSnapshot?,
            physicalNetworkHandle: Long?,
            physicalTicket: RecoveryCoordinator.Ticket?,
        ): AdaptiveLinkEligibility {
            val trackedHandle = tracked.networkHandle
            if (trackedHandle == null || liveActiveHandle == null) {
                return AdaptiveLinkEligibility.Ineligible(AdaptiveReason.NO_LINK)
            }
            if (tracked.uidBlocked) {
                return AdaptiveLinkEligibility.Ineligible(AdaptiveReason.NO_LINK)
            }
            val caps = tracked.capabilities
            if (caps == null || liveCapabilities == null) {
                return AdaptiveLinkEligibility.Ineligible(AdaptiveReason.ROUTE_UNKNOWN)
            }
            if (caps.captivePortal || liveCapabilities.captivePortal) {
                return AdaptiveLinkEligibility.Ineligible(AdaptiveReason.PORTAL)
            }
            if (caps.hasVpnTransport || liveCapabilities.hasVpnTransport || !caps.notVpn || !liveCapabilities.notVpn) {
                return AdaptiveLinkEligibility.Ineligible(AdaptiveReason.ROUTE_UNKNOWN)
            }
            if (!caps.hasInternet || !liveCapabilities.hasInternet || !caps.notSuspended || !liveCapabilities.notSuspended) {
                return AdaptiveLinkEligibility.Ineligible(AdaptiveReason.NO_LINK)
            }
            if (caps.transport == AdaptiveTransport.NONE || caps.transport == AdaptiveTransport.OTHER ||
                liveCapabilities.transport != caps.transport
            ) {
                return AdaptiveLinkEligibility.Ineligible(AdaptiveReason.ROUTE_UNKNOWN)
            }
            if (tracked.linkProperties == null) {
                return AdaptiveLinkEligibility.Ineligible(AdaptiveReason.ROUTE_UNKNOWN)
            }
            if (liveActiveHandle != trackedHandle) {
                return AdaptiveLinkEligibility.Ineligible(AdaptiveReason.ROUTE_UNKNOWN)
            }
            if (physicalTicket == null || !physicalTicket.present) {
                return AdaptiveLinkEligibility.Ineligible(AdaptiveReason.NO_LINK)
            }
            if (physicalNetworkHandle == null || physicalNetworkHandle != trackedHandle) {
                return AdaptiveLinkEligibility.Ineligible(AdaptiveReason.ROUTE_UNKNOWN)
            }
            val validated = caps.validated && liveCapabilities.validated
            return AdaptiveLinkEligibility.Eligible(
                validated = validated,
                reason = if (validated) AdaptiveReason.NONE else AdaptiveReason.UNVALIDATED,
                networkHandle = trackedHandle,
                pingNetworkType = caps.transport.toPingNetworkType(),
                weakNetworkHint = !validated,
            )
        }
    }
}

/**
 * Android ConnectivityManager adapter for tracking the excluded-UID default network.
 * Registered only while adaptive recovery is active and unregistered on stop/destroy.
 */
internal class AdaptiveLinkTracker(
    private val connectivityManager: ConnectivityManager,
    private val looper: Looper,
    private val onLinkChanged: (AdaptiveLinkSnapshot) -> Unit = {},
    nowElapsedMs: () -> Long = SystemClock::elapsedRealtime,
) {
    private val state = AdaptiveLinkState(nowElapsedMs = nowElapsedMs)
    private val regLock = Any()
    @Volatile private var activeCallback: ConnectivityManager.NetworkCallback? = null
    private val activeRegistrationCount = AtomicInteger(0)

    val registeredCount: Int
        get() = activeRegistrationCount.get()

    fun snapshot(): AdaptiveLinkSnapshot = state.snapshot()

    fun updatePhysicalRoute(route: PhysicalRouteObservation?): Boolean = state.onPhysicalRoute(route)

    fun notifyPhysicalChange() = onLinkChanged(state.snapshot())

    fun register(): Boolean {
        val old = synchronized(regLock) {
            val prev = activeCallback
            activeCallback = null
            prev
        }
        if (old != null) {
            unregisterCallbackSafe(old)
        }
        state.onRegistrationReplaced()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (activeCallback !== this) return
                if (state.onAvailable(network.networkHandle)) {
                    onLinkChanged(state.snapshot())
                }
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                if (activeCallback !== this) return
                if (state.onCapabilitiesChanged(network.networkHandle, fromCapabilities(networkCapabilities))) {
                    onLinkChanged(state.snapshot())
                }
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                if (activeCallback !== this) return
                if (state.onLinkPropertiesChanged(network.networkHandle, fromLinkProperties(linkProperties))) {
                    onLinkChanged(state.snapshot())
                }
            }

            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                if (activeCallback !== this) return
                if (state.onBlockedStatusChanged(network.networkHandle, blocked)) {
                    onLinkChanged(state.snapshot())
                }
            }

            override fun onLost(network: Network) {
                if (activeCallback !== this) return
                if (state.onLost(network.networkHandle)) {
                    onLinkChanged(state.snapshot())
                }
            }
        }
        return runCatching {
            synchronized(regLock) { activeCallback = cb }
            connectivityManager.registerDefaultNetworkCallback(cb, Handler(looper))
            activeRegistrationCount.incrementAndGet()
            true
        }.getOrElse {
            synchronized(regLock) {
                if (activeCallback === cb) activeCallback = null
            }
            false
        }
    }

    fun unregister() {
        val old = synchronized(regLock) {
            val prev = activeCallback ?: return
            activeCallback = null
            prev
        }
        state.onRegistrationReplaced()
        unregisterCallbackSafe(old)
    }

    fun evaluateLiveEligibility(
        physicalNetwork: Network?,
        physicalTicket: RecoveryCoordinator.Ticket?,
    ): AdaptiveLinkEligibility {
        val tracked = state.snapshot()
        val liveNet = runCatching { connectivityManager.activeNetwork }.getOrNull()
        val liveCaps = liveNet?.let { net ->
            runCatching { connectivityManager.getNetworkCapabilities(net) }.getOrNull()
        }?.let(::fromCapabilities)
        return AdaptiveLinkState.evaluateEligibility(
            tracked = tracked,
            liveActiveHandle = liveNet?.networkHandle,
            liveCapabilities = liveCaps,
            physicalNetworkHandle = physicalNetwork?.networkHandle,
            physicalTicket = physicalTicket,
        )
    }

    private fun unregisterCallbackSafe(cb: ConnectivityManager.NetworkCallback) {
        runCatching { connectivityManager.unregisterNetworkCallback(cb) }
        activeRegistrationCount.updateAndGet { (it - 1).coerceAtLeast(0) }
    }

    companion object {
        fun fromCapabilities(caps: NetworkCapabilities): AdaptiveCapabilitiesSnapshot {
            val transport = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> AdaptiveTransport.WIFI
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> AdaptiveTransport.CELLULAR
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> AdaptiveTransport.ETHERNET
                else -> AdaptiveTransport.OTHER
            }
            return AdaptiveCapabilitiesSnapshot(
                hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                notVpn = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
                notSuspended = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED),
                hasVpnTransport = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
                validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                captivePortal = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL),
                notMetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
                transport = transport,
                ownVpn = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && caps.ownerUid == Process.myUid(),
            )
        }

        fun fromLinkProperties(lp: LinkProperties): AdaptiveLinkPropertiesSnapshot {
            val addresses = lp.linkAddresses
                .map { it.address }
                .filterNot { it.isLinkLocalAddress }
                .mapNotNull { it.hostAddress }
                .toSortedSet()
            val dnsServers = lp.dnsServers
                .mapNotNull { it.hostAddress }
                .toSortedSet()
            var hasV4 = false
            var hasV6 = false
            for (route in lp.routes) {
                if (route.isDefaultRoute) {
                    val addr = route.destination.address
                    if (addr is Inet4Address) hasV4 = true
                    if (addr is Inet6Address) hasV6 = true
                }
            }
            return AdaptiveLinkPropertiesSnapshot(
                interfaceName = lp.interfaceName.orEmpty(),
                addresses = addresses,
                dnsServers = dnsServers,
                privateDnsActive = lp.isPrivateDnsActive,
                privateDnsServerName = lp.privateDnsServerName?.takeIf { it.isNotBlank() },
                hasDefaultIpv4Route = hasV4,
                hasDefaultIpv6Route = hasV6,
                mtu = lp.mtu,
            )
        }
    }
}
