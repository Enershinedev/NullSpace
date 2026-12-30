package com.mirage.vpn.vpn

import com.mirage.vpn.core.PingFailure
import com.mirage.vpn.core.PingOutcomeKind
import com.mirage.vpn.core.PingProbeResult
import com.mirage.vpn.core.PingRouteStability
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.PingEngine
import com.mirage.vpn.data.PingMeasurement
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.PingStatus
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.VpnProfile
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ServerQualityDataBoundaryTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun profile(
        id: String,
        config: String = "{\"a\":1}",
        protocol: ProfileProtocol = ProfileProtocol.VLESS,
        port: Int = 443,
    ) = VpnProfile(
        id = id,
        name = "Server $id",
        protocol = protocol,
        address = "host-$id.example",
        port = port,
        rawUri = "vless://secret@$id",
        configJson = config,
    )

    private fun savedWithProbe(
        base: VpnProfile,
        delayMs: Long?,
        sample: PingMeasurement,
        status: PingStatus = if (delayMs != null) PingStatus.REACHABLE else PingStatus.INCONCLUSIVE,
    ) = base.copy(
        latencyMs = delayMs,
        pingMeasurement = sample,
        pingStatus = status,
    )

    @Test
    fun recordCounts0_1_256_257InRecordProbeAndLoadFromJson() {
        val now = 1_000_000_000L
        val scorer = ServerQualityScorer()
        assertEquals(0, scorer.size())

        scorer.recordProbe(profile("p0"), true, PingNetworkType.WIFI, PingEngine.XRAY, 40L, now)
        assertEquals(1, scorer.size())

        for (i in 1 until 256) {
            scorer.recordProbe(profile("p$i"), true, PingNetworkType.WIFI, PingEngine.XRAY, 40L + i, now + i)
        }
        assertEquals(256, scorer.size())

        scorer.recordProbe(profile("p256"), true, PingNetworkType.WIFI, PingEngine.XRAY, 300L, now + 256)
        assertEquals(256, scorer.size())
        // Oldest record p0 must be evicted.
        assertNull(scorer.scoreFor(profile("p0"), true, PingNetworkType.WIFI, PingEngine.XRAY, now + 256))
        assertNotNull(scorer.scoreFor(profile("p1"), true, PingNetworkType.WIFI, PingEngine.XRAY, now + 256))
        assertNotNull(scorer.scoreFor(profile("p256"), true, PingNetworkType.WIFI, PingEngine.XRAY, now + 256))

        // Build JSON with 257 distinct valid entries.
        val arr = JSONArray()
        val p0Record = JSONArray(ServerQualityScorer().apply {
            recordProbe(profile("p0"), true, PingNetworkType.WIFI, PingEngine.XRAY, 20L, now)
        }.encode()).getJSONObject(0)
        arr.put(p0Record)
        val encoded256 = JSONArray(scorer.encode())
        for (i in 0 until encoded256.length()) {
            arr.put(encoded256.getJSONObject(i))
        }
        assertEquals(257, arr.length())

        val reloaded = ServerQualityScorer()
        reloaded.loadFromJson(arr.toString(), now + 300)
        assertEquals(256, reloaded.size())
        assertNull(reloaded.scoreFor(profile("p0"), true, PingNetworkType.WIFI, PingEngine.XRAY, now + 300))
        assertNotNull(reloaded.scoreFor(profile("p256"), true, PingNetworkType.WIFI, PingEngine.XRAY, now + 300))
    }

    @Test
    fun ttlBoundariesFreshAtMinusOneExpiredAtExactAndPlusOne() {
        val ttl = ServerQualityScorer.TTL_MS
        val recordedAt = 10_000_000L
        val p = profile("ttl")
        val scorer = ServerQualityScorer()
        scorer.recordProbe(p, true, PingNetworkType.WIFI, PingEngine.XRAY, 50L, recordedAt)
        val json = scorer.encode()

        // ttlMs - 1 -> fresh
        assertNotNull(scorer.scoreFor(p, true, PingNetworkType.WIFI, PingEngine.XRAY, recordedAt + ttl - 1))
        val freshReload = ServerQualityScorer().apply { loadFromJson(json, recordedAt + ttl - 1) }
        assertEquals(1, freshReload.size())

        // ttlMs -> expired
        assertNull(scorer.scoreFor(p, true, PingNetworkType.WIFI, PingEngine.XRAY, recordedAt + ttl))
        val exactReload = ServerQualityScorer().apply { loadFromJson(json, recordedAt + ttl) }
        assertEquals(0, exactReload.size())

        // ttlMs + 1 -> expired
        assertNull(scorer.scoreFor(p, true, PingNetworkType.WIFI, PingEngine.XRAY, recordedAt + ttl + 1))
        val overReload = ServerQualityScorer().apply { loadFromJson(json, recordedAt + ttl + 1) }
        assertEquals(0, overReload.size())
    }

    @Test
    fun futureTimestampsAndClockRollbackAreIgnoredInScorerAndLoadFromJson() {
        val now = 1_000_000_000L
        val p = profile("clock")
        val scorer = ServerQualityScorer()
        scorer.recordProbe(p, true, PingNetworkType.WIFI, PingEngine.XRAY, 45L, now + 60_000L)
        val json = scorer.encode()

        // updatedAtMs > nowMs (clock rolled back)
        assertNull(scorer.scoreFor(p, true, PingNetworkType.WIFI, PingEngine.XRAY, now))
        val reloaded = ServerQualityScorer().apply { loadFromJson(json, now) }
        assertEquals(0, reloaded.size())

        // Older probe at `now` does not overwrite a record with newer timestamp (now + 60_000).
        scorer.recordProbe(p, true, PingNetworkType.WIFI, PingEngine.XRAY, 999L, now)
        assertEquals(45.0, scorer.snapshot().single().emaLatencyMs!!, 0.001)
    }

    @Test
    fun loadFromJsonNearLongMaxValueDoesNotOverflowCooldownRange() {
        val now = Long.MAX_VALUE
        val p = profile("maxtime")
        val scorer = ServerQualityScorer()
        scorer.recordProbe(p, true, PingNetworkType.WIFI, PingEngine.XRAY, 50L, now - 100L)
        val reloaded = ServerQualityScorer().apply { loadFromJson(scorer.encode(), now) }
        assertEquals(1, reloaded.size())
        assertNotNull(reloaded.scoreFor(p, true, PingNetworkType.WIFI, PingEngine.XRAY, now))
    }

    @Test
    fun futureSampleIsRejectedByRecordScan() {
        val dir = temp.newFolder()
        val store = ServerQualityStore(dir)
        val on = AppSettings(qualityDiagnosticsEnabled = true)
        val now = System.currentTimeMillis()
        val futureSample = PingMeasurement(now + 60_000L, PingNetworkType.WIFI, PingEngine.XRAY)
        val base = profile("future")
        val saved = savedWithProbe(base, 35L, futureSample)
        val results = mapOf(base.id to PingProbeResult(35L, measurement = futureSample, outcomeKind = PingOutcomeKind.REACHABLE))

        store.recordScan(results, mapOf(base.id to base), listOf(saved), on, on)

        val file = File(dir, ServerQualityStore.FILE_NAME)
        assertFalse("Future sample must not be written to quality store", file.exists())
        assertEquals(0, store.load(now).size())
        assertEquals(0, store.load(now + 120_000L).size())
    }

    @Test
    fun malformedJsonTruncatedFileInvalidNumbersNegativeCountersAndBadHashAreHandledSafely() {
        val dir = temp.newFolder()
        val file = File(dir, ServerQualityStore.FILE_NAME)
        val store = ServerQualityStore(dir)
        val now = System.currentTimeMillis()

        // Corrupt JSON & truncated file must not crash store.load().
        file.writeText("not-json-at-all")
        assertEquals(0, store.load(now).size())
        file.writeText("[{\"k\":\"abc")
        assertEquals(0, store.load(now).size())
        file.writeText("")
        assertEquals(0, store.load(now).size())

        // Calling loadFromJson with corrupt JSON must not wipe existing valid records.
        val p = profile("valid")
        val scorer = ServerQualityScorer()
        scorer.recordProbe(p, true, PingNetworkType.WIFI, PingEngine.XRAY, 55L, now)
        val corruptThrew = runCatching { scorer.loadFromJson("[{\"broken", now) }.isFailure
        assertTrue(corruptThrew)
        assertEquals(1, scorer.size())

        // Mix valid entry with NaN/Infinity, negative counters, and malformed hashes.
        val validObj = JSONArray(scorer.encode()).getJSONObject(0)
        val badHash = JSONObject(validObj.toString()).put("k", "not-a-sha256")
        val badDigest = JSONObject(validObj.toString()).put("d", "ZZZZ" + "0".repeat(60))
        val badNumbers = JSONObject(validObj.toString())
            .put("k", "1".repeat(64))
            .put("d", "2".repeat(64))
            .put("ema", "NaN")
            .put("conn", "Infinity")
            .put("jit", -10.0)
            .put("ok", -5)
            .put("fail", -3)
            .put("okWeight", "NaN")
            .put("failWeight", "Infinity")
            .put("drops", -2)
            .put("dropWeight", -1.0)
            .put("rAll", -4)
            .put("rOk", -1)
        val array = JSONArray()
            .put(badHash)
            .put(badDigest)
            .put(badNumbers)
            .put(validObj)

        val reloaded = ServerQualityScorer()
        reloaded.loadFromJson(array.toString(), now)
        assertEquals(2, reloaded.size())
        val validRec = reloaded.snapshot().first { it.profileKeyHash == validObj.getString("k") }
        assertEquals(55.0, validRec.emaLatencyMs!!, 0.001)
        val sanitized = reloaded.snapshot().first { it.profileKeyHash == "1".repeat(64) }
        assertNull(sanitized.emaLatencyMs)
        assertNull(sanitized.recentConnectMs)
        assertEquals(0.0, sanitized.latencyJitterMs, 0.0001)
        assertEquals(0, sanitized.successCount)
        assertEquals(0, sanitized.failureCount)
        assertEquals(0, sanitized.recentDrops)
        assertEquals(0.0, sanitized.dropWeight, 0.0001)
        assertEquals(0, sanitized.recoveryAttempts)
        assertEquals(0, sanitized.recoverySuccesses)
    }

    @Test
    fun engineMismatchAndProfileConfigChangeIsolateHistory() {
        val now = 1_000_000L
        val hy2V1 = profile("node", config = "{\"sni\":\"a.example\"}", protocol = ProfileProtocol.HYSTERIA2)
        val hy2V2 = profile("node", config = "{\"sni\":\"b.example\"}", protocol = ProfileProtocol.HYSTERIA2)
        val scorer = ServerQualityScorer()

        scorer.recordProbe(hy2V1, hy2ViaXray = false, PingNetworkType.WIFI, PingEngine.NATIVE_HY2, 40L, now)
        assertNotNull(scorer.scoreFor(hy2V1, hy2ViaXray = false, PingNetworkType.WIFI, PingEngine.NATIVE_HY2, now))
        // Different engine must be isolated.
        assertNull(scorer.scoreFor(hy2V1, hy2ViaXray = true, PingNetworkType.WIFI, PingEngine.XRAY, now))
        assertNull(scorer.scoreFor(hy2V1, hy2ViaXray = false, PingNetworkType.WIFI, PingEngine.XRAY, now))
        // Same profile id with modified config must invalidate history.
        assertNull(scorer.scoreFor(hy2V2, hy2ViaXray = false, PingNetworkType.WIFI, PingEngine.NATIVE_HY2, now))
    }

    @Test
    fun cancelledNoInternetConfigErrorRouteChangedAndPortalNeverPenalizeServer() {
        val dir = temp.newFolder()
        val store = ServerQualityStore(dir)
        val on = AppSettings(qualityDiagnosticsEnabled = true)
        val now = System.currentTimeMillis()
        val sample = PingMeasurement(now, PingNetworkType.WIFI, PingEngine.XRAY)
        val base = profile("innocent")
        val saved = savedWithProbe(base, null, sample, PingStatus.INCONCLUSIVE)

        val nonPenalizing = listOf(
            PingProbeResult(null, error = "cancelled", measurement = sample, outcomeKind = PingOutcomeKind.CANCELLED),
            PingProbeResult(null, error = "no internet", measurement = sample, outcomeKind = PingOutcomeKind.NO_INTERNET),
            PingProbeResult(null, error = "bad json", measurement = sample, failure = PingFailure.CONFIG_ERROR),
            PingProbeResult(null, error = "timeout", measurement = sample, routeStability = PingRouteStability.ROUTE_CHANGED, outcomeKind = PingOutcomeKind.TIMEOUT),
            PingProbeResult(40L, measurement = sample, routeStability = PingRouteStability.ROUTE_CHANGED, outcomeKind = PingOutcomeKind.REACHABLE),
            PingProbeResult(null, error = "captive portal detected", measurement = sample),
            PingProbeResult(null, error = "local socket failure", measurement = sample, outcomeKind = PingOutcomeKind.INCONCLUSIVE),
        )

        nonPenalizing.forEach { result ->
            val current = savedWithProbe(base, result.delayMs, sample, PingStatus.INCONCLUSIVE)
            store.recordScan(mapOf(base.id to result), mapOf(base.id to base), listOf(current), on, on)
        }

        // Also check REACHABLE with negative delayMs must not be counted as failure.
        val negReachable = PingProbeResult(-1L, measurement = sample, outcomeKind = PingOutcomeKind.REACHABLE)
        val negSaved = savedWithProbe(base, -1L, sample, PingStatus.REACHABLE)
        store.recordScan(mapOf(base.id to negReachable), mapOf(base.id to base), listOf(negSaved), on, on)

        val scorer = store.load(now)
        assertEquals(0, scorer.size())
        assertTrue(scorer.snapshot().all { it.failureCount == 0 })
        assertNotNull(saved)
    }

    @Test
    fun duplicateDeliveryOfSameScanMeasurementDoesNotDoubleCounters() {
        val dir = temp.newFolder()
        val store = ServerQualityStore(dir)
        val on = AppSettings(qualityDiagnosticsEnabled = true)
        val now = System.currentTimeMillis() - 100L

        // Duplicate success
        val okSample = PingMeasurement(now, PingNetworkType.WIFI, PingEngine.XRAY)
        val okProfile = profile("ok")
        val okSaved = savedWithProbe(okProfile, 42L, okSample)
        val okResults = mapOf(okProfile.id to PingProbeResult(42L, measurement = okSample, outcomeKind = PingOutcomeKind.REACHABLE))
        store.recordScan(okResults, mapOf(okProfile.id to okProfile), listOf(okSaved), on, on, nowMs = now + 50L)
        store.recordScan(okResults, mapOf(okProfile.id to okProfile), listOf(okSaved), on, on, nowMs = now + 50L)

        val afterOk = store.load(now + 50L).snapshot().single()
        assertEquals(1, afterOk.successCount)
        assertEquals(1.0, afterOk.successWeight, 0.0001)

        // Newer measurement with a different measuredAtMs must still be recorded.
        val okSample2 = PingMeasurement(now + 20L, PingNetworkType.WIFI, PingEngine.XRAY)
        val okSaved2 = savedWithProbe(okProfile, 44L, okSample2)
        val okResults2 = mapOf(okProfile.id to PingProbeResult(44L, measurement = okSample2, outcomeKind = PingOutcomeKind.REACHABLE))
        store.recordScan(okResults2, mapOf(okProfile.id to okProfile), listOf(okSaved2), on, on, nowMs = now + 50L)
        assertEquals(2, store.load(now + 50L).snapshot().single().successCount)

        // Duplicate timeout/failure
        val failSample = PingMeasurement(now + 10L, PingNetworkType.WIFI, PingEngine.XRAY)
        val failProfile = profile("fail")
        val failSaved = savedWithProbe(failProfile, null, failSample)
        val failResults = mapOf(failProfile.id to PingProbeResult(null, error = "timeout", measurement = failSample, timedOut = true, outcomeKind = PingOutcomeKind.TIMEOUT))
        store.recordScan(failResults, mapOf(failProfile.id to failProfile), listOf(failSaved), on, on, nowMs = now + 50L)
        store.recordScan(failResults, mapOf(failProfile.id to failProfile), listOf(failSaved), on, on, nowMs = now + 50L)

        val afterFail = store.load(now + 50L).snapshot().first { it.failureCount > 0 }
        assertEquals(1, afterFail.failureCount)
        assertEquals(1.0, afterFail.failureWeight, 0.0001)
    }

    @Test
    fun disablingConsentDuringScanWritesZeroRecords() {
        val dir = temp.newFolder()
        val store = ServerQualityStore(dir)
        val on = AppSettings(qualityDiagnosticsEnabled = true)
        val off = AppSettings(qualityDiagnosticsEnabled = false)
        val now = System.currentTimeMillis()
        val sample = PingMeasurement(now, PingNetworkType.WIFI, PingEngine.XRAY)
        val base = profile("consent")
        val saved = savedWithProbe(base, 30L, sample)
        val results = mapOf(base.id to PingProbeResult(30L, measurement = sample, outcomeKind = PingOutcomeKind.REACHABLE))

        // Revoked between scan start and recordScan call.
        store.recordScan(results, mapOf(base.id to base), listOf(saved), on, off)
        assertEquals(0, store.load(now).size())

        // Revoked right before lock/write inside update.
        val enabled = AtomicBoolean(true)
        var checks = 0
        store.recordScan(
            results = results,
            tested = mapOf(base.id to base),
            saved = listOf(saved),
            scanSettings = on,
            currentSettings = on,
            nowMs = now,
            isDiagnosticsEnabled = {
                checks++
                if (checks >= 2) enabled.set(false)
                enabled.get()
            },
        )
        assertEquals(0, store.load(now).size())
        assertFalse(File(dir, ServerQualityStore.FILE_NAME).exists())
    }

    @Test
    fun twoParallelWritersPreserveBothEntriesAndJsonIntegrity() {
        val dir = temp.newFolder()
        val now = System.currentTimeMillis() - 100L
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val f1 = executor.submit<Boolean> {
                start.await()
                ServerQualityStore(dir).update { scorer ->
                    repeat(25) { i ->
                        scorer.recordProbe(profile("a$i"), true, PingNetworkType.WIFI, PingEngine.XRAY, 50L + i, now + i)
                    }
                }
            }
            val f2 = executor.submit<Boolean> {
                start.await()
                ServerQualityStore(dir).update { scorer ->
                    repeat(25) { i ->
                        scorer.recordProbe(profile("b$i"), true, PingNetworkType.CELLULAR, PingEngine.XRAY, 80L + i, now + i)
                    }
                }
            }
            start.countDown()
            assertTrue(f1.get(15, TimeUnit.SECONDS) == true)
            assertTrue(f2.get(15, TimeUnit.SECONDS) == true)
        } finally {
            executor.shutdownNow()
        }

        val file = File(dir, ServerQualityStore.FILE_NAME)
        val parsed = JSONArray(file.readText())
        assertEquals(50, parsed.length())
        val loaded = ServerQualityStore(dir).load(now + 100L)
        assertEquals(50, loaded.size())
        assertEquals(25, loaded.snapshot().count { it.networkType == PingNetworkType.WIFI })
        assertEquals(25, loaded.snapshot().count { it.networkType == PingNetworkType.CELLULAR })
        assertFalse(dir.listFiles().orEmpty().any { it.name.endsWith(".tmp") })
    }

    @Test
    fun emptyHistoryReturnsNullScoreAndSelectorWorksWithoutHistory() {
        val now = 500_000L
        val scorer = ServerQualityScorer()
        val slow = profile("slow").copy(
            latencyMs = 120L,
            pingStatus = PingStatus.REACHABLE,
            pingMeasurement = PingMeasurement(now, PingNetworkType.WIFI, PingEngine.XRAY),
        )
        val fast = profile("fast").copy(
            latencyMs = 35L,
            pingStatus = PingStatus.REACHABLE,
            pingMeasurement = PingMeasurement(now, PingNetworkType.WIFI, PingEngine.XRAY),
        )
        val ctx = FailoverPingContext(PingNetworkType.WIFI, true, now)

        assertNull(scorer.scoreFor(fast, true, PingNetworkType.WIFI, PingEngine.XRAY, now))
        assertEquals(fast, FailoverSelector.pickFastestReachable(listOf(slow, fast), ctx, qualityScorer = scorer))
    }
}
