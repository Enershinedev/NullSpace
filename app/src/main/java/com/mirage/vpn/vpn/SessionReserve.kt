package com.mirage.vpn.vpn

import com.mirage.vpn.data.VpnProfile

/**
 * Owned by the tunnel mutex. No configurations, sockets or scan jobs survive
 * planning. A network change also admits fresh measurements predating the plan.
 */
internal class SessionReserve private constructor(
    val selectionScope: SelectionScope,
    private val root: String,
    private val rootDigest: String,
    private val group: String,
    private var entries: Map<String, String>,
    private var plannedAtMs: Long,
    private var plannedNetwork: com.mirage.vpn.data.PingNetworkType?,
    private val knownEndpoints: MutableMap<String, Pair<String, Int>>,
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
        // Preserve the planned address even if the same ID moves to another host.
        profiles.forEach { if (it.id in tried) knownEndpoints.putIfAbsent(it.id, it.endpoint()) }
        // Never bounce back to a previously failed slot, even after Outage.recovered().
        val consumed = entries.keys.indexOf(active) + 1
        val past = entries.keys.take(consumed).toSet()
        val used = past + root + tried
        val usedEndpoints = HashSet<Pair<String, Int>>().apply {
            used.forEach { id -> knownEndpoints[id]?.let(::add) }
            profiles.forEach { if (it.id in used) add(it.endpoint()) }
        }
        fun available(): VpnProfile? = entries.keys.drop(consumed).filterNot { it in tried }.firstNotNullOfOrNull { id ->
            val p = profiles.singleOrNull { it.id == id } ?: return@firstNotNullOfOrNull null
            p.takeIf { accepts(it, context) && it.endpoint() !in usedEndpoints }
        }
        val networkSwitched = context.networkType != plannedNetwork
        if (!networkSwitched) available()?.let { return it }
        if (consumed == LIMIT || (!networkSwitched && context.nowMs <= plannedAtMs)) return null

        // The user may have rechecked the subscription while the tunnel was up,
        // or switched to another network that already had fresh measurements.
        // Never start a scan here or reuse a failed endpoint under a different id.
        val fresh = profiles.filter {
            it.id !in used && it.subscriptionId == group && it.endpoint() !in usedEndpoints &&
                (networkSwitched || (it.pingMeasurement?.measuredAtMs ?: 0L) > plannedAtMs) &&
                FailoverSelector.isFreshOnRoute(it, context)
        }
        if (fresh.isEmpty()) return null
        val added = slots(fresh, context, quality(), LIMIT - consumed)
        fresh.forEach { if (it.id in added) knownEndpoints[it.id] = it.endpoint() }
        entries = entries.filterKeys { it in past } + added
        plannedAtMs = context.nowMs
        plannedNetwork = context.networkType
        return available()
    }

    companion object {
        private const val LIMIT = 3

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
            selectionScope: SelectionScope = SelectionScope(),
        ): SessionReserve {
            val group = active.subscriptionId
            val activeEndpoint = active.endpoint()
            val candidates = profiles.filter {
                it.subscriptionId == group && it.id != active.id &&
                    it.endpoint() != activeEndpoint &&
                    FailoverSelector.isFreshOnRoute(it, context)
            }
            val plannedEntries = slots(candidates, context, quality, LIMIT)
            val endpoints = LinkedHashMap<String, Pair<String, Int>>().apply {
                put(active.id, activeEndpoint)
                candidates.forEach { if (it.id in plannedEntries) put(it.id, it.endpoint()) }
            }
            return SessionReserve(
                selectionScope = selectionScope,
                root = active.id,
                rootDigest = active.connectionConfigDigest(context.hy2ViaXray ?: true),
                group = group,
                entries = plannedEntries,
                plannedAtMs = context.nowMs,
                plannedNetwork = context.networkType,
                knownEndpoints = endpoints,
            )
        }
    }
}
