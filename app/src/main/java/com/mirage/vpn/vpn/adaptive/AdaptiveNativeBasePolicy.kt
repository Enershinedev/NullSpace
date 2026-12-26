package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.core.CoreValidationResult
import com.mirage.vpn.core.adaptive.AdaptivePlan
import com.mirage.vpn.core.adaptive.AdaptivePlanResult
import com.mirage.vpn.data.AdaptiveHmac
import com.mirage.vpn.data.AdaptiveOutcome
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.CandidateKey
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.vpn.StartOrigin

/**
 * Policy governing unverified primary native Hy2 fallback in `CoreVpnService.connectLocked` (B-11).
 *
 * - Adaptive switches (`ADAPTIVE_SWITCH` / non-null `adaptiveAdmission`): NEVER allow unverified
 *   primary fallback; any native Hy2 switch must have passed a separate verified native probe.
 * - Internal recovery inside an active adaptive session whose current engine is NOT `NATIVE_HY2`:
 *   NEVER silently downgrade to unverified native Hy2.
 * - Manual starts (`USER_MANUAL`, `USER_AUTO_SELECT`) and legacy OFF mode (`!isSessionAdaptive`):
 *   preserve existing manual Hy2 behavior and fallback.
 */
internal object PrimaryNativeFallbackPolicy {
    fun allowUnverifiedPrimaryFallback(
        isAdaptiveAdmission: Boolean,
        origin: StartOrigin,
        isSessionAdaptive: Boolean,
        activeSessionEngine: EngineKind?,
    ): Boolean {
        if (isAdaptiveAdmission) return false
        if (origin == StartOrigin.ADAPTIVE_SWITCH) return false
        if (origin == StartOrigin.INTERNAL_RECOVERY &&
            isSessionAdaptive &&
            activeSessionEngine != EngineKind.NATIVE_HY2
        ) {
            return false
        }
        return true
    }
}

internal sealed class NativeTrialPlanResult {
    data class Ready(
        val rawConfigJson: String,
        val candidateKey: CandidateKey,
    ) : NativeTrialPlanResult()

    data class Rejected(
        val outcome: AdaptiveOutcome,
        val reason: String,
    ) : NativeTrialPlanResult()
}

/**
 * Shared native Hy2 trial plan preparation for `:vpn` (`CoreVpnService` / `CandidateProbePool`).
 *
 * Uses the unified [AdaptivePlan.build] builder without invoking `:vpn`'s live active Xray instance:
 * - Native-only Hy2 profiles (`hy2ViaXray=false`, Gecko, ECH, converter-rejected) resolve directly
 *   to `NATIVE_HY2` without calling `validate`.
 * - `NEEDS_NATIVE` BASE Hy2 profiles resolve to `NATIVE_HY2` ONLY when their fingerprint was
 *   previously recorded after confirmed Xray cleanup (`verifiedNeedsNativeFingerprints`).
 * - Any unverified `hy2ViaXray=true` profile whose converter succeeds is rejected (`engine_mismatch`).
 */
internal object AdaptiveNativeTrialPlanHelper {
    suspend fun prepareNativeTrial(
        candidate: PlannedCandidate,
        profile: VpnProfile,
        group: SubscriptionGroup?,
        settings: AppSettings,
        effectivePolicy: AdaptiveEffectivePolicy,
        verifiedNeedsNativeFingerprints: Set<String>,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L,
    ): NativeTrialPlanResult {
        if (candidate.key.engineKind != EngineKind.NATIVE_HY2) {
            return NativeTrialPlanResult.Rejected(AdaptiveOutcome.REJECTED, "not_native_candidate")
        }
        if (!effectivePolicy.adaptiveRecovery || !effectivePolicy.autoNativeHy2Allowed) {
            return NativeTrialPlanResult.Rejected(AdaptiveOutcome.REJECTED, "native_hy2_disabled")
        }
        if (!effectivePolicy.isEngineAllowedForStrategy(candidate.key.engineKind, candidate.key.strategyId)) {
            return NativeTrialPlanResult.Rejected(AdaptiveOutcome.REJECTED, "native_non_base_disabled")
        }
        if (profile.protocol != ProfileProtocol.HYSTERIA2) {
            return NativeTrialPlanResult.Rejected(AdaptiveOutcome.REJECTED, "non_hy2_profile")
        }
        val fingerprint = AdaptiveHmac.profileFingerprint(profile)
        if (fingerprint != candidate.key.fingerprint) {
            return NativeTrialPlanResult.Rejected(AdaptiveOutcome.STALE, "fingerprint_mismatch")
        }
        val effectiveSettings = effectivePolicy.applyTo(settings)
        val built = AdaptivePlan.build(
            profile = profile,
            settings = effectiveSettings,
            auth = null,
            strategy = candidate.key.strategyId,
            group = group,
            nowEpochSec = nowEpochSec,
            isolateControlTargets = true,
            effectivePolicy = effectivePolicy,
            requireAdaptiveRecovery = true,
            expectedKey = candidate.key,
            validate = {
                if (candidate.key.strategyId == StrategyId.BASE &&
                    fingerprint in verifiedNeedsNativeFingerprints
                ) {
                    CoreValidationResult(ok = false, message = "verified_needs_native")
                } else {
                    CoreValidationResult(ok = true, message = "xray_not_rejected")
                }
            },
        )
        return when (built) {
            is AdaptivePlanResult.Rejected ->
                NativeTrialPlanResult.Rejected(AdaptiveOutcome.REJECTED, built.reason)
            is AdaptivePlanResult.Ready -> {
                if (built.engineKind != EngineKind.NATIVE_HY2 || built.candidateKey != candidate.key) {
                    NativeTrialPlanResult.Rejected(AdaptiveOutcome.REJECTED, "engine_or_key_mismatch")
                } else {
                    NativeTrialPlanResult.Ready(built.config, built.candidateKey)
                }
            }
        }
    }
}
