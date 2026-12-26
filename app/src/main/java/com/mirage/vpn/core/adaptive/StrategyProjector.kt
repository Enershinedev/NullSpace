package com.mirage.vpn.core.adaptive

import com.mirage.vpn.core.Hysteria2XrayConverter
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.vpn.adaptive.AdaptiveEffectivePolicy
import org.json.JSONObject

internal sealed class ProjectionResult {
    data class Accepted(
        val profile: VpnProfile,
        val strategyId: StrategyId,
        val allowGeckoInXray: Boolean = false,
        val disableChromeParrotInXray: Boolean = false,
    ) : ProjectionResult()

    data class Rejected(val reason: String) : ProjectionResult()
}

/**
 * Produces an immutable in-memory projection for a single allowed strategy.
 * Never mutates the source profile or library storage.
 */
internal object StrategyProjector {
    fun project(
        profile: VpnProfile,
        strategy: StrategyId,
        ephemeralAddress: String? = null,
        settings: AppSettings = AppSettings(),
        effectivePolicy: AdaptiveEffectivePolicy? = null,
        requireAdaptiveRecovery: Boolean = false,
    ): ProjectionResult {
        val policy = effectivePolicy ?: AdaptiveEffectivePolicy.resolve(settings)
        if (!policy.isStrategyAllowed(strategy, requireAdaptiveRecovery = requireAdaptiveRecovery)) {
            return ProjectionResult.Rejected("strategy_not_enabled:${strategy.name}")
        }
        val effectiveSettings = policy.applyTo(settings)
        val isEphemeralStrategy = strategy == StrategyId.DNS_V4 || strategy == StrategyId.DNS_V6
        if (!isEphemeralStrategy && ephemeralAddress != null) {
            return ProjectionResult.Rejected("ephemeral_address_not_enabled")
        }
        return when (strategy) {
            StrategyId.BASE -> ProjectionResult.Accepted(profile = profile, strategyId = StrategyId.BASE)
            StrategyId.TLS_RECORD_1 -> TlsFragmentProjection.applyTlsRecord(profile)
            StrategyId.TCP_WRITE_1 -> TlsFragmentProjection.applyTcpWrite(profile)
            StrategyId.TLS_FP_FIREFOX -> applyFirefoxFingerprint(profile)
            StrategyId.DNS_V4, StrategyId.DNS_V6 -> {
                if (ephemeralAddress.isNullOrBlank()) {
                    ProjectionResult.Rejected("missing_ephemeral_address")
                } else {
                    EndpointProjection.applyEphemeralAddress(profile, strategy, ephemeralAddress, effectiveSettings)
                }
            }
            StrategyId.GECKO_XRAY -> applyGeckoXray(profile, effectiveSettings)
            StrategyId.HY2_NO_PARROT -> applyHy2NoParrot(profile, effectiveSettings)
            else -> ProjectionResult.Rejected("strategy_not_enabled:${strategy.name}")
        }
    }

    private fun applyHy2NoParrot(profile: VpnProfile, settings: AppSettings): ProjectionResult {
        if (profile.protocol != ProfileProtocol.HYSTERIA2) {
            return ProjectionResult.Rejected("profile_ineligible_for_hy2_no_parrot")
        }
        val originalRoot = runCatching { JSONObject(profile.configJson) }.getOrNull()
            ?: return ProjectionResult.Rejected("invalid_json")
        if (!Hysteria2XrayConverter.isEligibleForHy2NoParrot(originalRoot)) {
            return ProjectionResult.Rejected("profile_ineligible_for_hy2_no_parrot")
        }
        if (settings.hy2ViaXray) {
            if (Hysteria2XrayConverter.toXrayOutboundConfig(
                    hy2ConfigJson = profile.configJson,
                    allowGecko = false,
                    disableChromeParrot = true,
                ).isFailure
            ) {
                return ProjectionResult.Rejected("profile_ineligible_for_hy2_no_parrot")
            }
            // Spec 6.3: for XH mode, pass typed option to converter instead of mutating native JSON.
            return ProjectionResult.Accepted(
                profile = profile,
                strategyId = StrategyId.HY2_NO_PARROT,
                disableChromeParrotInXray = true,
            )
        }
        val updatedRoot = JSONObject(profile.configJson)
        val hadQuic = updatedRoot.has("quic")
        val quicObj = if (hadQuic) {
            updatedRoot.optJSONObject("quic") ?: return ProjectionResult.Rejected("profile_ineligible_for_hy2_no_parrot")
        } else {
            JSONObject().also { updatedRoot.put("quic", it) }
        }
        quicObj.put("disableChromeParrot", true)

        val stripped = JSONObject(updatedRoot.toString())
        val strippedQuic = stripped.optJSONObject("quic")
            ?: return ProjectionResult.Rejected("structural_diff_mismatch")
        if (!strippedQuic.optBoolean("disableChromeParrot", false)) {
            return ProjectionResult.Rejected("structural_diff_mismatch")
        }
        if (hadQuic) {
            strippedQuic.remove("disableChromeParrot")
        } else {
            stripped.remove("quic")
        }
        if (!ProfileCapabilities.jsonStructurallyEquals(originalRoot, stripped)) {
            return ProjectionResult.Rejected("structural_diff_mismatch")
        }
        return ProjectionResult.Accepted(
            profile = profile.copy(configJson = updatedRoot.toString()),
            strategyId = StrategyId.HY2_NO_PARROT,
        )
    }

    private fun applyGeckoXray(profile: VpnProfile, settings: AppSettings): ProjectionResult {
        if (profile.protocol != ProfileProtocol.HYSTERIA2 || !settings.hy2ViaXray) {
            return ProjectionResult.Rejected("profile_ineligible_for_gecko_xray")
        }
        val originalRoot = runCatching { JSONObject(profile.configJson) }.getOrNull()
            ?: return ProjectionResult.Rejected("invalid_json")
        if (!Hysteria2XrayConverter.isEligibleForGeckoXray(originalRoot)) {
            return ProjectionResult.Rejected("profile_ineligible_for_gecko_xray")
        }
        // Spec 6.3: do not inject Xray fields into native Hy2 JSON; pass typed option to converter instead.
        return ProjectionResult.Accepted(
            profile = profile,
            strategyId = StrategyId.GECKO_XRAY,
            allowGeckoInXray = true,
        )
    }

    private fun applyFirefoxFingerprint(profile: VpnProfile): ProjectionResult {
        val originalRoot = runCatching { JSONObject(profile.configJson) }.getOrNull()
            ?: return ProjectionResult.Rejected("invalid_json")
        if (!TlsFragmentProjection.isRawTlsEligible(profile, originalRoot) ||
            !ProfileCapabilities.isEligibleForFirefoxFingerprint(originalRoot)
        ) {
            return ProjectionResult.Rejected("profile_ineligible_for_tls_fp_firefox")
        }

        val updatedRoot = JSONObject(profile.configJson)
        val tls = updatedRoot.getJSONArray("outbounds")
            .getJSONObject(0)
            .getJSONObject("streamSettings")
            .getJSONObject("tlsSettings")
        tls.put("fingerprint", FIREFOX_FINGERPRINT)

        val stripped = JSONObject(updatedRoot.toString())
        val strippedTls = stripped.optJSONArray("outbounds")
            ?.optJSONObject(0)
            ?.optJSONObject("streamSettings")
            ?.optJSONObject("tlsSettings")
            ?: return ProjectionResult.Rejected("structural_diff_mismatch")
        if (strippedTls.optString("fingerprint") != FIREFOX_FINGERPRINT) {
            return ProjectionResult.Rejected("structural_diff_mismatch")
        }
        strippedTls.remove("fingerprint")
        if (!ProfileCapabilities.jsonStructurallyEquals(originalRoot, stripped)) {
            return ProjectionResult.Rejected("structural_diff_mismatch")
        }
        return ProjectionResult.Accepted(
            profile = profile.copy(configJson = updatedRoot.toString()),
            strategyId = StrategyId.TLS_FP_FIREFOX,
        )
    }

    internal const val FIREFOX_FINGERPRINT = "firefox"
}
