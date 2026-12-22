package com.mirage.vpn.core

import java.io.File
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal fun cleanupLegacyHy2Files(cache: File) {
    val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1)
    cache.listFiles()?.filter {
        it.isFile && it.lastModified() in 1 until cutoff &&
            (it.name == "hysteria2_active.json" || it.name.startsWith("hy2_probe_") && it.extension == "json")
    }?.forEach { it.delete() }
}

internal fun hy2Directory(cache: File, probe: Boolean): File {
    val dir = File(cache, if (probe) "hy2-probes" else "hy2-vpn")
    check(dir.mkdirs() || dir.isDirectory) { "Не удалось создать каталог Hysteria 2" }
    val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1)
    dir.listFiles()?.filter { it.isFile && it.extension == "json" && it.lastModified() in 1 until cutoff }
        ?.forEach { it.delete() }
    return dir
}

internal fun createHy2ProbeConfigFile(cache: File, ownerPrefix: String): File {
    val safePrefix = ownerPrefix.replace(Regex("[^a-zA-Z0-9_-]"), "").ifBlank { "probe" }.take(24)
    val dir = hy2Directory(cache, probe = true)
    return File(dir, "${safePrefix}_${java.util.UUID.randomUUID()}.json")
}

internal fun readHy2Version(proc: Process, timeoutMs: Long = 3000): String {
    val output = FutureTask {
        val bytes = ByteArray(4096)
        var size = 0
        while (size < bytes.size) {
            val n = proc.inputStream.read(bytes, size, bytes.size - size)
            if (n <= 0) break
            size += n
        }
        String(bytes, 0, size, Charsets.UTF_8).lineSequence().first().trim()
    }
    try {
        thread(isDaemon = true, name = "hy2-version") { output.run() }
        check(proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) { "Таймаут команды Hysteria 2 version" }
        check(proc.exitValue() == 0) { "Ошибка команды Hysteria 2 version" }
        return output.get(300, TimeUnit.MILLISECONDS).ifBlank { "Hysteria 2" }
    } finally {
        try {
            terminateProcess(proc, gracefulMs = 0)
        } finally {
            output.cancel(true)
            runCatching { proc.inputStream.close() }
            runCatching { proc.errorStream.close() }
            runCatching { proc.outputStream.close() }
        }
    }
}
