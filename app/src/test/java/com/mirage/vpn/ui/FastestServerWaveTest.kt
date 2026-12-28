package com.mirage.vpn.ui

import com.mirage.vpn.core.PingProbeResult
import com.mirage.vpn.core.PingRouteSnapshot
import com.mirage.vpn.core.PingRouteStability
import com.mirage.vpn.data.PingEngine
import com.mirage.vpn.data.PingMeasurement
import com.mirage.vpn.data.PingMethod
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.PingStatus
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.vpn.FailoverPingContext
import com.mirage.vpn.vpn.NetworkMeasurementBoundary
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FastestServerWaveTest {

    @Test fun offlineWaveStopsExpansion() = runBlocking {
        val auto = AutomaticConnection()
        val id = auto.begin(VpnConnectionState.STOPPED, 0)
        var calls = 0
        val result = auto.findFastestTieredResult(id, makeProfiles(100), { boundary() },
            test = { wave ->
                calls++
                wave.associate { it.id to PingProbeResult(null, outcomeKind = com.mirage.vpn.core.PingOutcomeKind.NO_INTERNET) }
            },
            apply = { _, _ -> emptyList() },
        )
        assertEquals(1, calls)
        assertFalse(result is AutomaticFindResult.Selected)
        assertEquals(AutomaticFindResult.Offline, result)
    }

    @Test fun plannerReadsEachScoreOnlyOnce() {
        val profiles = makeProfiles(500)
        val seen = mutableSetOf<String>()
        val ordered = com.mirage.vpn.core.PingOrderPlanner.prioritize(profiles, qualityScoreOf = {
            assertTrue(seen.add(it.id))
            it.id.substringAfter('_').toDouble()
        })
        assertEquals(500, seen.size)
        assertEquals("srv_1", ordered.first().id)
        assertEquals("srv_499", ordered[2].id)
    }

    private fun makeProfiles(count: Int) = List(count) { i ->
        VpnProfile(
            id = "srv_$i",
            name = "Server $i",
            protocol = ProfileProtocol.VLESS,
            address = "198.18.0.1",
            port = 443,
            rawUri = "",
            configJson = "{}",
            isFavorite = i < 2,
        )
    }

    private fun boundary(nowMs: Long = 100_000L) = NetworkMeasurementBoundary(
        pingContext = FailoverPingContext(PingNetworkType.WIFI, hy2ViaXray = true, nowMs = nowMs),
        routeSnapshot = PingRouteSnapshot("wifi-1", PingNetworkType.WIFI, validated = true, revision = 1L, tracked = true),
    )

    @Test
    fun selectsReachableCandidateFromFirstWaveWithoutScanningAll200Servers() = runBlocking {
        val auto = AutomaticConnection()
        val id = auto.begin(VpnConnectionState.STOPPED, stopId = 0L)
        val profiles = makeProfiles(200)
        val testedWaves = mutableListOf<Int>()
        val result = auto.findFastestTieredResult(
            id = id,
            profiles = profiles,
            boundary = { boundary() },
            waveSizes = listOf(10, 20),
            test = { wave ->
                testedWaves.add(wave.size)
                wave.associate { p ->
                    val ms = if (p.id == "srv_3") 45L else 120L
                    p.id to PingProbeResult(
                        delayMs = ms,
                        measurement = PingMeasurement(100_000L, PingNetworkType.WIFI, PingEngine.XRAY, true, PingMethod.URL_TEST),
                        routeStability = PingRouteStability.STABLE_KNOWN,
                        routeSnapshot = boundary().routeSnapshot,
                    )
                }
            },
            apply = { results, _ ->
                profiles.map { p ->
                    val r = results[p.id] ?: return@map p
                    p.copy(latencyMs = r.delayMs, pingStatus = PingStatus.REACHABLE, pingMeasurement = r.measurement)
                }
            },
        )
        assertTrue(result is AutomaticFindResult.Selected)
        val selected = result as AutomaticFindResult.Selected
        assertEquals("srv_3", selected.candidate.profile.id)
        assertEquals(listOf(10), testedWaves)
        assertTrue(selected.partialSearch)
        assertEquals(10, selected.checkedCount)
        assertEquals(200, selected.totalCount)
    }

    @Test
    fun expandsToSecondWaveWhenFirstWaveHasNoReachableServers() = runBlocking {
        val auto = AutomaticConnection()
        val id = auto.begin(VpnConnectionState.STOPPED, stopId = 0L)
        val profiles = makeProfiles(40)
        val testedWaves = mutableListOf<Int>()
        val result = auto.findFastestTieredResult(
            id = id,
            profiles = profiles,
            boundary = { boundary() },
            waveSizes = listOf(10, 20),
            test = { wave ->
                testedWaves.add(wave.size)
                wave.associate { p ->
                    val ok = p.id == "srv_15"
                    p.id to PingProbeResult(
                        delayMs = if (ok) 65L else null,
                        error = if (ok) null else "timeout",
                        measurement = PingMeasurement(100_000L, PingNetworkType.WIFI, PingEngine.XRAY, true, PingMethod.URL_TEST),
                        routeStability = PingRouteStability.STABLE_KNOWN,
                        routeSnapshot = boundary().routeSnapshot,
                    )
                }
            },
            apply = { results, _ ->
                profiles.map { p ->
                    val r = results[p.id] ?: return@map p
                    p.copy(
                        latencyMs = r.delayMs,
                        pingStatus = if (r.delayMs != null) PingStatus.REACHABLE else PingStatus.INCONCLUSIVE,
                        pingMeasurement = r.measurement,
                    )
                }
            },
        )
        assertTrue(result is AutomaticFindResult.Selected)
        val selected = result as AutomaticFindResult.Selected
        assertEquals("srv_15", selected.candidate.profile.id)
        assertEquals(listOf(10, 20), testedWaves)
        assertTrue(selected.partialSearch)
        assertEquals(30, selected.checkedCount)
    }
}
