package com.mirage.vpn.data

import java.util.Locale

object ProfileSorter {

    fun sort(profiles: List<VpnProfile>, mode: ServerSortMode): List<VpnProfile> {
        if (profiles.size <= 1) return profiles
        if (mode == ServerSortMode.NAME_ASC) {
            // Precompute lowercase keys once O(N) instead of O(N log N) inside comparator (PERF-04).
            val keyed = Array(profiles.size) { i ->
                val p = profiles[i]
                NameSortEntry(p, p.name.lowercase(Locale.ROOT))
            }
            keyed.sortWith { a, b ->
                val fav = b.profile.isFavorite.compareTo(a.profile.isFavorite)
                if (fav != 0) return@sortWith fav
                val nameCmp = a.lowerName.compareTo(b.lowerName)
                if (nameCmp != 0) return@sortWith nameCmp
                a.profile.originalOrder.compareTo(b.profile.originalOrder)
            }
            return List(keyed.size) { keyed[it].profile }
        }
        val order: Comparator<VpnProfile> = when (mode) {
            ServerSortMode.DEFAULT -> Comparator { a, b ->
                a.originalOrder.compareTo(b.originalOrder)
            }

            ServerSortMode.PING_ASC -> Comparator { a, b ->
                val ba = availabilityBucket(a)
                val bb = availabilityBucket(b)
                if (ba != bb) return@Comparator ba.compareTo(bb)
                if (ba == 0) {
                    val latCmp = (a.latencyMs ?: Long.MAX_VALUE).compareTo(b.latencyMs ?: Long.MAX_VALUE)
                    if (latCmp != 0) return@Comparator latCmp
                }
                a.originalOrder.compareTo(b.originalOrder)
            }

            ServerSortMode.AVAILABLE_FIRST -> Comparator { a, b ->
                val ba = availabilityBucket(a)
                val bb = availabilityBucket(b)
                if (ba != bb) return@Comparator ba.compareTo(bb)
                a.originalOrder.compareTo(b.originalOrder)
            }

            ServerSortMode.NAME_ASC -> error("handled above")
        }
        // Called per subscription, including filtered results. Keep the chosen order in each tier.
        return profiles.sortedWith { a, b ->
            val fav = b.isFavorite.compareTo(a.isFavorite)
            if (fav != 0) fav else order.compare(a, b)
        }
    }

    private class NameSortEntry(val profile: VpnProfile, val lowerName: String)

    private fun availabilityBucket(profile: VpnProfile): Int = when {
        profile.pingStatus == PingStatus.REACHABLE && profile.latencyMs != null -> 0
        profile.pingStatus == PingStatus.UNTESTED -> 1
        profile.pingStatus == PingStatus.CONFIG_ERROR -> 3
        else -> 2
    }
}
