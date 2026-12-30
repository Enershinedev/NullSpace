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

/**
 * Классификация замены действующего TUN-интерфейса при переподключении.
 * В Android (AOSP Vpn.java):
 * - [NONE] — дескриптор переиспользуется без вызова Builder.establish().
 * - [LINK_PROPERTIES] — меняются маршруты/IPv6/DNS/MTU при тех же приложениях;
 *   Vpn.establish() асинхронно обновляет LinkProperties и синхронно вызывает jniReset(oldInterface).
 * - [APP_RULES] — меняются списки или режим split-tunneling;
 *   Vpn.establish() пересоздаёт NetworkAgent (startNewNetworkAgent), отключая старый агент до
 *   асинхронной готовности нового NetworkMonitor.
 */
enum class TunReplacementKind {
    NONE,
    LINK_PROPERTIES,
    APP_RULES,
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

    fun replacementKindTo(next: TunPolicy): TunReplacementKind = when {
        this == next -> TunReplacementKind.NONE
        includeOnly != next.includeOnly || apps != next.apps -> TunReplacementKind.APP_RULES
        else -> TunReplacementKind.LINK_PROPERTIES
    }

    /**
     * Выравнивает сетевые параметры настроек под уже активный TUN при переподключении
     * без замены TUN (смена сервера, ядра, failover, внутреннее восстановление),
     * сохраняя независимые параметры ядра и мониторинга (например, hy2ViaXray).
     */
    fun alignNetworkSettings(settings: AppSettings): AppSettings = settings.copy(
        mtu = mtu,
        ipv6Enabled = ipv6,
        bypassLan = bypassLan,
        dnsServer = dns.joinToString(", "),
    )

    fun routes(): List<Pair<String, Int>> = buildList {
        if (bypassLan) {
            addAll(publicV4)
            // VPN DNS takes precedence over the LAN exemption for these hosts only.
            dns.filter(NetworkValidators::isLanDns).forEach { add(it to 32) }
        } else add("0.0.0.0" to 0)
        if (ipv6) {
            if (bypassLan) addAll(publicV6)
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
        private val publicV4 by lazy { NetworkValidators.computeIpv4PublicRoutesExcludingLan() }
        private val publicV6 by lazy { NetworkValidators.publicRoutes(16, NetworkValidators.IPV6_LAN_PREFIXES) }

        internal const val EMPTY_INCLUDE_ERROR =
            "Для VPN выберите хотя бы одно установленное приложение, кроме NullSpace."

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
    private data class TunState<T : java.io.Closeable>(
        val descriptor: T,
        val policy: TunPolicy,
    )

    @Volatile
    private var state: TunState<T>? = null

    val current: T? get() = state?.descriptor
    val activePolicy: TunPolicy? get() = state?.policy

    // A replacement can be held before the bridge has ever run. Its routes are already
    // installed, but it has no successfully connected profile yet.
    var configDigest: String? = null
        private set
    var profileDigest: String? = null
        private set
    val mtu: Int? get() = state?.policy?.mtu

    fun activePolicyIfValid(valid: (T) -> Boolean): TunPolicy? {
        val snapshot = state ?: return null
        return if (valid(snapshot.descriptor)) snapshot.policy else null
    }

    fun markConnected(descriptor: T, hy2ViaXray: Boolean, connectedProfileDigest: String) {
        val snapshot = checkNotNull(state)
        check(descriptor === snapshot.descriptor)
        configDigest = snapshot.policy.appliedTunnelConfigDigest(hy2ViaXray)
        profileDigest = connectedProfileDigest
    }

    fun matchesCurrent(request: TunPolicy, valid: (T) -> Boolean): Boolean {
        val snapshot = state ?: return false
        return snapshot.policy == request && valid(snapshot.descriptor)
    }

    fun acquire(
        request: TunPolicy,
        valid: (T) -> Boolean,
        hy2ViaXray: Boolean = true,
        allowReplacement: Boolean = true,
        retireOld: (old: T, replacement: T, kind: TunReplacementKind) -> Unit = { oldFd, _, _ -> oldFd.close() },
        establish: (TunPolicy) -> T,
    ): T {
        val previous = state
        if (previous != null && valid(previous.descriptor)) {
            if (previous.policy == request) return previous.descriptor
            if (!allowReplacement) {
                configDigest = previous.policy.appliedTunnelConfigDigest(hy2ViaXray)
                return previous.descriptor
            }
        }
        val kind = previous?.policy?.replacementKindTo(request) ?: TunReplacementKind.NONE
        val digest = request.appliedTunnelConfigDigest(hy2ViaXray)
        val replacement = establish(request)
        state = TunState(replacement, request)
        configDigest = digest
        profileDigest = null
        if (previous != null) {
            retireOld(previous.descriptor, replacement, kind)
        }
        return replacement
    }

    fun close() {
        val previous = state
        state = null
        configDigest = null
        profileDigest = null
        previous?.descriptor?.close()
    }
}

/**
 * Управляет безопасным закрытием заменённого TUN-дескриптора после подтверждения
 * переключения интерфейса в ConnectivityService (или по ограниченному резервному таймеру).
 * Исключает гонку преждевременного close() с removeInterfaceFromNetwork/removeRoute (ENODEV)
 * и гарантирует немедленное закрытие всех дескрипторов при STOP / onRevoke / onDestroy.
 */
internal class TunRetirementCoordinator<T : java.io.Closeable>(
    private val fallbackTimeoutMs: Long = DEFAULT_FALLBACK_TIMEOUT_MS,
    private val scheduleFallback: (delayMs: Long, task: Runnable) -> (() -> Unit),
    private val registerHandoverObserver: (expectedIface: String, onObserved: () -> Unit) -> (() -> Unit)? = { _, _ -> null },
) {
    private data class PendingRetirement<T : java.io.Closeable>(
        val token: Long,
        val descriptor: T,
        val expectedIface: String?,
        var cancelFallback: (() -> Unit)? = null,
        var unregisterObserver: (() -> Unit)? = null,
        private val descriptorClosed: java.util.concurrent.atomic.AtomicBoolean =
            java.util.concurrent.atomic.AtomicBoolean(false),
    ) {
        fun closeDescriptorOnce() {
            if (descriptorClosed.compareAndSet(false, true)) {
                runCatching { descriptor.close() }
            }
        }
    }

    private val lock = Any()
    private var nextToken = 0L
    private var pending: PendingRetirement<T>? = null

    val hasPending: Boolean
        get() = synchronized(lock) { pending != null }

    fun retire(
        oldDescriptor: T,
        newInterfaceName: String?,
        kind: TunReplacementKind,
    ) {
        val normalizedIface = newInterfaceName?.trim()?.ifBlank { null }
        if (kind == TunReplacementKind.NONE) {
            closeAllNow()
            runCatching { oldDescriptor.close() }
            return
        }

        val evicted: PendingRetirement<T>?
        val entry: PendingRetirement<T>
        synchronized(lock) {
            evicted = pending
            val token = ++nextToken
            entry = PendingRetirement(token = token, descriptor = oldDescriptor, expectedIface = normalizedIface)
            pending = entry
        }
        finalizeEntry(evicted)

        val cancelTimer = runCatching {
            scheduleFallback(fallbackTimeoutMs, Runnable { completeIfCurrent(entry.token) })
        }.getOrNull()

        // Если имя нового интерфейса определить не удалось, не закрываем старый FD мгновенно —
        // полагаемся на ограниченный fallback-таймер и немедленное закрытие при closeAllNow()/STOP.
        val unregister = if (normalizedIface != null) {
            runCatching {
                registerHandoverObserver(normalizedIface) { completeIfCurrent(entry.token) }
            }.getOrNull()
        } else {
            null
        }

        var shouldCleanupCallbacks = false
        var shouldCloseDescriptor = false
        synchronized(lock) {
            if (pending?.token == entry.token) {
                entry.cancelFallback = cancelTimer
                entry.unregisterObserver = unregister
                if (unregister == null && cancelTimer == null) {
                    pending = null
                    shouldCleanupCallbacks = true
                    shouldCloseDescriptor = true
                }
            } else {
                shouldCleanupCallbacks = true
            }
        }
        if (shouldCleanupCallbacks) {
            runCatching { unregister?.invoke() }
            runCatching { cancelTimer?.invoke() }
        }
        if (shouldCloseDescriptor) {
            entry.closeDescriptorOnce()
        }
    }

    fun onVpnInterfaceObserved(interfaceName: String?) {
        val observed = interfaceName?.trim()?.ifBlank { null } ?: return
        val matchedToken = synchronized(lock) {
            pending?.takeIf { it.expectedIface == observed }?.token
        } ?: return
        completeIfCurrent(matchedToken)
    }

    fun closeAllNow() {
        val current = synchronized(lock) {
            val prev = pending
            pending = null
            prev
        }
        finalizeEntry(current)
    }

    private fun completeIfCurrent(token: Long) {
        val matched = synchronized(lock) {
            val cur = pending
            if (cur != null && cur.token == token) {
                pending = null
                cur
            } else {
                null
            }
        }
        finalizeEntry(matched)
    }

    private fun finalizeEntry(entry: PendingRetirement<T>?) {
        if (entry == null) return
        runCatching { entry.unregisterObserver?.invoke() }
        runCatching { entry.cancelFallback?.invoke() }
        entry.closeDescriptorOnce()
    }

    companion object {
        internal const val DEFAULT_FALLBACK_TIMEOUT_MS = 1_500L
    }
}
