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

internal fun terminateProcess(process: Process, gracefulMs: Long) {
    if (!process.isAlive) return
    process.destroy()
    if (!process.waitFor(gracefulMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
        process.destroyForcibly()
        check(process.waitFor(1_500, java.util.concurrent.TimeUnit.MILLISECONDS)) {
            "Процесс Hysteria 2 не завершился после принудительной остановки"
        }
    }
    check(!process.isAlive) { "Процесс Hysteria 2 по-прежнему активен" }
}
