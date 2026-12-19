package com.mirage.vpn.core

import hev.htproxy.TProxyService
import kotlinx.coroutines.delay
import java.io.File

internal interface TunnelBridge {
    fun start(configPath: String, tunFd: Int): Boolean
    fun stop(): Boolean
    fun isRunning(): Boolean
}

internal object HevTunnelBridge : TunnelBridge {

    override fun start(configPath: String, tunFd: Int): Boolean =
        TProxyService.TProxyStartService(configPath, tunFd)

    override fun stop(): Boolean =
        TProxyService.TProxyStopService()

    override fun isRunning(): Boolean =
        TProxyService.TProxyIsRunning()

    fun stats(): LongArray? =
        TProxyService.TProxyGetStats()
}

/** Owned by a single TUN. Keep the YAML in memory even if Android evicts the cache file. */
internal class HevSession(
    private val file: File,
    private val yaml: String,
    private val bridge: TunnelBridge = HevTunnelBridge,
) {
    private var needsStop = false

    fun prepare() {
        check(!needsStop) { "Не подтверждена остановка предыдущего HEV" }
        file.writeText(yaml, Charsets.UTF_8)
    }

    suspend fun start(fd: Int) {
        check(!needsStop) { "Не подтверждена остановка предыдущего HEV" }
        check(fd >= 0) { "Дескриптор TUN закрыт" }
        needsStop = true
        check(bridge.start(file.absolutePath, fd)) { "Не удалось запустить HEV" }
        // JNI returns immediately after pthread_create, before YAML has been read.
        delay(100)
        check(bridge.isRunning()) { "HEV завершился при инициализации" }
    }

    fun stop() {
        if (!needsStop) return
        check(bridge.stop() && !bridge.isRunning()) { "HEV не подтвердил остановку" }
        needsStop = false
    }

    fun deleteConfig() = file.delete()
}
