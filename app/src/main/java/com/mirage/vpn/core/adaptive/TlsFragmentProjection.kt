package com.mirage.vpn.core.adaptive

import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.VpnProfile
import org.json.JSONArray
import org.json.JSONObject

/**
 * Immutable FinalMask projections for RAW TLS experiments (spec 6.3, 6.4, E1).
 */
internal object TlsFragmentProjection {

    private val allowedProtocols = setOf(
        ProfileProtocol.VLESS,
        ProfileProtocol.VMESS,
        ProfileProtocol.TROJAN,
    )

    fun buildTlsRecordMask(): JSONObject = JSONObject().put(
        "tcp",
        JSONArray().put(
            JSONObject()
                .put("type", "fragment")
                .put(
                    "settings",
                    JSONObject()
                        .put("packets", "tlshello")
                        .put("length", 128)
                        .put("delay", 0)
                        .put("maxSplit", 3),
                ),
        ),
    )

    fun buildTcpWriteMask(): JSONObject = JSONObject().put(
        "tcp",
        JSONArray().put(
            JSONObject()
                .put("type", "fragment")
                .put(
                    "settings",
                    JSONObject()
                        .put("packets", "1-1")
                        .put("length", 128)
                        .put("delay", 2)
                        .put("maxSplit", 2),
                ),
        ),
    )

    fun isRawTlsEligible(profile: VpnProfile, parsedRoot: JSONObject? = null): Boolean {
        if (profile.protocol !in allowedProtocols) return false
        val root = parsedRoot ?: runCatching { JSONObject(profile.configJson) }.getOrNull() ?: return false
        val outbounds = root.optJSONArray("outbounds") ?: return false
        if (outbounds.length() != 1) return false
        val ob = outbounds.optJSONObject(0) ?: return false
        if (ob.has("proxySettings") || ob.has("mux") || ob.has("finalmask")) return false

        val stream = ob.optJSONObject("streamSettings") ?: return false
        if (stream.has("finalmask")) return false
        val sockopt = stream.optJSONObject("sockopt")
        if (sockopt != null && sockopt.optString("dialerProxy").isNotBlank()) return false

        val network = stream.optString("network").trim().lowercase().ifEmpty { "tcp" }
        if (network != "tcp" && network != "raw") return false

        if (hasTcpHeader(stream)) return false
        if (hasVlessFlow(profile.protocol, ob)) return false

        val security = stream.optString("security").trim().lowercase()
        if (security != "tls") return false
        val tls = stream.optJSONObject("tlsSettings") ?: return false
        if (tls.optBoolean("allowInsecure", false)) return false
        if (tls.optString("serverName").trim().isEmpty()) return false
        if (tls.optString("echConfigList").isNotEmpty()) return false
        if (hasNonEmptyArray(tls, "alpn")) return false

        return true
    }

    fun applyTlsRecord(profile: VpnProfile): ProjectionResult =
        applyMask(profile, StrategyId.TLS_RECORD_1, buildTlsRecordMask(), "profile_ineligible_for_tls_record")

    fun applyTcpWrite(profile: VpnProfile): ProjectionResult =
        applyMask(profile, StrategyId.TCP_WRITE_1, buildTcpWriteMask(), "profile_ineligible_for_tcp_write")

    private fun applyMask(
        profile: VpnProfile,
        strategyId: StrategyId,
        mask: JSONObject,
        ineligibleReason: String,
    ): ProjectionResult {
        val originalRoot = runCatching { JSONObject(profile.configJson) }.getOrNull()
            ?: return ProjectionResult.Rejected("invalid_json")
        if (!isRawTlsEligible(profile, originalRoot)) {
            return ProjectionResult.Rejected(ineligibleReason)
        }

        val updatedRoot = JSONObject(profile.configJson)
        val stream = updatedRoot.getJSONArray("outbounds").getJSONObject(0).getJSONObject("streamSettings")
        stream.put("finalmask", mask)

        if (!verifySingleFinalMaskDiff(originalRoot, updatedRoot, mask)) {
            return ProjectionResult.Rejected("structural_diff_mismatch")
        }
        return ProjectionResult.Accepted(
            profile = profile.copy(configJson = updatedRoot.toString()),
            strategyId = strategyId,
        )
    }

    fun verifySanitizedMaskPreserved(sanitizedConfig: String, strategy: StrategyId): Boolean {
        val expectedMask = when (strategy) {
            StrategyId.TLS_RECORD_1 -> buildTlsRecordMask()
            StrategyId.TCP_WRITE_1 -> buildTcpWriteMask()
            else -> return true
        }
        val root = runCatching { JSONObject(sanitizedConfig) }.getOrNull() ?: return false
        val primary = root.optJSONArray("outbounds")?.optJSONObject(0) ?: return false
        val actualMask = primary.optJSONObject("streamSettings")?.optJSONObject("finalmask") ?: return false
        return ProfileCapabilities.jsonStructurallyEquals(actualMask, expectedMask)
    }

    private fun hasTcpHeader(stream: JSONObject): Boolean {
        for (key in listOf("tcpSettings", "rawSettings")) {
            val settings = stream.optJSONObject(key) ?: continue
            val header = settings.optJSONObject("header") ?: continue
            val type = header.optString("type").trim().lowercase()
            if (type.isNotEmpty() && type != "none") return true
        }
        return false
    }

    private fun hasVlessFlow(protocol: ProfileProtocol, outbound: JSONObject): Boolean {
        if (protocol != ProfileProtocol.VLESS) return false
        val user = outbound.optJSONObject("settings")
            ?.optJSONArray("vnext")?.optJSONObject(0)
            ?.optJSONArray("users")?.optJSONObject(0)
            ?: return false
        return user.optString("flow").trim().isNotEmpty()
    }

    private fun hasNonEmptyArray(obj: JSONObject, key: String): Boolean {
        val arr = obj.optJSONArray(key) ?: return false
        for (i in 0 until arr.length()) {
            if (arr.optString(i).trim().isNotEmpty()) return true
        }
        return false
    }

    private fun verifySingleFinalMaskDiff(
        originalRoot: JSONObject,
        updatedRoot: JSONObject,
        expectedMask: JSONObject,
    ): Boolean {
        val stripped = JSONObject(updatedRoot.toString())
        val stream = stripped.optJSONArray("outbounds")
            ?.optJSONObject(0)
            ?.optJSONObject("streamSettings")
            ?: return false
        val actualMask = stream.optJSONObject("finalmask") ?: return false
        if (!ProfileCapabilities.jsonStructurallyEquals(actualMask, expectedMask)) return false
        stream.remove("finalmask")
        return ProfileCapabilities.jsonStructurallyEquals(originalRoot, stripped)
    }
}
