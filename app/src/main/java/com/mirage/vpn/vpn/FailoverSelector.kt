package com.mirage.vpn.vpn

import com.mirage.vpn.data.PingStatus
import com.mirage.vpn.data.VpnProfile

object FailoverSelector {

    fun pickFastestReachable(
        profiles: List<VpnProfile>,
        excludeIds: Set<String> = emptySet(),
    ): VpnProfile? = profiles
        .asSequence()
        .filter { it.id !in excludeIds }
        .filter { it.pingStatus == PingStatus.REACHABLE && it.latencyMs != null && it.latencyMs >= 0L }
        .minByOrNull { it.latencyMs!! }

    fun pickNextFailoverCandidate(
        profiles: List<VpnProfile>,
        excludeIds: Set<String>,
    ): VpnProfile? {
        val candidates = profiles.filter { it.id !in excludeIds }
        if (candidates.isEmpty()) return null

        pickFastestReachable(candidates)?.let { return it }

        val favUntested = candidates.firstOrNull { it.isFavorite && it.pingStatus == PingStatus.UNTESTED }
        if (favUntested != null) return favUntested

        return candidates.firstOrNull { it.pingStatus == PingStatus.UNTESTED }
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
