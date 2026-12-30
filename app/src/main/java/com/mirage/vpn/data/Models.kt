package com.mirage.vpn.data

import com.mirage.vpn.parser.NetworkValidators
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom

enum class ProfileProtocol(val displayName: String) {
    VLESS("VLESS"),
    VMESS("VMess"),
    TROJAN("Trojan"),
    SHADOWSOCKS("SS"),
    HYSTERIA2("Hysteria 2"),
    XRAY_JSON("Xray JSON"),
}

enum class ServerSortMode(val displayName: String) {
    DEFAULT("По умолчанию"),
    PING_ASC("По пингу"),
    AVAILABLE_FIRST("Сначала доступные"),
    NAME_ASC("По названию"),
}

enum class PingStatus {
    UNTESTED,
    REACHABLE,
    INCONCLUSIVE,
    CONFIG_ERROR,
}

enum class PingNetworkType { WIFI, CELLULAR, ETHERNET }

enum class PingEngine { XRAY, NATIVE_HY2 }

enum class PingMethod { URL_TEST, SOCKS_HTTPS }

data class PingMeasurement(
    val measuredAtMs: Long,
    val networkType: PingNetworkType? = null,
    val engine: PingEngine? = null,
    val hy2ViaXray: Boolean? = null,
    val method: PingMethod? = null,
)

data class VpnProfile(
    val id: String,
    val name: String,
    val protocol: ProfileProtocol,
    val address: String,
    val port: Int,
    val rawUri: String,
    val configJson: String,
    val latencyMs: Long? = null,
    val subscriptionId: String = SubscriptionGroup.MANUAL_GROUP_ID,
    val isFavorite: Boolean = false,
    val pingStatus: PingStatus = if (latencyMs != null && latencyMs >= 0L) PingStatus.REACHABLE else PingStatus.UNTESTED,
    val lastPingError: String? = null,
    val originalOrder: Int = 0,
    val dedupKey: String = "",
    val pingMeasurement: PingMeasurement? = null,
    val customName: Boolean = false,
) {
    internal fun canonicalConnectionConfigJson(): String {
        val json = runCatching { org.json.JSONObject(configJson) }.getOrNull() ?: return configJson
        if (protocol != ProfileProtocol.HYSTERIA2) {
            json.remove("remarks")
        }
        return com.mirage.vpn.parser.ShareLinkParsers.canonicalizeJson(json)
    }

    internal fun hasSameConnectionConfig(other: VpnProfile): Boolean =
        protocol == other.protocol && address == other.address && port == other.port &&
            (configJson == other.configJson || canonicalConnectionConfigJson() == other.canonicalConnectionConfigJson())

    internal fun connectionConfigDigest(hy2ViaXray: Boolean): String {
        val md = MessageDigest.getInstance("SHA-256")
        fun feed(value: String) {
            val bytes = value.toByteArray(StandardCharsets.UTF_8)
            md.update(bytes.size.toString().toByteArray(StandardCharsets.UTF_8))
            md.update(':'.code.toByte())
            md.update(bytes)
            md.update('\n'.code.toByte())
        }
        feed("v1")
        feed(id)
        feed(protocol.name)
        feed(address)
        feed(port.toString())
        feed(canonicalConnectionConfigJson())
        feed(if (hy2ViaXray) "1" else "0")
        return md.digest().toHexString()
    }
}

data class ProviderDetails(
    val announcement: String = "",
    val announcementUrl: String? = null,
    val supportUrl: String? = null,
    val webPageUrl: String? = null,
)

data class SubscriptionGroup(
    val id: String,
    val name: String,
    val url: String = "",
    val isManual: Boolean = false,
    val uploadBytes: Long? = null,
    val downloadBytes: Long? = null,
    val totalBytes: Long = 0L,
    val expireEpochSec: Long = 0L,
    val updateIntervalHours: Int = 0,
    val lastUpdatedMs: Long = 0L,
    val isCollapsed: Boolean = false,
    val isFavorite: Boolean = false,
    val sortMode: ServerSortMode = ServerSortMode.DEFAULT,
    val customName: Boolean = false,
    val provider: ProviderDetails = ProviderDetails(),
) {
    companion object {
        const val MANUAL_GROUP_ID = "manual_keys"
        const val MANUAL_GROUP_DEFAULT_NAME = "Отдельные ключи"

        fun normalizeUrl(rawUrl: String): String = rawUrl.trim()

        fun idForUrl(rawUrl: String): String {
            val normalized = normalizeUrl(rawUrl)
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(normalized.toByteArray(StandardCharsets.UTF_8))
            val hex = digest.take(6).joinToString("") { "%02x".format(it) }
            return "sub_$hex"
        }

        fun manualGroup(): SubscriptionGroup = SubscriptionGroup(
            id = MANUAL_GROUP_ID,
            name = MANUAL_GROUP_DEFAULT_NAME,
            isManual = true,
        )

        fun deriveNameFromUrl(url: String): String {
            val host = runCatching { URL(url).host }.getOrNull().orEmpty()
            return host.ifBlank { "Подписка" }
        }
    }
}

data class SubscriptionInfo(
    val url: String = "",
    val title: String = "",
    val uploadBytes: Long? = null,
    val downloadBytes: Long? = null,
    val totalBytes: Long = 0L,
    val expireEpochSec: Long = 0L,
    val updateIntervalHours: Int = 0,
    val lastUpdatedMs: Long = 0L,
    val provider: ProviderDetails = ProviderDetails(),
)

enum class AutoUpdateMode {
    INTERVAL,
    DAILY_TIME,
}

enum class SplitTunnelMode {
    EXCLUDE,
    INCLUDE,
}

enum class ServerSelectionMode {
    MANUAL,
    AUTO,
}

internal data class EffectiveSplitTunnelConfig(
    val mode: SplitTunnelMode,
    val apps: List<String>,
)

internal object TunnelConfigDigest {
    const val PREFIX_TC1 = "tc1:"
    const val PREFIX_TC2 = "tc2:"
    const val PREFIX_INTENT = "tci:"

    fun canonicalApps(apps: Set<String>): List<String> =
        apps.asSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted().toList()

    fun computeTc2(
        effectiveMtu: Int,
        canonicalDns: List<String>,
        ipv6Enabled: Boolean,
        bypassLan: Boolean,
        includeOnly: Boolean,
        resolvedApps: Map<String, Int>,
        hy2ViaXray: Boolean,
    ): String {
        val modeName = if (includeOnly) SplitTunnelMode.INCLUDE.name else SplitTunnelMode.EXCLUDE.name
        val encodedApps = resolvedApps.entries.asSequence()
            .map { it.key.trim() to it.value }
            .filter { it.first.isNotEmpty() }
            .sortedBy { it.first }
            .joinToString(",") { "${it.first}=${it.second}" }
        val payload = buildString {
            append("tc2|mtu=").append(effectiveMtu)
            append("|dns=").append(canonicalDns.joinToString(","))
            append("|ipv6=").append(ipv6Enabled)
            append("|lan=").append(bypassLan)
            append("|mode=").append(modeName)
            append("|apps=").append(encodedApps)
            append("|hy2x=").append(hy2ViaXray)
        }
        return PREFIX_TC2 + sha256Prefix16(payload)
    }

    /**
     * Exact legacy tc1 formula from pre-pause clients (no `|split=` field).
     */
    fun computeLegacyTc1(settings: AppSettings): String {
        val excluded = canonicalApps(settings.excludedApps).joinToString(",")
        val allowed = canonicalApps(settings.allowedApps).joinToString(",")
        val payload = buildString {
            append("tc1|mtu=").append(settings.effectiveMtu())
            append("|dns=").append(settings.canonicalDnsList().joinToString(","))
            append("|ipv6=").append(settings.ipv6Enabled)
            append("|lan=").append(settings.bypassLan)
            append("|mode=").append(settings.splitTunnelMode.name)
            append("|ex=").append(excluded)
            append("|al=").append(allowed)
            append("|hy2x=").append(settings.hy2ViaXray)
        }
        return PREFIX_TC1 + sha256Prefix16(payload)
    }

    /**
     * Canonical settings-intent digest without resolved UIDs.
     * Distinct prefix from tc2 so intent is never compared directly against resolved Builder policy.
     */
    fun computeIntent(settings: AppSettings): String {
        val split = settings.effectiveSplitTunnelConfig()
        val payload = buildString {
            append("tci|mtu=").append(settings.effectiveMtu())
            append("|dns=").append(settings.canonicalDnsList().joinToString(","))
            append("|ipv6=").append(settings.ipv6Enabled)
            append("|lan=").append(settings.bypassLan)
            append("|mode=").append(split.mode.name)
            append("|apps=").append(split.apps.joinToString(","))
            append("|hy2x=").append(settings.hy2ViaXray)
        }
        return PREFIX_INTENT + sha256Prefix16(payload)
    }

    private fun sha256Prefix16(payload: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8))
        return bytes.take(16).joinToString("") { "%02x".format(it) }
    }
}

data class TrafficStatsSnapshot(
    val txBytes: Long = 0L,
    val rxBytes: Long = 0L,
    val txBytesPerSec: Long = 0L,
    val rxBytesPerSec: Long = 0L,
)

internal data class TrafficStatsUpdate(
    val stats: TrafficStatsSnapshot,
    val servicePid: Int,
    val operationId: Long,
) {
    fun matches(snapshot: VpnStatusSnapshot): Boolean =
        snapshot.state == VpnConnectionState.RUNNING && snapshot.socksPort > 0 &&
            snapshot.servicePid == servicePid && snapshot.operationId == operationId
}

data class AppSettings(
    val mtu: Int = 1240,
    val dnsServer: String = NetworkValidators.DEFAULT_DNS_STRING,
    val dnsCustomSet: Boolean = false,
    val ipv6Enabled: Boolean = false,
    val bypassLan: Boolean = true,
    val hy2ViaXray: Boolean = true,
    val splitTunnelEnabled: Boolean = false,
    val excludedApps: Set<String> = emptySet(),
    val splitTunnelMode: SplitTunnelMode = SplitTunnelMode.EXCLUDE,
    val allowedApps: Set<String> = emptySet(),
    val autoConnectOnBoot: Boolean = false,
    val monitorEnabled: Boolean = true,
    val notifyLoss: Boolean = true,
    val notifyRecovery: Boolean = true,
    val checkIntervalSec: Int = 15,
    val adaptiveMonitoring: Boolean = false,
    val qualityDiagnosticsEnabled: Boolean = false,
    val autoFailoverEnabled: Boolean = false,
    val adaptiveRecovery: Boolean = false,
    val adaptiveRemember: Boolean = true,
    val adaptiveOtherGroups: Boolean = false,
    val adaptiveCarrierHint: Boolean = false,
    val adaptiveExperiments: Boolean = false,
    val adaptiveConsentVersion: Int = 0,
    val adaptiveDualSlotConsent: Boolean = false,
    val adaptiveAutoNativeHy2Consent: Boolean = false,
    val adaptiveExperimentsConsent: Boolean = false,
    val adaptiveResetGeneration: Long = 0L,
    val selectedProfileId: String? = null,
    val favoritesCollapsed: Boolean = false,
    val autoUpdateEnabled: Boolean = false,
    val autoUpdateMode: AutoUpdateMode = AutoUpdateMode.INTERVAL,
    val autoUpdateIntervalMinutes: Int = 360,
    val autoUpdateDailyHour: Int = 4,
    val autoUpdateDailyMinute: Int = 0,
    val lastAutoUpdateMs: Long = 0L,
    val nextAutoUpdateMs: Long = 0L,
    val accent: Int = 0,
    val amoled: Boolean = false,
    val reduceMotion: Boolean = false,
    val selectionMode: ServerSelectionMode = ServerSelectionMode.MANUAL,
    val autoSelectGroupId: String? = null,
) {
    internal fun effectiveMtu(): Int = mtu.coerceIn(if (ipv6Enabled) 1280 else 1200, 1500)

    internal fun canonicalDnsList(): List<String> =
        NetworkValidators.sanitizeDnsList(dnsServer, appendSecondaryFallback = true)

    /**
     * Canonical effective split-tunnel intent:
     * - OFF is canonicalized as EXCLUDE with an empty list.
     * - Enabled mode takes only its own deduplicated, sorted active list.
     */
    internal fun effectiveSplitTunnelConfig(): EffectiveSplitTunnelConfig = when {
        !splitTunnelEnabled -> EffectiveSplitTunnelConfig(SplitTunnelMode.EXCLUDE, emptyList())
        splitTunnelMode == SplitTunnelMode.INCLUDE ->
            EffectiveSplitTunnelConfig(SplitTunnelMode.INCLUDE, TunnelConfigDigest.canonicalApps(allowedApps))
        else ->
            EffectiveSplitTunnelConfig(SplitTunnelMode.EXCLUDE, TunnelConfigDigest.canonicalApps(excludedApps))
    }

    /**
     * Compact, privacy-safe tc2 digest of the tunnel/engine settings using resolved package UIDs
     * for the active split-tunnel list only. Excludes dormant lists and never exposes raw values.
     */
    internal fun appliedTunnelConfigDigest(resolvedApps: Map<String, Int>): String {
        val split = effectiveSplitTunnelConfig()
        val includeOnly = split.mode == SplitTunnelMode.INCLUDE
        val activeResolved = if (split.apps.isEmpty()) {
            emptyMap()
        } else {
            linkedMapOf<String, Int>().apply {
                for (pkg in split.apps) {
                    val uid = resolvedApps[pkg] ?: continue
                    put(pkg, uid)
                }
            }
        }
        return TunnelConfigDigest.computeTc2(
            effectiveMtu = effectiveMtu(),
            canonicalDns = canonicalDnsList(),
            ipv6Enabled = ipv6Enabled,
            bypassLan = bypassLan,
            includeOnly = includeOnly,
            resolvedApps = activeResolved,
            hy2ViaXray = hy2ViaXray,
        )
    }

    internal fun legacyTc1TunnelConfigDigest(): String = TunnelConfigDigest.computeLegacyTc1(this)

    internal fun tunnelConfigIntentDigest(): String = TunnelConfigDigest.computeIntent(this)
}

data class SocksCredentials(
    val port: Int,
    val username: String,
    val password: String,
) {
    companion object {
        private val rng = SecureRandom()

        fun generate(port: Int): SocksCredentials {
            val u = ByteArray(8).also(rng::nextBytes).joinToString("") { "%02x".format(it) }
            val p = ByteArray(16).also(rng::nextBytes).joinToString("") { "%02x".format(it) }
            return SocksCredentials(port = port, username = "ns_$u", password = p)
        }
    }
}

val checkIntervals = listOf(10, 15, 30, 60)

enum class ConnectionHealth(val title: String, val failed: Boolean = false) {
    HEALTHY("Туннель активен"),
    UNVERIFIED("Доступ через VPN не подтверждён"),
    CHECKING("Проверка соединения"),
    LOCAL_ERROR("Ошибка локального туннеля", true),
    PROBE_ERROR("Не удалось проверить доступ в интернет", true),
    PATH_UNAVAILABLE("Нет доступа к интернету через VPN", true),
    SERVER_DOWN("VPN-сервер перестал отвечать", true),
    OFFLINE("Нет физической сети", true),
    RECONNECTING("Восстанавливаем соединение"),
    SWITCHING("Переключение на резервный сервер"),
    EXHAUSTED("Не удалось найти доступный сервер", true),
    RESTORED("Соединение восстановлено");

    companion object {
        fun parseOrNull(value: String?): ConnectionHealth? =
            if (value.isNullOrBlank()) null else entries.firstOrNull { it.name == value }

        fun parse(value: String?): ConnectionHealth = parseOrNull(value) ?: CHECKING
    }
}

enum class VpnConnectionState {
    STOPPED,
    STARTING,
    RUNNING,
    STOPPING,
}

data class VpnStatusSnapshot(
    val state: VpnConnectionState = VpnConnectionState.STOPPED,
    val profileId: String? = null,
    val profileName: String = "",
    val engineName: String = "",
    val mtu: Int = 1240,
    val socksPort: Int = 0,
    val errorMessage: String? = null,
    val connectedSinceMs: Long = 0L,
    val servicePid: Int = 0,
    val updatedAtMs: Long = 0L,
    val operationId: Long = 0L,
    val commandId: Long = 0L,
    val alwaysOn: Boolean = false,
    val lockdown: Boolean = false,
    val networkNotice: String = "",
    val health: ConnectionHealth = ConnectionHealth.HEALTHY,
    val failoverActive: Boolean = false,
    val adaptiveActive: Boolean = false,
    val adaptivePhase: AdaptivePhase = AdaptivePhase.OFF,
    val adaptiveReason: AdaptiveReason = AdaptiveReason.NONE,
    val strategy: StrategyId = StrategyId.BASE,
    val attemptCount: Int = 0,
    val nextRetryAtElapsedMs: Long = 0L,
    val trafficHeld: Boolean = false,
    val appliedConfigDigest: String? = null,
    val appliedProfileDigest: String? = null,
    val diagnosticStateName: String? = null,
) {
    internal fun activeSession(): VpnSession? {
        if (state != VpnConnectionState.RUNNING && state != VpnConnectionState.STARTING) return null
        return profileId?.let { VpnSession(it, servicePid, operationId, commandId) }
    }
}

internal data class VpnSession(
    val profileId: String,
    val servicePid: Int,
    val operationId: Long,
    val commandId: Long,
)
