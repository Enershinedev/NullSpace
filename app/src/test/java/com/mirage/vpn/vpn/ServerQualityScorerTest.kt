package com.mirage.vpn.vpn

import com.mirage.vpn.data.PingEngine
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.VpnProfile
import kotlinx.coroutines.async
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerQualityScorerTest {
    @Test fun unrelatedProbeFailureDoesNotRestoreWeekOldDropPenaltyAfterReload() {
        val wifi = PingNetworkType.WIFI
        val p = profile("p")
        val later = 1_000L + 7 * ServerQualityScorer.HALF_LIFE_MS
        fun score(drops: Int): Double {
            val original = ServerQualityScorer()
            repeat(drops) { original.recordDrop(p, true, wifi, PingEngine.XRAY, 1_000L) }
            original.recordProbe(p, true, wifi, PingEngine.XRAY, 100, later - 1)
            val restored = ServerQualityScorer().apply { loadFromJson(original.encode(), later) }
            restored.recordProbe(p, true, wifi, PingEngine.XRAY, null, later)
            return restored.scoreFor(p, true, wifi, nowMs = later)!!
        }
        assertEquals(4 * 8.0 / 128, score(0) - score(4), 0.001)
    }

    @Test fun missingLatencyHistoryCannotBorrowFromAnotherNetworkOrExpiredTest() {
        val now = 5_000_000L
        val wifi = PingNetworkType.WIFI
        val p = profile("p")
        val scorer = ServerQualityScorer()
        val context = FailoverPingContext(wifi, true, now)
        val cellular = p.copy(latencyMs = 1, pingStatus = com.mirage.vpn.data.PingStatus.REACHABLE,
            pingMeasurement = com.mirage.vpn.data.PingMeasurement(now, PingNetworkType.CELLULAR))
        val stale = cellular.copy(pingMeasurement = com.mirage.vpn.data.PingMeasurement(1, wifi))
        repeat(2) {
            for (candidate in listOf(cellular, stale)) {
                assertEquals(scorer.selectionScore(p, context), scorer.selectionScore(candidate, context), 0.001)
            }
            scorer.recordRecovery(p, true, wifi, PingEngine.XRAY, true, now)
        }
    }

    @Test fun legacyDropPenaltySurvivesUpgradeWithoutResettingItsAge() {
        val wifi = PingNetworkType.WIFI
        val p = profile("legacy")
        val later = 1_000L + ServerQualityScorer.HALF_LIFE_MS
        val scorer = ServerQualityScorer()
        scorer.recordDrop(p, true, wifi, PingEngine.XRAY, 1_000)
        scorer.recordProbe(p, true, wifi, PingEngine.XRAY, 30, later)
        val old = org.json.JSONArray(scorer.encode())
        old.getJSONObject(0).remove("dropWeight")
        val restored = ServerQualityScorer().apply { loadFromJson(old.toString(), later) }
        assertEquals(0.5, restored.snapshot().single().dropWeight, 0.001)
        restored.recordDrop(p, true, wifi, PingEngine.XRAY, later)
        assertEquals(1.5, restored.snapshot().single().dropWeight, 0.001)
    }

    @Test fun completedAttemptsPersistButNotAcrossNetworkOrEngine() {
        val p = profile("p")
        val scorer = ServerQualityScorer()
        val wifi = PingNetworkType.WIFI
        scorer.recordRecovery(p, true, wifi, PingEngine.XRAY, false, 1_000)
        val failed = scorer.scoreFor(p, true, wifi, PingEngine.XRAY, 1_000)!!
        assertEquals(1_000L, scorer.snapshot().single().lastFailureAtMs)
        val restarted = ServerQualityScorer().apply { loadFromJson(scorer.encode(), 1_001) }
        restarted.recordRecovery(p, true, wifi, PingEngine.XRAY, true, 1_002)
        assertEquals(2, restarted.snapshot().single().recoveryAttempts)
        assertEquals(1, restarted.snapshot().single().recoverySuccesses)
        assertTrue(restarted.scoreFor(p, true, wifi, PingEngine.XRAY, 1_002)!! > failed)
        assertNull(restarted.scoreFor(p, true, wifi, PingEngine.NATIVE_HY2, 1_002))
    }

    @Test fun stableNodeWinsOverLowerLatencyWithRepeatedDropsAfterCooldown() {
        val now = 100_000_000L
        val wifi = PingNetworkType.WIFI
        val scorer = ServerQualityScorer()
        fun candidate(id: String, ms: Long) = profile(id).copy(
            latencyMs = ms, pingStatus = com.mirage.vpn.data.PingStatus.REACHABLE,
            pingMeasurement = com.mirage.vpn.data.PingMeasurement(now, wifi),
        )
        val stable = candidate("stable", 65)
        val fast = candidate("fast", 42)
        repeat(12) {
            val at = now - (12 - it) * 600_000L
            for (p in listOf(stable, fast)) scorer.recordProbe(p, true, wifi, PingEngine.XRAY, p.latencyMs, at)
            scorer.recordDrop(fast, true, wifi, PingEngine.XRAY, at)
        }
        val ctx = FailoverPingContext(wifi, true, now)
        val both = listOf(stable, fast)
        assertEquals(fast, FailoverSelector.pickFastestReachable(both, ctx))
        assertEquals(stable, FailoverSelector.pickFastestReachable(both, ctx, qualityScorer = scorer))
    }


    @Test fun recentDropCannotOutrankFreshUnscoredSuccess() {
        val scorer = ServerQualityScorer()
        val context = FailoverPingContext(PingNetworkType.WIFI, true, 10_000)
        fun candidate(id: String, delay: Long) = profile(id).copy(
            latencyMs = delay, pingStatus = com.mirage.vpn.data.PingStatus.REACHABLE,
            pingMeasurement = com.mirage.vpn.data.PingMeasurement(9000, PingNetworkType.WIFI),
        )
        val flaky = candidate("a", 15)
        val stable = candidate("b", 25)
        scorer.recordDrop(flaky, true, PingNetworkType.WIFI, PingEngine.XRAY, 9500)
        val profiles = listOf(flaky, stable)
        assertEquals(stable, FailoverSelector.pickFastestReachable(profiles, context, qualityScorer = scorer))
        assertEquals(stable, Outage.next(profiles, "active", emptySet(), context, scorer))
        assertEquals(stable, FailoverSelector.orderedForFailover(profiles, pingContext = context, qualityScorer = scorer).first())
    }

    @get:org.junit.Rule val temp = org.junit.rules.TemporaryFolder()

    @Test fun concurrentStoreWritersMergeWithoutLosingNewerObservations() = kotlinx.coroutines.runBlocking {
        val dir = temp.newFolder()
        val now = System.currentTimeMillis()
        val writers = List(12) { index ->
            async(kotlinx.coroutines.Dispatchers.IO) {
                ServerQualityStore(dir).update {
                    it.recordProbe(profile("p$index"), true, PingNetworkType.WIFI, PingEngine.XRAY, 50, now)
                }
            }
        }
        writers.forEach { assertTrue(it.await()) }
        val store = ServerQualityStore(dir)
        assertTrue(store.update {
            it.recordDrop(profile("p0"), true, PingNetworkType.WIFI, PingEngine.XRAY, now)
            it.recordProbe(profile("p0"), true, PingNetworkType.WIFI, PingEngine.XRAY, 1, now - 1)
        })
        val records = store.load().snapshot()
        assertEquals(12, records.size)
        assertEquals(1, records.sumOf { it.recentDrops })
        assertTrue(records.all { it.emaLatencyMs == 50.0 })
        assertFalse(dir.listFiles()!!.any { it.name.endsWith(".tmp") })
    }

    @Test fun historyRequiresConsentAndAnAcceptedMeasurement() {
        val dir = temp.newFolder()
        val store = ServerQualityStore(dir)
        val off = com.mirage.vpn.data.AppSettings(qualityDiagnosticsEnabled = false)
        val on = off.copy(qualityDiagnosticsEnabled = true)
        val sample = com.mirage.vpn.data.PingMeasurement(System.currentTimeMillis(), PingNetworkType.WIFI, PingEngine.XRAY)
        val original = profile("test")
        val saved = original.copy(latencyMs = 30, pingMeasurement = sample, pingStatus = com.mirage.vpn.data.PingStatus.REACHABLE)
        val results = mapOf(original.id to com.mirage.vpn.core.PingProbeResult(30, measurement = sample))
        val tested = mapOf(original.id to original)
        store.recordScan(results, tested, listOf(saved), off, on)
        store.recordScan(results, tested, listOf(saved), on, off)
        store.recordScan(results, tested, listOf(saved.copy(port = 8443)), on, on)
        store.recordScan(results, tested, listOf(original), on, on)
        assertTrue(dir.listFiles()!!.isEmpty())
        store.recordScan(results, tested, listOf(saved), on, on)
        assertEquals(1, store.load().size())
    }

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

    @Test fun freshSuccessDoesNotRenewOldFailuresAcrossReload() {
        val p = profile("p")
        val wifi = PingNetworkType.WIFI
        val later = 1_000L + 7 * ServerQualityScorer.HALF_LIFE_MS
        val original = ServerQualityScorer()
        repeat(4) { original.recordProbe(p, true, wifi, PingEngine.XRAY, null, 1_000L) }
        original.recordProbe(p, true, wifi, PingEngine.XRAY, 50, later)
        val restored = ServerQualityScorer().apply { loadFromJson(original.encode(), later) }
        restored.recordRecovery(p, true, wifi, PingEngine.XRAY, true, later + ServerQualityScorer.HALF_LIFE_MS)
        val record = restored.snapshot().single()
        assertEquals(4, record.failureCount)
        assertEquals(4.0 / 256, record.failureWeight, 0.00001)
        assertEquals(0.5, record.successWeight, 0.00001)
    }
}
