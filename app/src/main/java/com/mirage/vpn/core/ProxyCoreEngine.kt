package com.mirage.vpn.core

data class CoreValidationResult(
    val ok: Boolean,
    val message: String,
)

interface ProxyCoreEngine {
    val name: String
    suspend fun version(): String
    suspend fun validateConfig(config: String): CoreValidationResult
    suspend fun start(config: String, socksPort: Int): Result<Unit>
    suspend fun stop(): Result<Unit>
    fun isRunning(): Boolean
}

internal suspend fun ProxyCoreEngine.stopChecked() {
    stop().getOrThrow()
    check(!isRunning()) { "Ядро $name не подтвердило остановку" }
}

internal fun closeProcessStreams(process: Process) {
    runCatching { process.outputStream.close() }
    runCatching { process.inputStream.close() }
    runCatching { process.errorStream.close() }
}

internal fun terminateProcess(process: Process, gracefulMs: Long) {
    var interrupted = Thread.interrupted()
    fun awaitExit(timeoutMs: Long): Boolean {
        if (timeoutMs <= 0L) {
            return try {
                process.waitFor(0L, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                interrupted = true
                !process.isAlive
            }
        }
        val deadlineNs = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (true) {
            val remainingMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())
                .coerceAtLeast(1L)
            try {
                return process.waitFor(remainingMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                interrupted = true
                if (!process.isAlive) return true
                if (System.nanoTime() >= deadlineNs) return false
            }
        }
    }
    try {
        if (!process.isAlive) return
        if (gracefulMs <= 0L) {
            // Closing stdin triggers immediate POLLHUP -> SIGKILL + config unlink in libhy2guard.so.
            runCatching { process.outputStream.close() }
        }
        process.destroy()
        if (!awaitExit(gracefulMs)) {
            runCatching { process.outputStream.close() }
            process.destroyForcibly()
            check(awaitExit(1_500L)) {
                "Процесс Hysteria 2 не завершился после принудительной остановки"
            }
        }
        check(!process.isAlive) { "Процесс Hysteria 2 по-прежнему активен" }
    } finally {
        closeProcessStreams(process)
        if (interrupted) {
            Thread.currentThread().interrupt()
        }
    }
}
