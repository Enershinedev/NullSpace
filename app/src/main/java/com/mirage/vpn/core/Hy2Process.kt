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

// Called only by the VPN service under its tunnel lock, before starting an engine.
internal fun cleanupStaleHy2VpnFiles(cache: File) {
    File(cache, "hy2-vpn").listFiles()?.filter {
        it.isFile && (it.name == "active.json" || it.name.startsWith("active-") && it.extension == "json")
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

internal const val HY2_GUARD_LIB_NAME = "libhy2guard.so"
private const val DEFAULT_HY2_GUARD_GRACE_MS = 150L
private val HY2_PROBE_PID_REGEX = Regex("""_p(\d+)_""")

internal class Hy2GuardUnavailableException(message: String) : IllegalStateException(message)

internal fun hy2GuardFile(binaryFile: File): File? {
    val parent = binaryFile.parentFile ?: return null
    val guard = File(parent, HY2_GUARD_LIB_NAME)
    return guard.takeIf { it.isFile }
}

internal fun isHy2GuardAvailable(binaryFile: File): Boolean = hy2GuardFile(binaryFile) != null

internal fun buildHy2ProbeCommand(
    binaryFile: File,
    configFile: File,
    guardFile: File? = hy2GuardFile(binaryFile),
    graceMs: Long = DEFAULT_HY2_GUARD_GRACE_MS,
    requireGuard: Boolean = true,
): List<String> {
    if (guardFile != null && guardFile.isFile) {
        return listOf(
            guardFile.absolutePath,
            "--config",
            configFile.absolutePath,
            "--grace-ms",
            graceMs.coerceIn(0L, 5_000L).toString(),
            "--",
            binaryFile.absolutePath,
            "-c",
            configFile.absolutePath,
            "--disable-update-check",
            "client",
        )
    }
    if (requireGuard) {
        throw Hy2GuardUnavailableException(
            "Контроллер жизненного цикла Hysteria 2 ($HY2_GUARD_LIB_NAME) недоступен",
        )
    }
    return listOf(
        binaryFile.absolutePath,
        "-c",
        configFile.absolutePath,
        "--disable-update-check",
        "client",
    )
}

internal fun currentProcessPid(): Long {
    val androidPid = runCatching { android.os.Process.myPid() }.getOrDefault(0)
    if (androidPid > 0) return androidPid.toLong()
    val procSelfPid = runCatching { File("/proc/self").canonicalFile.name.toLong() }.getOrDefault(0L)
    if (procSelfPid > 0L) return procSelfPid
    return 0L
}

internal fun parseHy2ProbeFilePid(fileName: String): Long? =
    HY2_PROBE_PID_REGEX.find(fileName)?.groupValues?.getOrNull(1)?.toLongOrNull()

internal fun defaultIsPidAlive(pid: Long, currentPid: Long = currentProcessPid()): Boolean {
    if (pid <= 0L) return false
    if (currentPid > 0L && pid == currentPid) return true
    val procRoot = File("/proc")
    if (!procRoot.isDirectory) return false
    val pidDir = File(procRoot, pid.toString())
    if (!pidDir.exists()) return false
    val stat = runCatching { File(pidDir, "stat").readText(Charsets.UTF_8) }.getOrNull() ?: return true
    val rparen = stat.lastIndexOf(')')
    if (rparen >= 0 && rparen + 2 < stat.length) {
        val state = stat[rparen + 2]
        if (state == 'Z' || state == 'X') return false
    }
    return true
}

internal fun sanitizeHy2OwnerPrefix(ownerPrefix: String): String =
    ownerPrefix.replace(Regex("[^a-zA-Z0-9_-]"), "").ifBlank { "probe" }.take(24)

internal fun createHy2ProbeConfigFile(
    cache: File,
    ownerPrefix: String,
    pid: Long = currentProcessPid(),
): File {
    val safePrefix = sanitizeHy2OwnerPrefix(ownerPrefix)
    val dir = hy2Directory(cache, probe = true)
    val pidPart = if (pid > 0L) "_p$pid" else ""
    return File(dir, "${safePrefix}${pidPart}_${java.util.UUID.randomUUID()}.json")
}

internal fun sweepStaleHy2ProbeFiles(
    cache: File,
    ownerPrefix: String? = null,
    activePaths: Set<String> = emptySet(),
    currentPid: Long = currentProcessPid(),
    isPidAlive: (Long) -> Boolean = { pid -> defaultIsPidAlive(pid, currentPid) },
): Int {
    val dir = File(cache, "hy2-probes")
    if (!dir.isDirectory) return 0
    val prefixMatch = ownerPrefix?.let { "${sanitizeHy2OwnerPrefix(it)}_" }
    var deleted = 0
    val files = dir.listFiles() ?: return 0
    for (file in files) {
        if (!file.isFile || file.extension != "json") continue
        if (prefixMatch != null && !file.name.startsWith(prefixMatch)) continue
        if (file.absolutePath in activePaths) continue
        val filePid = parseHy2ProbeFilePid(file.name)
        val shouldDelete = when {
            filePid != null && currentPid > 0L && filePid == currentPid -> true
            filePid != null -> !isPidAlive(filePid)
            else -> ownerPrefix != null && activePaths.isEmpty()
        }
        if (shouldDelete && runCatching { file.delete() }.getOrDefault(false)) {
            deleted++
        }
    }
    return deleted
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
