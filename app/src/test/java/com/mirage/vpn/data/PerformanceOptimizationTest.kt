package com.mirage.vpn.data

import com.mirage.vpn.core.PingFailure
import com.mirage.vpn.core.PingOutcomeKind
import com.mirage.vpn.core.PingProbeResult
import com.mirage.vpn.parser.ProfileConfigValidator
import com.mirage.vpn.parser.ShareLinkParsers
import com.mirage.vpn.ui.PingBatchWriter
import com.mirage.vpn.ui.PingProgressTracker
import com.mirage.vpn.ui.protocolLabel
import com.mirage.vpn.vpn.FailoverPingContext
import com.mirage.vpn.vpn.FailoverSelector
import com.mirage.vpn.vpn.ServerQualityScorer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regressions & correctness parity tests for Block 5 (PERF-01..06).
 */
class PerformanceOptimizationTest {

    @Test
    fun perf01_pingBatchWriterScalesFlushIntervalForLargeLibrariesAndRespectsExplicitOverride() {
        assertEquals(350L, PingBatchWriter.adaptiveFlushIntervalMs(50, 350L))
        assertEquals(350L, PingBatchWriter.adaptiveFlushIntervalMs(100, 350L))
        assertEquals(1_000L, PingBatchWriter.adaptiveFlushIntervalMs(101, 350L))
        assertEquals(1_000L, PingBatchWriter.adaptiveFlushIntervalMs(500, 350L))
        assertEquals(2_500L, PingBatchWriter.adaptiveFlushIntervalMs(501, 350L))
        // Explicit non-default interval (e.g., tests) is preserved unchanged.
        assertEquals(50L, PingBatchWriter.adaptiveFlushIntervalMs(5_000, 50L))
        assertEquals(0L, PingBatchWriter.adaptiveFlushIntervalMs(5_000, 0L))
    }

    @Test
    fun perf02_pingProgressTrackerIncrementalCountsAndBestLatencyStayExactAcrossUpdatesAndRetries() {
        var now = 1_000L
        val tracker = PingProgressTracker(nowMs = { now })
        tracker.begin(runId = 1L, totalCount = 500)

        // Feed 100 batches of 5 items with mixed outcomes.
        for (b in 0 until 100) {
            now += 100L
            val batch = LinkedHashMap<String, PingProbeResult>()
            for (k in 0 until 5) {
                val i = b * 5 + k
                val res = when (i % 5) {
                    0 -> PingProbeResult(delayMs = (20 + (i % 80)).toLong(), outcomeKind = PingOutcomeKind.REACHABLE)
                    1 -> PingProbeResult(delayMs = null, error = "down", outcomeKind = PingOutcomeKind.UNREACHABLE)
                    2 -> PingProbeResult(delayMs = null, error = "cfg", failure = PingFailure.CONFIG_ERROR, outcomeKind = PingOutcomeKind.CONFIG_ERROR)
                    3 -> PingProbeResult(delayMs = null, error = "offline", outcomeKind = PingOutcomeKind.NO_INTERNET)
                    else -> PingProbeResult(delayMs = null, error = "timeout", outcomeKind = PingOutcomeKind.TIMEOUT)
                }
                batch["p$i"] = res
            }
            tracker.onBatchResult(1L, batch)
        }

        // Retry improves p4 (TIMEOUT -> REACHABLE with new best latency 9ms) and degrades p0 (ignored).
        tracker.onBatchResult(
            1L,
            mapOf(
                "p4" to PingProbeResult(delayMs = 9L, outcomeKind = PingOutcomeKind.REACHABLE),
                "p0" to PingProbeResult(delayMs = null, error = "retry-fail", outcomeKind = PingOutcomeKind.TIMEOUT),
            ),
        )
        // Update best owner p4 to higher latency 35ms -> must recompute bestLatencyMs to 20ms.
        tracker.onBatchResult(
            1L,
            mapOf("p4" to PingProbeResult(delayMs = 35L, outcomeKind = PingOutcomeKind.REACHABLE)),
        )

        tracker.complete(1L)
        val snap = tracker.snapshot
        assertEquals(500, snap.completedCount)
        assertEquals(101, snap.reachableCount)
        assertEquals(200, snap.unreachableCount) // UNREACHABLE (100) + CONFIG_ERROR (100)
        assertEquals(199, snap.inconclusiveCount) // NO_INTERNET (100) + TIMEOUT (99)
        assertEquals(100, snap.offlineCount)
        assertEquals(20L, snap.bestLatencyMs)
    }

    @Test
    fun perf03_protocolLabelCacheReturnsConsistentLabels() {
        val vless = ShareLinkParsers.parseUri(
            "vless://11111111-2222-3333-4444-555555555555@node.example:443?security=reality&type=tcp&pbk=abc#N",
            0,
        )!!
        val first = protocolLabel(vless.protocol, vless.configJson)
        val second = protocolLabel(vless.protocol, vless.configJson)
        assertEquals("VLESS\u00a0· TCP\u00a0· REALITY", first.text)
        assertEquals(first, second)
    }

    @Test
    fun sequentialScansReuseAllLiveConfigsBeyondTheOldLruLimit() {
        val configs = List(10_000) { """{"server":"node$it.example.org:443"}""" }
        val cache = ProfileConfigCache<Int>()
        var misses = 0
        repeat(2) {
            configs.forEachIndexed { index, config ->
                assertEquals(index, cache.getOrCompute(ProfileProtocol.HYSTERIA2, config) { misses++; index })
            }
        }
        assertEquals(configs.size, misses)
        // Keep the original keys live throughout both scans, even under aggressive GC.
        java.lang.ref.Reference.reachabilityFence(configs)
    }

    @Test
    fun cachedValidationAndLabelsRespectProtocolAndConfigChanges() {
        val config = """{"server":"node.example.org:443"}"""
        assertTrue(ProfileConfigValidator.isUsable(ProfileProtocol.HYSTERIA2, config))
        assertFalse(ProfileConfigValidator.isUsable(ProfileProtocol.VLESS, config))
        assertFalse(ProfileConfigValidator.isUsable(ProfileProtocol.HYSTERIA2, """{"server":""}"""))
        assertTrue(protocolLabel(ProfileProtocol.XRAY_JSON, config).text.endsWith("JSON"))
        assertFalse(protocolLabel(ProfileProtocol.HYSTERIA2, config).text.endsWith("JSON"))
        assertEquals("Hysteria2", protocolLabel(ProfileProtocol.HYSTERIA2, "{}").text)
        // Equal Java hashes must never substitute one configuration for another.
        val valid = """{"server":"Aa"}"""
        val invalid = """{"server":"BB"}"""
        assertEquals(valid.hashCode(), invalid.hashCode())
        val cache = ProfileConfigCache<Boolean>()
        assertTrue(cache.getOrCompute(ProfileProtocol.HYSTERIA2, valid) { true })
        assertFalse(cache.getOrCompute(ProfileProtocol.HYSTERIA2, invalid) { false })
    }

    @Test
    fun perf04_profileSorterPrecomputedKeysMatchExpectedOrder() {
        val base = ShareLinkParsers.parseUri(
            "vless://11111111-2222-3333-4444-555555555555@1.1.1.1:443?security=tls#Base",
            0,
        )!!
        val list = listOf(
            base.copy(id = "a", name = "zebra", originalOrder = 0, isFavorite = false, pingStatus = PingStatus.REACHABLE, latencyMs = 90L),
            base.copy(id = "b", name = "Alpha", originalOrder = 1, isFavorite = false, pingStatus = PingStatus.REACHABLE, latencyMs = 30L),
            base.copy(id = "c", name = "middle", originalOrder = 2, isFavorite = true, pingStatus = PingStatus.UNTESTED, latencyMs = null),
            base.copy(id = "d", name = "alpha", originalOrder = 3, isFavorite = false, pingStatus = PingStatus.CONFIG_ERROR, latencyMs = null),
        )
        assertEquals(listOf("c", "b", "d", "a"), ProfileSorter.sort(list, ServerSortMode.NAME_ASC).map { it.id })
        assertEquals(listOf("c", "b", "a", "d"), ProfileSorter.sort(list, ServerSortMode.PING_ASC).map { it.id })
        assertEquals(listOf("c", "a", "b", "d"), ProfileSorter.sort(list, ServerSortMode.AVAILABLE_FIRST).map { it.id })
    }

    @Test
    fun perf06_pickNextFailoverCandidateMatchesOrderedForFailoverExactly() {
        val now = 1_000_000L
        val base = ShareLinkParsers.parseUri(
            "vless://11111111-2222-3333-4444-555555555555@1.1.1.1:443?security=tls#N",
            0,
        )!!
        val profiles = (0 until 200).map { i ->
            val status = when (i % 5) {
                0 -> PingStatus.REACHABLE
                1 -> PingStatus.UNTESTED
                2 -> PingStatus.INCONCLUSIVE
                3 -> PingStatus.CONFIG_ERROR
                else -> PingStatus.REACHABLE
            }
            val net = if (i % 2 == 0) PingNetworkType.WIFI else PingNetworkType.CELLULAR
            base.copy(
                id = "p-$i",
                address = "198.51.100.${(i % 250) + 1}",
                isFavorite = (i % 7 == 0),
                pingStatus = status,
                latencyMs = if (status == PingStatus.REACHABLE) (20 + (i * 17) % 150).toLong() else null,
                pingMeasurement = PingMeasurement(now - 10_000L, net, PingEngine.XRAY, true),
            )
        }
        val ctx = FailoverPingContext(networkType = PingNetworkType.WIFI, hy2ViaXray = true, nowMs = now)
        val excluded = setOf("p-0", "p-4", "p-10")
        val scorer = ServerQualityScorer()

        val ordered = FailoverSelector.orderedForFailover(profiles, excluded, ctx, scorer)
        val picked = FailoverSelector.pickNextFailoverCandidate(profiles, excluded, ctx, scorer)
        assertEquals(ordered.firstOrNull()?.id, picked?.id)

        val orderedNoScorer = FailoverSelector.orderedForFailover(profiles, excluded, ctx, null)
        val pickedNoScorer = FailoverSelector.pickNextFailoverCandidate(profiles, excluded, ctx, null)
        assertEquals(orderedNoScorer.firstOrNull()?.id, pickedNoScorer?.id)
    }

    @Test
    fun perf06_largeBackupExportUsesCompactJsonAndRoundTripsCleanly() {
        val group = SubscriptionGroup(id = "sub-1", name = "Big", url = "https://example.test/big")
        val template = ShareLinkParsers.parseUri(
            "vless://11111111-2222-3333-4444-555555555555@198.51.100.1:443?security=tls#N",
            0,
        )!!
        val profiles = List(250) { i ->
            template.copy(id = "p-$i", name = "Node-$i", subscriptionId = group.id, originalOrder = i)
        }
        val compact = BackupManager.exportToJson(AppSettings(selectedProfileId = "p-0"), listOf(group), profiles, nowMs = 5_000L)
        assertFalse("Large backup (>200 profiles) must use compact JSON without newlines", compact.contains('\n'))
        val restored = BackupManager.parseBackupJson(compact).getOrThrow()
        assertEquals(250, restored.profiles.size)
        assertEquals("p-0", restored.settings.selectedProfileId)
    }
}
