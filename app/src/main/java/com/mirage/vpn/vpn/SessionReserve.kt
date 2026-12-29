package com.mirage.vpn.vpn

import com.mirage.vpn.data.VpnProfile

/**
 * Owned by the tunnel mutex. No configurations, sockets or scan jobs survive
 * planning. Refill unused slots only from measurements newer than the plan.
 */
internal class SessionReserve private constructor(
    private val root: String,
    private val rootDigest: String,
    private val group: String,
    private var entries: Map<String, String>,
    private var plannedAtMs: Long,
) {
    fun accepts(profile: VpnProfile, context: FailoverPingContext): Boolean {
        val hy2 = context.hy2ViaXray ?: return false
        return profile.subscriptionId == group && FailoverSelector.isFreshOnRoute(profile, context) &&
            entries[profile.id] == profile.connectionConfigDigest(hy2)
    }

    fun next(
        profiles: List<VpnProfile>,
        active: String,
        tried: Set<String>,
        context: FailoverPingContext,
        quality: () -> ServerQualityScorer? = { null },
    ): VpnProfile? {
        if (tried.size >= 3 || context.networkType == null) return null
        val current = profiles.singleOrNull { it.id == active } ?: return null
        val hy2 = context.hy2ViaXray ?: return null
        val expected = if (active == root) rootDigest else entries[active] ?: return null
        if (current.subscriptionId != group || current.connectionConfigDigest(hy2) != expected) return null
        // Never bounce back to a previously failed slot, even after Outage.recovered().
        val consumed = entries.keys.indexOf(active) + 1
        fun available(): VpnProfile? = entries.keys.drop(consumed).filterNot { it in tried }.firstNotNullOfOrNull { id ->
            val p = profiles.singleOrNull { it.id == id } ?: return@firstNotNullOfOrNull null
            p.takeIf { accepts(it, context) }
        }
        available()?.let { return it }
        if (consumed == LIMIT || context.nowMs <= plannedAtMs) return null

        // The user may have rechecked the subscription while the tunnel was up.
        // Never start a scan here or reuse a failed endpoint under a different id.
        val past = entries.keys.take(consumed).toSet()
        val used = past + root + tried
        val endpoints = profiles.filter { it.id in used }.mapTo(mutableSetOf()) { it.endpoint() }
        val fresh = profiles.filter {
            it.id !in used && it.subscriptionId == group && it.endpoint() !in endpoints &&
                (it.pingMeasurement?.measuredAtMs ?: 0L) > plannedAtMs &&
                FailoverSelector.isFreshOnRoute(it, context)
        }
        if (fresh.isEmpty()) return null
        entries = entries.filterKeys { it in past } + slots(fresh, context, quality(), LIMIT - consumed)
        plannedAtMs = context.nowMs
        return available()
    }

    companion object {
        private const val LIMIT = 3
        private fun VpnProfile.endpoint() = address.lowercase() to port

        private fun slots(
            candidates: List<VpnProfile>, context: FailoverPingContext, quality: ServerQualityScorer?, limit: Int,
        ) = FailoverSelector.orderedForFailover(candidates, pingContext = context, qualityScorer = quality)
            .asSequence().distinctBy { it.id }.distinctBy { it.endpoint() }
            .take(limit).associate { it.id to it.connectionConfigDigest(context.hy2ViaXray ?: true) }

        fun plan(
            profiles: List<VpnProfile>,
            active: VpnProfile,
            context: FailoverPingContext,
            quality: ServerQualityScorer?,
        ): SessionReserve {
            val group = active.subscriptionId
            val candidates = profiles.filter {
                it.subscriptionId == group && it.id != active.id &&
                    !(it.address.equals(active.address, ignoreCase = true) && it.port == active.port) &&
                    FailoverSelector.isFreshOnRoute(it, context)
            }
            return SessionReserve(active.id, active.connectionConfigDigest(context.hy2ViaXray ?: true),
                group, slots(candidates, context, quality, LIMIT), context.nowMs)
        }
    }
}
