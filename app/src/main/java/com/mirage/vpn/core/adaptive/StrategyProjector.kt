package com.mirage.vpn.core.adaptive

import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.vpn.adaptive.AdaptiveRuntimeFeatures

internal sealed class ProjectionResult {
    data class Accepted(
        val profile: VpnProfile,
        val strategyId: StrategyId,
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
    ): ProjectionResult {
        if (!AdaptiveRuntimeFeatures.isStrategyEnabled(strategy)) {
            return ProjectionResult.Rejected("strategy_not_enabled:${strategy.name}")
        }
        if (ephemeralAddress != null) {
            return ProjectionResult.Rejected("ephemeral_address_not_enabled")
        }
        return when (strategy) {
            StrategyId.BASE -> ProjectionResult.Accepted(profile = profile, strategyId = StrategyId.BASE)
            StrategyId.TLS_RECORD_1 -> TlsFragmentProjection.applyTlsRecord(profile)
            StrategyId.TCP_WRITE_1 -> TlsFragmentProjection.applyTcpWrite(profile)
            else -> ProjectionResult.Rejected("strategy_not_enabled:${strategy.name}")
        }
    }
}
