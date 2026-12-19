package com.mirage.vpn.parser

import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.VpnProfile
import org.json.JSONArray
import org.json.JSONObject

object SubscriptionParser {

    fun parse(rawContent: String): List<VpnProfile> =
        parseInternal(rawContent, depth = 0).mapIndexed { idx, p ->
            val key = p.dedupKey.ifBlank { ShareLinkParsers.canonicalDedupKey(p.rawUri, p.configJson) }
            p.copy(dedupKey = key, originalOrder = idx)
        }

    fun parseForSubscription(rawContent: String, subscriptionId: String): List<VpnProfile> {
        val base = parse(rawContent)
        val counts = HashMap<String, Int>()
        return base.mapIndexed { idx, profile ->
            val key = profile.dedupKey.ifBlank {
                ShareLinkParsers.canonicalDedupKey(profile.rawUri, profile.configJson)
            }
            val occ = counts.getOrDefault(key, 0)
            counts[key] = occ + 1
            profile.copy(
                id = ShareLinkParsers.scopedProfileId(subscriptionId, key, occ),
                subscriptionId = subscriptionId,
                originalOrder = idx,
                dedupKey = key,
            )
        }
    }

    private fun parseInternal(rawContent: String, depth: Int): List<VpnProfile> {
        val trimmed = rawContent.trim()
        if (trimmed.isEmpty()) return emptyList()

        if (trimmed.startsWith("{")) {
            return parseSingleXrayJson(trimmed)?.let { listOf(it) } ?: emptyList()
        }

        if (trimmed.startsWith("[")) {
            return parseXrayJsonArray(trimmed)
        }

        val lines = trimmed.lines().map { it.trim() }.filter {
            it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("//")
        }
        val directProfiles = lines.mapIndexedNotNull { idx, line ->
            ShareLinkParsers.parseUri(line, idx)
        }
        if (directProfiles.isNotEmpty()) {
            return if (directProfiles.size == lines.size) directProfiles else emptyList()
        }

        if (depth == 0) {
            val decoded = Base64Helper.decodeLenient(trimmed)
            if (!decoded.isNullOrBlank() && decoded != trimmed) {
                return parseInternal(decoded, depth = 1)
            }
        }

        return emptyList()
    }

    private fun parseSingleXrayJson(rawJson: String, index: Int = 0): VpnProfile? {
        val json = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
        val outbounds = json.optJSONArray("outbounds") ?: return null
        if (outbounds.length() == 0) return null
        for (i in 0 until outbounds.length()) {
            val outbound = outbounds.optJSONObject(i) ?: return null
            if (outbound.optString("protocol").isBlank()) return null
        }

        val remarks = json.optString("remarks").ifBlank { "Xray JSON #${index + 1}" }
        val firstOutbound = json.optJSONArray("outbounds")?.optJSONObject(0)
        val (address, port) = extractAddressPort(firstOutbound)

        return VpnProfile(
            id = ShareLinkParsers.stableId(rawJson, index),
            name = remarks,
            protocol = ProfileProtocol.XRAY_JSON,
            address = address,
            port = port,
            rawUri = "",
            configJson = json.toString(),
        )
    }

    private fun parseXrayJsonArray(rawJson: String): List<VpnProfile> {
        val arr = runCatching { JSONArray(rawJson) }.getOrNull() ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: return emptyList()
                add(parseSingleXrayJson(obj.toString(), i) ?: return emptyList())
            }
        }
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
        return "" to 0
    }
}
