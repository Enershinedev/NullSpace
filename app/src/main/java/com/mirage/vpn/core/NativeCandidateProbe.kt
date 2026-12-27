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
        outcome == AdaptiveOutcome.TIMEOUT ->
            PingProbeResult(null, errorMessage ?: "Таймаут проверки Hysteria 2", timedOut = true)
        isConfigError ->
            PingProbeResult(null, errorMessage ?: "Ошибка конфигурации Hysteria 2", failure = PingFailure.CONFIG_ERROR)
        else ->
            PingProbeResult(null, errorMessage ?: "Не удалось проверить HTTPS-цели")
    }
}

internal enum class NativeProbePhase {
    CONFIG_WRITTEN,
    PROCESS_STARTED,
    LISTENER_READY,
    STOPPING,
}

/**
 * Isolated temporary runner for native `libhysteria2.so` probes.
 *
 * Writes a PID-tagged owner-prefixed config file exclusively under `hy2-probes/`
 * (never `hy2-vpn/active.json`), uses fresh per-attempt SOCKS5 credentials
 * (never touching `saveActiveSocksAuth`), launches `libhysteria2.so` through the native
 * parent-bound supervisor `libhy2guard.so` (`PR_SET_PDEATHSIG(SIGKILL)` + stdin `POLLHUP`
 * + config unlink without relying on `finally`), sweeps stale probe files and confirms
 * prior child termination before every launch and retry, closes all process pipe FDs,
 * and fails closed if guard availability or cleanup is uncertain.
 */
internal class NativeCandidateProbe(
    private val ownerPrefix: String = "adaptive",
) {
    private data class PendingProbeStop(
        val process: Process,
        val configFile: File,
        val reader: Thread?,
    )

    private val stateLock = Any()
    private val pendingProbeStops = mutableSetOf<PendingProbeStop>()
    private val activeConfigFiles = mutableSetOf<String>()

    fun hasPendingStops(): Boolean = synchronized(stateLock) {
        pendingProbeStops.isNotEmpty()
    }

    fun retryPendingStops(terminate: (Process, Long) -> Unit = ::terminateProcess): Boolean {
        val snapshot = synchronized(stateLock) { pendingProbeStops.toList() }
        if (snapshot.isEmpty()) return true
        val cleared = mutableListOf<PendingProbeStop>()
        for (entry in snapshot) {
            val stopped = runCatching {
                terminate(entry.process, 0L)
                !entry.process.isAlive
            }.getOrDefault(false)
            if (stopped) {
                runCatching { closeProcessStreams(entry.process) }
                runCatching { entry.reader?.join(250) }
                runCatching { entry.configFile.delete() }
                cleared.add(entry)
            }
        }
        return synchronized(stateLock) {
            cleared.forEach { entry ->
                pendingProbeStops.remove(entry)
                activeConfigFiles.remove(entry.configFile.absolutePath)
            }
            pendingProbeStops.isEmpty()
        }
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
            ProcessBuilder(buildHy2ProbeCommand(bin, cfg, requireGuard = true))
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
        isPidAlive: (Long) -> Boolean = { pid -> defaultIsPidAlive(pid) },
        onPhase: ((NativeProbePhase, File, Process?) -> Unit)? = null,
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
                    // Ensure confirmed cleanup and stale-file sweep before every attempt/retry.
                    if (!retryPendingStops(terminate)) {
                        val fin = nowElapsedMs()
                        return@openPort NativeProbeTypedResult(
                            outcome = AdaptiveOutcome.CLEANUP_FAILED,
                            elapsedMs = (fin - startedMs).coerceAtLeast(0L),
                            finishedElapsedMs = fin,
                            errorMessage = "Предыдущий процесс проверки Hy2 ещё активен",
                        )
                    }
                    // Reserve and sweep under one lock so a worker cannot delete a
                    // config created after it took a snapshot of the active owners.
                    val file = synchronized(stateLock) {
                        runCatching {
                            sweepStaleHy2ProbeFiles(
                                cache = cacheDir,
                                ownerPrefix = ownerPrefix,
                                activePaths = activeConfigFiles,
                                isPidAlive = isPidAlive,
                            )
                        }
                        createHy2ProbeConfigFile(cacheDir, ownerPrefix).also {
                            activeConfigFiles.add(it.absolutePath)
                        }
                    }
                    var proc: Process? = null
                    var reader: Thread? = null
                    var cleanupError = false
                    val innerResult = try {
                        val prepared = Hysteria2ConfigHelper.prepareConfig(rawConfigJson, auth.port, auth)
                        file.writeText(prepared, Charsets.UTF_8)
                        onPhase?.invoke(NativeProbePhase.CONFIG_WRITTEN, file, null)
                        // Preparing the config and retrying a busy port both take time.
                        // Recheck each attempt immediately before creating a child.
                        currentCoroutineContext().ensureActive()
                        requireDirectRoute()
                        currentCoroutineContext().ensureActive()
                        if (remainingMs() == 0L) {
                            val fin = nowElapsedMs()
                            return@openPort NativeProbeTypedResult(
                                outcome = AdaptiveOutcome.TIMEOUT,
                                elapsedMs = (fin - startedMs).coerceAtLeast(0L),
                                finishedElapsedMs = fin,
                                errorMessage = "Таймаут проверки Hysteria 2",
                            )
                        }
                        val child = startProcess(binaryFile, file)
                        proc = child
                        onPhase?.invoke(NativeProbePhase.PROCESS_STARTED, file, child)
                        val conflict = AtomicBoolean(false)
                        val stdoutReader = kotlin.concurrent.thread(isDaemon = true, name = "hy2-probe-stdout") {
                            runCatching {
                                child.inputStream.bufferedReader().useLines { lines ->
                                    lines.forEach { if (isBindConflict(it)) conflict.set(true) }
                                }
                            }
                        }
                        reader = stdoutReader

                        val socksBudget = minOf(socksTimeoutMs, remainingMs())
                        val socksUntil = nowElapsedMs() + socksBudget
                        var socksReady = false
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            if (!child.isAlive) {
                                stdoutReader.join(250)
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
                            onPhase?.invoke(NativeProbePhase.LISTENER_READY, file, child)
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
                            runCatching { onPhase?.invoke(NativeProbePhase.STOPPING, file, proc) }
                            runCatching { file.delete() }
                            val p = proc
                            if (p != null) {
                                val stopped = try {
                                    terminate(p, 300L)
                                    !p.isAlive
                                } catch (_: Exception) {
                                    false
                                }
                                runCatching { closeProcessStreams(p) }
                                if (stopped) {
                                    runCatching { reader?.join(250) }
                                    runCatching { file.delete() }
                                    synchronized(stateLock) { activeConfigFiles.remove(file.absolutePath) }
                                } else {
                                    synchronized(stateLock) {
                                        pendingProbeStops.add(PendingProbeStop(p, file, reader))
                                    }
                                    cleanupError = true
                                }
                            } else {
                                runCatching { file.delete() }
                                synchronized(stateLock) { activeConfigFiles.remove(file.absolutePath) }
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
        } catch (err: Hy2GuardUnavailableException) {
            val fin = nowElapsedMs()
            NativeProbeTypedResult(
                outcome = AdaptiveOutcome.LOCAL,
                elapsedMs = (fin - startedMs).coerceAtLeast(0L),
                finishedElapsedMs = fin,
                errorMessage = err.message ?: "Контроллер жизненного цикла Hysteria 2 недоступен",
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
