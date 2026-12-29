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

internal fun VpnProfile.endpoint() = address.trim().removeSuffix(".").lowercase() to port

object FailoverSelector {
    internal const val PING_FRESH_MS = 30L * 60L * 1000L

    // An explicit choice of group is also the boundary for automatic selection.
    internal fun inSelectedGroup(profiles: List<VpnProfile>, selectedId: String?): List<VpnProfile> {
        if (selectedId == null) return profiles
        val group = profiles.firstOrNull { it.id == selectedId }?.subscriptionId ?: return emptyList()
        return profiles.filter { it.subscriptionId == group }
    }

    internal fun isFreshOnRoute(profile: VpnProfile, context: FailoverPingContext): Boolean =
        context.routeStability != PingRouteStability.ROUTE_CHANGED &&
            rank(profile, context) == Rank.CURRENT_NETWORK &&
            (profile.protocol != ProfileProtocol.HYSTERIA2 ||
                (context.hy2ViaXray != null && profile.pingMeasurement?.hy2ViaXray == context.hy2ViaXray))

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
        val fastest = eligible.minBy { it.latencyMs!! }
        if (qualityScorer == null || context.networkType == null || eligible.size == 1) return fastest
        val scores = eligible.associate { it.id to qualityScorer.selectionScore(it, context) }
        val best = eligible.maxBy { scores.getValue(it.id) }
        return if (qualityScorer.shouldSwitchCandidate(scores[fastest.id], scores[best.id])) best else fastest
    }

    internal fun orderedForFailover(
        profiles: List<VpnProfile>,
        excludeIds: Set<String> = emptySet(),
        pingContext: FailoverPingContext = FailoverPingContext(),
        qualityScorer: ServerQualityScorer? = null,
    ): List<VpnProfile> {
        val eligible = ArrayList<Pair<IndexedValue<VpnProfile>, Rank>>(profiles.size)
        for (index in profiles.indices) {
            val profile = profiles[index]
            if (profile.id in excludeIds) continue
            val r = rank(profile, pingContext) ?: continue
            eligible.add(IndexedValue(index, profile) to r)
        }
        if (eligible.isEmpty()) return emptyList()
        val scores = if (qualityScorer != null && pingContext.networkType != null) {
            eligible.associate { it.first.value.id to qualityScorer.selectionScore(it.first.value, pingContext) }
        } else emptyMap()
        return eligible
            .sortedWith(
                compareBy<Pair<IndexedValue<VpnProfile>, Rank>> { it.second }
                    .thenByDescending { scores[it.first.value.id] }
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

    internal fun pickDistinctBackup(
        profiles: List<VpnProfile>,
        excluded: Set<String>,
        context: FailoverPingContext,
        quality: ServerQualityScorer?,
    ): VpnProfile? {
        if (context.routeStability == PingRouteStability.ROUTE_CHANGED) return null
        val endpoints = profiles.asSequence().filter { it.id in excluded }.mapTo(HashSet()) { it.endpoint() }
        val candidates = profiles.filterNot { it.id in excluded || it.endpoint() in endpoints }
        return pickNextFailoverCandidate(candidates, emptySet(), context, quality)
    }

    internal fun pickNextFailoverCandidate(
        profiles: List<VpnProfile>,
        excludeIds: Set<String>,
        pingContext: FailoverPingContext = FailoverPingContext(),
        qualityScorer: ServerQualityScorer? = null,
    ): VpnProfile? {
        // Single-pass O(N) minimum matching orderedForFailover's exact comparator (PERF-06).
        val scorer = if (pingContext.networkType != null) qualityScorer else null
        var bestProfile: VpnProfile? = null
        var bestRank: Rank? = null
        var bestScore: Double? = null
        var bestMetric = Long.MAX_VALUE
        var bestIndex = Int.MAX_VALUE

        for (index in profiles.indices) {
            val profile = profiles[index]
            if (profile.id in excludeIds) continue
            val r = rank(profile, pingContext) ?: continue
            val score = scorer?.selectionScore(profile, pingContext)
            val metric = if (r == Rank.UNTESTED || r == Rank.INCONCLUSIVE) {
                if (profile.isFavorite) 0L else 1L
            } else {
                profile.latencyMs ?: Long.MAX_VALUE
            }
            val better = if (bestProfile == null) {
                true
            } else {
                compareFailoverKey(
                    r, score, metric, index, profile.id,
                    bestRank!!, bestScore, bestMetric, bestIndex, bestProfile.id,
                ) < 0
            }
            if (better) {
                bestProfile = profile
                bestRank = r
                bestScore = score
                bestMetric = metric
                bestIndex = index
            }
        }
        return bestProfile
    }

    private fun compareFailoverKey(
        r1: Rank, s1: Double?, m1: Long, i1: Int, id1: String,
        r2: Rank, s2: Double?, m2: Long, i2: Int, id2: String,
    ): Int {
        val rankCmp = r1.compareTo(r2)
        if (rankCmp != 0) return rankCmp
        // Higher score wins (compareValues(s2, s1) matches thenByDescending).
        val scoreCmp = compareValues(s2, s1)
        if (scoreCmp != 0) return scoreCmp
        val metricCmp = m1.compareTo(m2)
        if (metricCmp != 0) return metricCmp
        val idxCmp = i1.compareTo(i2)
        if (idxCmp != 0) return idxCmp
        return id1.compareTo(id2)
    }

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
