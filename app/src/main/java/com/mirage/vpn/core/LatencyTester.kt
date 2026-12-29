package com.mirage.vpn.core

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import com.mirage.vpn.BuildConfig
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.NullSpaceLogger
import com.mirage.vpn.data.NullSpaceStorage
import com.mirage.vpn.data.PingEngine
import com.mirage.vpn.data.PingMeasurement
import com.mirage.vpn.data.PingMethod
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.SocksCredentials
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.parser.XrayConfigSanitizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.HttpURLConnection
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicReference
import java.util.UUID
import kotlin.coroutines.coroutineContext

object LatencyTester {

    const val TEST_URL = "https://www.gstatic.com/generate_204"
    private const val SECONDARY_TEST_URL = "https://cp.cloudflare.com/generate_204"
    private const val SECONDARY_DELAY_MS = 750L
    private const val TAG = "Ping"
    private val profilePingMutex = Mutex()
    private val deepProfileProbe = DeepProfileProbe()
    private val uiNativeProbe = NativeCandidateProbe(ownerPrefix = "ui")

    internal suspend fun testActiveSocks5(
        context: Context,
        socksPort: Int,
        timeoutMs: Int = 4_500,
    ): ActiveProbe = withContext(Dispatchers.IO) {
        val auth = runCatching { NullSpaceStorage.readActiveSocksAuth(context) }.getOrNull()
        probeActive(auth?.takeIf { it.port == socksPort }, timeoutMs)
    }

    internal suspend fun probeActive(
        creds: SocksCredentials?,
        timeoutMs: Int,
        onAttempt: ((ProbeDestination, ProbeAttemptEvent) -> Unit)? = null,
    ): ActiveProbe = probeRound(
        creds = creds,
        timeoutMs = timeoutMs,
        onAttempt = onAttempt,
    ).probe

    internal suspend fun probeRound(
        creds: SocksCredentials?,
        timeoutMs: Int,
        nowElapsedMs: () -> Long = { System.nanoTime() / 1_000_000L },
        onAttempt: ((ProbeDestination, ProbeAttemptEvent) -> Unit)? = null,
        onOutcome: ((ProbeAttemptOutcome) -> Unit)? = null,
    ): ProbeRoundResult {
        if (creds == null || creds.port !in 1..65535 || creds.username.isBlank() || creds.password.isBlank()) {
            val now = nowElapsedMs()
            val failure = ActiveProbe.failure(ProbeStage.LOCAL, IllegalStateException("Нет данных активной сессии SOCKS5"))
            val outcome = failure.toAttemptOutcome(ProbeDestination.PRIMARY)
            onOutcome?.invoke(outcome)
            return ProbeRoundResult(
                probe = failure,
                primary = outcome,
                secondary = null,
                startedElapsedMs = now,
                finishedElapsedMs = now,
            )
        }
        return probeEndpointsRound(
            nowElapsedMs = nowElapsedMs,
            onAttempt = onAttempt,
            onOutcome = onOutcome,
        ) { url ->
            val stage = AtomicReference(ProbeStage.LOCAL)
            try {
                // A socket read timeout restarts on every read. Also bound the whole attempt.
                val ms = withTimeoutOrNull(timeoutMs.toLong()) {
                    val socket = AtomicReference<Socket>()
                    awaitProbeIo(close = { runCatching { socket.get()?.close() } }) {
                        performSocksHttp204(creds, timeoutMs, url, stage::set) {
                            socket.set(it)
                            ensureActive()
                        }
                    }
                } ?: throw SocketTimeoutException()
                ActiveProbe.success(ms)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ActiveProbe.failure(stage.get(), e)
            }
        }
    }

    // Only await() delivers I/O errors. An exception raised by close after cancellation
    // must not replace the outer timeout with a spurious TLS or transport failure.
    internal suspend fun awaitProbeIo(close: () -> Unit, request: suspend CoroutineScope.() -> Long): Long =
        supervisorScope {
            val job = async(Dispatchers.IO) { request() }
            try {
                job.await()
            } finally {
                job.cancel()
                close()
            }
        }

    internal suspend fun probeEndpoints(
        secondaryDelayMs: Long = SECONDARY_DELAY_MS,
        onAttempt: ((ProbeDestination, ProbeAttemptEvent) -> Unit)? = null,
        probe: suspend (String) -> ActiveProbe,
    ): ActiveProbe = probeEndpointsRound(
        secondaryDelayMs = secondaryDelayMs,
        onAttempt = onAttempt,
        probe = probe,
    ).probe

    internal suspend fun probeEndpointsRound(
        secondaryDelayMs: Long = SECONDARY_DELAY_MS,
        nowElapsedMs: () -> Long = { System.nanoTime() / 1_000_000L },
        onAttempt: ((ProbeDestination, ProbeAttemptEvent) -> Unit)? = null,
        onOutcome: ((ProbeAttemptOutcome) -> Unit)? = null,
        probe: suspend (String) -> ActiveProbe,
    ): ProbeRoundResult {
        val startedElapsedMs = nowElapsedMs()
        val primaryOutcome = AtomicReference<ProbeAttemptOutcome?>(null)
        val secondaryOutcome = AtomicReference<ProbeAttemptOutcome?>(null)

        fun record(outcome: ProbeAttemptOutcome) {
            val targetRef = if (outcome.destination == ProbeDestination.PRIMARY) primaryOutcome else secondaryOutcome
            if (targetRef.compareAndSet(null, outcome)) {
                onOutcome?.invoke(outcome)
            }
        }

        val finalProbe = coroutineScope {
            suspend fun attempt(destination: ProbeDestination, url: String): ActiveProbe {
                onAttempt?.invoke(destination, ProbeAttemptEvent.STARTED)
                val result = try {
                    val response = probe(url)
                    // Closing a cancelled socket may surface as an ordinary I/O error.
                    currentCoroutineContext().ensureActive()
                    response.copy(destination = destination)
                } catch (e: CancellationException) {
                    record(ProbeAttemptOutcome.cancelled(destination))
                    onAttempt?.invoke(destination, ProbeAttemptEvent.CANCELLED)
                    throw e
                }
                val outcome = result.toAttemptOutcome(destination)
                record(outcome)
                if (onAttempt != null) onAttempt(destination, outcome.attemptEvent())
                return result
            }

            val primary = async { attempt(ProbeDestination.PRIMARY, TEST_URL) }
            val early = withTimeoutOrNull(secondaryDelayMs) { primary.await() }
            if (early?.verdict == ProbeVerdict.SUCCESS || early?.verdict == ProbeVerdict.LOCAL) {
                return@coroutineScope early
            }
            // Once both attempts are underway only a success can stop the other attempt.
            val secondary = async { attempt(ProbeDestination.SECONDARY, SECONDARY_TEST_URL) }
            try {
                select {
                    primary.onAwait { result ->
                        if (result.verdict == ProbeVerdict.SUCCESS) result
                        else combineProbes(result, secondary.await())
                    }
                    secondary.onAwait { result ->
                        if (result.verdict == ProbeVerdict.SUCCESS) result
                        else combineProbes(primary.await(), result)
                    }
                }
            } finally {
                primary.cancel()
                secondary.cancel()
            }
        }

        val finishedElapsedMs = nowElapsedMs().coerceAtLeast(startedElapsedMs)
        return ProbeRoundResult(
            probe = finalProbe,
            primary = primaryOutcome.get(),
            secondary = secondaryOutcome.get(),
            startedElapsedMs = startedElapsedMs,
            finishedElapsedMs = finishedElapsedMs,
            cancelled = false,
        )
    }

    private fun combineProbes(primary: ActiveProbe, secondary: ActiveProbe): ActiveProbe = when {
        secondary.verdict == ProbeVerdict.SUCCESS -> secondary
        primary.verdict == ProbeVerdict.SUCCESS || primary.verdict == ProbeVerdict.LOCAL -> primary
        // A target error rules out two independent transport failures.
        primary.verdict == ProbeVerdict.TARGET && secondary.verdict == ProbeVerdict.TRANSPORT -> primary
        else -> secondary
    }

    private fun performSocksHttp204(
        creds: SocksCredentials, timeoutMs: Int, url: String = TEST_URL,
        onStage: (ProbeStage) -> Unit = {}, onSocket: (Socket) -> Unit = {},
    ): Long {
        val startNs = System.nanoTime()
        val resp = Socks5Client.httpGet(
            rawUrl = url,
            creds = creds,
            headers = mapOf("User-Agent" to "NullSpace/${BuildConfig.VERSION_NAME}"),
            timeoutMs = timeoutMs,
            statusOnly = true,
            onSocket = onSocket,
            onStage = onStage,
        )
        check(resp.statusCode == HttpURLConnection.HTTP_NO_CONTENT) {
            "HTTP ${resp.statusCode} (ожидался 204)"
        }
        return ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
    }

    suspend fun testHysteria2Profile(
        context: Context,
        profile: VpnProfile,
        timeoutMs: Int = 4_500,
    ): PingProbeResult {
        val bin = File(context.applicationInfo.nativeLibraryDir, "libhysteria2.so")
        return uiNativeProbe.runTyped(
            binaryFile = bin,
            cacheDir = context.cacheDir,
            rawConfigJson = profile.configJson,
            totalTimeoutMs = timeoutMs + SECONDARY_DELAY_MS + 2_000L,
            socksTimeoutMs = 1_500L,
            httpTimeoutMs = timeoutMs.toLong(),
            nowElapsedMs = SystemClock::elapsedRealtime,
        ).toPingProbeResult()
    }

    suspend fun testProfiles(
        context: Context,
        xrayEngine: XrayCoreEngine,
        profiles: List<VpnProfile>,
        settings: AppSettings,
        maxConcurrency: Int = 5,
        timeoutSec: Int = 4,
        onProfileStarting: (Set<String>) -> Unit = {},
        onBatchResult: (Map<String, PingProbeResult>) -> Unit = {},
    ): Map<String, PingProbeResult> = testProfilesInternal(
        context = context,
        xrayEngine = xrayEngine,
        profiles = profiles,
        settings = settings,
        maxConcurrency = maxConcurrency,
        timeoutSec = timeoutSec,
        onProfileStarting = onProfileStarting,
        onBatchResult = onBatchResult,
        routeObserver = null,
    )

    internal suspend fun testProfilesWithMode(
        context: Context,
        xrayEngine: XrayCoreEngine,
        profiles: List<VpnProfile>,
        settings: AppSettings,
        mode: PingScanMode = PingScanMode.FAST,
        maxConcurrency: Int = 2,
        onProfileStarting: (Set<String>) -> Unit = {},
        onBatchResult: (Map<String, PingProbeResult>) -> Unit = {},
        onRetryBatchResult: (Map<String, PingProbeResult>) -> Unit = onBatchResult,
        onPhaseChange: (PingBatchPhase) -> Unit = {},
        routeObserver: PingRouteObserver? = null,
        qualityScoreOf: ((VpnProfile) -> Double?)? = null,
    ): Map<String, PingProbeResult> = testProfilesInternal(
        context = context,
        xrayEngine = xrayEngine,
        profiles = profiles,
        settings = settings,
        maxConcurrency = maxConcurrency,
        timeoutSec = PingScanConfig.forMode(mode, maxConcurrency).primaryTimeoutSec,
        onProfileStarting = onProfileStarting,
        onBatchResult = onBatchResult,
        onRetryBatchResult = onRetryBatchResult,
        onPhaseChange = onPhaseChange,
        routeObserver = routeObserver,
        scanConfig = PingScanConfig.forMode(mode, maxConcurrency),
        qualityScoreOf = qualityScoreOf,
    )

    internal suspend fun testProfilesInternal(
        context: Context,
        xrayEngine: XrayCoreEngine,
        profiles: List<VpnProfile>,
        settings: AppSettings,
        maxConcurrency: Int = 5,
        timeoutSec: Int = 4,
        onProfileStarting: (Set<String>) -> Unit = {},
        onBatchResult: (Map<String, PingProbeResult>) -> Unit = {},
        onRetryBatchResult: (Map<String, PingProbeResult>) -> Unit = onBatchResult,
        onPhaseChange: (PingBatchPhase) -> Unit = {},
        routeObserver: PingRouteObserver? = null,
        scanConfig: PingScanConfig? = null,
        qualityScoreOf: ((VpnProfile) -> Double?)? = null,
    ): Map<String, PingProbeResult> = profilePingMutex.withLock {
        if (profiles.isEmpty()) {
            onPhaseChange(PingBatchPhase.COMPLETED)
            return@withLock emptyMap()
        }
        val admissionLease = ProbeAdmission.forContext(context).tryAcquire()
            ?: throw DeepProbeUnavailable("Выполняется фоновая проверка резерва. Повторите попытку позже")
        try {
            val startMs = SystemClock.elapsedRealtime()
            val effectiveConfig = scanConfig ?: PingScanConfig(
                mode = if (timeoutSec <= 2) PingScanMode.FAST else PingScanMode.DEEP,
                primaryTimeoutSec = timeoutSec.coerceIn(1, 10),
                retryTimeoutSec = timeoutSec.coerceIn(1, 10),
                retryOnAlternate = true,
                xrayBatchSize = XRAY_PING_BATCH_SIZE,
                minXrayBatchSize = 3,
                nativeWorkerCount = maxConcurrency.coerceIn(1, 3),
                coalesceWindowMs = 60L,
            )
            fun hy2Option(profile: VpnProfile) = settings.hy2ViaXray.takeIf { profile.protocol == ProfileProtocol.HYSTERIA2 }
            val ownedTracker = if (routeObserver == null) PingNetworkTracker(context) else null
            val network = routeObserver ?: ownedTracker!!
            suspend fun runXrayBatch(
                batch: List<PreparedXrayPing>,
                url: String,
                batchTimeoutSec: Int,
            ): List<PingProbeResult> {
                val before = network.observe()
                val targets = withContext(Dispatchers.IO) {
                    batch.map { item ->
                        XrayPingTarget(item.config, XrayConfigSanitizer.findPrimaryOutboundTag(item.config))
                    }
                }
                val results = xrayEngine.pingBatch(targets, batchTimeoutSec, url, settings.dnsServer)
                val atMs = System.currentTimeMillis()
                val after = network.observe()
                val stability = before.compareWith(after)
                val type = if (stability == PingRouteStability.STABLE_KNOWN) after.type else null
                return results.mapIndexed { i, result ->
                    val kind = result.resolvedOutcomeKind().let { k ->
                        if (stability == PingRouteStability.ROUTE_CHANGED) PingOutcomeKind.ROUTE_CHANGED else k
                    }
                    result.copy(
                        measurement = PingMeasurement(atMs, type, PingEngine.XRAY, hy2Option(batch[i].profile), PingMethod.URL_TEST),
                        routeStability = stability,
                        routeSnapshot = after,
                        outcomeKind = kind,
                        timedOut = result.timedOut || kind == PingOutcomeKind.TIMEOUT,
                    )
                }
            }
            val allResults = try {
                val orderedProfiles = withContext(Dispatchers.Default) {
                    PingOrderPlanner.prioritize(profiles, network.observe().type, qualityScoreOf = qualityScoreOf)
                }
                withContext(Dispatchers.Default) {
                    runProfilePingBatchV2(
                        profiles = orderedProfiles,
                        scanConfig = effectiveConfig,
                        isDirectNative = { it.protocol == ProfileProtocol.HYSTERIA2 && !settings.hy2ViaXray },
                        prepare = { profile ->
                            withContext(Dispatchers.IO) { planEngine(profile, settings, null, xrayEngine::validateConfig) }
                        },
                        probeNative = { profile ->
                            measurePing(network, PingEngine.NATIVE_HY2, hy2Option(profile)) {
                                testHysteria2Profile(context, profile, effectiveConfig.primaryTimeoutSec * 1000)
                            }
                        },
                        probeXrayPrimary = { batch ->
                            runXrayBatch(batch, TEST_URL, effectiveConfig.primaryTimeoutSec)
                        },
                        probeXrayRetry = if (effectiveConfig.retryOnAlternate) {
                            { batch -> runXrayBatch(batch, SECONDARY_TEST_URL, effectiveConfig.retryTimeoutSec) }
                        } else {
                            null
                        },
                        failure = { profile, error ->
                            val base = profilePingFailure(error)
                            val snapshot = network.observe()
                            val kind = classifyPingError(base.error, base.failure)
                            base.copy(
                                measurement = PingMeasurement(
                                    measuredAtMs = System.currentTimeMillis(),
                                    networkType = snapshot.type.takeIf { base.failure != PingFailure.CONFIG_ERROR && snapshot.validated },
                                    hy2ViaXray = hy2Option(profile),
                                    method = PingMethod.URL_TEST,
                                ),
                                routeStability = null,
                                routeSnapshot = snapshot,
                                outcomeKind = kind,
                                timedOut = kind == PingOutcomeKind.TIMEOUT,
                            )
                        },
                        onProfileStarting = onProfileStarting,
                        onBatchResult = onBatchResult,
                        onRetryBatchResult = onRetryBatchResult,
                        onPhaseChange = onPhaseChange,
                        routeObserver = network,
                    )
                }
            } finally {
                ownedTracker?.close()
            }

            val durationMs = SystemClock.elapsedRealtime() - startMs
            val reachable = allResults.values.count { it.resolvedOutcomeKind() == PingOutcomeKind.REACHABLE }
            val unreachable = allResults.size - reachable
            NullSpaceLogger.i(
                context,
                TAG,
                "URL-тест завершён",
                mapOf(
                    "mode" to effectiveConfig.mode.name,
                    "total" to allResults.size,
                    "reachable" to reachable,
                    "unreachable" to unreachable,
                    "durationMs" to durationMs,
                ),
            )
            allResults
        } finally {
            admissionLease.close()
        }
    }

    internal suspend fun testProfileDeep(
        context: Context,
        engine: XrayCoreEngine,
        profile: VpnProfile,
        settings: AppSettings,
    ): PingProbeResult = profilePingMutex.withLock {
        val admissionLease = ProbeAdmission.forContext(context).tryAcquire()
            ?: throw DeepProbeUnavailable("Выполняется фоновая проверка резерва. Повторите попытку позже")
        try {
            withContext(Dispatchers.IO) {
                // The UI process shares the app UID excluded by CoreVpnService in both TUN modes.
                check(Application.getProcessName() == context.packageName)
                val manager = context.getSystemService(ConnectivityManager::class.java)
                    ?: throw DeepProbeUnavailable("Не удалось определить доступную сеть")
                PingNetworkTracker(context).use { network ->
                    val before = network.observe()
                    var finalSnapshot = before
                    var finalStability = PingRouteStability.STABLE_UNKNOWN
                    val probeResult = deepProfileProbe.run(
                        engine = engine,
                        prepare = { auth ->
                            engine.ensureBootstrapDnsForUiProcess(settings.dnsServer)
                            planEngine(profile, settings, auth, engine::validateConfig)
                        },
                        awaitSocks = { auth ->
                            awaitAuthenticatedSocks(
                                timeoutMs = 4_000,
                                nowMs = SystemClock::elapsedRealtime,
                                checkEngine = { check(engine.isRunning()) { "Временный Xray остановился" } },
                                authenticate = { Socks5Client.checkReady(auth, it) },
                            )
                        },
                        probe = { auth -> probeActive(auth, 4_500) },
                        requireDirectRoute = {
                            // Do not infer direct access from the absence of a local VPN session.
                            val active = manager.activeNetwork
                            val caps = active?.let { manager.getNetworkCapabilities(it) }
                            if (caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) != true ||
                                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                            ) {
                                throw DeepProbeUnavailable("Для глубокой проверки нужна сеть вне VPN")
                            }
                        },
                        networkType = {
                            val after = network.observe()
                            finalSnapshot = after
                            finalStability = before.compareWith(after)
                            if (finalStability == PingRouteStability.STABLE_KNOWN) after.type else null
                        },
                        hy2ViaXray = settings.hy2ViaXray.takeIf { profile.protocol == ProfileProtocol.HYSTERIA2 },
                    )
                    val after = network.observe()
                    val stability = if (finalStability == PingRouteStability.ROUTE_CHANGED) {
                        PingRouteStability.ROUTE_CHANGED
                    } else {
                        before.compareWith(after)
                    }
                    val type = if (stability == PingRouteStability.STABLE_KNOWN) after.type else null
                    probeResult.copy(
                        measurement = probeResult.measurement?.copy(networkType = type),
                        routeStability = stability,
                        routeSnapshot = after,
                    )
                }
            }
        } finally {
            admissionLease.close()
        }
    }

    internal suspend fun pingWithAlternateTarget(
        targets: List<XrayPingTarget>,
        ping: suspend (List<XrayPingTarget>, String) -> List<PingProbeResult>,
    ): List<PingProbeResult> {
        val results = ping(targets, TEST_URL).toMutableList()
        val failed = results.indices.filter { results[it].delayMs == null && results[it].failure != PingFailure.CONFIG_ERROR }
        if (failed.isEmpty()) return results
        coroutineContext.ensureActive()
        val retried = try {
            ping(failed.map { targets[it] }, SECONDARY_TEST_URL)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return results
        }
        failed.forEachIndexed { index, original ->
            if (retried[index].delayMs != null) results[original] = retried[index]
        }
        return results
    }

    internal suspend fun measurePing(
        network: PingRouteObserver,
        engine: PingEngine,
        hy2ViaXray: Boolean?,
        nowMs: () -> Long = System::currentTimeMillis,
        probe: suspend () -> PingProbeResult,
    ): PingProbeResult {
        val before = network.observe()
        val result = probe()
        val after = network.observe()
        val stability = before.compareWith(after)
        val type = if (stability == PingRouteStability.STABLE_KNOWN) after.type else null
        return result.copy(
            measurement = PingMeasurement(nowMs(), type, engine, hy2ViaXray, PingMethod.SOCKS_HTTPS),
            routeStability = stability,
            routeSnapshot = after,
        )
    }
}

internal fun profilePingFailure(error: Exception): PingProbeResult = PingProbeResult(
    null,
    error.message ?: "Ошибка проверки профиля",
    failure = if (error is ProfileConfigException) PingFailure.CONFIG_ERROR else PingFailure.INCONCLUSIVE,
)
