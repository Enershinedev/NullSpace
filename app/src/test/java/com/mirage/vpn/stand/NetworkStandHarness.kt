package com.mirage.vpn.stand

import com.mirage.vpn.core.EnginePlan
import com.mirage.vpn.core.PingFailure
import com.mirage.vpn.core.PingProbeResult
import com.mirage.vpn.core.PreparedXrayPing
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.VpnProfile
import kotlinx.coroutines.delay
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * Детерминированный стенд для моделирования сетевых условий при массовом URL-тесте,
 * восстановлении соединения и проверке жизненного цикла.
 * Поддерживает два режима:
 *  - синтетические задержки и потери (по управляемому seed);
 *  - реальный локальный HTTP 204 loopback-сервер для измерения накладных расходов JVM/HTTP.
 */
internal object NetworkStandHarness {

    data class ProfileBehavior(
        val primaryDelayMs: Long,
        val primaryFails: Boolean,
        val primaryTimesOut: Boolean = false,
        val secondaryDelayMs: Long = primaryDelayMs,
        val secondaryFails: Boolean = primaryFails,
        val secondaryTimesOut: Boolean = primaryTimesOut,
        val configError: Boolean = false,
    )

    data class ScenarioConfig(
        val serverCount: Int,
        val lossRate: Double,
        val baseLatencyMs: Long,
        val jitterMs: Long = 0L,
        val timeoutRate: Double = 0.0,
        val configErrorRate: Double = 0.0,
        val secondaryRecoversRate: Double = 0.35,
        val seed: Long = 42L,
        val timeScaleDivisor: Long = 20L,
    )

    data class SimulationMetrics(
        val serverCount: Int,
        val lossRate: Double,
        val totalElapsedSimMs: Long,
        val firstResultSimMs: Long,
        val reachableCount: Int,
        val unreachableCount: Int,
        val configErrorCount: Int,
        val primaryCalls: Int,
        val secondaryCalls: Int,
        val maxConcurrentCalls: Int,
        val duplicateResultIds: Int,
        val publishedEvents: Int,
    )

    fun buildProfiles(count: Int, favoriteEvery: Int = 10): List<VpnProfile> =
        List(count) { i ->
            VpnProfile(
                id = "srv_${i.toString().padStart(4, '0')}",
                name = "Stand Server ${i + 1}",
                protocol = ProfileProtocol.VLESS,
                address = "198.18.0.${(i % 250) + 1}",
                port = 443,
                rawUri = "",
                configJson = """{"outbounds":[{"tag":"proxy","protocol":"vless"}]}""",
                isFavorite = favoriteEvery > 0 && i % favoriteEvery == 0,
                originalOrder = i,
            )
        }

    fun generateBehaviors(
        profiles: List<VpnProfile>,
        config: ScenarioConfig,
    ): Map<String, ProfileBehavior> {
        val rng = Random(config.seed)
        return profiles.associate { profile ->
            val configErr = config.configErrorRate > 0.0 && rng.nextDouble() < config.configErrorRate
            val jitter = if (config.jitterMs > 0L) rng.nextLong(-config.jitterMs, config.jitterMs + 1) else 0L
            val baseDelay = (config.baseLatencyMs + jitter).coerceAtLeast(10L)
            val roll = rng.nextDouble()
            val primaryTimesOut = !configErr && roll < config.timeoutRate
            val primaryFails = !configErr && !primaryTimesOut && roll < (config.timeoutRate + config.lossRate)
            val secondaryRecovers = (primaryFails || primaryTimesOut) && rng.nextDouble() < config.secondaryRecoversRate
            profile.id to ProfileBehavior(
                primaryDelayMs = baseDelay,
                primaryFails = primaryFails,
                primaryTimesOut = primaryTimesOut,
                secondaryDelayMs = if (secondaryRecovers) (baseDelay * 1.15).toLong() else baseDelay,
                secondaryFails = if (secondaryRecovers) false else primaryFails,
                secondaryTimesOut = if (secondaryRecovers) false else primaryTimesOut,
                configError = configErr,
            )
        }
    }

    /**
     * Виртуальные часы для детерминированной симуляции длительных батчей без реального сна по 30+ секунд.
     * Моделирует время как max времени ответа внутри одного синхронного вызова pingBatch (как в libXray v26.11.9).
     */
    class VirtualBatchSimulator(
        private val behaviors: Map<String, ProfileBehavior>,
        private val config: ScenarioConfig,
        private val networkAvailable: () -> Boolean = { true },
    ) {
        val simTimeMs = AtomicLong(0L)
        val firstResultSimMs = AtomicLong(-1L)
        val primaryCalls = AtomicInteger(0)
        val secondaryCalls = AtomicInteger(0)
        val activeCalls = AtomicInteger(0)
        val maxConcurrentCalls = AtomicInteger(0)

        fun prepare(profile: VpnProfile): EnginePlan {
            val behavior = behaviors.getValue(profile.id)
            if (behavior.configError) {
                throw com.mirage.vpn.core.ProfileConfigException("Invalid stand config")
            }
            return EnginePlan(profile.id, nativeHy2 = false)
        }

        suspend fun probeBatch(
            items: List<PreparedXrayPing>,
            timeoutSec: Int,
            isSecondary: Boolean,
        ): List<PingProbeResult> {
            val current = activeCalls.incrementAndGet()
            maxConcurrentCalls.accumulateAndGet(current, ::maxOf)
            try {
                if (isSecondary) secondaryCalls.addAndGet(items.size) else primaryCalls.addAndGet(items.size)
                val timeoutMs = timeoutSec * 1000L
                val batchWallMs = if (!networkAvailable()) {
                    50L
                } else {
                    items.maxOfOrNull { item ->
                        val b = behaviors.getValue(item.config)
                        val timesOut = if (isSecondary) b.secondaryTimesOut else b.primaryTimesOut
                        val delayMs = if (isSecondary) b.secondaryDelayMs else b.primaryDelayMs
                        if (timesOut) timeoutMs else minOf(delayMs, timeoutMs)
                    } ?: 0L
                }
                // Лёгкий реальный delay только для переключения диспетчера корутин.
                val realMs = (batchWallMs / config.timeScaleDivisor.coerceAtLeast(1L)).coerceIn(0L, 1L)
                if (realMs > 0L) delay(realMs)
                val endSimMs = simTimeMs.addAndGet(batchWallMs)
                firstResultSimMs.compareAndSet(-1L, endSimMs)
                return items.map { item ->
                    if (!networkAvailable()) {
                        return@map PingProbeResult(
                            delayMs = null,
                            error = "network is unreachable",
                            failure = PingFailure.INCONCLUSIVE,
                        )
                    }
                    val b = behaviors.getValue(item.config)
                    val timesOut = if (isSecondary) b.secondaryTimesOut else b.primaryTimesOut
                    val fails = if (isSecondary) b.secondaryFails else b.primaryFails
                    val delayMs = if (isSecondary) b.secondaryDelayMs else b.primaryDelayMs
                    when {
                        timesOut || delayMs > timeoutMs -> PingProbeResult(
                            delayMs = null,
                            error = "context deadline exceeded (Client.Timeout)",
                            failure = PingFailure.INCONCLUSIVE,
                        )
                        fails -> PingProbeResult(
                            delayMs = null,
                            error = "connection refused",
                            failure = PingFailure.INCONCLUSIVE,
                        )
                        else -> PingProbeResult(delayMs = delayMs)
                    }
                }
            } finally {
                activeCalls.decrementAndGet()
            }
        }
    }

    /**
     * Реальный локальный HTTP 204 сервер на loopback для проверки транспортного стека без внешней сети.
     */
    class LocalHttp204Server(
        private val responseDelayMs: Long = 0L,
        private val payloadBytes: Int = 0,
        private val stallPayloadAfterBytes: Int? = null,
    ) : AutoCloseable {
        private val running = AtomicBoolean(true)
        private val socket = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        private val executor = Executors.newCachedThreadPool()
        val requestCount = AtomicInteger(0)
        val port: Int get() = socket.localPort
        val url: String get() = "http://127.0.0.1:$port/generate_204"

        init {
            executor.submit {
                while (running.get()) {
                    val client = try {
                        socket.accept()
                    } catch (_: Exception) {
                        break
                    }
                    executor.submit { handleClient(client) }
                }
            }
        }

        private fun handleClient(client: Socket) {
            client.use { s ->
                runCatching {
                    s.soTimeout = 5_000
                    val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                    var line = reader.readLine()
                    while (!line.isNullOrEmpty()) {
                        line = reader.readLine()
                    }
                    requestCount.incrementAndGet()
                    if (responseDelayMs > 0L) Thread.sleep(responseDelayMs)
                    val out = s.getOutputStream()
                    if (payloadBytes <= 0) {
                        out.write("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n".toByteArray())
                        out.flush()
                    } else {
                        val header = "HTTP/1.1 200 OK\r\nContent-Length: $payloadBytes\r\nConnection: close\r\n\r\n"
                        out.write(header.toByteArray())
                        val body = ByteArray(payloadBytes) { 'A'.code.toByte() }
                        if (stallPayloadAfterBytes != null && stallPayloadAfterBytes < payloadBytes) {
                            out.write(body, 0, stallPayloadAfterBytes)
                            out.flush()
                            Thread.sleep(4_000L)
                        } else {
                            out.write(body)
                            out.flush()
                        }
                    }
                }
            }
        }

        override fun close() {
            running.set(false)
            runCatching { socket.close() }
            executor.shutdownNow()
        }
    }

    val defaultNetworkType: PingNetworkType = PingNetworkType.WIFI
}
