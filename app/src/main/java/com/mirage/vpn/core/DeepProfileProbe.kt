package com.mirage.vpn.core

import com.mirage.vpn.data.AdaptiveOutcome
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.PingEngine
import com.mirage.vpn.data.PingMeasurement
import com.mirage.vpn.data.PingMethod
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.SocksCredentials
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal class DeepProbeUnavailable(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

internal class AdaptivePlanRejectedException(val reason: String) : IllegalStateException(reason)

internal class AdaptiveRouteStaleException(message: String = "Route changed") : IllegalStateException(message)

internal data class DeepProbeTypedResult(
    val outcome: AdaptiveOutcome,
    val roundResult: ProbeRoundResult? = null,
    val actualEngine: EngineKind? = null,
    val elapsedMs: Long = 0L,
    val finishedElapsedMs: Long = 0L,
)

// Calls are serialized with URL tests by LatencyTester.profilePingMutex.
internal class DeepProfileProbe {
    @Volatile
    private var cleanupFailed = false

    val isCleanupFailed: Boolean
        get() = cleanupFailed

    internal fun markCleanupFailed() {
        cleanupFailed = true
    }

    suspend fun run(
        engine: ProxyCoreEngine,
        prepare: suspend (SocksCredentials) -> EnginePlan,
        awaitSocks: suspend (SocksCredentials) -> Unit,
        probe: suspend (SocksCredentials) -> ActiveProbe,
        requireDirectRoute: () -> Unit,
        networkType: () -> PingNetworkType?,
        hy2ViaXray: Boolean?,
        nowMs: () -> Long = System::currentTimeMillis,
        timeoutMs: Long = 12_000,
        openPort: suspend (suspend (SocksCredentials) -> PingProbeResult) -> PingProbeResult =
            { start -> withSocksPort(start = start) },
    ): PingProbeResult {
        check(!cleanupFailed) { "Остановка временного Xray не подтверждена. Перезапустите приложение" }
        requireDirectRoute()
        val result = try {
            withTimeoutOrNull(timeoutMs) {
                if (engine.isRunning()) throw DeepProbeUnavailable("Xray процесса интерфейса уже запущен")
                openPort { auth ->
                    val plan = prepare(auth)
                    if (plan.nativeHy2) throw DeepProbeUnavailable("Глубокая проверка доступна для Xray")
                    requireDirectRoute()
                    currentCoroutineContext().ensureActive()
                    try {
                        engine.start(plan.config, auth.port).getOrThrow()
                        awaitSocks(auth)
                        requireDirectRoute()
                        probe(auth).result.fold(
                            onSuccess = { PingProbeResult(it) },
                            onFailure = { PingProbeResult(null, "Не удалось подтвердить доступ через HTTPS") },
                        )
                    } finally {
                        // runXray may have allocated resources before returning an error.
                        withContext(NonCancellable) {
                            try {
                                engine.stopChecked()
                            } catch (error: Exception) {
                                cleanupFailed = true
                                throw DeepProbeUnavailable("Остановка временного Xray не подтверждена", error)
                            }
                        }
                    }
                }
            } ?: PingProbeResult(null, "Таймаут глубокой проверки")
        } catch (error: CancellationException) {
            throw error
        } catch (error: DeepProbeUnavailable) {
            throw error
        } catch (error: Exception) {
            profilePingFailure(error)
        }
        currentCoroutineContext().ensureActive()
        requireDirectRoute()
        return result.copy(measurement = PingMeasurement(nowMs(), networkType(), PingEngine.XRAY, hy2ViaXray, PingMethod.SOCKS_HTTPS))
    }

    /**
     * Typed adaptive probe runner preserving both HTTPS targets, [AdaptiveOutcome],
     * actual engine, and pre-cleanup [finishedElapsedMs].
     */
    internal suspend fun runTyped(
        engine: ProxyCoreEngine,
        engineKindForXray: EngineKind,
        prepare: suspend (SocksCredentials) -> EnginePlan,
        awaitSocks: suspend (SocksCredentials, Long) -> Unit,
        probeRound: suspend (SocksCredentials, Long) -> ProbeRoundResult,
        requireDirectRoute: () -> Unit,
        nowElapsedMs: () -> Long = { System.nanoTime() / 1_000_000L },
        totalTimeoutMs: Long = 8_000L,
        socksTimeoutMs: Long = 1_500L,
        httpTimeoutMs: Long = 3_000L,
        cleanupTimeoutMs: Long = 2_000L,
        openPort: suspend (suspend (SocksCredentials) -> DeepProbeTypedResult) -> DeepProbeTypedResult =
            { start -> withSocksPort(start = start) },
        armNativeWatchdog: ((Long) -> Unit)? = null,
        disarmNativeWatchdog: (() -> Unit)? = null,
        allowNativeFallbackOnStartConfigFailure: Boolean = false,
    ): DeepProbeTypedResult {
        val startedMs = nowElapsedMs()
        if (cleanupFailed) {
            return DeepProbeTypedResult(
                outcome = AdaptiveOutcome.CLEANUP_FAILED,
                elapsedMs = 0L,
                finishedElapsedMs = startedMs,
            )
        }
        if (totalTimeoutMs <= 0L) {
            return DeepProbeTypedResult(
                outcome = AdaptiveOutcome.TIMEOUT,
                elapsedMs = 0L,
                finishedElapsedMs = startedMs,
            )
        }

        val deadlineMs = startedMs + totalTimeoutMs
        fun remainingMs(): Long = (deadlineMs - nowElapsedMs()).coerceAtLeast(0L)

        try {
            requireDirectRoute()
        } catch (_: AdaptiveRouteStaleException) {
            val fin = nowElapsedMs()
            return DeepProbeTypedResult(AdaptiveOutcome.STALE, elapsedMs = fin - startedMs, finishedElapsedMs = fin)
        }

        val timedResult = try {
            withTimeoutOrNull(totalTimeoutMs) {
                val running = try {
                    armNativeWatchdog?.invoke(remainingMs())
                    engine.isRunning()
                } finally {
                    disarmNativeWatchdog?.invoke()
                }
                if (cleanupFailed) {
                    val fin = nowElapsedMs()
                    return@withTimeoutOrNull DeepProbeTypedResult(
                        outcome = AdaptiveOutcome.CLEANUP_FAILED,
                        elapsedMs = (fin - startedMs).coerceAtLeast(0L),
                        finishedElapsedMs = fin,
                    )
                }
                if (remainingMs() <= 0L) {
                    val fin = nowElapsedMs()
                    return@withTimeoutOrNull DeepProbeTypedResult(
                        outcome = AdaptiveOutcome.TIMEOUT,
                        actualEngine = engineKindForXray,
                        elapsedMs = (fin - startedMs).coerceAtLeast(0L),
                        finishedElapsedMs = fin,
                    )
                }
                currentCoroutineContext().ensureActive()
                if (running) {
                    val fin = nowElapsedMs()
                    return@withTimeoutOrNull DeepProbeTypedResult(
                        outcome = AdaptiveOutcome.BUSY,
                        elapsedMs = fin - startedMs,
                        finishedElapsedMs = fin,
                    )
                }
                openPort { auth ->
                    val plan = prepare(auth)
                    if (cleanupFailed) {
                        val fin = nowElapsedMs()
                        return@openPort DeepProbeTypedResult(
                            outcome = AdaptiveOutcome.CLEANUP_FAILED,
                            elapsedMs = (fin - startedMs).coerceAtLeast(0L),
                            finishedElapsedMs = fin,
                        )
                    }
                    if (remainingMs() <= 0L) {
                        val fin = nowElapsedMs()
                        return@openPort DeepProbeTypedResult(
                            outcome = AdaptiveOutcome.TIMEOUT,
                            actualEngine = engineKindForXray,
                            elapsedMs = (fin - startedMs).coerceAtLeast(0L),
                            finishedElapsedMs = fin,
                        )
                    }
                    requireDirectRoute()
                    currentCoroutineContext().ensureActive()
                    if (plan.nativeHy2) {
                        val fin = nowElapsedMs()
                        return@openPort DeepProbeTypedResult(
                            outcome = AdaptiveOutcome.NEEDS_NATIVE,
                            actualEngine = EngineKind.NATIVE_HY2,
                            elapsedMs = (fin - startedMs).coerceAtLeast(0L),
                            finishedElapsedMs = fin,
                        )
                    }
                    var startAttempted = false
                    var cleanupError = false
                    var startConfigFailureNeedsNative = false
                    val innerResult = try {
                        val remBeforeStart = remainingMs()
                        if (remBeforeStart <= 0L) {
                            val fin = nowElapsedMs()
                            return@openPort DeepProbeTypedResult(
                                outcome = AdaptiveOutcome.TIMEOUT,
                                actualEngine = engineKindForXray,
                                elapsedMs = fin - startedMs,
                                finishedElapsedMs = fin,
                            )
                        }
                        startAttempted = true
                        val startedOk = try {
                            armNativeWatchdog?.invoke(remBeforeStart)
                            engine.start(plan.config, auth.port).getOrThrow()
                            true
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            if (allowNativeFallbackOnStartConfigFailure &&
                                engineKindForXray == EngineKind.XRAY_HY2 &&
                                isXrayConfigFailure(e)
                            ) {
                                startConfigFailureNeedsNative = true
                                false
                            } else {
                                throw e
                            }
                        } finally {
                            disarmNativeWatchdog?.invoke()
                        }

                        if (!startedOk && startConfigFailureNeedsNative) {
                            val fin = nowElapsedMs()
                            DeepProbeTypedResult(
                                outcome = AdaptiveOutcome.NEEDS_NATIVE,
                                actualEngine = EngineKind.NATIVE_HY2,
                                elapsedMs = (fin - startedMs).coerceAtLeast(0L),
                                finishedElapsedMs = fin,
                            )
                        } else {
                            val socksBudget = minOf(socksTimeoutMs, remainingMs())
                            if (socksBudget <= 0L) {
                                val fin = nowElapsedMs()
                                DeepProbeTypedResult(
                                    outcome = AdaptiveOutcome.TIMEOUT,
                                    actualEngine = engineKindForXray,
                                    elapsedMs = fin - startedMs,
                                    finishedElapsedMs = fin,
                                )
                            } else {
                                awaitSocks(auth, socksBudget)
                                requireDirectRoute()
                                val httpBudget = minOf(httpTimeoutMs, remainingMs())
                                if (httpBudget <= 0L) {
                                    val fin = nowElapsedMs()
                                    DeepProbeTypedResult(
                                        outcome = AdaptiveOutcome.TIMEOUT,
                                        actualEngine = engineKindForXray,
                                        elapsedMs = fin - startedMs,
                                        finishedElapsedMs = fin,
                                    )
                                } else {
                                    val round = probeRound(auth, httpBudget)
                                    val fin = round.finishedElapsedMs.coerceAtLeast(startedMs)
                                    requireDirectRoute()
                                    val outcome = mapProbeVerdict(round.probe.verdict, round.cancelled)
                                    DeepProbeTypedResult(
                                        outcome = outcome,
                                        roundResult = round,
                                        actualEngine = engineKindForXray,
                                        elapsedMs = (fin - startedMs).coerceAtLeast(0L),
                                        finishedElapsedMs = fin,
                                    )
                                }
                            }
                        }
                    } finally {
                        if (startAttempted) {
                            withContext(NonCancellable) {
                                val cleanupStartedMs = nowElapsedMs()
                                val stopped = withTimeoutOrNull(cleanupTimeoutMs) {
                                    try {
                                        armNativeWatchdog?.invoke(cleanupTimeoutMs)
                                        engine.stopChecked()
                                        currentCoroutineContext().ensureActive()
                                        (nowElapsedMs() - cleanupStartedMs) < cleanupTimeoutMs && !cleanupFailed
                                    } catch (_: Exception) {
                                        false
                                    } finally {
                                        disarmNativeWatchdog?.invoke()
                                    }
                                } ?: false
                                if (!stopped) {
                                    cleanupFailed = true
                                    cleanupError = true
                                }
                            }
                        }
                    }
                    when {
                        cleanupError || cleanupFailed -> innerResult.copy(outcome = AdaptiveOutcome.CLEANUP_FAILED)
                        startConfigFailureNeedsNative && remainingMs() <= 0L -> innerResult.copy(
                            outcome = AdaptiveOutcome.TIMEOUT,
                            actualEngine = engineKindForXray,
                        )
                        startConfigFailureNeedsNative -> {
                            requireDirectRoute()
                            innerResult
                        }
                        else -> innerResult
                    }
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: AdaptiveRouteStaleException) {
            val fin = nowElapsedMs()
            DeepProbeTypedResult(AdaptiveOutcome.STALE, elapsedMs = fin - startedMs, finishedElapsedMs = fin)
        } catch (_: AdaptivePlanRejectedException) {
            val fin = nowElapsedMs()
            DeepProbeTypedResult(AdaptiveOutcome.REJECTED, elapsedMs = fin - startedMs, finishedElapsedMs = fin)
        } catch (_: ProfileConfigException) {
            val fin = nowElapsedMs()
            DeepProbeTypedResult(AdaptiveOutcome.REJECTED, elapsedMs = fin - startedMs, finishedElapsedMs = fin)
        } catch (_: Exception) {
            val fin = nowElapsedMs()
            val outcome = when {
                cleanupFailed -> AdaptiveOutcome.CLEANUP_FAILED
                remainingMs() <= 0L -> AdaptiveOutcome.TIMEOUT
                else -> AdaptiveOutcome.LOCAL
            }
            DeepProbeTypedResult(outcome, actualEngine = engineKindForXray, elapsedMs = (fin - startedMs).coerceAtLeast(0L), finishedElapsedMs = fin)
        }

        if (cleanupFailed) {
            val fin = timedResult?.finishedElapsedMs ?: nowElapsedMs()
            return DeepProbeTypedResult(
                outcome = AdaptiveOutcome.CLEANUP_FAILED,
                roundResult = timedResult?.roundResult,
                actualEngine = timedResult?.actualEngine,
                elapsedMs = (fin - startedMs).coerceAtLeast(0L),
                finishedElapsedMs = fin,
            )
        }

        if (timedResult == null) {
            val fin = nowElapsedMs()
            return DeepProbeTypedResult(
                outcome = AdaptiveOutcome.TIMEOUT,
                actualEngine = engineKindForXray,
                elapsedMs = (fin - startedMs).coerceAtLeast(0L),
                finishedElapsedMs = fin,
            )
        }
        return timedResult
    }

    companion object {
        internal fun mapProbeVerdict(verdict: ProbeVerdict, cancelled: Boolean): AdaptiveOutcome {
            if (cancelled) return AdaptiveOutcome.CANCELLED
            return when (verdict) {
                ProbeVerdict.SUCCESS -> AdaptiveOutcome.VERIFIED
                ProbeVerdict.LOCAL -> AdaptiveOutcome.LOCAL
                ProbeVerdict.TARGET -> AdaptiveOutcome.TARGET
                ProbeVerdict.TRANSPORT -> AdaptiveOutcome.TRANSPORT
            }
        }
    }
}
