package com.mirage.vpn.core

import android.content.Context
import android.os.SystemClock
import com.mirage.vpn.BuildConfig
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.MirageLogger
import com.mirage.vpn.data.MirageStorage
import com.mirage.vpn.data.SocksCredentials
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.parser.XrayConfigSanitizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CancellationException
import java.io.File
import java.net.HttpURLConnection
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicReference
import java.util.UUID
import kotlin.coroutines.coroutineContext

object LatencyTester {

    const val TEST_URL = "https://www.gstatic.com/generate_204"
    private const val TAG = "Ping"
    private const val XRAY_PING_CONCURRENCY = 10
    private val pendingProbeStops = mutableSetOf<Process>()

    private fun retryProbeStops(): Boolean = synchronized(pendingProbeStops) {
        pendingProbeStops.removeAll { process ->
            runCatching { terminateProcess(process, gracefulMs = 0) }.isSuccess
        }
        pendingProbeStops.isEmpty()
    }

    suspend fun testActiveSocks5(
        context: Context,
        socksPort: Int,
        timeoutMs: Int = 4_500,
    ): Result<Long> = withContext(Dispatchers.IO) {
        runCatching {
            val creds = MirageStorage.readActiveSocksAuth(context)
                ?.takeIf { it.port == socksPort }
                ?: error("Нет данных активной сессии SOCKS5")
            probeEndpoints { url ->
                // Socket.soTimeout alone restarts at every SOCKS/TLS/HTTP read.
                // Close the socket on deadline or cancellation, including during a switch.
                withTimeoutOrNull(timeoutMs.toLong()) {
                    val socket = AtomicReference<Socket>()
                    val job = async(Dispatchers.IO) {
                        performSocksHttp204(creds, timeoutMs, url) {
                            socket.set(it)
                            ensureActive()
                        }
                    }
                    try {
                        job.await()
                    } finally {
                        job.cancel()
                        runCatching { socket.get()?.close() }
                    }
                } ?: throw SocketTimeoutException()
            }
        }
    }

    internal inline fun probeEndpoints(probe: (String) -> Long): Long {
        return try {
            probe(TEST_URL)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            probe("https://cp.cloudflare.com/generate_204")
        }
    }

    private fun performSocksHttp204(creds: SocksCredentials, timeoutMs: Int, url: String = TEST_URL, onSocket: (Socket) -> Unit = {}): Long {
        val startNs = System.nanoTime()
        val resp = Socks5Client.httpGet(
            rawUrl = url,
            creds = creds,
            headers = mapOf("User-Agent" to "NullSpace/${BuildConfig.VERSION_NAME}"),
            timeoutMs = timeoutMs,
            maxBodyBytes = 64 * 1024,
            onSocket = onSocket,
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
            return@withContext PingProbeResult(null, validation.message)
        }

        if (!retryProbeStops()) {
            return@withContext PingProbeResult(null, "Предыдущий процесс проверки Hy2 ещё активен")
        }
        try {
            withTimeoutOrNull(timeoutMs + 2_000L) {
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
                        PingProbeResult(performSocksHttp204(auth, timeoutMs))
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
    ): Map<String, PingProbeResult> {
        if (profiles.isEmpty()) return emptyMap()
        val startMs = SystemClock.elapsedRealtime()
        val allResults = LinkedHashMap<String, PingProbeResult>(profiles.size)

        val xraySlots = Semaphore(XRAY_PING_CONCURRENCY)
        val nativeSlots = Semaphore(maxConcurrency.coerceIn(1, 3))
        coroutineScope {
            profiles.map { profile ->
                async {
                    xraySlots.withPermit {
                        onProfileStarting(setOf(profile.id))
                        val result = try {
                            withContext(Dispatchers.IO) {
                                val plan = planEngine(profile, settings, null, xrayEngine::validateConfig)
                                if (plan.nativeHy2) {
                                    nativeSlots.withPermit {
                                        testHysteria2Profile(context, profile, timeoutSec * 1000)
                                    }
                                } else {
                                    xrayEngine.pingSingle(
                                        plan.config, XrayConfigSanitizer.findPrimaryOutboundTag(plan.config),
                                        timeoutSec, TEST_URL, settings.dnsServer,
                                    )
                                }
                            }
                        } catch (err: Exception) {
                            if (err is CancellationException) throw err
                            PingProbeResult(null, err.message ?: "Ошибка проверки профиля")
                        }
                        coroutineContext.ensureActive()
                        synchronized(allResults) { allResults[profile.id] = result }
                        onBatchResult(mapOf(profile.id to result))
                    }
                }
            }.awaitAll()
        }

        val durationMs = SystemClock.elapsedRealtime() - startMs
        val reachable = allResults.values.count { it.delayMs != null }
        val unreachable = allResults.size - reachable
        MirageLogger.i(
            context,
            TAG,
            "URL-тест завершён",
            mapOf("total" to allResults.size, "reachable" to reachable, "unreachable" to unreachable, "durationMs" to durationMs),
        )
        return allResults
    }
}
