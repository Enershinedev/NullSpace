package com.mirage.vpn.adaptive

import com.mirage.vpn.core.adaptive.TlsFragmentProjection
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.parser.XrayConfigSanitizer
import com.mirage.vpn.vpn.adaptive.AdaptiveRuntimeFeatures
import org.json.JSONArray
import org.json.JSONObject

internal sealed class ChainProjectionResult {
    data class Ready(val rawChainJson: String) : ChainProjectionResult()
    data class Rejected(val reason: String) : ChainProjectionResult()
}

/**
 * E7 test-only projection for an explicitly owner-selected two-hop Xray RAW TLS chain (A -> B).
 *
 * Assigns tag `entry` to A and tag `exit` to B, places `exit` first in `outbounds`, and sets
 * `exit.streamSettings.sockopt = {"dialerProxy": "entry"}`. Never mutates source profiles and
 * rejects cycles, duplicate endpoints, existing sockopt/chains/proxySettings, REALITY, ECH,
 * non-RAW transports, and second-level nesting (spec 13, E7).
 */
internal object ChainProjection {
    const val ENTRY_TAG = "entry"
    const val EXIT_TAG = "exit"

    fun build(entryA: VpnProfile, exitB: VpnProfile): ChainProjectionResult {
        if (!AdaptiveRuntimeFeatures.isChainLabEnabled) {
            return ChainProjectionResult.Rejected("chain_lab_disabled")
        }
        if (entryA.address.equals(exitB.address, ignoreCase = true) && entryA.port == exitB.port) {
            return ChainProjectionResult.Rejected("same_endpoint")
        }

        val entryOb = extractEligibleRawTlsOutbound(entryA)
            ?: return ChainProjectionResult.Rejected("ineligible_entry")
        val exitOb = extractEligibleRawTlsOutbound(exitB)
            ?: return ChainProjectionResult.Rejected("ineligible_exit")

        val entryCopy = JSONObject(entryOb.toString())
        val exitCopy = JSONObject(exitOb.toString())

        entryCopy.put("tag", ENTRY_TAG)
        exitCopy.put("tag", EXIT_TAG)
        exitCopy.getJSONObject("streamSettings")
            .put("sockopt", JSONObject().put("dialerProxy", ENTRY_TAG))

        val rawRoot = JSONObject().put(
            "outbounds",
            JSONArray()
                .put(exitCopy)
                .put(entryCopy),
        )
        if (!verifyChainStructure(rawRoot)) {
            return ChainProjectionResult.Rejected("chain_post_check_failed")
        }
        return ChainProjectionResult.Ready(rawRoot.toString())
    }

    private fun extractEligibleRawTlsOutbound(profile: VpnProfile): JSONObject? {
        if (profile.protocol !in setOf(ProfileProtocol.VLESS, ProfileProtocol.VMESS, ProfileProtocol.TROJAN)) {
            return null
        }
        val root = runCatching { JSONObject(profile.configJson) }.getOrNull() ?: return null
        if (!TlsFragmentProjection.isRawTlsEligible(profile, root)) return null

        val outbounds = root.optJSONArray("outbounds") ?: return null
        if (outbounds.length() != 1) return null
        val ob = outbounds.optJSONObject(0) ?: return null
        if (ob.has("proxySettings") || ob.has("mux") || ob.has("finalmask")) return null

        val stream = ob.optJSONObject("streamSettings") ?: return null
        if (stream.has("sockopt") || stream.has("finalmask") || stream.has("realitySettings")) return null
        val tls = stream.optJSONObject("tlsSettings") ?: return null
        if (tls.optString("echConfigList").isNotEmpty()) return null
        return ob
    }

    fun verifyChainStructure(root: JSONObject): Boolean {
        val outbounds = root.optJSONArray("outbounds") ?: return false
        if (outbounds.length() < 2) return false
        val first = outbounds.optJSONObject(0) ?: return false
        val second = outbounds.optJSONObject(1) ?: return false
        if (first.optString("tag") != EXIT_TAG || second.optString("tag") != ENTRY_TAG) return false
        if (first.has("proxySettings") || second.has("proxySettings")) return false

        val exitDialer = first.optJSONObject("streamSettings")
            ?.optJSONObject("sockopt")
            ?.optString("dialerProxy")
        if (exitDialer != ENTRY_TAG) return false

        val entrySockopt = second.optJSONObject("streamSettings")?.optJSONObject("sockopt")
        if (entrySockopt != null && entrySockopt.optString("dialerProxy").isNotBlank()) return false

        // Reject any third proxy outbound or second-level dialerProxy nesting.
        val allTags = mutableSetOf<String>()
        for (i in 0 until outbounds.length()) {
            val ob = outbounds.optJSONObject(i) ?: return false
            val tag = ob.optString("tag")
            if (tag.isNotBlank() && !allTags.add(tag)) return false
            if (i >= 2) {
                val dialer = ob.optJSONObject("streamSettings")
                    ?.optJSONObject("sockopt")
                    ?.optString("dialerProxy")
                if (!dialer.isNullOrBlank()) return false
            }
        }
        return ENTRY_TAG in allTags && EXIT_TAG in allTags
    }

    fun verifySanitizedChain(sanitizedJson: String, isolateControlTargets: Boolean): Boolean {
        val primary = runCatching { XrayConfigSanitizer.findPrimaryOutboundTag(sanitizedJson) }.getOrNull()
        if (primary != EXIT_TAG) return false
        val root = runCatching { JSONObject(sanitizedJson) }.getOrNull() ?: return false
        if (!verifyChainStructure(root)) return false
        if (isolateControlTargets) {
            val firstRule = root.optJSONObject("routing")?.optJSONArray("rules")?.optJSONObject(0)
                ?: return false
            if (firstRule.optString("outboundTag") != EXIT_TAG) return false
        }
        return true
    }
}
