package com.mirage.vpn.core

import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.PingStatus
import com.mirage.vpn.data.VpnProfile

/**
 * Упорядочивает профили перед массовой проверкой:
 *  1. Избранные (сначала ранее доступные/быстрые на текущей сети).
 *  2. Исторически стабильные / ранее доступные на текущей сети.
 *  3. Ранее доступные (другая сеть или устаревший замер).
 *  4. Непроверенные.
 *  5. Неопределённые / ранее неответившие.
 *  6. Ошибки конфигурации (пропускаются без сетевого слота в конце или сразу возвращают ошибку).
 */
internal object PingOrderPlanner {

    fun prioritize(
        profiles: List<VpnProfile>,
        currentNetwork: PingNetworkType? = null,
        nowMs: Long = System.currentTimeMillis(),
        freshWindowMs: Long = 30L * 60L * 1000L,
        qualityScoreOf: ((VpnProfile) -> Double?)? = null,
    ): List<VpnProfile> {
        if (profiles.size <= 1) return profiles
        val scores = qualityScoreOf?.let { profiles.map(it) }
        return profiles
            .withIndex()
            .sortedWith(
                compareBy<IndexedValue<VpnProfile>> { tierOf(it.value, currentNetwork, nowMs, freshWindowMs) }
                    .thenByDescending { scores?.get(it.index) ?: Double.NEGATIVE_INFINITY }
                    .thenBy { latencySortKey(it.value) }
                    .thenBy { it.index },
            )
            .map { it.value }
    }

    private fun tierOf(
        profile: VpnProfile,
        currentNetwork: PingNetworkType?,
        nowMs: Long,
        freshWindowMs: Long,
    ): Int {
        if (profile.pingStatus == PingStatus.CONFIG_ERROR) return 7
        val measurement = profile.pingMeasurement
        val fresh = measurement != null &&
            measurement.measuredAtMs in 1..nowMs &&
            nowMs - measurement.measuredAtMs < freshWindowMs
        val sameNetwork = currentNetwork != null && measurement?.networkType == currentNetwork
        val reachable = profile.pingStatus == PingStatus.REACHABLE && profile.latencyMs != null && profile.latencyMs >= 0L
        return when {
            profile.isFavorite && reachable && fresh && sameNetwork -> 0
            profile.isFavorite && reachable -> 1
            profile.isFavorite -> 2
            reachable && fresh && sameNetwork -> 3
            reachable -> 4
            profile.pingStatus == PingStatus.UNTESTED -> 5
            else -> 6
        }
    }

    private fun latencySortKey(profile: VpnProfile): Long =
        if (profile.pingStatus == PingStatus.REACHABLE) profile.latencyMs ?: Long.MAX_VALUE else Long.MAX_VALUE
}
