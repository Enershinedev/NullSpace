package com.mirage.vpn.vpn

import com.mirage.vpn.core.PingRouteStability
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.PingStatus
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.VpnProfile

internal data class FailoverPingContext(
    val networkType: PingNetworkType? = null,
    val hy2ViaXray: Boolean? = null,
    val nowMs: Long = System.currentTimeMillis(),
    val routeStability: PingRouteStability? = null,
)

object FailoverSelector {
    internal const val PING_FRESH_MS = 30L * 60L * 1000L

    internal fun pickFastestReachable(
        profiles: List<VpnProfile>,
        context: FailoverPingContext,
        fromCurrentRun: Boolean = false,
        excludeIds: Set<String> = emptySet(),
        qualityScorer: ServerQualityScorer? = null,
    ): VpnProfile? {
        if (context.routeStability == PingRouteStability.ROUTE_CHANGED) return null
        val eligible = profiles
            .asSequence()
            .filter { it.id !in excludeIds }
            .filter { profile ->
                val rank = rank(profile, context)
                val compatible = profile.protocol != ProfileProtocol.HYSTERIA2 ||
                    (context.hy2ViaXray != null && profile.pingMeasurement?.hy2ViaXray == context.hy2ViaXray)
                compatible && (rank == Rank.CURRENT_NETWORK ||
                    (fromCurrentRun && context.networkType == null && rank == Rank.UNKNOWN_NETWORK))
            }
            .toList()
        if (eligible.isEmpty()) return null
        val hy2 = context.hy2ViaXray ?: true
        if (qualityScorer != null && context.networkType != null) {
            return eligible.minWithOrNull(
                compareByDescending<VpnProfile> {
                    qualityScorer.scoreFor(it, hy2, context.networkType, nowMs = context.nowMs) ?: Double.NEGATIVE_INFINITY
                }.thenBy { it.latencyMs!! },
            )
        }
        return eligible.minByOrNull { it.latencyMs!! }
    }

    internal fun orderedForFailover(
        profiles: List<VpnProfile>,
        excludeIds: Set<String> = emptySet(),
        pingContext: FailoverPingContext = FailoverPingContext(),
        qualityScorer: ServerQualityScorer? = null,
    ): List<VpnProfile> {
        val hy2 = pingContext.hy2ViaXray ?: true
        return profiles
            .withIndex()
            .filter { it.value.id !in excludeIds }
            .mapNotNull { indexed -> rank(indexed.value, pingContext)?.let { indexed to it } }
            .sortedWith(
                compareBy<Pair<IndexedValue<VpnProfile>, Rank>> { it.second }
                    .thenByDescending {
                        if (qualityScorer != null && pingContext.networkType != null) {
                            qualityScorer.scoreFor(it.first.value, hy2, pingContext.networkType, nowMs = pingContext.nowMs)
                                ?: Double.NEGATIVE_INFINITY
                        } else {
                            Double.NEGATIVE_INFINITY
                        }
                    }
                    .thenBy {
                        if (it.second == Rank.UNTESTED || it.second == Rank.INCONCLUSIVE) {
                            if (it.first.value.isFavorite) 0L else 1L
                        } else {
                            it.first.value.latencyMs ?: Long.MAX_VALUE
                        }
                    }
                    .thenBy { it.first.index }
                    .thenBy { it.first.value.id },
            )
            .map { it.first.value }
    }

    internal fun pickNextFailoverCandidate(
        profiles: List<VpnProfile>,
        excludeIds: Set<String>,
        pingContext: FailoverPingContext = FailoverPingContext(),
        qualityScorer: ServerQualityScorer? = null,
    ): VpnProfile? = orderedForFailover(profiles, excludeIds, pingContext, qualityScorer).firstOrNull()

    private enum class Rank { CURRENT_NETWORK, OTHER_NETWORK, UNKNOWN_NETWORK, OLD_SUCCESS, UNTESTED, INCONCLUSIVE }

    private fun rank(profile: VpnProfile, context: FailoverPingContext): Rank? {
        if (profile.pingStatus == PingStatus.CONFIG_ERROR) return null
        val measurement = profile.pingMeasurement
        if (profile.protocol == ProfileProtocol.HYSTERIA2 && context.hy2ViaXray != null &&
            measurement?.hy2ViaXray != null && measurement.hy2ViaXray != context.hy2ViaXray
        ) return Rank.UNTESTED
        val invalidTimestamp = measurement != null &&
            (measurement.measuredAtMs <= 0L || measurement.measuredAtMs > context.nowMs)
        val fresh = measurement != null && !invalidTimestamp &&
            context.nowMs - measurement.measuredAtMs < PING_FRESH_MS
        val measuredNetwork = measurement?.networkType
        return when (profile.pingStatus) {
            PingStatus.UNTESTED -> Rank.UNTESTED
            PingStatus.REACHABLE -> when {
                profile.latencyMs == null || profile.latencyMs < 0 -> Rank.UNTESTED
                invalidTimestamp -> Rank.UNTESTED
                !fresh -> Rank.OLD_SUCCESS
                measuredNetwork == null -> Rank.UNKNOWN_NETWORK
                measuredNetwork == context.networkType -> Rank.CURRENT_NETWORK
                else -> Rank.OTHER_NETWORK
            }
            PingStatus.INCONCLUSIVE -> if (fresh && measuredNetwork != null && measuredNetwork == context.networkType) {
                Rank.INCONCLUSIVE
            } else {
                Rank.UNTESTED
            }
            PingStatus.CONFIG_ERROR -> null
        }
    }
}

/** Count only eligible consecutive rounds on the same network and link. */
internal class ProbeFailures {
    private var failedRevision: Long? = null
    fun reset() { failedRevision = null }

    fun record(startRevision: Long, revision: Long, success: Boolean, eligible: Boolean): Int {
        if (success || !eligible || startRevision != revision) {
            reset()
            return 0
        }
        val count = if (failedRevision == revision) 2 else 1
        failedRevision = revision
        return count
    }
}
