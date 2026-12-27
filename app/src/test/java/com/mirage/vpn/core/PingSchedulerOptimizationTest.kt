package com.mirage.vpn.core

import com.mirage.vpn.data.PingMeasurement
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.PingStatus
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.stand.NetworkStandHarness
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class PingSchedulerOptimizationTest {
    @Test fun offlineScanPreservesLegacySuccessAndNativeTimeoutIsTyped() {
        val profile = makeProfile("a", status = PingStatus.REACHABLE, latencyMs = 81)
        val state = com.mirage.vpn.data.LibraryState(emptyList(), listOf(profile), profile.id)
        val skipped = PingProbeResult(null, outcomeKind = PingOutcomeKind.NO_INTERNET)
        assertEquals(state, com.mirage.vpn.data.SubscriptionManager.applyPingResults(
            state, mapOf(profile.id to skipped), mapOf(profile.id to profile),
        ))
        val timeout = NativeProbeTypedResult(com.mirage.vpn.data.AdaptiveOutcome.TIMEOUT, errorMessage = "SOCKS")
        assertEquals(PingOutcomeKind.TIMEOUT, timeout.toPingProbeResult().resolvedOutcomeKind())
    }

    @Test fun routeChangeOverridesNativeLatency() {
        val result = PingProbeResult(23L, routeStability = PingRouteStability.ROUTE_CHANGED)
        assertEquals(PingOutcomeKind.ROUTE_CHANGED, result.resolvedOutcomeKind())
    }

    @Test fun slowPreparationCannotHoldFirstReadyProfile() = runBlocking {
        val dispatched = CompletableDeferred<Unit>()
        val batches = mutableListOf<Int>()
        withTimeout(2500) {
            runProfilePingBatchV2(
                profiles = listOf(makeProfile("a"), makeProfile("b")),
                scanConfig = PingScanConfig(),
                isDirectNative = { false },
                prepare = {
                    if (it.id == "b") dispatched.await()
                    EnginePlan("{}", false)
                },
                probeNative = { error("unexpected") },
                probeXrayPrimary = {
                    batches.add(it.size)
                    dispatched.complete(Unit)
                    it.map { PingProbeResult(42) }
                },
                failure = { _, e -> throw e },
                onProfileStarting = {},
                onBatchResult = {},
            )
        }
        assertEquals(listOf(1, 1), batches)
    }

    @Test fun retryAfterRouteSwitchIsSuppressed() = runBlocking {
        var route = 1L
        var retries = 0
        val observer = object : PingRouteObserver {
            override fun observe() = PingRouteSnapshot(route, PingNetworkType.WIFI, true, route)
        }
        runProfilePingBatchV2(
            profiles = listOf(makeProfile("a")),
            scanConfig = PingScanConfig(),
            isDirectNative = { false },
            prepare = { EnginePlan("{}", false) },
            probeNative = { error("unexpected") },
            probeXrayPrimary = { listOf(PingProbeResult(null, "timeout")) },
            probeXrayRetry = { retries++; listOf(PingProbeResult(10)) },
            failure = { _, e -> throw e },
            onProfileStarting = {},
            onBatchResult = {},
            onPhaseChange = { if (it == PingBatchPhase.RETRYING) route++ },
            routeObserver = observer,
        )
        assertEquals(0, retries)
    }


    private fun makeProfile(
        id: String,
        favorite: Boolean = false,
        status: PingStatus = PingStatus.UNTESTED,
        latencyMs: Long? = null,
        network: PingNetworkType? = null,
        measuredAtMs: Long = 0L,
    ) = VpnProfile(
        id = id,
        name = "P-$id",
        protocol = ProfileProtocol.VLESS,
        address = "198.18.0.1",
        port = 443,
        rawUri = "",
        configJson = "{}",
        isFavorite = favorite,
        pingStatus = status,
        latencyMs = latencyMs,
        pingMeasurement = if (measuredAtMs > 0L) PingMeasurement(measuredAtMs, network) else null,
    )

    @Test
    fun optimizedFastModeMatrixAcrossSubscriptionSizesAndLossRates() = runBlocking {
        val sizes = listOf(1, 10, 50, 100, 300, 500)
        val scenarios = listOf(
            Triple(0.0, 0.0, 200L),
            Triple(0.10, 0.05, 250L),
            Triple(0.20, 0.10, 300L),
            Triple(0.30, 0.15, 350L),
        )
        val fastConfig = PingScanConfig.forMode(PingScanMode.FAST)
        println("=== OPTIMIZED FAST (batch=3..5, timeout=2s, decoupled retry queue) ===")
        for (size in sizes) {
            for ((loss, timeout, base) in scenarios) {
                val config = NetworkStandHarness.ScenarioConfig(
                    serverCount = size,
                    lossRate = loss,
                    timeoutRate = timeout,
                    baseLatencyMs = base,
                    jitterMs = 80L,
                    configErrorRate = 0.0,
                    secondaryRecoversRate = 0.30,
                    seed = 1000L + size + (loss * 100).toLong(),
                    timeScaleDivisor = 10_000L,
                )
                val profiles = NetworkStandHarness.buildProfiles(size)
                val behaviors = NetworkStandHarness.generateBehaviors(profiles, config)
                val sim = NetworkStandHarness.VirtualBatchSimulator(behaviors, config)
                val seenPrimary = mutableSetOf<String>()
                var primaryDuplicates = 0
                val phases = mutableListOf<PingBatchPhase>()

                val results = runProfilePingBatchV2(
                    profiles = profiles,
                    scanConfig = fastConfig.copy(coalesceWindowMs = 0L),
                    isDirectNative = { false },
                    prepare = sim::prepare,
                    probeNative = { error("no native") },
                    probeXrayPrimary = { batch ->
                        sim.probeBatch(batch, timeoutSec = fastConfig.primaryTimeoutSec, isSecondary = false)
                    },
                    probeXrayRetry = { batch ->
                        sim.probeBatch(batch, timeoutSec = fastConfig.retryTimeoutSec, isSecondary = true)
                    },
                    failure = { _, err -> profilePingFailure(err) },
                    onProfileStarting = {},
                    onBatchResult = { batch ->
                        batch.keys.forEach { if (!seenPrimary.add(it)) primaryDuplicates++ }
                    },
                    onRetryBatchResult = {},
                    onPhaseChange = { phases.add(it) },
                )

                val ok = results.values.count { it.delayMs != null }
                val fail = results.values.count { it.delayMs == null }
                println(
                    "FAST n=$size loss=${(loss * 100).toInt()}% to=${(timeout * 100).toInt()}% " +
                        "totalSimMs=${sim.simTimeMs.get()} firstSimMs=${sim.firstResultSimMs.get()} " +
                        "ok=$ok fail=$fail pCalls=${sim.primaryCalls.get()} sCalls=${sim.secondaryCalls.get()} " +
                        "maxConc=${sim.maxConcurrentCalls.get()} pDup=$primaryDuplicates",
                )
                val failed = behaviors.filterValues { it.primaryFails || it.primaryTimesOut }
                val retries = failed.keys.take((size * fastConfig.maxRetryRatio).toInt().coerceAtLeast(1))
                val expected = behaviors.filter { (id, behavior) ->
                    id !in failed || (id in retries && !behavior.secondaryFails && !behavior.secondaryTimesOut)
                }.keys
                assertEquals(expected, results.filterValues { it.delayMs != null }.keys)
                assertEquals(retries.size, sim.secondaryCalls.get())
                assertEquals(size, ok + fail)
                assertEquals(0, primaryDuplicates)
                assertEquals(1, sim.maxConcurrentCalls.get())
                assertTrue(phases.contains(PingBatchPhase.COMPLETED))
            }
        }
    }

    @Test
    fun retryQueueRunsAfterPrimaryPassWithoutBlockingHealthyServers() = runBlocking {
        val profiles = (0 until 10).map { makeProfile("p$it") }
        val eventOrder = mutableListOf<String>()
        val results = runProfilePingBatchV2(
            profiles = profiles,
            scanConfig = PingScanConfig.forMode(PingScanMode.FAST).copy(coalesceWindowMs = 0L),
            isDirectNative = { false },
            prepare = { EnginePlan(it.id, nativeHy2 = false) },
            probeNative = { error("no native") },
            probeXrayPrimary = { batch ->
                eventOrder.add("primary:${batch.joinToString(",") { it.profile.id }}")
                batch.map { item ->
                    if (item.profile.id == "p0") {
                        PingProbeResult(
                            delayMs = null,
                            error = "context deadline exceeded",
                            outcomeKind = PingOutcomeKind.TIMEOUT,
                            timedOut = true,
                        )
                    } else {
                        PingProbeResult(delayMs = 120L, outcomeKind = PingOutcomeKind.REACHABLE)
                    }
                }
            },
            probeXrayRetry = { batch ->
                eventOrder.add("retry:${batch.joinToString(",") { it.profile.id }}")
                batch.map { PingProbeResult(delayMs = 240L, outcomeKind = PingOutcomeKind.REACHABLE) }
            },
            failure = { _, err -> profilePingFailure(err) },
            onProfileStarting = {},
            onBatchResult = {},
        )
        assertEquals(10, results.size)
        assertEquals(240L, results.getValue("p0").delayMs)
        assertTrue(results.getValue("p0").isRetry)
        // Второй первичный батч (p5..p9) обязан завершиться ДО запуска retry для p0.
        val retryIndex = eventOrder.indexOfFirst { it.startsWith("retry:") }
        assertEquals(2, retryIndex)
    }

    @Test
    fun adaptiveBatchSizeShrinksAfterHeavyTimeoutsAndRecovers() = runBlocking {
        val profiles = (0 until 18).map { makeProfile("a$it") }
        val batchSizes = mutableListOf<Int>()
        runProfilePingBatchV2(
            profiles = profiles,
            scanConfig = PingScanConfig.forMode(PingScanMode.FAST).copy(coalesceWindowMs = 0L),
            isDirectNative = { false },
            prepare = { EnginePlan(it.id, nativeHy2 = false) },
            probeNative = { error("no native") },
            probeXrayPrimary = { batch ->
                batchSizes.add(batch.size)
                val firstBatch = batchSizes.size == 1
                batch.map {
                    if (firstBatch) {
                        PingProbeResult(null, "timeout", outcomeKind = PingOutcomeKind.TIMEOUT, timedOut = true)
                    } else {
                        PingProbeResult(90L, outcomeKind = PingOutcomeKind.REACHABLE)
                    }
                }
            },
            probeXrayRetry = null,
            failure = { _, err -> profilePingFailure(err) },
            onProfileStarting = {},
            onBatchResult = {},
        )
        assertEquals(5, batchSizes[0])
        assertEquals(3, batchSizes[1])
        assertEquals(4, batchSizes[2])
        assertEquals(5, batchSizes[3])
    }

    @Test
    fun networkLossAbortsGracefullyAndPreservesCompletedResults() = runBlocking {
        val profiles = (0 until 10).map { makeProfile("n$it") }
        val online = java.util.concurrent.atomic.AtomicBoolean(true)
        val clock = AtomicLong(1_000L)
        val observer = object : PingRouteObserver {
            override fun observe(): PingRouteSnapshot = if (online.get()) {
                PingRouteSnapshot("wifi", PingNetworkType.WIFI, validated = true, revision = 1L, tracked = true)
            } else {
                PingRouteSnapshot(null, null, validated = false, revision = 2L, tracked = true)
            }
        }
        val phases = mutableListOf<PingBatchPhase>()
        val results = runProfilePingBatchV2(
            profiles = profiles,
            scanConfig = PingScanConfig.forMode(PingScanMode.FAST).copy(
                coalesceWindowMs = 0L,
                maxWaitForNetworkMs = 150L,
            ),
            isDirectNative = { false },
            prepare = { EnginePlan(it.id, nativeHy2 = false) },
            probeNative = { error("no native") },
            probeXrayPrimary = { batch ->
                online.set(false)
                batch.map { PingProbeResult(85L, outcomeKind = PingOutcomeKind.REACHABLE) }
            },
            probeXrayRetry = null,
            failure = { _, err -> profilePingFailure(err) },
            onProfileStarting = {},
            onBatchResult = {},
            onPhaseChange = { phases.add(it) },
            routeObserver = observer,
            networkWaitStepMs = 10L,
            nowMs = { clock.addAndGet(50L) },
        )
        assertTrue(phases.contains(PingBatchPhase.WAITING_NETWORK))
        assertEquals(5, results.values.count { it.delayMs == 85L })
        assertEquals(5, results.values.count { it.outcomeKind == PingOutcomeKind.NO_INTERNET })
    }

    @Test
    fun cancellationStopsBatchPromptlyAndKeepsPrimaryResults() = runBlocking {
        withTimeout(3_000L) {
            val profiles = (0 until 10).map { makeProfile("c$it") }
            val firstPublished = CompletableDeferred<Unit>()
            val secondStarted = CompletableDeferred<Unit>()
            val published = mutableMapOf<String, PingProbeResult>()
            val job = async {
                runProfilePingBatchV2(
                    profiles = profiles,
                    scanConfig = PingScanConfig.forMode(PingScanMode.FAST).copy(coalesceWindowMs = 0L),
                    isDirectNative = { false },
                    prepare = { EnginePlan(it.id, nativeHy2 = false) },
                    probeNative = { error("no native") },
                    probeXrayPrimary = { batch ->
                        if (published.isEmpty()) {
                            batch.map { PingProbeResult(70L, outcomeKind = PingOutcomeKind.REACHABLE) }
                        } else {
                            secondStarted.complete(Unit)
                            CompletableDeferred<List<PingProbeResult>>().await()
                        }
                    },
                    probeXrayRetry = null,
                    failure = { _, err -> profilePingFailure(err) },
                    onProfileStarting = {},
                    onBatchResult = {
                        published.putAll(it)
                        firstPublished.complete(Unit)
                    },
                )
            }
            firstPublished.await()
            secondStarted.await()
            job.cancelAndJoin()
            assertEquals(5, published.size)
            assertTrue(published.values.all { it.delayMs == 70L })
        }
    }

    @Test
    fun configValidationCacheAvoidsDuplicateEntriesAndRespectsLimitAndTtl() {
        val now = AtomicLong(10_000L)
        val cache = ConfigValidationCache(maxEntries = 3, ttlMs = 1_000L, nowMs = now::get)
        cache.put("c1", CoreValidationResult(true, "ok1"))
        cache.put("c2", CoreValidationResult(true, "ok2"))
        cache.put("c3", CoreValidationResult(false, "bad"))
        assertEquals("ok1", cache.get("c1")?.message)
        cache.put("c4", CoreValidationResult(true, "ok4"))
        // c2 должен быть вытеснен как наименее недавно использованный.
        assertNull(cache.get("c2"))
        assertNotNull(cache.get("c1"))
        assertEquals(3, cache.size())
        now.addAndGet(2_000L)
        assertNull(cache.get("c1"))
    }

    @Test
    fun orderPlannerPrioritizesFavoritesThenFreshStableBeforeUntestedAndErrors() {
        val now = 100_000_000L
        val profiles = listOf(
            makeProfile("err", status = PingStatus.CONFIG_ERROR),
            makeProfile("inc", status = PingStatus.INCONCLUSIVE),
            makeProfile("new", status = PingStatus.UNTESTED),
            makeProfile("old", status = PingStatus.REACHABLE, latencyMs = 40L, network = PingNetworkType.CELLULAR, measuredAtMs = now - 10_000L),
            makeProfile("fresh", status = PingStatus.REACHABLE, latencyMs = 80L, network = PingNetworkType.WIFI, measuredAtMs = now - 10_000L),
            makeProfile("fav_new", favorite = true, status = PingStatus.UNTESTED),
            makeProfile("fav_fresh", favorite = true, status = PingStatus.REACHABLE, latencyMs = 110L, network = PingNetworkType.WIFI, measuredAtMs = now - 5_000L),
        )
        val ordered = PingOrderPlanner.prioritize(profiles, PingNetworkType.WIFI, nowMs = now).map { it.id }
        assertEquals(listOf("fav_fresh", "fav_new", "fresh", "old", "new", "inc", "err"), ordered)
    }

    @Test
    fun classifyPingErrorDistinguishesTimeoutFromUnreachable() {
        assertEquals(PingOutcomeKind.TIMEOUT, classifyPingError("context deadline exceeded", PingFailure.INCONCLUSIVE))
        assertEquals(PingOutcomeKind.UNREACHABLE, classifyPingError("connection refused", PingFailure.INCONCLUSIVE))
        assertEquals(PingOutcomeKind.NO_INTERNET, classifyPingError("network is unreachable", PingFailure.INCONCLUSIVE))
        assertEquals(PingOutcomeKind.CONFIG_ERROR, classifyPingError("bad json", PingFailure.CONFIG_ERROR))
        assertEquals(PingOutcomeKind.ROUTE_CHANGED, classifyPingError("ok", PingFailure.INCONCLUSIVE, PingRouteStability.ROUTE_CHANGED))
    }

    @Test
    fun rejectsUnverifiedParallelXrayBatches() {
        var threw = false
        try {
            runBlocking {
                runProfilePingBatchV2(
                    profiles = listOf(makeProfile("x")),
                    scanConfig = PingScanConfig.forMode(PingScanMode.FAST),
                    isDirectNative = { false },
                    prepare = { EnginePlan("x", nativeHy2 = false) },
                    probeNative = { error("no native") },
                    probeXrayPrimary = { listOf(PingProbeResult(10L)) },
                    failure = { _, err -> profilePingFailure(err) },
                    onProfileStarting = {},
                    onBatchResult = {},
                    maxConcurrentXrayBatches = 2,
                )
            }
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
    }
}
