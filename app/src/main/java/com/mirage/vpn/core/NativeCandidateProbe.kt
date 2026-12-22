package com.mirage.vpn.core

import com.mirage.vpn.data.AdaptiveOutcome
import com.mirage.vpn.data.SocksCredentials
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.BindException
import java.util.concurrent.atomic.AtomicBoolean

internal data class NativeProbeTypedResult(
    val outcome: AdaptiveOutcome,
    val roundResult: ProbeRoundResult? = null,
    val elapsedMs: Long = 0L,
    val finishedElapsedMs: Long = 0L,
    val errorMessage: String? = null,
    val isConfigError: Boolean = false,
) {
    fun toPingProbeResult(): PingProbeResult = when {
        outcome == AdaptiveOutcome.VERIFIED && roundResult?.probe?.result?.isSuccess == true ->
            PingProbeResult(roundResult.probe.result.getOrNull())
        isConfigError ->
            PingProbeResult(null, errorMessage ?: "Ошибка конфигурации Hysteria 2", failure = PingFailure.CONFIG_ERROR)
        else ->
            PingProbeResult(null, errorMessage ?: "Не удалось проверить HTTPS-цели")
    }
}

/**
 * Isolated temporary runner for native `libhysteria2.so` probes.
 *
 * Writes an owner-prefixed config file exclusively under `hy2-probes/` (never `hy2-vpn/active.json`),
 * uses fresh per-attempt SOCKS5 credentials (never touching `saveActiveSocksAuth`),
 * deletes the config file immediately after listener readiness and again in `finally`,
 * and blocks subsequent launches if a child process failed confirmed shutdown.
 */
internal class NativeCandidateProbe(
    private val ownerPrefix: String = "adaptive",
) {
    private val pendingProbeStops = mutableSetOf<Process>()

    fun hasPendingStops(): Boolean = synchronized(pendingProbeStops) {
        pendingProbeStops.isNotEmpty()
    }

    fun retryPendingStops(terminate: (Process, Long) -> Unit = ::terminateProcess): Boolean =
        synchronized(pendingProbeStops) {
            pendingProbeStops.removeAll { process ->
                runCatching { terminate(process, 0L) }.isSuccess
            }
            pendingProbeStops.isEmpty()
        }

    suspend fun runTyped(
        binaryFile: File,
        cacheDir: File,
        rawConfigJson: String,
        totalTimeoutMs: Long = 8_000L,
        socksTimeoutMs: Long = 1_500L,
        httpTimeoutMs: Long = 3_000L,
        nowElapsedMs: () -> Long = { System.nanoTime() / 1_000_000L },
        startProcess: (File, File) -> Process = { bin, cfg ->
            ProcessBuilder(bin.absolutePath, "-c", cfg.absolutePath, "--disable-update-check", "client")
                .redirectErrorStream(true)
                .start()
        },
        checkSocksReady: (SocksCredentials) -> Unit = { Socks5Client.checkReady(it) },
        probeRound: suspend (SocksCredentials, Long) -> ProbeRoundResult = { auth, timeout ->
            LatencyTester.probeRound(auth, timeout.toInt().coerceAtLeast(1), nowElapsedMs = nowElapsedMs)
        },
        requireDirectRoute: () -> Unit = {},
        openPort: suspend (suspend (SocksCredentials) -> NativeProbeTypedResult) -> NativeProbeTypedResult = { start ->
            withSocksPort(start = start)
        },
        terminate: (Process, Long) -> Unit = ::terminateProcess,
        pauseMs: suspend (Long) -> Unit = { delay(it) },
    ): NativeProbeTypedResult = withContext(Dispatchers.IO) {
        val startedMs = nowElapsedMs()
        if (!binaryFile.exists()) {
            return@withContext NativeProbeTypedResult(
                outcome = AdaptiveOutcome.LOCAL,
                elapsedMs = 0L,
                finishedElapsedMs = startedMs,
                errorMessage = "Бинарник Hysteria 2 не найден",
            )
        }
        val validation = Hysteria2ConfigHelper.validate(rawConfigJson)
        if (!validation.ok) {
            return@withContext NativeProbeTypedResult(
                outcome = AdaptiveOutcome.REJECTED,
                elapsedMs = 0L,
                finishedElapsedMs = startedMs,
                errorMessage = validation.message,
                isConfigError = true,
            )
        }
        if (!retryPendingStops(terminate)) {
            return@withContext NativeProbeTypedResult(
                outcome = AdaptiveOutcome.CLEANUP_FAILED,
                elapsedMs = 0L,
                finishedElapsedMs = startedMs,
                errorMessage = "Предыдущий процесс проверки Hy2 ещё активен",
            )
        }
        if (totalTimeoutMs <= 0L) {
            return@withContext NativeProbeTypedResult(
                outcome = AdaptiveOutcome.TIMEOUT,
                elapsedMs = 0L,
                finishedElapsedMs = startedMs,
                errorMessage = "Таймаут проверки Hysteria 2",
            )
        }

        val deadlineMs = startedMs + totalTimeoutMs
        fun remainingMs(): Long = (deadlineMs - nowElapsedMs()).coerceAtLeast(0L)

        try {
            requireDirectRoute()
        } catch (_: AdaptiveRouteStaleException) {
            val fin = nowElapsedMs()
            return@withContext NativeProbeTypedResult(
                outcome = AdaptiveOutcome.STALE,
                elapsedMs = (fin - startedMs).coerceAtLeast(0L),
                finishedElapsedMs = fin,
                errorMessage = "Сеть изменилась",
            )
        }

        val timedResult = try {
            withTimeoutOrNull(totalTimeoutMs) {
                openPort { auth ->
                    val file = createHy2ProbeConfigFile(cacheDir, ownerPrefix)
                    var proc: Process? = null
                    var cleanupError = false
                    val innerResult = try {
                        val prepared = Hysteria2ConfigHelper.prepareConfig(rawConfigJson, auth.port, auth)
                        file.writeText(prepared, Charsets.UTF_8)
                        val child = startProcess(binaryFile, file)
                        proc = child
                        val conflict = AtomicBoolean(false)
                        val reader = kotlin.concurrent.thread(isDaemon = true, name = "hy2-probe-stdout") {
                            runCatching {
                                child.inputStream.bufferedReader().useLines { lines ->
                                    lines.forEach { if (isBindConflict(it)) conflict.set(true) }
                                }
                            }
                        }

                        val socksBudget = minOf(socksTimeoutMs, remainingMs())
                        val socksUntil = nowElapsedMs() + socksBudget
                        var socksReady = false
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            if (!child.isAlive) {
                                reader.join(250)
                                if (conflict.get()) {
                                    throw BindException("SOCKS5: EADDRINUSE")
                                }
                                error("Процесс Hysteria 2 завершился")
                            }
                            if (runCatching { checkSocksReady(auth) }.isSuccess) {
                                socksReady = true
                                break
                            }
                            if (nowElapsedMs() >= socksUntil) break
                            pauseMs(60L)
                        }

                        if (!socksReady) {
                            val fin = nowElapsedMs()
                            NativeProbeTypedResult(
                                outcome = AdaptiveOutcome.TIMEOUT,
                                elapsedMs = (fin - startedMs).coerceAtLeast(0L),
                                finishedElapsedMs = fin,
                                errorMessage = "SOCKS5 не подтвердил авторизацию",
                            )
                        } else {
                            // Delete temporary config immediately once listener is ready.
                            runCatching { file.delete() }
                            requireDirectRoute()
                            val httpBudget = minOf(httpTimeoutMs, remainingMs())
                            if (httpBudget <= 0L) {
                                val fin = nowElapsedMs()
                                NativeProbeTypedResult(
                                    outcome = AdaptiveOutcome.TIMEOUT,
                                    elapsedMs = (fin - startedMs).coerceAtLeast(0L),
                                    finishedElapsedMs = fin,
                                    errorMessage = "Таймаут проверки Hysteria 2",
                                )
                            } else {
                                val round = probeRound(auth, httpBudget)
                                val fin = round.finishedElapsedMs.coerceAtLeast(startedMs)
                                requireDirectRoute()
                                val outcome = DeepProfileProbe.mapProbeVerdict(round.probe.verdict, round.cancelled)
                                NativeProbeTypedResult(
                                    outcome = outcome,
                                    roundResult = round,
                                    elapsedMs = (fin - startedMs).coerceAtLeast(0L),
                                    finishedElapsedMs = fin,
                                    errorMessage = round.probe.result.exceptionOrNull()?.message,
                                )
                            }
                        }
                    } finally {
                        withContext(NonCancellable) {
                            runCatching { file.delete() }
                            proc?.let { p ->
                                try {
                                    terminate(p, 300L)
                                } catch (_: Exception) {
                                    synchronized(pendingProbeStops) { pendingProbeStops.add(p) }
                                    cleanupError = true
                                }
                            }
                        }
                    }
                    if (cleanupError) {
                        innerResult.copy(
                            outcome = AdaptiveOutcome.CLEANUP_FAILED,
                            errorMessage = "Не подтверждена остановка проверки Hy2",
                        )
                    } else {
                        innerResult
                    }
                }
            }
        } catch (err: CancellationException) {
            throw err
        } catch (_: AdaptiveRouteStaleException) {
            val fin = nowElapsedMs()
            NativeProbeTypedResult(
                outcome = AdaptiveOutcome.STALE,
                elapsedMs = (fin - startedMs).coerceAtLeast(0L),
                finishedElapsedMs = fin,
                errorMessage = "Сеть изменилась",
            )
        } catch (err: Exception) {
            val fin = nowElapsedMs()
            val outcome = if (hasPendingStops()) AdaptiveOutcome.CLEANUP_FAILED else AdaptiveOutcome.LOCAL
            NativeProbeTypedResult(
                outcome = outcome,
                elapsedMs = (fin - startedMs).coerceAtLeast(0L),
                finishedElapsedMs = fin,
                errorMessage = err.message ?: "Ошибка проверки Hysteria 2",
            )
        }

        if (hasPendingStops()) {
            val fin = timedResult?.finishedElapsedMs ?: nowElapsedMs()
            return@withContext NativeProbeTypedResult(
                outcome = AdaptiveOutcome.CLEANUP_FAILED,
                roundResult = timedResult?.roundResult,
                elapsedMs = (fin - startedMs).coerceAtLeast(0L),
                finishedElapsedMs = fin,
                errorMessage = "Не подтверждена остановка проверки Hy2",
            )
        }

        if (timedResult == null) {
            val fin = nowElapsedMs()
            return@withContext NativeProbeTypedResult(
                outcome = AdaptiveOutcome.TIMEOUT,
                elapsedMs = (fin - startedMs).coerceAtLeast(0L),
                finishedElapsedMs = fin,
                errorMessage = "Таймаут проверки Hysteria 2",
            )
        }
        timedResult
    }
}
