package com.mirage.vpn.core.adaptive

import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.parser.Hy2Config
import com.mirage.vpn.parser.Hy2Endpoint
import org.json.JSONObject
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/**
 * Immutable in-memory projection for E4 (ephemeral IPv4/IPv6 address resolved from system DNS).
 * Never mutates VpnProfile.address, SNI, Host, pin, or subscription data (spec 13, E4).
 */
internal object EndpointProjection {

    fun isDomainEntryHost(host: String): Boolean {
        val trimmed = host.trim().removePrefix("[").removeSuffix("]")
        if (trimmed.isEmpty()) return false
        if (GlobalAddressPolicy.isGloballyRoutableIp(trimmed)) return false
        if (':' in trimmed) return false
        if (trimmed.all { it.isDigit() || it == '.' }) return false
        return GlobalAddressPolicy.isAllowedEntryHost(trimmed)
    }

    fun isValidExplicitSni(sni: String): Boolean {
        val trimmed = sni.trim()
        if (trimmed.isEmpty()) return false
        return isDomainEntryHost(trimmed)
    }

    fun isRawTlsEligibleForDns(profile: VpnProfile, parsedRoot: JSONObject? = null): Boolean {
        if (!isDomainEntryHost(profile.address)) return false
        val root = parsedRoot ?: runCatching { JSONObject(profile.configJson) }.getOrNull() ?: return false
        if (!TlsFragmentProjection.isRawTlsEligible(profile, root)) return false
        val tls = root.optJSONArray("outbounds")
            ?.optJSONObject(0)
            ?.optJSONObject("streamSettings")
            ?.optJSONObject("tlsSettings")
            ?: return false
        return isValidExplicitSni(tls.optString("serverName"))
    }

    fun isNativeHy2EligibleForDns(
        profile: VpnProfile,
        settings: AppSettings,
        parsedRoot: JSONObject? = null,
    ): Boolean {
        if (profile.protocol != ProfileProtocol.HYSTERIA2) return false
        if (settings.hy2ViaXray) return false
        if (!isDomainEntryHost(profile.address)) return false
        val root = parsedRoot ?: runCatching { JSONObject(profile.configJson) }.getOrNull() ?: return false
        val copy = JSONObject(root.toString())
        val endpoint = runCatching { Hy2Config.normalize(copy) }.getOrNull() ?: return false
        if (endpoint.hopping) return false
        if (!isDomainEntryHost(endpoint.host)) return false
        if (copy.has("obfs")) return false

        val tls = copy.optJSONObject("tls") ?: return false
        if (tls.optBoolean("insecure", false)) return false
        if (tls.optString("ech").isNotEmpty()) return false
        return isValidExplicitSni(tls.optString("sni"))
    }

    fun isValidEphemeralAddressForStrategy(
        ephemeralAddress: String,
        strategy: StrategyId,
        allowLoopbackForTest: Boolean = false,
    ): Boolean {
        val trimmed = ephemeralAddress.trim().removePrefix("[").removeSuffix("]")
        if (trimmed.isEmpty() || '%' in trimmed) return false
        // Reject IPv4-mapped IPv6 literals (::ffff:a.b.c.d or ::ffff:xxxx:xxxx)
        if (trimmed.lowercase().startsWith("::ffff:")) return false

        val addr = runCatching { InetAddress.getByName(trimmed) }.getOrNull() ?: return false
        if (!allowLoopbackForTest && !GlobalAddressPolicy.isGloballyRoutableIp(trimmed)) return false

        return when (strategy) {
            StrategyId.DNS_V4 -> addr is Inet4Address && '.' in trimmed && ':' !in trimmed
            StrategyId.DNS_V6 -> addr is Inet6Address && ':' in trimmed
            else -> false
        }
    }

    fun applyEphemeralAddress(
        profile: VpnProfile,
        strategy: StrategyId,
        ephemeralAddress: String,
        settings: AppSettings = AppSettings(),
        allowLoopbackForTest: Boolean = false,
    ): ProjectionResult {
        if (strategy != StrategyId.DNS_V4 && strategy != StrategyId.DNS_V6) {
            return ProjectionResult.Rejected("strategy_not_ephemeral_dns")
        }
        val cleanIp = ephemeralAddress.trim().removePrefix("[").removeSuffix("]")
        if (!isValidEphemeralAddressForStrategy(cleanIp, strategy, allowLoopbackForTest)) {
            return ProjectionResult.Rejected("invalid_ephemeral_address")
        }

        val originalRoot = runCatching { JSONObject(profile.configJson) }.getOrNull()
            ?: return ProjectionResult.Rejected("invalid_json")

        return when (profile.protocol) {
            ProfileProtocol.VLESS, ProfileProtocol.VMESS -> applyXrayVnextAddress(profile, originalRoot, strategy, cleanIp)
            ProfileProtocol.TROJAN -> applyXrayServerAddress(profile, originalRoot, strategy, cleanIp)
            ProfileProtocol.HYSTERIA2 -> applyNativeHy2Address(profile, originalRoot, strategy, cleanIp, settings)
            else -> ProjectionResult.Rejected("protocol_ineligible_for_dns")
        }
    }

    private fun applyXrayVnextAddress(
        profile: VpnProfile,
        originalRoot: JSONObject,
        strategy: StrategyId,
        cleanIp: String,
    ): ProjectionResult {
        if (!isRawTlsEligibleForDns(profile, originalRoot)) {
            return ProjectionResult.Rejected("profile_ineligible_for_dns")
        }
        val updated = JSONObject(profile.configJson)
        val vnext0 = updated.getJSONArray("outbounds")
            .getJSONObject(0)
            .getJSONObject("settings")
            .getJSONArray("vnext")
            .getJSONObject(0)
        val originalAddress = vnext0.optString("address")
        vnext0.put("address", cleanIp)

        // Structural diff: restoring address must match originalRoot identically.
        val verify = JSONObject(updated.toString())
        verify.getJSONArray("outbounds")
            .getJSONObject(0)
            .getJSONObject("settings")
            .getJSONArray("vnext")
            .getJSONObject(0)
            .put("address", originalAddress)
        if (!ProfileCapabilities.jsonStructurallyEquals(originalRoot, verify)) {
            return ProjectionResult.Rejected("structural_diff_mismatch")
        }
        return ProjectionResult.Accepted(profile.copy(configJson = updated.toString()), strategy)
    }

    private fun applyXrayServerAddress(
        profile: VpnProfile,
        originalRoot: JSONObject,
        strategy: StrategyId,
        cleanIp: String,
    ): ProjectionResult {
        if (!isRawTlsEligibleForDns(profile, originalRoot)) {
            return ProjectionResult.Rejected("profile_ineligible_for_dns")
        }
        val updated = JSONObject(profile.configJson)
        val server0 = updated.getJSONArray("outbounds")
            .getJSONObject(0)
            .getJSONObject("settings")
            .getJSONArray("servers")
            .getJSONObject(0)
        val originalAddress = server0.optString("address")
        server0.put("address", cleanIp)

        val verify = JSONObject(updated.toString())
        verify.getJSONArray("outbounds")
            .getJSONObject(0)
            .getJSONObject("settings")
            .getJSONArray("servers")
            .getJSONObject(0)
            .put("address", originalAddress)
        if (!ProfileCapabilities.jsonStructurallyEquals(originalRoot, verify)) {
            return ProjectionResult.Rejected("structural_diff_mismatch")
        }
        return ProjectionResult.Accepted(profile.copy(configJson = updated.toString()), strategy)
    }

    private fun applyNativeHy2Address(
        profile: VpnProfile,
        originalRoot: JSONObject,
        strategy: StrategyId,
        cleanIp: String,
        settings: AppSettings,
    ): ProjectionResult {
        if (!isNativeHy2EligibleForDns(profile, settings, originalRoot)) {
            return ProjectionResult.Rejected("hy2_ineligible_for_dns")
        }
        val updated = JSONObject(profile.configJson)
        val originalServer = updated.getString("server")
        val parsed = Hy2Endpoint.parse(originalServer.trim(), updated.opt("mport")?.toString())
        if (parsed.hopping) {
            return ProjectionResult.Rejected("hy2_hopping_disallowed")
        }
        val newServer = Hy2Endpoint(cleanIp, parsed.port, parsed.port.toString()).server
        updated.put("server", newServer)

        val verify = JSONObject(updated.toString())
        verify.put("server", originalServer)
        if (!ProfileCapabilities.jsonStructurallyEquals(originalRoot, verify)) {
            return ProjectionResult.Rejected("structural_diff_mismatch")
        }
        return ProjectionResult.Accepted(profile.copy(configJson = updated.toString()), strategy)
    }
}
