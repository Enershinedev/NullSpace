package com.mirage.vpn.vpn

import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.SplitTunnelMode
import com.mirage.vpn.parser.NetworkValidators

internal interface TunBuilderTarget {
    fun setSession(session: String)
    fun setMtu(mtu: Int)
    fun setMetered(isMetered: Boolean)
    fun setUnderlyingNetworks(networks: Array<android.net.Network>?)
    fun addAddress(address: String, prefixLength: Int)
    fun addRoute(address: String, prefixLength: Int)
    fun addDnsServer(address: String)
    fun addAllowedApplication(packageName: String)
    fun addDisallowedApplication(packageName: String)
    fun allowFamily(family: Int)
}

internal data class TunPolicy(
    val mtu: Int,
    val ipv6: Boolean,
    val bypassLan: Boolean,
    val dns: List<String>,
    val includeOnly: Boolean,
    val apps: Map<String, Int>,
) {
    fun routes(): List<Pair<String, Int>> = buildList {
        if (bypassLan) addAll(NetworkValidators.computeIpv4PublicRoutesExcludingLan())
        else add("0.0.0.0" to 0)
        if (ipv6) {
            if (bypassLan) addAll(NetworkValidators.publicRoutes(16, NetworkValidators.IPV6_LAN_PREFIXES))
            else add("::" to 0)
        }
    }

    fun applyTo(
        target: TunBuilderTarget,
        selfPackageName: String,
        ownUid: Int,
        resolveUid: (String) -> Int,
    ) {
        target.setSession("NullSpace VPN")
        target.setMtu(mtu)
        target.setMetered(false)
        target.setUnderlyingNetworks(null)
        target.addAddress("198.18.0.1", 24)
        if (ipv6) target.addAddress("fc00::1", 128)
        for ((addr, prefix) in routes()) target.addRoute(addr, prefix)
        dns.forEach { target.addDnsServer(it) }

        if (!includeOnly) target.addDisallowedApplication(selfPackageName)
        for ((pkg, uid) in apps) {
            check(resolveUid(pkg) == uid && uid != ownUid) {
                "Изменился UID приложения $pkg, повторите подключение"
            }
            if (includeOnly) target.addAllowedApplication(pkg)
            else target.addDisallowedApplication(pkg)
        }
    }

    companion object {
        fun resolve(context: android.content.Context, settings: AppSettings): TunPolicy =
            resolve(settings, android.os.Process.myUid()) { pkg ->
                try {
                    context.packageManager.getPackageUid(pkg, 0)
                } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
                    null
                }
            }

        fun resolve(settings: AppSettings, ownUid: Int, uid: (String) -> Int?): TunPolicy {
            val include = settings.splitTunnelMode == SplitTunnelMode.INCLUDE
            val packages = if (include) settings.allowedApps else settings.excludedApps
            val apps = packages.mapNotNull { name ->
                uid(name)?.takeUnless { it == ownUid }?.let { name to it }
            }.toMap()
            require(!include || apps.isNotEmpty()) {
                "Для режима «Только выбранные» выберите хотя бы одно установленное приложение кроме NullSpace"
            }
            return TunPolicy(
                settings.mtu.coerceIn(if (settings.ipv6Enabled) 1280 else 1200, 1500),
                settings.ipv6Enabled, settings.bypassLan,
                NetworkValidators.sanitizeDnsList(settings.dnsServer, appendSecondaryFallback = true),
                include, apps,
            )
        }
    }
}

// Owned exclusively under CoreVpnService.stateMutex. Failed establishment must
// leave the old descriptor available for the next recovery attempt or STOP.
internal class TunOwner<T : java.io.Closeable> {
    @Volatile
    var current: T? = null
        private set
    private var policy: TunPolicy? = null

    fun matchesCurrent(request: TunPolicy, valid: (T) -> Boolean): Boolean {
        val old = current ?: return false
        return policy == request && valid(old)
    }

    fun acquire(request: TunPolicy, valid: (T) -> Boolean, establish: (TunPolicy) -> T): T {
        val old = current
        if (policy == request && old != null && valid(old)) return old
        val replacement = establish(request)
        current = replacement
        policy = request
        old?.close()
        return replacement
    }

    fun close() {
        current?.close()
        current = null
        policy = null
    }
}
