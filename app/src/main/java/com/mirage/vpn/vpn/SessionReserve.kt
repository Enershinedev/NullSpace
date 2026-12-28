package com.mirage.vpn.vpn

import com.mirage.vpn.data.VpnProfile

/**
 * Ordered once for an automatic start. No configurations, sockets or scan jobs
 * survive planning. A later incident must still pass live library and route checks.
 */
internal class SessionReserve private constructor(
    private val root: String,
    private val rootDigest: String,
    private val group: String,
    private val entries: Map<String, String>,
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
    ): VpnProfile? {
        if (tried.size >= 3 || context.networkType == null) return null
        val current = profiles.singleOrNull { it.id == active } ?: return null
        val hy2 = context.hy2ViaXray ?: return null
        val expected = if (active == root) rootDigest else entries[active] ?: return null
        if (current.subscriptionId != group || current.connectionConfigDigest(hy2) != expected) return null
        // Never bounce back to a previously failed slot, even after Outage.recovered().
        val remaining = entries.keys.drop(entries.keys.indexOf(active) + 1)
        return remaining.filterNot { it in tried }.firstNotNullOfOrNull { id ->
            val p = profiles.singleOrNull { it.id == id } ?: return@firstNotNullOfOrNull null
            p.takeIf { accepts(it, context) }
        }
    }

    companion object {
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
            val ordered = FailoverSelector.orderedForFailover(candidates, pingContext = context, qualityScorer = quality)
            val entries = ordered.asSequence().distinctBy { it.id }
                .distinctBy { it.address.lowercase() to it.port }
                .take(3).associate { it.id to it.connectionConfigDigest(context.hy2ViaXray ?: true) }
            return SessionReserve(active.id, active.connectionConfigDigest(context.hy2ViaXray ?: true), group, entries)
        }
    }
}
