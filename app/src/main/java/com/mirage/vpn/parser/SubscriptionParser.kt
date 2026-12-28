package com.mirage.vpn.parser

import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.VpnProfile
import org.json.JSONArray
import org.json.JSONObject

data class SubscriptionParseReport(
    val profiles: List<VpnProfile>,
    val unsupportedCount: Int = 0,
    val invalidCount: Int = 0,
    val firstReason: String? = null,
    internal val commentHeaders: Map<String, String> = emptyMap(),
)

object SubscriptionParser {

    internal const val UNSUPPORTED_NATIVE_HY2_JSON_REASON =
        "Нативный JSON Hysteria 2 не поддерживается при импорте; используйте ссылку hy2://"
    internal const val UNSUPPORTED_PROTOCOL_REASON = "Неподдерживаемый протокол"
    private val uriSchemeRegex = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://")

    fun parse(rawContent: String): List<VpnProfile> = parseDetailed(rawContent).profiles

    fun parseDetailed(rawContent: String): SubscriptionParseReport {
        val report = parseInternal(rawContent, depth = 0)
        if (report.profiles.isEmpty()) return report
        val normalized = report.profiles.mapIndexed { idx, p ->
            val key = p.dedupKey.ifBlank { ShareLinkParsers.canonicalDedupKey(p.rawUri, p.configJson) }
            p.copy(dedupKey = key, originalOrder = idx)
        }
        return report.copy(profiles = normalized)
    }

    internal fun isNativeHysteria2Json(json: JSONObject): Boolean {
        if (json.has("outbounds")) return false
        val server = json.optString("server", "").trim()
        if (server.isEmpty()) return false
        val hasAuth = json.optString("auth", "").trim().isNotEmpty()
        val hasHy2Block = json.optJSONObject("obfs") != null ||
            json.optJSONObject("bandwidth") != null ||
            json.optJSONObject("quic") != null ||
            json.optJSONObject("tls") != null ||
            json.optJSONObject("socks5") != null
        return hasAuth || hasHy2Block
    }

    private fun parseInternal(rawContent: String, depth: Int): SubscriptionParseReport {
        val trimmed = rawContent.trim()
        if (trimmed.isEmpty()) return SubscriptionParseReport(emptyList())

        if (trimmed.startsWith("{")) {
            return parseSingleXrayJsonReport(trimmed)
        }

        if (trimmed.startsWith("[")) {
            return parseXrayJsonArrayDetailed(trimmed)
        }

        val rawLines = trimmed.lines()
        val lines = rawLines.map { it.trim() }.filter {
            it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("//")
        }
        val directProfiles = ArrayList<VpnProfile>(lines.size)
        var unsupported = 0
        var invalid = 0
        var firstReason: String? = null

        for ((idx, line) in lines.withIndex()) {
            val lower = line.lowercase()
            if (ShareLinkParsers.SUPPORTED_SCHEMES.any { lower.startsWith(it) }) {
                var reason: String? = null
                val parsed = ShareLinkParsers.parseUri(line, idx) { reason = it }
                if (parsed != null) {
                    directProfiles.add(parsed)
                } else if (reason == ShareLinkParsers.UNSUPPORTED_SS_PLUGIN_REASON) {
                    unsupported++
                    if (firstReason == null) firstReason = reason
                } else {
                    invalid++
                    if (firstReason == null) firstReason = reason
                }
            } else if (uriSchemeRegex.containsMatchIn(line)) {
                unsupported++
                if (firstReason == null) firstReason = UNSUPPORTED_PROTOCOL_REASON
            } else {
                invalid++
            }
        }

        if (directProfiles.isNotEmpty()) {
            return if (directProfiles.size == lines.size) {
                SubscriptionParseReport(directProfiles, commentHeaders = SubscriptionMetadata.comments(rawLines))
            } else {
                SubscriptionParseReport(
                    profiles = emptyList(),
                    unsupportedCount = unsupported,
                    invalidCount = invalid,
                    firstReason = firstReason ?: "Подписка содержит некорректные или неподдерживаемые записи",
                )
            }
        }

        if (depth == 0) {
            val decoded = Base64Helper.decodeLenient(trimmed)
            if (!decoded.isNullOrBlank() && decoded != trimmed) {
                val decodedReport = parseInternal(decoded, depth = 1)
                if (decodedReport.profiles.isNotEmpty() || decodedReport.firstReason != null || decodedReport.unsupportedCount > 0) {
                    return decodedReport
                }
            }
        }

        return SubscriptionParseReport(
            profiles = emptyList(),
            unsupportedCount = unsupported,
            invalidCount = invalid,
            firstReason = firstReason,
        )
    }

    private fun parseSingleXrayJsonReport(rawJson: String, index: Int = 0): SubscriptionParseReport {
        val json = runCatching { com.mirage.vpn.data.LibraryJsonCodec.readJsonObject(rawJson) }.getOrNull()
            ?: return SubscriptionParseReport(
                profiles = emptyList(),
                invalidCount = 1,
                firstReason = "Некорректный JSON конфигурации",
            )
        if (isNativeHysteria2Json(json)) {
            return SubscriptionParseReport(
                profiles = emptyList(),
                unsupportedCount = 1,
                firstReason = UNSUPPORTED_NATIVE_HY2_JSON_REASON,
            )
        }
        val parsed = parseValidatedXrayJsonObject(json, rawJson, index)
        return parsed.fold(
            onSuccess = { SubscriptionParseReport(listOf(it)) },
            onFailure = { err ->
                SubscriptionParseReport(
                    profiles = emptyList(),
                    invalidCount = 1,
                    firstReason = safeValidatorReason(err),
                )
            },
        )
    }

    private fun parseValidatedXrayJsonObject(
        json: JSONObject,
        rawJson: String,
        index: Int,
    ): Result<VpnProfile> = runCatching {
        val inspected = ProfileConfigValidator.validateXrayJsonObject(json, rawJson, "Конфигурация")
            ?: throw IllegalArgumentException("Конфигурация: несовместимый протокол конфигурации")
        val remarks = json.optString("remarks").ifBlank { "Xray JSON #${index + 1}" }
        val (address, port) = extractAddressPort(inspected.primary)

        VpnProfile(
            id = ShareLinkParsers.stableId(rawJson, index),
            name = remarks,
            protocol = ProfileProtocol.XRAY_JSON,
            address = address,
            port = port,
            rawUri = "",
            configJson = json.toString(),
        )
    }

    private fun safeValidatorReason(err: Throwable): String {
        val msg = err.message.orEmpty()
        val stripped = msg.removePrefix("Конфигурация: ").trim()
        return stripped.ifBlank { "Некорректный JSON конфигурации" }
    }

    private fun parseXrayJsonArrayDetailed(rawJson: String): SubscriptionParseReport {
        val arr = runCatching { JSONArray(rawJson) }.getOrNull()
            ?: return SubscriptionParseReport(emptyList(), invalidCount = 1, firstReason = "Некорректный JSON конфигурации")
        if (arr.length() == 0) {
            return SubscriptionParseReport(emptyList(), invalidCount = 1, firstReason = "Пустой список конфигураций")
        }
        val list = ArrayList<VpnProfile>(arr.length())
        var unsupported = 0
        var invalid = 0
        var firstReason: String? = null
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i)
            if (obj == null) {
                invalid++
                if (firstReason == null) firstReason = "Некорректный JSON конфигурации"
                continue
            }
            if (isNativeHysteria2Json(obj)) {
                unsupported++
                if (firstReason == null) firstReason = UNSUPPORTED_NATIVE_HY2_JSON_REASON
                continue
            }
            val parsed = parseValidatedXrayJsonObject(obj, obj.toString(), i)
            parsed.onSuccess { list.add(it) }
                .onFailure { err ->
                    invalid++
                    if (firstReason == null) firstReason = safeValidatorReason(err)
                }
        }
        if (invalid > 0 || unsupported > 0) {
            return SubscriptionParseReport(
                profiles = emptyList(),
                unsupportedCount = unsupported,
                invalidCount = invalid,
                firstReason = firstReason ?: "Подписка содержит некорректные или неподдерживаемые записи",
            )
        }
        return SubscriptionParseReport(list)
    }

    private fun extractAddressPort(outbound: JSONObject?): Pair<String, Int> {
        if (outbound == null) return "" to 0
        val settings = outbound.optJSONObject("settings") ?: return "" to 0
        val vnext = settings.optJSONArray("vnext")?.optJSONObject(0)
        if (vnext != null) {
            return vnext.optString("address", "") to vnext.optInt("port", 0)
        }
        val servers = settings.optJSONArray("servers")?.optJSONObject(0)
        if (servers != null) {
            return servers.optString("address", "") to servers.optInt("port", 0)
        }
        val flatAddress = settings.optString("address", "")
        if (flatAddress.isNotBlank()) {
            return flatAddress to settings.optInt("port", 0)
        }
        val peerEndpoint = settings.optJSONArray("peers")?.optJSONObject(0)?.optString("endpoint", "").orEmpty()
        if (peerEndpoint.isNotBlank()) {
            val idx = peerEndpoint.lastIndexOf(':')
            if (idx > 0) {
                val host = peerEndpoint.substring(0, idx).removePrefix("[").removeSuffix("]")
                val port = peerEndpoint.substring(idx + 1).toIntOrNull() ?: 0
                return host to port
            }
        }
        return "" to 0
    }
}
