package com.mirage.vpn.core.adaptive

import com.mirage.vpn.core.CoreValidationResult
import com.mirage.vpn.core.EnginePlan
import com.mirage.vpn.core.Hysteria2XrayConverter
import com.mirage.vpn.core.ProfileConfigException
import com.mirage.vpn.core.planEngine
import com.mirage.vpn.data.AdaptiveHmac
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.CandidateKey
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.OuterTransport
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.SocksCredentials
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.parser.XrayConfigSanitizer
import com.mirage.vpn.vpn.adaptive.AdaptiveEffectivePolicy
import org.json.JSONArray
import org.json.JSONObject

internal sealed class AdaptivePlanResult {
    data class Ready(
        val engineKind: EngineKind,
        val config: String,
        val primaryOutboundTag: String?,
        val candidateKey: CandidateKey,
        val outerTransport: OuterTransport,
        val fallbackReason: String? = null,
    ) : AdaptivePlanResult() {
        fun toEnginePlan(): EnginePlan = EnginePlan(
            config = config,
            nativeHy2 = engineKind == EngineKind.NATIVE_HY2,
            fallbackReason = fallbackReason,
        )
    }

    data class Rejected(val reason: String) : AdaptivePlanResult()
}

internal object AdaptivePlan {
    private val expectedControlDomains = listOf("full:www.gstatic.com", "full:cp.cloudflare.com")

    suspend fun build(
        profile: VpnProfile,
        settings: AppSettings,
        auth: SocksCredentials?,
        strategy: StrategyId = StrategyId.BASE,
        group: SubscriptionGroup? = null,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L,
        isolateControlTargets: Boolean = true,
        ephemeralAddress: String? = null,
        effectivePolicy: AdaptiveEffectivePolicy? = null,
        requireAdaptiveRecovery: Boolean = false,
        expectedKey: CandidateKey? = null,
        validate: suspend (String) -> CoreValidationResult,
    ): AdaptivePlanResult {
        val policy = effectivePolicy ?: AdaptiveEffectivePolicy.resolve(settings)
        if (requireAdaptiveRecovery && !policy.adaptiveRecovery) {
            return AdaptivePlanResult.Rejected("adaptive_recovery_disabled")
        }
        val effectiveSettings = policy.applyTo(settings)
        val profileFingerprint = AdaptiveHmac.profileFingerprint(profile)
        if (expectedKey != null) {
            if (expectedKey.strategyId != strategy || expectedKey.fingerprint != profileFingerprint) {
                return AdaptivePlanResult.Rejected("candidate_key_mismatch")
            }
            if (!policy.isEngineAllowedForStrategy(expectedKey.engineKind, strategy)) {
                val reason = if (expectedKey.engineKind == EngineKind.NATIVE_HY2 &&
                    strategy != StrategyId.BASE &&
                    policy.autoNativeHy2Allowed
                ) {
                    "native_non_base_disabled"
                } else {
                    "native_hy2_disabled"
                }
                return AdaptivePlanResult.Rejected(reason)
            }
        }
        val inspection = ProfileCapabilities.inspect(profile, effectiveSettings, group, nowEpochSec)
        if (!inspection.eligible) {
            return AdaptivePlanResult.Rejected(inspection.rejectionReason ?: "profile_ineligible")
        }
        if (strategy !in inspection.allowedStrategies) {
            return AdaptivePlanResult.Rejected("strategy_disallowed:${strategy.name}")
        }
        val projection = when (
            val res = StrategyProjector.project(
                profile = profile,
                strategy = strategy,
                ephemeralAddress = ephemeralAddress,
                settings = effectiveSettings,
                effectivePolicy = policy,
                requireAdaptiveRecovery = requireAdaptiveRecovery,
            )
        ) {
            is ProjectionResult.Accepted -> res
            is ProjectionResult.Rejected -> return AdaptivePlanResult.Rejected(res.reason)
        }

        if (strategy == StrategyId.GECKO_XRAY && !projection.allowGeckoInXray) {
            return AdaptivePlanResult.Rejected("gecko_xray_projection_mismatch")
        }
        if (strategy == StrategyId.HY2_NO_PARROT &&
            projection.disableChromeParrotInXray != effectiveSettings.hy2ViaXray
        ) {
            return AdaptivePlanResult.Rejected("hy2_no_parrot_projection_mismatch")
        }

        val allowNativeFallback = strategy == StrategyId.BASE
        val plan = try {
            planEngine(
                profile = projection.profile,
                settings = effectiveSettings,
                auth = auth,
                isolateControlTargets = isolateControlTargets,
                allowGeckoInXray = projection.allowGeckoInXray,
                disableChromeParrotInXray = projection.disableChromeParrotInXray,
                allowNativeFallback = allowNativeFallback,
                validate = validate,
            )
        } catch (e: ProfileConfigException) {
            return when {
                strategy == StrategyId.GECKO_XRAY ->
                    AdaptivePlanResult.Rejected("gecko_xray_fallback_rejected")
                strategy == StrategyId.HY2_NO_PARROT && effectiveSettings.hy2ViaXray ->
                    AdaptivePlanResult.Rejected("hy2_no_parrot_xh_fallback_rejected")
                else -> AdaptivePlanResult.Rejected("config_error")
            }
        }

        if (strategy == StrategyId.GECKO_XRAY && plan.nativeHy2) {
            return AdaptivePlanResult.Rejected("gecko_xray_fallback_rejected")
        }
        if (strategy == StrategyId.HY2_NO_PARROT && effectiveSettings.hy2ViaXray && plan.nativeHy2) {
            return AdaptivePlanResult.Rejected("hy2_no_parrot_xh_fallback_rejected")
        }

        val actualEngine = plan.actualEngineKind(profile.protocol)
        if (expectedKey != null && actualEngine != expectedKey.engineKind) {
            return AdaptivePlanResult.Rejected("engine_mismatch:${actualEngine.name}!=${expectedKey.engineKind.name}")
        }
        if ((requireAdaptiveRecovery || expectedKey != null) &&
            !policy.isEngineAllowedForStrategy(actualEngine, strategy)
        ) {
            val reason = if (actualEngine == EngineKind.NATIVE_HY2 &&
                strategy != StrategyId.BASE &&
                policy.autoNativeHy2Allowed
            ) {
                "native_non_base_disabled"
            } else {
                "native_hy2_disabled"
            }
            return AdaptivePlanResult.Rejected(reason)
        }

        var primaryTag: String? = null
        if (!plan.nativeHy2) {
            primaryTag = runCatching { XrayConfigSanitizer.findPrimaryOutboundTag(plan.config) }.getOrNull()
                ?: return AdaptivePlanResult.Rejected("missing_primary_outbound")
            if (!verifyXrayPostConditions(plan.config, primaryTag, isolateControlTargets, strategy)) {
                return AdaptivePlanResult.Rejected("xray_post_condition_failed")
            }
        } else if (strategy == StrategyId.HY2_NO_PARROT) {
            val nativeDisable = runCatching {
                JSONObject(plan.config).optJSONObject("quic")?.optBoolean("disableChromeParrot", false) == true
            }.getOrDefault(false)
            if (!nativeDisable) {
                return AdaptivePlanResult.Rejected("native_hy2_post_condition_failed")
            }
        }

        val key = CandidateKey(
            fingerprint = profileFingerprint,
            strategyId = strategy,
            engineKind = actualEngine,
            ephemeralAddressKey = ephemeralAddress?.let { AdaptiveHmac.macHex("eph", it) },
        )
        if (expectedKey != null && key != expectedKey) {
            return AdaptivePlanResult.Rejected("candidate_key_mismatch")
        }
        return AdaptivePlanResult.Ready(
            engineKind = actualEngine,
            config = plan.config,
            primaryOutboundTag = primaryTag,
            candidateKey = key,
            outerTransport = inspection.outerTransport,
            fallbackReason = plan.fallbackReason,
        )
    }

    private fun verifyXrayPostConditions(
        sanitizedConfig: String,
        primaryTag: String,
        isolateControlTargets: Boolean,
        strategy: StrategyId,
    ): Boolean {
        val root = runCatching { JSONObject(sanitizedConfig) }.getOrNull() ?: return false
        val outbounds = root.optJSONArray("outbounds") ?: return false
        if (outbounds.length() == 0) return false
        if (outbounds.optJSONObject(0)?.optString("tag") != primaryTag) return false
        if (!TlsFragmentProjection.verifySanitizedMaskPreserved(sanitizedConfig, strategy)) {
            return false
        }
        if (strategy == StrategyId.TLS_FP_FIREFOX) {
            val fp = outbounds.optJSONObject(0)
                ?.optJSONObject("streamSettings")
                ?.optJSONObject("tlsSettings")
                ?.optString("fingerprint")
            if (fp != StrategyProjector.FIREFOX_FINGERPRINT) return false
        }
        if (strategy == StrategyId.GECKO_XRAY) {
            val stream = outbounds.optJSONObject(0)?.optJSONObject("streamSettings") ?: return false
            val finalmask = stream.optJSONObject("finalmask") ?: return false
            val udp = finalmask.optJSONArray("udp") ?: return false
            if (udp.length() != 1) return false
            val mask = udp.optJSONObject(0) ?: return false
            if (mask.optString("type") != "salamander") return false
            val maskSettings = mask.optJSONObject("settings") ?: return false
            if (maskSettings.optString("password").isEmpty()) return false
            if (maskSettings.optString("packetSize") != Hysteria2XrayConverter.GECKO_DEFAULT_PACKET_SIZE) return false
            if (finalmask.optJSONObject("quicParams") == null) return false
        }
        if (strategy == StrategyId.HY2_NO_PARROT) {
            val quicParams = outbounds.optJSONObject(0)
                ?.optJSONObject("streamSettings")
                ?.optJSONObject("finalmask")
                ?.optJSONObject("quicParams")
                ?: return false
            if (!quicParams.optBoolean("disableChromeParrot", false)) return false
        }

        val rules = root.optJSONObject("routing")?.optJSONArray("rules") ?: return false
        if (rules.length() == 0) return false

        if (isolateControlTargets) {
            val first = rules.optJSONObject(0) ?: return false
            if (first.optString("type") != "field") return false
            if (first.optString("network") != "tcp") return false
            if (first.optString("port") != "443") return false
            if (first.optString("outboundTag") != primaryTag) return false
            if (first.optJSONArray("inboundTag")?.toStringList() != listOf("socks-in")) return false
            if (first.optJSONArray("domain")?.toStringList() != expectedControlDomains) return false
        }

        val dnsRuleIndex = if (isolateControlTargets) 1 else 0
        val dnsRule = rules.optJSONObject(dnsRuleIndex) ?: return false
        return dnsRule.optString("outboundTag") == "dns-out" &&
            dnsRule.optInt("port", -1) == 53 &&
            dnsRule.optJSONArray("inboundTag")?.toStringList() == listOf("socks-in")
    }

    private fun JSONArray.toStringList(): List<String> =
        (0 until length()).map { optString(it) }
}
