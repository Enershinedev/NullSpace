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
    private val pendingProbeStops = mutableSetOf<Process>()

    private fun retryProbeStops(): Boolean = synchronized(pendingProbeStops) {
        pendingProbeStops.removeAll { process ->
            runCatching { terminateProcess(process, gracefulMs = 0) }.isSuccess
        }
        pendingProbeStops.isEmpty()
    }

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
    ): PingProbeResult = withContext(Dispatchers.IO) {
        val bin = File(context.applicationInfo.nativeLibraryDir, "libhysteria2.so")
        if (!bin.exists()) {
            return@withContext PingProbeResult(null, "Бинарник Hysteria 2 не найден")
        }
        val validation = Hysteria2ConfigHelper.validate(profile.configJson)
        if (!validation.ok) {
            return@withContext PingProbeResult(null, validation.message, failure = PingFailure.CONFIG_ERROR)
        }

        if (!retryProbeStops()) {
            return@withContext PingProbeResult(null, "Предыдущий процесс проверки Hy2 ещё активен")
        }
        try {
            withTimeoutOrNull(timeoutMs + SECONDARY_DELAY_MS + 2_000L) {
                withSocksPort { auth ->
                    val dir = hy2Directory(context.cacheDir, probe = true)
                    val file = File(dir, "probe_${UUID.randomUUID()}.json")
                    var proc: Process? = null
                    try {
                        file.writeText(Hysteria2ConfigHelper.prepareConfig(profile.configJson, auth.port, auth))
                        val child = ProcessBuilder(bin.absolutePath, "-c", file.absolutePath, "--disable-update-check", "client")
                            .redirectErrorStream(true).start()
                        proc = child
                        val conflict = java.util.concurrent.atomic.AtomicBoolean()
                        val reader = kotlin.concurrent.thread(isDaemon = true) {
                            runCatching {
                                child.inputStream.bufferedReader().useLines { lines ->
                                    lines.forEach { if (isBindConflict(it)) conflict.set(true) }
                                }
                            }
                        }
                        val until = SystemClock.elapsedRealtime() + 1_500L
                        while (true) {
                            coroutineContext.ensureActive()
                            if (!child.isAlive) {
                                reader.join(250)
                                error(if (conflict.get()) "SOCKS5: EADDRINUSE" else "Процесс Hysteria 2 завершился")
                            }
                            if (runCatching { Socks5Client.checkReady(auth) }.isSuccess) break
                            check(SystemClock.elapsedRealtime() < until) { "SOCKS5 не подтвердил авторизацию" }
                            delay(60)
                        }
                        probeActive(auth, timeoutMs).result.fold(
                            onSuccess = { PingProbeResult(it) },
                            onFailure = { PingProbeResult(null, it.message ?: "Не удалось проверить HTTPS-цели") },
                        )
                    } finally {
                        withContext(NonCancellable) {
                            file.delete()
                            proc?.let { p ->
                                try {
                                    terminateProcess(p, gracefulMs = 300)
                                } catch (err: Exception) {
                                    synchronized(pendingProbeStops) { pendingProbeStops.add(p) }
                                    throw IllegalStateException("Не подтверждена остановка проверки Hy2", err)
                                }
                            }
                        }
                    }
                }
            } ?: PingProbeResult(null, "Таймаут проверки Hysteria 2")
        } catch (err: Exception) {
            if (err is CancellationException) throw err
            PingProbeResult(null, err.message ?: "Ошибка проверки Hysteria 2")
        }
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
    ): Map<String, PingProbeResult> = profilePingMutex.withLock {
        if (profiles.isEmpty()) return@withLock emptyMap()
        val admissionLease = ProbeAdmission.forContext(context).tryAcquire()
            ?: throw DeepProbeUnavailable("Выполняется фоновая проверка резерва. Повторите попытку позже")
        try {
            val startMs = SystemClock.elapsedRealtime()
            fun hy2Option(profile: VpnProfile) = settings.hy2ViaXray.takeIf { profile.protocol == ProfileProtocol.HYSTERIA2 }
            val allResults = PingNetworkTracker(context).use { network ->
                runProfilePingBatch(
                    profiles = profiles,
                    nativeWorkerCount = maxConcurrency.coerceIn(1, 3),
                    isDirectNative = { it.protocol == ProfileProtocol.HYSTERIA2 && !settings.hy2ViaXray },
                    prepare = { profile ->
                        withContext(Dispatchers.IO) { planEngine(profile, settings, null, xrayEngine::validateConfig) }
                    },
                    probeNative = { profile ->
                        measurePing(network, PingEngine.NATIVE_HY2, hy2Option(profile)) {
                            testHysteria2Profile(context, profile, timeoutSec * 1000)
                        }
                    },
                    probeXray = { batch ->
                        val before = network.observe()
                        val targets = withContext(Dispatchers.IO) {
                            batch.map { item ->
                                XrayPingTarget(item.config, XrayConfigSanitizer.findPrimaryOutboundTag(item.config))
                            }
                        }
                        val results = pingWithAlternateTarget(targets) { candidates, url ->
                            xrayEngine.pingBatch(candidates, timeoutSec, url, settings.dnsServer)
                        }
                        val atMs = System.currentTimeMillis()
                        val type = before?.takeIf { it == network.observe() }?.type
                        results.mapIndexed { i, result ->
                            result.copy(measurement = PingMeasurement(atMs, type, PingEngine.XRAY, hy2Option(batch[i].profile), PingMethod.URL_TEST))
                        }
                    },
                    failure = { profile, error ->
                        profilePingFailure(error).copy(
                            measurement = PingMeasurement(System.currentTimeMillis(), hy2ViaXray = hy2Option(profile), method = PingMethod.URL_TEST),
                        )
                    },
                    onProfileStarting = onProfileStarting,
                    onBatchResult = onBatchResult,
                )
            }

            val durationMs = SystemClock.elapsedRealtime() - startMs
            val reachable = allResults.values.count { it.delayMs != null }
            val unreachable = allResults.size - reachable
            NullSpaceLogger.i(
                context,
                TAG,
                "URL-тест завершён",
                mapOf("total" to allResults.size, "reachable" to reachable, "unreachable" to unreachable, "durationMs" to durationMs),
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
                    deepProfileProbe.run(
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
                                authenticate = { Socks5Client.checkReady(auth) },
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
                        networkType = { before?.takeIf { it == network.observe() }?.type },
                        hy2ViaXray = settings.hy2ViaXray.takeIf { profile.protocol == ProfileProtocol.HYSTERIA2 },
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

    private suspend fun measurePing(
        network: PingNetworkTracker,
        engine: PingEngine,
        hy2ViaXray: Boolean?,
        probe: suspend () -> PingProbeResult,
    ): PingProbeResult {
        val before = network.observe()
        val result = probe()
        val type = before?.takeIf { it == network.observe() }?.type
        return result.copy(measurement = PingMeasurement(System.currentTimeMillis(), type, engine, hy2ViaXray, PingMethod.SOCKS_HTTPS))
    }
}

internal fun profilePingFailure(error: Exception): PingProbeResult = PingProbeResult(
    null,
    error.message ?: "Ошибка проверки профиля",
    failure = if (error is ProfileConfigException) PingFailure.CONFIG_ERROR else PingFailure.INCONCLUSIVE,
)
