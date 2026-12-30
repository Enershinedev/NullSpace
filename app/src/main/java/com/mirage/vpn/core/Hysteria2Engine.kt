package com.mirage.vpn.core

import android.content.Context
import android.os.SystemClock
import com.mirage.vpn.data.LogSanitizer
import com.mirage.vpn.data.NullSpaceLogger
import com.mirage.vpn.data.SocksCredentials
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import com.mirage.vpn.parser.Hy2Config
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

object Hysteria2ConfigHelper {

    fun prepareConfig(
        rawConfigJson: String,
        socksPort: Int,
        socksAuth: SocksCredentials? = null,
    ): String {
        val root = JSONObject(rawConfigJson)
        Hy2Config.normalize(root)
        root.put("lazy", true)
        root.optJSONObject("tls")?.remove("alpn")
        val socks = root.optJSONObject("socks5") ?: JSONObject()
        socks.put("listen", "127.0.0.1:$socksPort")
        socks.put("disableUDP", false)
        if (socksAuth != null && socksAuth.username.isNotBlank()) {
            socks.put("username", socksAuth.username)
            socks.put("password", socksAuth.password)
        } else {
            socks.remove("username")
            socks.remove("password")
        }
        root.put("socks5", socks)
        return root.toString()
    }

    fun validate(rawConfigJson: String): CoreValidationResult = runCatching {
        val root = JSONObject(rawConfigJson)
        Hy2Config.normalize(root)
        CoreValidationResult(true, "Поля Hysteria 2 проверены")
    }.getOrElse { e ->
        CoreValidationResult(false, e.message ?: "Некорректный JSON Hysteria 2")
    }
}

class Hysteria2Engine(context: Context) : ProxyCoreEngine {

    override val name: String = "Hysteria 2"

    private val appContext = context.applicationContext
    private val mutex = Mutex()
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stopping = AtomicBoolean(false)

    @Volatile
    private var process: Process? = null
    private var logJob: Job? = null
    private var bindConflict = AtomicBoolean()

    suspend fun startupFailure(): String {
        kotlinx.coroutines.withTimeoutOrNull(250) { logJob?.join() }
        return if (bindConflict.get()) "SOCKS5: EADDRINUSE" else "Процесс Hysteria 2 завершился при запуске"
    }

    private var exitWatchJob: Job? = null
    private var configFile: File? = null

    @Volatile
    var socksAuth: SocksCredentials? = null

    @Volatile
    var onUnexpectedExit: ((exitCode: Int) -> Unit)? = null

    private fun binaryFile(): File =
        File(appContext.applicationInfo.nativeLibraryDir, "libhysteria2.so")

    override suspend fun version(): String = withContext(Dispatchers.IO) {
        val bin = binaryFile()
        if (!bin.exists()) return@withContext "missing"
        runCatching {
            val startedProc = ProcessBuilder(bin.absolutePath, "version")
                .redirectErrorStream(true)
                .start()
            readHy2Version(startedProc)
        }.getOrElse { err ->
            NullSpaceLogger.w(
                appContext,
                "Hy2",
                "Ошибка получения версии Hysteria 2",
                mapOf("code" to LogSanitizer.classifyFailureCode(err)),
            )
            "error: ${LogSanitizer.classifyFailureCode(err)}"
        }
    }

    override suspend fun validateConfig(config: String): CoreValidationResult =
        withContext(Dispatchers.IO) {
            Hysteria2ConfigHelper.validate(config)
        }

    override suspend fun start(config: String, socksPort: Int): Result<Unit> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                runCatching {
                    val bin = binaryFile()
                    check(bin.exists()) { "Бинарник Hysteria 2 не найден" }
                    if (process != null) {
                        stopInternal()
                    }
                    stopping.set(false)
                    val prepared = Hysteria2ConfigHelper.prepareConfig(config, socksPort, socksAuth)
                    val dir = hy2Directory(appContext.cacheDir, probe = false)
                    // A retiring guard may still unlink its own file after the next start.
                    val cfg = File.createTempFile("active-", ".json", dir)
                    configFile = cfg
                    cfg.writeText(prepared, Charsets.UTF_8)

                    val proc = ProcessBuilder(buildHy2ProbeCommand(bin, cfg, requireGuard = true))
                        .redirectErrorStream(true)
                        .start()
                    process = proc

                    val conflict = AtomicBoolean()
                    bindConflict = conflict
                    logJob = ioScope.launch {
                        runCatching {
                            proc.inputStream.bufferedReader().useLines { lines ->
                                lines.forEach { line ->
                                    if (isBindConflict(line)) {
                                        conflict.set(true)
                                        NullSpaceLogger.w(appContext, "Hy2", "Конфликт локального порта SOCKS5 Hysteria 2")
                                    } else if (line.contains("fatal", ignoreCase = true) ||
                                        line.contains("error", ignoreCase = true)
                                    ) {
                                        // Never forward raw process stdout lines that may contain server/SNI/auth strings (spec 9.2).
                                        NullSpaceLogger.w(appContext, "Hy2", "Ошибка процесса Hysteria 2")
                                    }
                                }
                            }
                        }.onFailure {
                            if (!stopping.get()) {
                                NullSpaceLogger.w(appContext, "Hy2", "Прервано чтение stdout Hysteria 2")
                            }
                        }
                    }

                    val reportExit = onUnexpectedExit
                    exitWatchJob = ioScope.launch {
                        var code = -1
                        while (!stopping.get()) {
                            try {
                                code = proc.waitFor()
                                break
                            } catch (ie: InterruptedException) {
                                if (stopping.get() || !proc.isAlive) {
                                    code = runCatching { proc.exitValue() }.getOrDefault(-1)
                                    break
                                }
                                // Spurious thread interruption while child is still alive: continue watching.
                                Thread.interrupted()
                            } catch (err: Throwable) {
                                NullSpaceLogger.w(
                                    appContext,
                                    "Hy2",
                                    "Ошибка ожидания процесса Hysteria 2",
                                    mapOf("code" to LogSanitizer.classifyFailureCode(err)),
                                )
                                if (!proc.isAlive) {
                                    code = runCatching { proc.exitValue() }.getOrDefault(-1)
                                    break
                                }
                                return@launch
                            }
                        }
                        if (stopping.get() || proc.isAlive) return@launch
                        mutex.withLock watch@{
                            if (stopping.get() || process !== proc || proc.isAlive) return@watch
                            closeProcessStreams(proc)
                            process = null
                            cfg.delete()
                            configFile = null
                            NullSpaceLogger.e(appContext, "Hy2", "Процесс Hysteria 2 завершился неожиданно", mapOf("exitCode" to code))
                            reportExit?.invoke(code)
                        }
                    }
                }.onFailure { err ->
                    NullSpaceLogger.e(
                        appContext,
                        "Hy2",
                        "Ошибка запуска Hysteria 2",
                        mapOf("code" to LogSanitizer.classifyFailureCode(err)),
                    )
                    stopInternal()
                }
            }
        }

    // Once authenticated, Hy2 has consumed its startup config. Do not rely on a guard
    // surviving Android's process-group kill to remove credentials from disk.
    internal suspend fun awaitReady(auth: SocksCredentials, timeoutMs: Long) {
        val started = process ?: error(startupFailure())
        awaitAuthenticatedSocks(
            timeoutMs = timeoutMs,
            nowMs = SystemClock::elapsedRealtime,
            checkEngine = { if (!started.isAlive || process !== started) error(startupFailure()) },
            authenticate = { Socks5Client.checkReady(auth, it) },
        )
        mutex.withLock {
            check(process === started && started.isAlive && socksAuth == auth) {
                "Сеанс Hysteria 2 изменился во время запуска"
            }
            configFile?.let { cfg ->
                check(cfg.delete() || !cfg.exists()) { "Не удалось удалить временный файл Hysteria 2" }
                configFile = null
            }
        }
    }

    override suspend fun stop(): Result<Unit> = withContext(Dispatchers.IO) {
        mutex.withLock {
            runCatching { stopInternal() }
        }
    }

    private fun stopInternal() {
        stopping.set(true)
        exitWatchJob?.cancel()
        exitWatchJob = null
        process?.let { terminateProcess(it, gracefulMs = 1_500) }
        process = null
        logJob?.cancel()
        logJob = null
        configFile?.delete()
        configFile = null
    }

    suspend fun release() = mutex.withLock {
        onUnexpectedExit = null
        try {
            stopInternal()
        } finally {
            ioScope.cancel()
        }
    }

    // Only the independent timeout handler uses this if the VPN process must exit.
    internal fun terminateChildOnTimeout() {
        process?.let { terminateProcess(it, gracefulMs = 0) }
    }

    override fun isRunning(): Boolean = process?.isAlive == true
}
