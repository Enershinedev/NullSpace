package com.mirage.vpn.core.adaptive

import com.mirage.vpn.core.Hysteria2XrayConverter
import com.mirage.vpn.data.AdaptiveHmac
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.OuterTransport
import com.mirage.vpn.data.PingStatus
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.parser.Hy2Config
import com.mirage.vpn.parser.ShareLinkParsers
import com.mirage.vpn.vpn.adaptive.AdaptiveRuntimeFeatures
import com.mirage.vpn.vpn.adaptive.CandidatePlanner
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet6Address
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.Collections

internal data class ProfileInspection(
    val eligible: Boolean,
    val rejectionReason: String? = null,
    val outerTransport: OuterTransport = OuterTransport.UNKNOWN,
    val preferredEngine: EngineKind? = null,
    val allowedStrategies: Set<StrategyId> = emptySet(),
    val endpointKey: String? = null,
    val credentialKey: String? = null,
) {
    companion object {
        fun rejected(reason: String) = ProfileInspection(eligible = false, rejectionReason = reason)
    }
}

internal object GlobalAddressPolicy {
    private val ipv4Regex = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")
    private val dnsLabelRegex = Regex("""^[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?$""")
    private val ipv6CharsRegex = Regex("""^[0-9a-fA-F:.]+$""")

    // Static IANA IPv4 Special-Purpose Address Registry non-global ranges (RFC 6890).
    private val ipv4NonGlobalRanges: List<Pair<Long, Int>> = listOf(
        ipv4ToLong(0, 0, 0, 0) to 8,          // This host / unspecified
        ipv4ToLong(10, 0, 0, 0) to 8,         // RFC 1918
        ipv4ToLong(100, 64, 0, 0) to 10,      // CGNAT RFC 6598
        ipv4ToLong(127, 0, 0, 0) to 8,        // Loopback
        ipv4ToLong(169, 254, 0, 0) to 16,     // Link-local
        ipv4ToLong(172, 16, 0, 0) to 12,      // RFC 1918
        ipv4ToLong(192, 0, 0, 0) to 24,       // IETF protocol assignments
        ipv4ToLong(192, 0, 2, 0) to 24,       // TEST-NET-1
        ipv4ToLong(192, 88, 99, 0) to 24,     // 6to4 relay anycast
        ipv4ToLong(192, 168, 0, 0) to 16,     // RFC 1918
        ipv4ToLong(198, 18, 0, 0) to 15,      // Benchmarking / TUN
        ipv4ToLong(198, 51, 100, 0) to 24,    // TEST-NET-2
        ipv4ToLong(203, 0, 113, 0) to 24,     // TEST-NET-3
        ipv4ToLong(224, 0, 0, 0) to 4,        // Multicast
        ipv4ToLong(240, 0, 0, 0) to 4,        // Reserved & broadcast
    )

    private fun ipv4ToLong(a: Int, b: Int, c: Int, d: Int): Long =
        ((a.toLong() and 0xFFL) shl 24) or
            ((b.toLong() and 0xFFL) shl 16) or
            ((c.toLong() and 0xFFL) shl 8) or
            (d.toLong() and 0xFFL)

    fun isGloballyRoutableIp(raw: String): Boolean {
        val trimmed = raw.trim().removePrefix("[").removeSuffix("]")
        if (trimmed.isEmpty()) return false
        parseIpv4(trimmed)?.let { ip -> return isGlobalIpv4(ip) }
        if (':' in trimmed) {
            val bytes = parseIpv6Bytes(trimmed) ?: return false
            return isGlobalIpv6(bytes)
        }
        return false
    }

    fun isAllowedEntryHost(rawHost: String): Boolean {
        val host = rawHost.trim().removePrefix("[").removeSuffix("]")
        if (host.isEmpty() || host.length > 253) return false
        parseIpv4(host)?.let { return isGlobalIpv4(it) }
        if (':' in host) {
            val bytes = parseIpv6Bytes(host) ?: return false
            return isGlobalIpv6(bytes)
        }
        val lower = host.lowercase()
        if (lower == "localhost" || lower.endsWith(".localhost") || lower.endsWith(".local")) {
            return false
        }
        if (lower.startsWith('.') || lower.endsWith('.') || ".." in lower) return false
        val labels = lower.split('.')
        if (labels.size < 2) return false
        if (labels.last().all { it.isDigit() }) return false
        return labels.all { dnsLabelRegex.matches(it) }
    }

    private fun parseIpv4(host: String): Long? {
        val match = ipv4Regex.matchEntire(host) ?: return null
        val octets = (1..4).map { idx ->
            val part = match.groupValues[idx]
            if (part.length > 1 && part.startsWith('0')) return null
            val n = part.toIntOrNull() ?: return null
            if (n !in 0..255) return null
            n
        }
        return ipv4ToLong(octets[0], octets[1], octets[2], octets[3])
    }

    private fun isGlobalIpv4(ip: Long): Boolean = ipv4NonGlobalRanges.none { (base, prefix) ->
        val mask = (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL
        (ip and mask) == (base and mask)
    }

    private fun parseIpv6Bytes(host: String): ByteArray? {
        if ('%' in host || !ipv6CharsRegex.matches(host)) return null
        val addr = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return null
        if (addr !is Inet6Address) return null
        return addr.address.takeIf { it.size == 16 }
    }

    // Positive IANA IPv6 Global Unicast check: inside 2000::/3 minus special-purpose sub-ranges.
    private fun isGlobalIpv6(b: ByteArray): Boolean {
        val b0 = b[0].toInt() and 0xFF
        val b1 = b[1].toInt() and 0xFF
        val b2 = b[2].toInt() and 0xFF
        val b3 = b[3].toInt() and 0xFF
        val b4 = b[4].toInt() and 0xFF
        val b5 = b[5].toInt() and 0xFF
        // Must be inside 2000::/3 (top 3 bits == 001).
        if ((b0 and 0xE0) != 0x20) return false
        // 2001::/32 (Teredo)
        if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00) return false
        // 2001:2::/48 (Benchmarking)
        if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x02 && b4 == 0x00 && b5 == 0x00) return false
        // 2001:db8::/32 (Documentation)
        if (b0 == 0x20 && b1 == 0x01 && b2 == 0x0d && b3 == 0xb8) return false
        // 2001:10::/28 (ORCHID) and 2001:20::/28 (ORCHIDv2)
        if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && ((b3 and 0xF0) == 0x10 || (b3 and 0xF0) == 0x20)) return false
        // 2002::/16 (6to4)
        if (b0 == 0x20 && b1 == 0x02) return false
        // 3fff::/20 (Documentation RFC 9637)
        if (b0 == 0x3f && b1 == 0xff && (b2 and 0xF0) == 0x00) return false
        return true
    }
}

internal object ProfileCapabilities {
    private const val MAX_ECH_BASE64_LENGTH = 16 * 1024
    private const val CACHE_MAX_ENTRIES = 128

    private val allowedSsMethods = setOf("aes-128-gcm", "aes-256-gcm", "chacha20-ietf-poly1305")
    private val allowedXrayNetworks = setOf("tcp", "raw", "ws", "grpc", "httpupgrade", "xhttp")
    private val pinRegex = Regex("[0-9a-f]{64}|[0-9a-f]{2}(?:[:-][0-9a-f]{2}){31}")
    private val forbiddenRootKeys = setOf("inbounds", "routing", "dns", "api", "reverse", "fakedns", "policy", "metrics")

    private val reparseCache: MutableMap<String, Boolean> = Collections.synchronizedMap(
        object : LinkedHashMap<String, Boolean>(CACHE_MAX_ENTRIES, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean =
                size > CACHE_MAX_ENTRIES
        },
    )

    fun inspect(
        profile: VpnProfile,
        settings: AppSettings,
        group: SubscriptionGroup? = null,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L,
    ): ProfileInspection {
        if (profile.pingStatus == PingStatus.CONFIG_ERROR) {
            return ProfileInspection.rejected("config_error")
        }
        if (group != null && group.expireEpochSec > 0L && nowEpochSec >= group.expireEpochSec) {
            return ProfileInspection.rejected("group_expired")
        }
        if (profile.protocol == ProfileProtocol.XRAY_JSON) {
            return ProfileInspection.rejected("xray_json_disallowed")
        }
        if (profile.rawUri.isBlank()) {
            return ProfileInspection.rejected("missing_raw_uri")
        }
        if (profile.port !in 1..65535 || !GlobalAddressPolicy.isAllowedEntryHost(profile.address)) {
            return ProfileInspection.rejected("disallowed_entry_host")
        }

        if (!verifyReparseMatches(profile)) {
            return ProfileInspection.rejected("uri_json_mismatch")
        }

        return when (profile.protocol) {
            ProfileProtocol.HYSTERIA2 -> inspectHysteria2(profile, settings)
            ProfileProtocol.SHADOWSOCKS -> inspectShadowsocks(profile)
            ProfileProtocol.VLESS, ProfileProtocol.VMESS, ProfileProtocol.TROJAN -> inspectXrayProxy(profile, settings)
            ProfileProtocol.XRAY_JSON -> ProfileInspection.rejected("xray_json_disallowed")
        }
    }

    private fun verifyReparseMatches(profile: VpnProfile): Boolean {
        val cacheKey = AdaptiveHmac.macHex(
            "reparse-v1",
            profile.protocol.name,
            profile.address,
            profile.port.toString(),
            profile.configJson,
            profile.rawUri,
        )
        reparseCache[cacheKey]?.let { return it }
        val ok = runCatching {
            val reparsed = ShareLinkParsers.parseUri(profile.rawUri, 0) ?: return@runCatching false
            if (reparsed.protocol != profile.protocol ||
                reparsed.address != profile.address ||
                reparsed.port != profile.port
            ) {
                return@runCatching false
            }
            val actualJson = JSONObject(profile.configJson)
            val expectedJson = JSONObject(reparsed.configJson)
            jsonStructurallyEquals(actualJson, expectedJson)
        }.getOrDefault(false)
        reparseCache[cacheKey] = ok
        return ok
    }

    private fun inspectHysteria2(profile: VpnProfile, settings: AppSettings): ProfileInspection {
        val copy = runCatching { JSONObject(profile.configJson) }.getOrNull()
            ?: return ProfileInspection.rejected("invalid_json")
        val endpoint = runCatching { Hy2Config.normalize(copy) }.getOrNull()
            ?: return ProfileInspection.rejected("hy2_invalid_fields")
        if (!GlobalAddressPolicy.isAllowedEntryHost(endpoint.host)) {
            return ProfileInspection.rejected("disallowed_entry_host")
        }

        val tls = copy.optJSONObject("tls")
        val insecure = tls?.optBoolean("insecure", false) == true
        val pin = tls?.optString("pinSHA256").orEmpty().trim()
        if (insecure && pin.isEmpty()) {
            return ProfileInspection.rejected("hy2_insecure_without_pin")
        }
        if (pin.isNotEmpty() && !pinRegex.matches(pin.lowercase())) {
            return ProfileInspection.rejected("hy2_invalid_pin")
        }

        val ech = tls?.optString("ech").orEmpty()
        val hasEch = ech.isNotEmpty()
        if (hasEch && !isValidInlineEchConfigList(ech, allowUrlSafe = true)) {
            return ProfileInspection.rejected("hy2_invalid_ech")
        }

        var isGecko = false
        val obfs = copy.optJSONObject("obfs")
        if (obfs != null) {
            val type = obfs.optString("type").lowercase()
            if (type != "salamander" && type != "gecko") {
                return ProfileInspection.rejected("hy2_unsupported_obfs")
            }
            isGecko = type == "gecko"
            val pw = obfs.optJSONObject(type)?.optString("password").orEmpty()
            if (pw.toByteArray(StandardCharsets.UTF_8).size < 4) {
                return ProfileInspection.rejected("hy2_short_obfs_password")
            }
        }

        val preferredEngine = if (!settings.hy2ViaXray ||
            isGecko ||
            hasEch ||
            Hysteria2XrayConverter.toXrayOutboundConfig(profile.configJson).isFailure
        ) {
            EngineKind.NATIVE_HY2
        } else {
            EngineKind.XRAY_HY2
        }
        val auth = copy.optString("auth")
        val strategies = buildSet {
            add(StrategyId.BASE)
            if (AdaptiveRuntimeFeatures.allowEndpointDns &&
                EndpointProjection.isNativeHy2EligibleForDns(profile, settings, copy)
            ) {
                add(StrategyId.DNS_V4)
                if (settings.ipv6Enabled) add(StrategyId.DNS_V6)
            }
            if (AdaptiveRuntimeFeatures.isStrategyEnabled(StrategyId.GECKO_XRAY, settings) &&
                settings.hy2ViaXray &&
                Hysteria2XrayConverter.isEligibleForGeckoXray(copy)
            ) {
                add(StrategyId.GECKO_XRAY)
            }
            if (AdaptiveRuntimeFeatures.isStrategyEnabled(StrategyId.HY2_NO_PARROT, settings) &&
                Hysteria2XrayConverter.isEligibleForHy2NoParrot(copy) &&
                (!settings.hy2ViaXray ||
                    (preferredEngine == EngineKind.XRAY_HY2 &&
                        Hysteria2XrayConverter.toXrayOutboundConfig(
                            hy2ConfigJson = profile.configJson,
                            allowGecko = false,
                            disableChromeParrot = true,
                        ).isSuccess))
            ) {
                add(StrategyId.HY2_NO_PARROT)
            }
        }
        return ProfileInspection(
            eligible = true,
            outerTransport = OuterTransport.QUIC_UDP,
            preferredEngine = preferredEngine,
            allowedStrategies = strategies,
            endpointKey = AdaptiveHmac.macHex("ep", CandidatePlanner.normalizeEndpointHost(endpoint.host), endpoint.port.toString()),
            credentialKey = AdaptiveHmac.macHex("cred", "hy2", auth),
        )
    }

    private fun inspectShadowsocks(profile: VpnProfile): ProfileInspection {
        val rawBeforeFragment = profile.rawUri.substringBefore('#')
        val queryPart = rawBeforeFragment.substringAfter('?', "")
        if (queryPart.isNotEmpty()) {
            val hasPlugin = queryPart.split('&').any { param ->
                param.substringBefore('=').trim().equals("plugin", ignoreCase = true)
            }
            if (hasPlugin) return ProfileInspection.rejected("ss_plugin_disallowed")
        }

        val root = runCatching { JSONObject(profile.configJson) }.getOrNull()
            ?: return ProfileInspection.rejected("invalid_json")
        if (hasForbiddenRootKeys(root)) return ProfileInspection.rejected("forbidden_root_fields")
        val outbounds = root.optJSONArray("outbounds") ?: return ProfileInspection.rejected("missing_outbounds")
        if (outbounds.length() != 1) return ProfileInspection.rejected("multiple_outbounds")
        val ob = outbounds.optJSONObject(0) ?: return ProfileInspection.rejected("invalid_outbound")
        if (!ob.optString("protocol").equals("shadowsocks", ignoreCase = true)) {
            return ProfileInspection.rejected("protocol_mismatch")
        }
        if (hasDisallowedOutboundControls(ob)) return ProfileInspection.rejected("disallowed_outbound_controls")

        val server = ob.optJSONObject("settings")?.optJSONArray("servers")?.optJSONObject(0)
            ?: return ProfileInspection.rejected("missing_ss_server")
        val method = server.optString("method").trim().lowercase()
        if (method !in allowedSsMethods) {
            return ProfileInspection.rejected("unsupported_ss_method")
        }
        val password = server.optString("password")
        if (password.isBlank()) {
            return ProfileInspection.rejected("missing_ss_password")
        }
        return ProfileInspection(
            eligible = true,
            outerTransport = OuterTransport.TCP,
            preferredEngine = EngineKind.XRAY,
            allowedStrategies = setOf(StrategyId.BASE),
            endpointKey = AdaptiveHmac.macHex("ep", CandidatePlanner.normalizeEndpointHost(profile.address), profile.port.toString()),
            credentialKey = AdaptiveHmac.macHex("cred", "ss", password),
        )
    }

    private fun inspectXrayProxy(profile: VpnProfile, settings: AppSettings): ProfileInspection {
        val root = runCatching { JSONObject(profile.configJson) }.getOrNull()
            ?: return ProfileInspection.rejected("invalid_json")
        if (hasForbiddenRootKeys(root)) return ProfileInspection.rejected("forbidden_root_fields")
        val outbounds = root.optJSONArray("outbounds") ?: return ProfileInspection.rejected("missing_outbounds")
        if (outbounds.length() != 1) return ProfileInspection.rejected("multiple_outbounds")
        val ob = outbounds.optJSONObject(0) ?: return ProfileInspection.rejected("invalid_outbound")
        if (hasDisallowedOutboundControls(ob)) return ProfileInspection.rejected("disallowed_outbound_controls")

        val stream = ob.optJSONObject("streamSettings") ?: return ProfileInspection.rejected("missing_stream_settings")
        if (stream.has("finalmask")) return ProfileInspection.rejected("existing_finalmask")
        val sockopt = stream.optJSONObject("sockopt")
        if (sockopt != null && sockopt.optString("dialerProxy").isNotBlank()) {
            return ProfileInspection.rejected("existing_dialer_proxy")
        }

        val network = stream.optString("network").trim().lowercase().ifEmpty { "tcp" }
        if (network !in allowedXrayNetworks) {
            return ProfileInspection.rejected("unsupported_network")
        }
        if (network == "xhttp") {
            val xhttp = stream.optJSONObject("xhttpSettings")
            if (xhttp != null && xhttp.has("extra")) {
                return ProfileInspection.rejected("xhttp_extra_disallowed")
            }
        }

        val security = stream.optString("security").trim().lowercase()
        when (security) {
            "tls" -> {
                val tls = stream.optJSONObject("tlsSettings") ?: return ProfileInspection.rejected("missing_tls_settings")
                if (tls.optBoolean("allowInsecure", false)) {
                    return ProfileInspection.rejected("insecure_tls")
                }
                val pin = tls.optString("pinnedPeerCertSha256").trim()
                if (pin.isNotEmpty() && !pinRegex.matches(pin.lowercase())) {
                    return ProfileInspection.rejected("invalid_pin")
                }
                val ech = tls.optString("echConfigList")
                if (ech.isNotEmpty() && !isValidInlineEchConfigList(ech, allowUrlSafe = false)) {
                    return ProfileInspection.rejected("invalid_ech")
                }
            }
            "reality" -> {
                val reality = stream.optJSONObject("realitySettings")
                    ?: return ProfileInspection.rejected("missing_reality_settings")
                val sni = reality.optString("serverName").trim()
                val pubKey = reality.optString("publicKey").ifBlank { reality.optString("password") }.trim()
                if (sni.isEmpty() || pubKey.isEmpty()) {
                    return ProfileInspection.rejected("invalid_reality")
                }
            }
            else -> return ProfileInspection.rejected("insecure_transport")
        }

        val credSecret = extractXrayCredential(profile.protocol, ob)
            ?: return ProfileInspection.rejected("missing_credential")

        val outer = if (network == "xhttp") OuterTransport.UNKNOWN else OuterTransport.TCP
        val rawTlsEligible = TlsFragmentProjection.isRawTlsEligible(profile, root)
        val strategies = buildSet {
            add(StrategyId.BASE)
            if (rawTlsEligible && AdaptiveRuntimeFeatures.isStrategyEnabled(StrategyId.TLS_RECORD_1, settings)) {
                add(StrategyId.TLS_RECORD_1)
            }
            if (rawTlsEligible && AdaptiveRuntimeFeatures.isStrategyEnabled(StrategyId.TCP_WRITE_1, settings)) {
                add(StrategyId.TCP_WRITE_1)
            }
            if (rawTlsEligible &&
                AdaptiveRuntimeFeatures.isStrategyEnabled(StrategyId.TLS_FP_FIREFOX, settings) &&
                isEligibleForFirefoxFingerprint(root)
            ) {
                add(StrategyId.TLS_FP_FIREFOX)
            }
            if (AdaptiveRuntimeFeatures.allowEndpointDns && EndpointProjection.isRawTlsEligibleForDns(profile, root)) {
                add(StrategyId.DNS_V4)
                if (settings.ipv6Enabled) add(StrategyId.DNS_V6)
            }
        }
        val normalizedCred = when (profile.protocol) {
            ProfileProtocol.VLESS, ProfileProtocol.VMESS -> credSecret.trim().lowercase()
            else -> credSecret
        }
        return ProfileInspection(
            eligible = true,
            outerTransport = outer,
            preferredEngine = EngineKind.XRAY,
            allowedStrategies = strategies,
            endpointKey = AdaptiveHmac.macHex("ep", CandidatePlanner.normalizeEndpointHost(profile.address), profile.port.toString()),
            credentialKey = AdaptiveHmac.macHex("cred", profile.protocol.name.lowercase(), normalizedCred),
        )
    }

    fun resolveEngineForStrategy(
        profile: VpnProfile,
        strategy: StrategyId,
        settings: AppSettings,
        preferredEngine: EngineKind,
    ): EngineKind? = when (strategy) {
        StrategyId.BASE -> preferredEngine
        StrategyId.GECKO_XRAY ->
            if (profile.protocol == ProfileProtocol.HYSTERIA2 && settings.hy2ViaXray) EngineKind.XRAY_HY2 else null
        StrategyId.HY2_NO_PARROT -> when {
            profile.protocol != ProfileProtocol.HYSTERIA2 -> null
            settings.hy2ViaXray -> if (preferredEngine == EngineKind.XRAY_HY2) EngineKind.XRAY_HY2 else null
            else -> EngineKind.NATIVE_HY2
        }
        StrategyId.TLS_RECORD_1,
        StrategyId.TCP_WRITE_1,
        StrategyId.TLS_FP_FIREFOX ->
            if (preferredEngine == EngineKind.XRAY) EngineKind.XRAY else null
        StrategyId.DNS_V4,
        StrategyId.DNS_V6 -> preferredEngine
        StrategyId.CHAIN_LAB -> null
    }

    internal fun isEligibleForFirefoxFingerprint(root: JSONObject): Boolean {
        val tls = root.optJSONArray("outbounds")
            ?.optJSONObject(0)
            ?.optJSONObject("streamSettings")
            ?.optJSONObject("tlsSettings")
            ?: return false
        if (tls.optString("fingerprint").trim().isNotEmpty()) return false
        if (tls.has("fromMitm")) return false
        return true
    }

    private fun extractXrayCredential(protocol: ProfileProtocol, ob: JSONObject): String? {
        val settings = ob.optJSONObject("settings") ?: return null
        return when (protocol) {
            ProfileProtocol.VLESS, ProfileProtocol.VMESS -> settings
                .optJSONArray("vnext")?.optJSONObject(0)
                ?.optJSONArray("users")?.optJSONObject(0)
                ?.optString("id")?.takeIf { it.isNotBlank() }
            ProfileProtocol.TROJAN -> settings
                .optJSONArray("servers")?.optJSONObject(0)
                ?.optString("password")?.takeIf { it.isNotBlank() }
            else -> null
        }
    }

    private fun hasForbiddenRootKeys(root: JSONObject): Boolean =
        forbiddenRootKeys.any { root.has(it) }

    private fun hasDisallowedOutboundControls(ob: JSONObject): Boolean =
        ob.has("proxySettings") || ob.has("mux") || ob.has("finalmask")

    internal fun isValidInlineEchConfigList(raw: String, allowUrlSafe: Boolean): Boolean {
        if (raw.isEmpty() || raw.length > MAX_ECH_BASE64_LENGTH) return false
        if (raw.any { it.isWhitespace() } || raw.contains("://") || raw.contains('\\')) return false
        val decoded = if (allowUrlSafe) {
            val isUrlSafe = '-' in raw || '_' in raw
            val decoder = if (isUrlSafe) Base64.getUrlDecoder() else Base64.getDecoder()
            runCatching { decoder.decode(raw) }.getOrNull() ?: return false
        } else {
            if (raw.length % 4 != 0) return false
            runCatching { Base64.getDecoder().decode(raw) }.getOrNull() ?: return false
        }
        if (decoded.size < 6) return false
        val totalLength = ((decoded[0].toInt() and 0xFF) shl 8) or (decoded[1].toInt() and 0xFF)
        if (totalLength != decoded.size - 2) return false
        var offset = 2
        var count = 0
        while (offset < decoded.size) {
            if (offset + 4 > decoded.size) return false
            val entryLen = ((decoded[offset + 2].toInt() and 0xFF) shl 8) or (decoded[offset + 3].toInt() and 0xFF)
            if (entryLen <= 0 || offset + 4 + entryLen > decoded.size) return false
            offset += 4 + entryLen
            count++
        }
        return count >= 1 && offset == decoded.size
    }

    internal fun jsonStructurallyEquals(a: Any?, b: Any?): Boolean {
        if (a === b) return true
        if (a == null || b == null) return false
        return when {
            a is JSONObject && b is JSONObject -> {
                if (a.length() != b.length()) return false
                val keys = a.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    if (!b.has(key)) return false
                    if (!jsonStructurallyEquals(a.opt(key), b.opt(key))) return false
                }
                true
            }
            a is JSONArray && b is JSONArray -> {
                if (a.length() != b.length()) return false
                for (i in 0 until a.length()) {
                    if (!jsonStructurallyEquals(a.opt(i), b.opt(i))) return false
                }
                true
            }
            a is Number && b is Number -> a::class == b::class && a == b
            else -> a::class == b::class && a == b
        }
    }
}
