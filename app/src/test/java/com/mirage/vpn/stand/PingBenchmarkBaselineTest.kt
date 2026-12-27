package com.mirage.vpn.stand

import com.mirage.vpn.core.LatencyTester
import com.mirage.vpn.core.PingProbeResult
import com.mirage.vpn.core.XrayPingTarget
import com.mirage.vpn.core.PreparedXrayPing
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL

/**
 * Базовые замеры («ДО» оптимизации) на детерминированном стенде:
 * независимая модель прежней очереди (batch=5, timeout=4с, синхронный retry по SECONDARY_TEST_URL внутри батча).
 */
class PingBenchmarkBaselineTest {

    private suspend fun runBaseline(
        serverCount: Int,
        lossRate: Double,
        timeoutRate: Double,
        baseLatencyMs: Long,
        jitterMs: Long = 80L,
    ): NetworkStandHarness.SimulationMetrics {
        val config = NetworkStandHarness.ScenarioConfig(
            serverCount = serverCount,
            lossRate = lossRate,
            timeoutRate = timeoutRate,
            baseLatencyMs = baseLatencyMs,
            jitterMs = jitterMs,
            configErrorRate = 0.0,
            secondaryRecoversRate = 0.30,
            seed = 1000L + serverCount + (lossRate * 100).toLong(),
            timeScaleDivisor = 10_000L,
        )
        val profiles = NetworkStandHarness.buildProfiles(serverCount)
        val behaviors = NetworkStandHarness.generateBehaviors(profiles, config)
        val sim = NetworkStandHarness.VirtualBatchSimulator(behaviors, config)
        val seenIds = mutableSetOf<String>()
        var duplicates = 0
        var published = 0

        val results = linkedMapOf<String, PingProbeResult>()
        var firstFinished = -1L
        for (group in profiles.chunked(5)) {
            val batch = group.map { PreparedXrayPing(it, sim.prepare(it).config) }
            val targets = batch.map { XrayPingTarget(it.config, "proxy") }
            val byId = batch.associateBy { it.config }
            val measured = LatencyTester.pingWithAlternateTarget(targets) { candidates, url ->
                sim.probeBatch(candidates.map { byId.getValue(it.config) }, 4, url != LatencyTester.TEST_URL)
            }
            if (firstFinished < 0L) firstFinished = sim.simTimeMs.get()
            published++
            group.forEachIndexed { index, profile ->
                if (!seenIds.add(profile.id)) duplicates++
                results[profile.id] = measured[index]
            }
        }
        assertEquals(behaviors.filterValues { !it.secondaryFails && !it.secondaryTimesOut }.keys,
            results.filterValues { it.delayMs != null }.keys)

        return NetworkStandHarness.SimulationMetrics(
            serverCount = serverCount,
            lossRate = lossRate,
            totalElapsedSimMs = sim.simTimeMs.get(),
            firstResultSimMs = firstFinished,
            reachableCount = results.values.count { it.delayMs != null },
            unreachableCount = results.values.count { it.delayMs == null },
            configErrorCount = 0,
            primaryCalls = sim.primaryCalls.get(),
            secondaryCalls = sim.secondaryCalls.get(),
            maxConcurrentCalls = sim.maxConcurrentCalls.get(),
            duplicateResultIds = duplicates,
            publishedEvents = published,
        )
    }

    @Test
    fun baselineMatrixAcrossSubscriptionSizesAndLossRates() = runBlocking {
        val sizes = listOf(1, 10, 50, 100, 300, 500)
        val scenarios = listOf(
            Triple(0.0, 0.0, 200L),
            Triple(0.10, 0.05, 250L),
            Triple(0.20, 0.10, 300L),
            Triple(0.30, 0.15, 350L),
        )
        println("=== BASELINE (batch=5, timeout=4s, sync-retry) ===")
        for (size in sizes) {
            for ((loss, timeout, base) in scenarios) {
                val m = runBaseline(size, loss, timeout, base)
                println(
                    "BASELINE n=${m.serverCount} loss=${(loss * 100).toInt()}% to=${(timeout * 100).toInt()}% " +
                        "totalSimMs=${m.totalElapsedSimMs} firstSimMs=${m.firstResultSimMs} " +
                        "ok=${m.reachableCount} fail=${m.unreachableCount} " +
                        "pCalls=${m.primaryCalls} sCalls=${m.secondaryCalls} maxConc=${m.maxConcurrentCalls} dup=${m.duplicateResultIds}",
                )
                assertEquals(size, m.reachableCount + m.unreachableCount)
                assertEquals(0, m.duplicateResultIds)
                assertEquals(1, m.maxConcurrentCalls)
            }
        }
    }

    @Test
    fun realLoopbackHttp204RespondsWithinExpectedBudget() {
        NetworkStandHarness.LocalHttp204Server(responseDelayMs = 25L).use { server ->
            val startNs = System.nanoTime()
            val conn = (URL(server.url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 2_000
                readTimeout = 2_000
                instanceFollowRedirects = false
                requestMethod = "GET"
            }
            val code = conn.responseCode
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            conn.disconnect()
            assertEquals(204, code)
            assertTrue("Expected loopback 204 under 1500ms, got ${elapsedMs}ms", elapsedMs < 1_500L)
            assertEquals(1, server.requestCount.get())
        }
    }
}
