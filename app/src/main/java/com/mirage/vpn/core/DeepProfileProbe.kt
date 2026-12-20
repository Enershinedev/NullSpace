package com.mirage.vpn.core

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

// Calls are serialized with URL tests by LatencyTester.profilePingMutex.
internal class DeepProfileProbe {
    private var cleanupFailed = false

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
}
