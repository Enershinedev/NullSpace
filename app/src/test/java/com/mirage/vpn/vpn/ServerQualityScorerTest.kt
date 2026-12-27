package com.mirage.vpn.vpn

import com.mirage.vpn.data.PingEngine
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.VpnProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerQualityScorerTest {

    private fun profile(id: String, config: String = "{\"a\":1}", favorite: Boolean = false) = VpnProfile(
        id = id,
        name = "Server $id",
        protocol = ProfileProtocol.VLESS,
        address = "secret-host-$id.example",
        port = 443,
        rawUri = "vless://secret@$id",
        configJson = config,
        isFavorite = favorite,
    )

    @Test
    fun emptyHistoryReturnsNullAndSeparateNetworksAreIsolated() {
        val scorer = ServerQualityScorer()
        val p = profile("s1")
        assertNull(scorer.scoreFor(p, hy2ViaXray = true, network = PingNetworkType.WIFI, nowMs = 10_000L))

        scorer.recordProbe(p, true, PingNetworkType.WIFI, PingEngine.XRAY, latencyMs = 80L, nowMs = 10_000L)
        assertNotNull(scorer.scoreFor(p, true, PingNetworkType.WIFI, nowMs = 10_500L))
        assertNull(scorer.scoreFor(p, true, PingNetworkType.CELLULAR, nowMs = 10_500L))
    }

    @Test
    fun prefersStableReliableServerOverJitteryDroppingServerAndEnforcesCooldown() {
        val scorer = ServerQualityScorer(cooldownDurationMs = 60_000L)
        val stable = profile("stable")
        val flaky = profile("flaky")
        val now = 1_000_000L

        repeat(5) { i ->
            scorer.recordProbe(stable, true, PingNetworkType.WIFI, PingEngine.XRAY, latencyMs = 70L + (i % 2) * 5L, nowMs = now + i * 1_000L)
        }
        scorer.recordProbe(flaky, true, PingNetworkType.WIFI, PingEngine.XRAY, latencyMs = 40L, nowMs = now)
        scorer.recordProbe(flaky, true, PingNetworkType.WIFI, PingEngine.XRAY, latencyMs = 500L, nowMs = now + 1_000L)
        scorer.recordDrop(flaky, true, PingNetworkType.WIFI, PingEngine.XRAY, nowMs = now + 2_000L)

        val stableScore = scorer.scoreFor(stable, true, PingNetworkType.WIFI, nowMs = now + 5_000L)!!
        val flakyScore = scorer.scoreFor(flaky, true, PingNetworkType.WIFI, nowMs = now + 5_000L)!!
        assertTrue("Expected stable ($stableScore) > flaky ($flakyScore)", stableScore > flakyScore)
        assertTrue(scorer.shouldSwitchCandidate(flakyScore, stableScore))
        assertFalse(scorer.shouldSwitchCandidate(stableScore, stableScore + 5.0))
    }

    @Test
    fun invalidatesScoreWhenCriticalProfileConfigChanges() {
        val scorer = ServerQualityScorer()
        val p1 = profile("x", config = "{\"port\":443}")
        val p2 = profile("x", config = "{\"port\":8443}")
        scorer.recordProbe(p1, true, PingNetworkType.WIFI, PingEngine.XRAY, latencyMs = 50L, nowMs = 50_000L)
        assertNotNull(scorer.scoreFor(p1, true, PingNetworkType.WIFI, nowMs = 51_000L))
        assertNull(scorer.scoreFor(p2, true, PingNetworkType.WIFI, nowMs = 51_000L))
    }

    @Test
    fun encodedJsonContainsNoRawAddressesOrUrisAndRoundTripsCleanly() {
        val scorer = ServerQualityScorer()
        val p = profile("priv-1")
        scorer.recordProbe(p, true, PingNetworkType.WIFI, PingEngine.XRAY, latencyMs = 95L, nowMs = 100_000L, connectDurationMs = 400L)
        val json = scorer.encode()
        assertFalse(json.contains("secret-host"))
        assertFalse(json.contains("vless://"))
        assertFalse(json.contains("priv-1"))

        val reloaded = ServerQualityScorer()
        reloaded.loadFromJson(json, nowMs = 105_000L)
        assertEquals(1, reloaded.size())
        assertEquals(
            scorer.scoreFor(p, true, PingNetworkType.WIFI, nowMs = 105_000L)!!,
            reloaded.scoreFor(p, true, PingNetworkType.WIFI, nowMs = 105_000L)!!,
            0.001,
        )
    }

    @Test
    fun oldFailuresDecayAndLimitOf256RecordsIsEnforced() {
        val scorer = ServerQualityScorer(
            maxRecords = 5,
            ttlMs = 1_000_000L,
            halfLifeMs = 10_000L,
            cooldownDurationMs = 5_000L,
        )
        val p = profile("decay")
        scorer.recordDrop(p, true, PingNetworkType.WIFI, PingEngine.XRAY, nowMs = 10_000L)
        val rightAfter = scorer.scoreFor(p, true, PingNetworkType.WIFI, nowMs = 11_000L)!!
        val later = scorer.scoreFor(p, true, PingNetworkType.WIFI, nowMs = 80_000L)!!
        assertTrue("Expected drop penalty to decay: $later vs $rightAfter", later > rightAfter)

        repeat(10) { i ->
            scorer.recordProbe(profile("r$i"), true, PingNetworkType.WIFI, PingEngine.XRAY, 60L, nowMs = 100_000L + i)
        }
        assertEquals(5, scorer.size())
    }
}
