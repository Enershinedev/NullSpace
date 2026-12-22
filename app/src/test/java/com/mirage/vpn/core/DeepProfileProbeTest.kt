package com.mirage.vpn.core

import com.mirage.vpn.data.LibraryState
import com.mirage.vpn.data.PingEngine
import com.mirage.vpn.data.PingMeasurement
import com.mirage.vpn.data.PingMethod
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.PingStatus
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.SocksCredentials
import com.mirage.vpn.data.SubscriptionManager
import com.mirage.vpn.data.VpnProfile
import java.net.SocketTimeoutException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class DeepProfileProbeTest {
    private val profile = VpnProfile("C", "Probe", ProfileProtocol.VLESS, "example.test", 443, "", "{}")
    private val auth = SocksCredentials.generate(12345)
    private val quick = PingMeasurement(1, PingNetworkType.CELLULAR, PingEngine.XRAY, method = PingMethod.URL_TEST)
    private val initial = LibraryState(emptyList(), listOf(profile.copy(id = "A"), profile.copy(id = "B"), profile), "B")
    private fun save(state: LibraryState, result: PingProbeResult) =
        SubscriptionManager.applyPingResults(state, mapOf(profile.id to result), mapOf(profile.id to profile))
    private fun timeout() = ActiveProbe.failure(ProbeStage.CONNECT, SocketTimeoutException())

    private class TestEngine : ProxyCoreEngine {
        override val name = "Temporary Xray"
        var starts = 0
        var stops = 0
        var running = false
        var failStart = false
        var failStop = false

        override suspend fun version() = "fixture"
        override suspend fun validateConfig(config: String) = CoreValidationResult(true, "")
        override fun isRunning() = running

        override suspend fun start(config: String, socksPort: Int): Result<Unit> {
            assertEquals("regular connection config", config)
            assertEquals(12345, socksPort)
            starts++
            running = true
            return if (failStart) Result.failure(IllegalStateException("Start failed")) else Result.success(Unit)
        }

        override suspend fun stop(): Result<Unit> {
            stops++
            if (failStop) return Result.failure(IllegalStateException("Stop failed"))
            running = false
            return Result.success(Unit)
        }
    }

    private suspend fun DeepProfileProbe.check(
        engine: TestEngine,
        awaitSocks: suspend (SocksCredentials) -> Unit = {},
        requireDirectRoute: () -> Unit = {},
        timeoutMs: Long = 12_000,
        probe: suspend (SocksCredentials) -> ActiveProbe,
    ) = run(
        engine,
        prepare = { assertEquals(auth, it); EnginePlan("regular connection config", false) },
        awaitSocks = awaitSocks,
        probe = { assertTrue(engine.running); assertEquals(auth, it); probe(it) },
        requireDirectRoute = requireDirectRoute,
        networkType = { PingNetworkType.CELLULAR },
        hy2ViaXray = null,
        nowMs = { 2L },
        timeoutMs = timeoutMs,
        openPort = { it(auth) },
    )

    @Test fun deepSuccessAfterQuickFailurePersistsFreshLatencyForOneProfile() = runBlocking {
        val engine = TestEngine()
        val endpoints = mutableSetOf<String>()
        val failed = save(initial, PingProbeResult(null, "timeout", quick))
        assertEquals(PingStatus.INCONCLUSIVE, failed.profiles.last().pingStatus)
        assertEquals(quick, failed.profiles.last().pingMeasurement)
        assertNull(failed.profiles.last().latencyMs)
        val result = DeepProfileProbe().check(engine) {
            LatencyTester.probeEndpoints { url ->
                endpoints.add(url)
                if (url == LatencyTester.TEST_URL) timeout() else ActiveProbe.success(142)
            }
        }
        val saved = save(failed, result)
        val checked = saved.profiles.last()
        assertEquals(2, endpoints.size)
        assertEquals(PingStatus.REACHABLE, checked.pingStatus)
        assertEquals(142L, checked.latencyMs)
        assertEquals(quick.copy(measuredAtMs = 2L, method = PingMethod.SOCKS_HTTPS), checked.pingMeasurement)
        assertNull(checked.lastPingError)
        assertEquals("B", saved.selectedProfileId)
        assertEquals(failed.profiles.dropLast(1), saved.profiles.dropLast(1))
        assertEquals(1, engine.stops)
        assertFalse(engine.running)
    }

    @Test fun twoFailedHttpsTargetsPersistInconclusiveAfterStopping() = runBlocking {
        val engine = TestEngine()
        val endpoints = mutableSetOf<String>()
        val result = DeepProfileProbe().check(engine) {
            LatencyTester.probeEndpoints { url -> endpoints.add(url); timeout() }
        }
        val checked = save(initial, result).profiles.last()
        assertEquals(2, endpoints.size)
        assertEquals(PingStatus.INCONCLUSIVE, checked.pingStatus)
        assertEquals(PingMethod.SOCKS_HTTPS, checked.pingMeasurement?.method)
        assertNull(checked.latencyMs)
        assertNotNull(checked.lastPingError)
        assertEquals(1, engine.stops)
        assertFalse(engine.running)
    }

    @Test fun cancellationClosesBothAttemptsAndPreservesSavedQuickResult() = runBlocking {
        withTimeout(3_000) {
            val engine = TestEngine()
            val bothStarted = CompletableDeferred<Unit>()
            val cancelled = mutableSetOf<String>()
            var started = 0
            val previous = save(initial, PingProbeResult(null, "timeout", quick))
            var saved = previous
            val job = async {
                val result = DeepProfileProbe().check(engine) {
                    LatencyTester.probeEndpoints(secondaryDelayMs = 0) { url ->
                        if (++started == 2) bothStarted.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            cancelled.add(url)
                        }
                    }
                }
                saved = save(saved, result)
            }
            bothStarted.await()
            job.cancelAndJoin()
            assertEquals(2, cancelled.size)
            assertEquals(previous, saved)
            assertEquals(1, engine.stops)
            assertFalse(engine.running)
        }
    }

    @Test fun deadlineDuringSocksStartupStillStopsEngine() = runBlocking {
        val engine = TestEngine()
        val result = DeepProfileProbe().check(engine, awaitSocks = { awaitCancellation() }, timeoutMs = 100) {
            error("HTTPS ran before SOCKS was ready")
        }
        assertEquals(PingStatus.INCONCLUSIVE, save(initial, result).profiles.last().pingStatus)
        assertEquals(1, engine.stops)
        assertFalse(engine.running)
    }

    @Test fun partialStartWithUnconfirmedStopBlocksAnotherLaunch() = runBlocking {
        val engine = TestEngine().apply { failStart = true; failStop = true }
        val probe = DeepProfileProbe()
        repeat(2) {
            assertTrue(runCatching { probe.check(engine) { error("Unexpected HTTPS probe") } }.isFailure)
        }
        assertEquals(1, engine.starts)
        assertEquals(1, engine.stops)
    }

    @Test fun invalidConnectionConfigIsSavedSeparatelyWithoutStartingXray() = runBlocking {
        val engine = TestEngine()
        val result = DeepProfileProbe().run(
            engine,
            prepare = { throw ProfileConfigException("Invalid fixture") },
            awaitSocks = { error("Unexpected SOCKS check") },
            probe = { error("Unexpected HTTPS check") },
            requireDirectRoute = {},
            networkType = { null },
            hy2ViaXray = null,
            openPort = { it(auth) },
        )
        val saved = save(initial, result)
        assertEquals(PingStatus.CONFIG_ERROR, saved.profiles.last().pingStatus)
        assertEquals("Invalid fixture", saved.profiles.last().lastPingError)
        assertNull(saved.profiles.last().latencyMs)
        assertEquals(initial.selectedProfileId, saved.selectedProfileId)
        assertEquals(0, engine.starts)
        assertEquals(0, engine.stops)
    }

    @Test fun unverifiableRouteDoesNotStartEngine() = runBlocking {
        val engine = TestEngine()
        val failure = runCatching {
            DeepProfileProbe().check(engine, requireDirectRoute = { throw DeepProbeUnavailable("VPN route") }) {
                error("Unexpected HTTPS probe")
            }
        }
        assertTrue(failure.exceptionOrNull() is DeepProbeUnavailable)
        assertEquals(0, engine.starts)
        assertEquals(0, engine.stops)
    }

    @Test fun runTypedPreservesBothTargetsAndFinishedElapsedBeforeCleanup() = runBlocking {
        val engine = TestEngine()
        var now = 1_000L
        var armed = 0
        var disarmed = 0
        val res = DeepProfileProbe().runTyped(
            engine = engine,
            engineKindForXray = com.mirage.vpn.data.EngineKind.XRAY,
            prepare = { EnginePlan("regular connection config", false) },
            awaitSocks = { _, _ -> now += 120L },
            probeRound = { _, _ ->
                now += 250L
                LatencyTester.probeEndpointsRound(secondaryDelayMs = 0L, nowElapsedMs = { now }) { url ->
                    if (url == LatencyTester.TEST_URL) ActiveProbe.failure(ProbeStage.HTTP, IllegalStateException("HTTP 503"))
                    else ActiveProbe.success(95L)
                }
            },
            requireDirectRoute = {},
            nowElapsedMs = { now },
            openPort = { it(auth) },
            armNativeWatchdog = { armed++ },
            disarmNativeWatchdog = { disarmed++ },
        )
        assertEquals(com.mirage.vpn.data.AdaptiveOutcome.VERIFIED, res.outcome)
        assertEquals(com.mirage.vpn.data.EngineKind.XRAY, res.actualEngine)
        assertNotNull(res.roundResult)
        assertEquals(ProbeVerdict.SUCCESS, res.roundResult?.probe?.verdict)
        assertEquals(1_370L, res.finishedElapsedMs)
        assertEquals(1, engine.starts)
        assertEquals(1, engine.stops)
        assertEquals(armed, disarmed)
        assertTrue(armed >= 3) // isRunning + start + stopChecked
    }

    @Test fun runTypedReturnsNeedsNativeWithoutStartingXray() = runBlocking {
        val engine = TestEngine()
        val res = DeepProfileProbe().runTyped(
            engine = engine,
            engineKindForXray = com.mirage.vpn.data.EngineKind.XRAY_HY2,
            prepare = { EnginePlan("native-hy2", nativeHy2 = true, fallbackReason = "gecko") },
            awaitSocks = { _, _ -> error("Should not await SOCKS") },
            probeRound = { _, _ -> error("Should not probe HTTPS") },
            requireDirectRoute = {},
            openPort = { it(auth) },
        )
        assertEquals(com.mirage.vpn.data.AdaptiveOutcome.NEEDS_NATIVE, res.outcome)
        assertEquals(com.mirage.vpn.data.EngineKind.NATIVE_HY2, res.actualEngine)
        assertEquals(0, engine.starts)
        assertEquals(0, engine.stops)
    }

    @Test fun runTypedBindConflictRetriesDifferentPortAndCleanupFailureBlocksFutureRuns() = runBlocking {
        val portsSeen = mutableListOf<Int>()
        var attempts = 0
        val engine = object : ProxyCoreEngine {
            override val name = "RetryXray"
            var running = false
            var failStop = false
            override suspend fun version() = "fixture"
            override suspend fun validateConfig(config: String) = CoreValidationResult(true, "")
            override fun isRunning() = running
            override suspend fun start(config: String, socksPort: Int): Result<Unit> {
                portsSeen.add(socksPort)
                attempts++
                running = true
                if (attempts == 1) return Result.failure(java.net.BindException("address already in use"))
                return Result.success(Unit)
            }
            override suspend fun stop(): Result<Unit> {
                if (failStop) return Result.failure(IllegalStateException("stuck"))
                running = false
                return Result.success(Unit)
            }
        }
        val probe = DeepProfileProbe()
        val first = probe.runTyped(
            engine = engine,
            engineKindForXray = com.mirage.vpn.data.EngineKind.XRAY,
            prepare = { EnginePlan("cfg", false) },
            awaitSocks = { _, _ -> },
            probeRound = { _, _ ->
                ProbeRoundResult(ActiveProbe.success(42L), null, null, 10L, 52L)
            },
            requireDirectRoute = {},
        )
        assertEquals(com.mirage.vpn.data.AdaptiveOutcome.VERIFIED, first.outcome)
        assertEquals(2, portsSeen.size)
        assertNotEquals(portsSeen[0], portsSeen[1])

        // Now simulate cleanup failure -> subsequent runs must be blocked with CLEANUP_FAILED
        engine.failStop = true
        val second = probe.runTyped(
            engine = engine,
            engineKindForXray = com.mirage.vpn.data.EngineKind.XRAY,
            prepare = { EnginePlan("cfg", false) },
            awaitSocks = { _, _ -> },
            probeRound = { _, _ -> ProbeRoundResult(ActiveProbe.success(10L), null, null, 10L, 20L) },
            requireDirectRoute = {},
        )
        assertEquals(com.mirage.vpn.data.AdaptiveOutcome.CLEANUP_FAILED, second.outcome)
        assertTrue(probe.isCleanupFailed)

        val startsBefore = attempts
        val third = probe.runTyped(
            engine = engine,
            engineKindForXray = com.mirage.vpn.data.EngineKind.XRAY,
            prepare = { error("Must not prepare after cleanup failure") },
            awaitSocks = { _, _ -> },
            probeRound = { _, _ -> error("Must not probe") },
            requireDirectRoute = {},
        )
        assertEquals(com.mirage.vpn.data.AdaptiveOutcome.CLEANUP_FAILED, third.outcome)
        assertEquals(startsBefore, attempts)
    }
}
