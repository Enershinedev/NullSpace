package com.mirage.vpn.vpn

import com.mirage.vpn.core.PingRouteStability
import com.mirage.vpn.data.PingMeasurement
import com.mirage.vpn.data.PingMethod
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.PingStatus
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.VpnProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FailoverSelectorTest {

    private fun profile(
        id: String,
        status: PingStatus,
        latency: Long? = null,
        favorite: Boolean = false,
    ) = VpnProfile(
        id = id,
        name = id,
        protocol = ProfileProtocol.VLESS,
        address = "1.1.1.1",
        port = 443,
        rawUri = "",
        configJson = "{}",
        latencyMs = latency,
        pingStatus = status,
        isFavorite = favorite,
    )

    @Test
    fun pickFastestReachable_picksLowestLatencyRespectingExclusions() {
        val list = listOf(
            profile("p1", PingStatus.REACHABLE, 120L),
            profile("p2", PingStatus.REACHABLE, 45L),
            profile("p3", PingStatus.CONFIG_ERROR, null),
        ).map { it.copy(pingMeasurement = PingMeasurement(999, PingNetworkType.WIFI)) }
        val context = FailoverPingContext(PingNetworkType.WIFI, nowMs = 1000)
        assertEquals("p2", FailoverSelector.pickFastestReachable(list, context)?.id)
        assertEquals("p1", FailoverSelector.pickFastestReachable(list, context, excludeIds = setOf("p2"))?.id)
        assertNull(FailoverSelector.pickFastestReachable(listOf(profile("p3", PingStatus.UNTESTED)), context))
    }

    @Test fun fastestRequiresFreshCurrentNetworkAndCompatibleHy2ForBothMethods() {
        val now = 4_000_000L
        val context = FailoverPingContext(PingNetworkType.CELLULAR, true, now)
        for (method in PingMethod.values()) {
            val ping = PingMeasurement(now - 1, context.networkType, method = method)
            val lte = profile("lte", PingStatus.REACHABLE, 80).copy(pingMeasurement = ping)
            val wifi = ping.copy(networkType = PingNetworkType.WIFI)
            val hy2 = lte.copy(protocol = ProfileProtocol.HYSTERIA2, latencyMs = 1)
            val invalid = listOf(
                profile("old", PingStatus.REACHABLE, 20).copy(pingMeasurement = wifi.copy(measuredAtMs = 1)),
                profile("wifi", PingStatus.REACHABLE, 10).copy(pingMeasurement = wifi),
                lte.copy(pingMeasurement = ping.copy(measuredAtMs = now - 1_800_000)),
                lte.copy(pingMeasurement = ping.copy(measuredAtMs = now + 1)),
                lte.copy(pingMeasurement = null),
                lte.copy(pingMeasurement = ping.copy(networkType = null)),
                hy2, hy2.copy(pingMeasurement = ping.copy(hy2ViaXray = false)),
            )
            assertNull(FailoverSelector.pickFastestReachable(invalid, context))
            assertEquals(lte, FailoverSelector.pickFastestReachable(invalid + lte, context))
            val fast = hy2.copy(pingMeasurement = ping.copy(hy2ViaXray = true))
            assertEquals(fast, FailoverSelector.pickFastestReachable(listOf(lte, fast), context))
        }
    }

    @Test
    fun pickNextFailoverCandidate_prefersReachableThenFavoriteUntestedThenUntested() {
        val list = listOf(
            profile("dead", PingStatus.CONFIG_ERROR),
            profile("untested", PingStatus.UNTESTED),
            profile("fav_untested", PingStatus.UNTESTED, favorite = true),
            profile("fast", PingStatus.REACHABLE, 60L),
        )
        assertEquals("fast", FailoverSelector.pickNextFailoverCandidate(list, emptySet())?.id)
        assertEquals("fav_untested", FailoverSelector.pickNextFailoverCandidate(list, setOf("fast"))?.id)
        assertEquals("untested", FailoverSelector.pickNextFailoverCandidate(list, setOf("fast", "fav_untested"))?.id)
        assertNull(FailoverSelector.pickNextFailoverCandidate(list, setOf("fast", "fav_untested", "untested")))
    }

    @Test fun recentResultOnCurrentTransportOutranksLowerPingsFromOtherNetworksAndOldBackups() {
        val now = 4_000_000L
        val wifi = PingNetworkType.WIFI
        val lte = PingNetworkType.CELLULAR
        val recentWifi = profile("wifi", PingStatus.REACHABLE, 200).copy(pingMeasurement = PingMeasurement(now - 100, wifi))
        val recentLte = profile("lte", PingStatus.REACHABLE, 90).copy(pingMeasurement = PingMeasurement(now - 100, lte))
        val staleWifi = profile("old", PingStatus.REACHABLE, 5).copy(pingMeasurement = PingMeasurement(now - 1_800_000, wifi))
        val legacy = profile("legacy", PingStatus.REACHABLE, 20)
        val profiles = listOf(staleWifi, legacy, recentLte, recentWifi)
        val context = FailoverPingContext(wifi, nowMs = now)
        assertEquals("wifi", FailoverSelector.pickNextFailoverCandidate(profiles, emptySet(), context)?.id)
        assertEquals("lte", FailoverSelector.pickNextFailoverCandidate(profiles, emptySet(), context.copy(networkType = lte))?.id)
        assertEquals("lte", FailoverSelector.pickNextFailoverCandidate(profiles, setOf("wifi"), context)?.id)
        assertEquals("old", FailoverSelector.pickNextFailoverCandidate(profiles, setOf("wifi", "lte"), context)?.id)
    }

    @Test fun inconclusiveResultsRankLastOnlyOnFreshMatchingNetwork() {
        val now = 4_000_000L
        val wifi = PingNetworkType.WIFI
        val profile = profile("candidate", PingStatus.INCONCLUSIVE, favorite = true)
        val known = profile.copy(pingMeasurement = PingMeasurement(now - 100, wifi))
        val context = FailoverPingContext(wifi, nowMs = now)
        fun pick(candidate: VpnProfile, scope: FailoverPingContext = context) =
            FailoverSelector.pickNextFailoverCandidate(listOf(candidate), emptySet(), scope)?.id
        val untested = profile("untested", PingStatus.UNTESTED)
        fun pickWithUntested(candidate: VpnProfile, scope: FailoverPingContext = context) =
            FailoverSelector.pickNextFailoverCandidate(listOf(candidate, untested), emptySet(), scope)?.id
        assertEquals("candidate", pick(known))
        assertEquals("untested", pickWithUntested(known))
        assertEquals("candidate", pickWithUntested(known, context.copy(networkType = null)))
        assertEquals("candidate", pickWithUntested(profile))
        assertNull(pick(known.copy(pingStatus = PingStatus.CONFIG_ERROR)))
        assertEquals("candidate", pick(known, context.copy(networkType = PingNetworkType.CELLULAR)))
        assertEquals("candidate", pick(known, context.copy(nowMs = now + 1_800_000)))
        assertEquals("candidate", pick(known.copy(pingMeasurement = PingMeasurement(now - 100))))
    }

    @Test fun pingForPreviousHysteriaModeIsOnlyAnUntestedCandidate() {
        val oldMode = profile("hy2", PingStatus.REACHABLE, 5).copy(
            protocol = ProfileProtocol.HYSTERIA2, pingMeasurement = PingMeasurement(1_000, hy2ViaXray = false),
        )
        val legacy = profile("legacy", PingStatus.REACHABLE, 90)
        val context = FailoverPingContext(hy2ViaXray = true, nowMs = 2_000)
        assertEquals("legacy", FailoverSelector.pickNextFailoverCandidate(listOf(oldMode, legacy), emptySet(), context)?.id)
        assertEquals("hy2", FailoverSelector.pickNextFailoverCandidate(listOf(oldMode), emptySet(), context)?.id)
    }

    @Test fun manualSocksHttpsUsesSameFreshnessAndExclusionsAsUrlTest() {
        val context = FailoverPingContext(PingNetworkType.CELLULAR, nowMs = 2_000_000)
        val manual = profile("manual", PingStatus.REACHABLE, 110).copy(
            pingMeasurement = PingMeasurement(1_999_900, context.networkType, method = PingMethod.SOCKS_HTTPS))
        val other = profile("other", PingStatus.REACHABLE, 5).copy(
            address = "other.example.org",
            pingMeasurement = PingMeasurement(1_999_900, PingNetworkType.WIFI, method = PingMethod.URL_TEST))
        val invalid = manual.copy(id = "invalid", latencyMs = 1, pingStatus = PingStatus.CONFIG_ERROR)
        fun next(candidate: VpnProfile, tried: Set<String> = emptySet()) =
            Outage.next(listOf(other, invalid, candidate), "active", tried, context)?.id
        assertEquals("manual", next(manual))
        assertEquals("other", next(manual, setOf("manual")))
        assertEquals("other", next(manual.copy(pingMeasurement = manual.pingMeasurement!!.copy(measuredAtMs = 200_000))))
        assertNull(next(manual, setOf("manual", "other")))
    }

    @Test fun orderedForFailoverPreservesOriginalComparatorAndLibraryTieBreaker() {
        val list = listOf(
            profile("b_untested", PingStatus.UNTESTED),
            profile("a_untested", PingStatus.UNTESTED),
            profile("fav_second", PingStatus.UNTESTED, favorite = true),
            profile("fav_first", PingStatus.UNTESTED, favorite = true),
            profile("dead", PingStatus.CONFIG_ERROR),
            profile("fast", PingStatus.REACHABLE, 50L),
        )
        val ordered = FailoverSelector.orderedForFailover(list)
        assertEquals(listOf("fast", "fav_second", "fav_first", "b_untested", "a_untested"), ordered.map { it.id })
        assertEquals(ordered.first(), FailoverSelector.pickNextFailoverCandidate(list, emptySet()))
    }

    @Test fun freshnessBoundariesFutureAndRouteStabilityAreEnforcedForBothMethods() {
        val now = 10_000_000L
        val thirtyMin = 30L * 60L * 1000L
        for (method in PingMethod.values()) {
            val baseContext = FailoverPingContext(PingNetworkType.WIFI, hy2ViaXray = true, nowMs = now)
            // 30 минут минус 1 мс -> свежий
            val justFresh = profile("fresh", PingStatus.REACHABLE, 50L).copy(
                pingMeasurement = PingMeasurement(now - thirtyMin + 1L, PingNetworkType.WIFI, method = method),
            )
            // ровно 30 минут -> устаревший
            val exactly30m = profile("exact30m", PingStatus.REACHABLE, 10L).copy(
                pingMeasurement = PingMeasurement(now - thirtyMin, PingNetworkType.WIFI, method = method),
            )
            // будущее -> недостоверный (отклонён и не обгоняет UNTESTED в failover)
            val future = profile("future", PingStatus.REACHABLE, 5L).copy(
                pingMeasurement = PingMeasurement(now + 1L, PingNetworkType.WIFI, method = method),
            )
            val configErr = profile("cfgErr", PingStatus.CONFIG_ERROR, 1L).copy(
                pingMeasurement = PingMeasurement(now - 1L, PingNetworkType.WIFI, method = method),
            )
            val wrongHy2 = profile("wrongHy2", PingStatus.REACHABLE, 2L).copy(
                protocol = ProfileProtocol.HYSTERIA2,
                pingMeasurement = PingMeasurement(now - 1L, PingNetworkType.WIFI, hy2ViaXray = false, method = method),
            )
            assertEquals(
                "fresh",
                FailoverSelector.pickFastestReachable(
                    listOf(exactly30m, future, configErr, wrongHy2, justFresh),
                    baseContext,
                )?.id,
            )
            assertNull(FailoverSelector.pickFastestReachable(listOf(exactly30m, future, configErr, wrongHy2), baseContext))

            // В обычном failover будущий замер не обгоняет старый валидный и исключает CONFIG_ERROR
            val ordered = FailoverSelector.orderedForFailover(listOf(future, configErr, exactly30m), pingContext = baseContext)
            assertEquals(listOf("exact30m", "future"), ordered.map { it.id })

            // Неизвестный тип: стабильно неизвестный допускается только с fromCurrentRun=true, а ROUTE_CHANGED всегда отклонён
            val unknownMeasured = profile("unk", PingStatus.REACHABLE, 40L).copy(
                pingMeasurement = PingMeasurement(now - 10L, networkType = null, method = method),
            )
            val stableUnknownCtx = FailoverPingContext(
                networkType = null,
                hy2ViaXray = true,
                nowMs = now,
                routeStability = PingRouteStability.STABLE_UNKNOWN,
            )
            assertNull(FailoverSelector.pickFastestReachable(listOf(unknownMeasured), stableUnknownCtx, fromCurrentRun = false))
            assertEquals("unk", FailoverSelector.pickFastestReachable(listOf(unknownMeasured), stableUnknownCtx, fromCurrentRun = true)?.id)

            val changedCtx = stableUnknownCtx.copy(routeStability = PingRouteStability.ROUTE_CHANGED)
            assertNull(FailoverSelector.pickFastestReachable(listOf(unknownMeasured), changedCtx, fromCurrentRun = true))
        }
    }
}
