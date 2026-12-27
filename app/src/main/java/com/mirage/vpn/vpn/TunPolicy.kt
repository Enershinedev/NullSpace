package com.mirage.vpn.vpn

import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.SplitTunnelMode
import com.mirage.vpn.data.TunnelConfigDigest
import com.mirage.vpn.parser.NetworkValidators

internal enum class EffectiveSplitTunnelMode {
    OFF,
    EXCLUDE,
    INCLUDE,
}

internal sealed interface TunPolicyResolution {
    data object Pending : TunPolicyResolution
    data class Resolved(val policy: TunPolicy) : TunPolicyResolution
    data class InvalidInclude(val message: String) : TunPolicyResolution
    data object Failed : TunPolicyResolution
}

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
    fun appliedTunnelConfigDigest(hy2ViaXray: Boolean): String =
        TunnelConfigDigest.computeTc2(
            effectiveMtu = mtu,
            canonicalDns = dns,
            ipv6Enabled = ipv6,
            bypassLan = bypassLan,
            includeOnly = includeOnly,
            resolvedApps = apps,
            hy2ViaXray = hy2ViaXray,
        )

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
        check(!includeOnly || apps.isNotEmpty()) { EMPTY_INCLUDE_ERROR }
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
            check(pkg != selfPackageName && uid != ownUid && resolveUid(pkg) == uid) {
                "Изменился UID выбранного приложения, повторите подключение"
            }
            if (includeOnly) target.addAllowedApplication(pkg)
            else target.addDisallowedApplication(pkg)
        }
    }

    companion object {
        internal const val EMPTY_INCLUDE_ERROR =
            "Для режима «Только выбранные» выберите хотя бы одно установленное приложение кроме NullSpace"

        private const val GENERIC_POLICY_ERROR = "Не удалось проверить список приложений"

        fun effectiveMode(settings: AppSettings): EffectiveSplitTunnelMode = when {
            !settings.splitTunnelEnabled -> EffectiveSplitTunnelMode.OFF
            settings.splitTunnelMode == SplitTunnelMode.INCLUDE -> EffectiveSplitTunnelMode.INCLUDE
            else -> EffectiveSplitTunnelMode.EXCLUDE
        }

        fun userErrorMessage(error: Throwable?): String = when {
            error is IllegalArgumentException && !error.message.isNullOrBlank() -> error.message!!
            else -> GENERIC_POLICY_ERROR
        }

        fun normalizeSharedUidSelection(
            selected: Set<String>,
            knownUids: Map<String, Int>,
            ownUid: Int,
        ): Set<String> {
            val cleaned = selected.asSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && knownUids[it] != ownUid }
                .toCollection(LinkedHashSet())
            val activeGroupUids = cleaned.mapNotNull { knownUids[it] }
                .filterTo(HashSet()) { it != ownUid }
            if (activeGroupUids.isEmpty()) return cleaned
            for ((pkg, pkgUid) in knownUids) {
                if (pkgUid != ownUid && pkgUid in activeGroupUids) {
                    cleaned += pkg
                }
            }
            return cleaned
        }

        fun toggleSharedUidSelection(
            selected: Set<String>,
            packageName: String,
            checked: Boolean,
            knownUids: Map<String, Int>,
            ownUid: Int,
        ): Set<String> {
            val base = normalizeSharedUidSelection(selected, knownUids, ownUid)
            val trimmed = packageName.trim()
            if (trimmed.isEmpty() || knownUids[trimmed] == ownUid) return base
            val targetUid = knownUids[trimmed]
            val group = if (targetUid != null) {
                knownUids.entries.asSequence()
                    .filter { it.value == targetUid && it.value != ownUid }
                    .map { it.key }
                    .toSet()
            } else {
                setOf(trimmed)
            }
            return if (checked) base + group else base - group
        }

        fun resolveImmediateOrNull(settings: AppSettings): TunPolicyResolution? {
            val split = settings.effectiveSplitTunnelConfig()
            if (split.apps.isNotEmpty()) return null
            if (split.mode == SplitTunnelMode.INCLUDE) {
                return TunPolicyResolution.InvalidInclude(EMPTY_INCLUDE_ERROR)
            }
            return TunPolicyResolution.Resolved(resolve(settings, ownUid = -1) { null })
        }

        fun resolve(context: android.content.Context, settings: AppSettings): TunPolicy =
            resolve(settings, android.os.Process.myUid()) { pkg ->
                try {
                    context.packageManager.getPackageUid(pkg, 0)
                } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
                    null
                }
            }

        fun resolve(settings: AppSettings, ownUid: Int, uid: (String) -> Int?): TunPolicy {
            val mode = effectiveMode(settings)
            val include = mode == EffectiveSplitTunnelMode.INCLUDE
            val apps = when (mode) {
                EffectiveSplitTunnelMode.OFF -> emptyMap()
                EffectiveSplitTunnelMode.EXCLUDE,
                EffectiveSplitTunnelMode.INCLUDE -> {
                    val packages = if (include) settings.allowedApps else settings.excludedApps
                    linkedMapOf<String, Int>().apply {
                        for (name in packages.asSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted()) {
                            val resolvedUid = uid(name) ?: continue
                            if (resolvedUid != ownUid) {
                                put(name, resolvedUid)
                            }
                        }
                    }
                }
            }
            require(!include || apps.isNotEmpty()) { EMPTY_INCLUDE_ERROR }
            return TunPolicy(
                settings.mtu.coerceIn(if (settings.ipv6Enabled) 1280 else 1200, 1500),
                settings.ipv6Enabled,
                settings.bypassLan,
                NetworkValidators.sanitizeDnsList(settings.dnsServer, appendSecondaryFallback = true),
                include,
                apps,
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

    // A replacement can be held before the bridge has ever run. Its routes are already
    // installed, but it has no successfully connected profile yet.
    var configDigest: String? = null
        private set
    var profileDigest: String? = null
        private set
    val mtu: Int? get() = policy?.mtu

    fun markConnected(descriptor: T, hy2ViaXray: Boolean, connectedProfileDigest: String) {
        check(descriptor === current)
        configDigest = checkNotNull(policy).appliedTunnelConfigDigest(hy2ViaXray)
        profileDigest = connectedProfileDigest
    }

    fun matchesCurrent(request: TunPolicy, valid: (T) -> Boolean): Boolean {
        val old = current ?: return false
        return policy == request && valid(old)
    }

    fun acquire(
        request: TunPolicy,
        valid: (T) -> Boolean,
        hy2ViaXray: Boolean = true,
        establish: (TunPolicy) -> T,
    ): T {
        val old = current
        if (policy == request && old != null && valid(old)) return old
        val digest = request.appliedTunnelConfigDigest(hy2ViaXray)
        val replacement = establish(request)
        current = replacement
        policy = request
        configDigest = digest
        profileDigest = null
        old?.close()
        return replacement
    }

    fun close() {
        current?.close()
        current = null
        policy = null
        configDigest = null
        profileDigest = null
    }
}
