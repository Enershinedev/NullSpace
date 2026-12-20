package com.mirage.vpn.data

import java.util.Locale

object ProfileSorter {

    fun sort(profiles: List<VpnProfile>, mode: ServerSortMode): List<VpnProfile> {
        return when (mode) {
            ServerSortMode.DEFAULT -> profiles.sortedBy { it.originalOrder }

            ServerSortMode.PING_ASC -> profiles.sortedWith(
                compareBy<VpnProfile>(
                    { availabilityBucket(it) },
                    { if (availabilityBucket(it) == 0) it.latencyMs ?: Long.MAX_VALUE else 0L },
                    { it.originalOrder },
                ),
            )

            ServerSortMode.AVAILABLE_FIRST -> profiles.sortedWith(
                compareBy<VpnProfile>(
                    { availabilityBucket(it) },
                    { it.originalOrder },
                ),
            )

            ServerSortMode.NAME_ASC -> profiles.sortedWith(
                compareBy<VpnProfile>(
                    { it.name.lowercase(Locale.ROOT) },
                    { it.originalOrder },
                ),
            )
        }
    }

    private fun availabilityBucket(profile: VpnProfile): Int = when {
        profile.pingStatus == PingStatus.REACHABLE && profile.latencyMs != null -> 0
        profile.pingStatus == PingStatus.UNTESTED -> 1
        profile.pingStatus == PingStatus.CONFIG_ERROR -> 3
        else -> 2
    }
}
