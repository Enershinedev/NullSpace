package com.mirage.vpn.data

import java.util.Locale

object ProfileSorter {

    fun sort(profiles: List<VpnProfile>, mode: ServerSortMode): List<VpnProfile> {
        val order = when (mode) {
            ServerSortMode.DEFAULT -> compareBy<VpnProfile> { it.originalOrder }

            ServerSortMode.PING_ASC -> compareBy<VpnProfile>(
                { availabilityBucket(it) },
                { if (availabilityBucket(it) == 0) it.latencyMs ?: Long.MAX_VALUE else 0L },
                { it.originalOrder },
            )

            ServerSortMode.AVAILABLE_FIRST -> compareBy<VpnProfile>(
                { availabilityBucket(it) },
                { it.originalOrder },
            )

            ServerSortMode.NAME_ASC -> compareBy<VpnProfile>(
                { it.name.lowercase(Locale.ROOT) },
                { it.originalOrder },
            )
        }
        // Called per subscription, including filtered results. Keep the chosen order in each tier.
        return profiles.sortedWith(compareByDescending<VpnProfile> { it.isFavorite }.then(order))
    }

    private fun availabilityBucket(profile: VpnProfile): Int = when {
        profile.pingStatus == PingStatus.REACHABLE && profile.latencyMs != null -> 0
        profile.pingStatus == PingStatus.UNTESTED -> 1
        profile.pingStatus == PingStatus.CONFIG_ERROR -> 3
        else -> 2
    }
}
