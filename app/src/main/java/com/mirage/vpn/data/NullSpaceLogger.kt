package com.mirage.vpn.data

import android.content.Context
import android.os.Debug
import android.util.Log
import com.mirage.vpn.BuildConfig
import java.io.File
import java.io.PrintWriter
import java.io.RandomAccessFile
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

enum class LogLevel(val label: String) {
    DEBUG("DEBUG"),
    INFO("INFO "),
    WARN("WARN "),
    ERROR("ERROR"),
}

object LogSanitizer {

    private val shareLinkRegex = Regex(
        """\b(vless|vmess|trojan|ss|hy2|hysteria2)://[^\s"']+""",
        RegexOption.IGNORE_CASE,
    )
    private val httpUrlWithPathRegex = Regex(
        """\b(https?)://([^/\s"'?#]+)([^\s"']*)""",
        RegexOption.IGNORE_CASE,
    )
    private val uuidRegex = Regex(
        """\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\b""",
    )
    private val jsonSecretRegex = Regex(
        """("(?:password|pass|auth|obfs-password|privateKey|publicKey|pbk|sid|shortId|token|secret|authorization|salamander|seed|ech|echConfigList|pinSHA256|pcs|id|sni|serverName|username|user|server|address|host|profileName|fingerprint|networkKey|profileKey|policyKey)"\s*:\s*")([^"]*)(")""",
        RegexOption.IGNORE_CASE,
    )
    private val authHeaderRegex = Regex(
        """(?i)\b((?:proxy-)?authorization\s*[=:]\s*)([^\r\n,;"'}\]&|]+)""",
    )
    private val authSchemeRegex = Regex(
        """(?i)\b(Bearer|Basic)\s+[^\s,;"'}\]&|]+""",
    )
    private val kvSecretRegex = Regex(
        """(\b(?:password|pass|auth|obfs-password|privateKey|publicKey|pbk|sid|shortId|token|secret|authorization|salamander|seed|ech|echConfigList|pinSHA256|pcs|sni|serverName|username|user|server|address|host|profileName|fingerprint|networkKey|profileKey|policyKey)\s*[=:]\s*)([^\s,;'"&|]+)""",
        RegexOption.IGNORE_CASE,
    )
    private val jwtRegex = Regex("""\beyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\b""")
    private val hex64Regex = Regex("""\b[0-9a-fA-F]{64}\b""")

    fun redact(input: String): String {
        if (input.isEmpty()) return input
        var out = shareLinkRegex.replace(input) { m -> "${m.groupValues[1].lowercase()}://<redacted>" }
        out = httpUrlWithPathRegex.replace(out) { m ->
            val scheme = m.groupValues[1].lowercase()
            val rawHost = m.groupValues[2]
            val host = if ('@' in rawHost) "<redacted>@${rawHost.substringAfterLast('@')}" else rawHost
            val suffix = m.groupValues[3]
            if (suffix.isNotEmpty() && suffix != "/") "$scheme://$host/<redacted>" else "$scheme://$host$suffix"
        }
        out = uuidRegex.replace(out, "<uuid>")
        out = jsonSecretRegex.replace(out) { m -> "${m.groupValues[1]}***${m.groupValues[3]}" }
        out = authHeaderRegex.replace(out) { m ->
            val rawValue = m.groupValues[2]
            val trimmed = rawValue.trimEnd(' ', '\t')
            val trailingWs = rawValue.substring(trimmed.length)
            "${m.groupValues[1]}***$trailingWs"
        }
        out = authSchemeRegex.replace(out) { m -> "${m.groupValues[1]} ***" }
        out = kvSecretRegex.replace(out) { m -> "${m.groupValues[1]}***" }
        out = jwtRegex.replace(out, "<jwt>")
        out = hex64Regex.replace(out, "<hash>")
        return out
    }

    fun classifyFailureCode(throwable: Throwable?): String {
        if (throwable == null) return "UNKNOWN"
        val className = throwable.javaClass.simpleName
        val msg = throwable.message.orEmpty().lowercase(Locale.US)
        return when {
            className == "ProfileConfigException" || "json" in className.lowercase(Locale.US) -> "CONFIG_INVALID"
            "eaddrinuse" in msg || "address already in use" in msg || "bind" in msg -> "BIND_CONFLICT"
            "timeout" in className.lowercase(Locale.US) || "timed out" in msg -> "TIMEOUT"
            throwable is IllegalArgumentException -> "INVALID_ARGUMENT"
            throwable is SecurityException -> "SECURITY_DENIED"
            throwable is java.io.IOException -> "IO_ERROR"
            throwable is IllegalStateException -> "ILLEGAL_STATE"
            else -> "INTERNAL_ERROR"
        }
    }

    fun classifyFallbackReason(reason: String?): String {
        if (reason.isNullOrBlank()) return "NATIVE_PREFERRED"
        val lower = reason.lowercase(Locale.US)
        return when {
            "gecko" in lower -> "UNSUPPORTED_OBFS"
            "ech" in lower -> "UNSUPPORTED_TLS"
            "mport" in lower || "hop" in lower -> "UNSUPPORTED_PORT_HOP"
            "конверт" in lower || "convert" in lower -> "CONVERSION_FAILED"
            "xray" in lower || "config" in lower || "valid" in lower -> "XRAY_VALIDATION_FAILED"
            else -> "FALLBACK_NATIVE"
        }
    }
}

class RotatingFileLogWriter(
    private val dir: File,
    private val maxFileBytes: Long = 512L * 1024L,
    private val maxArchives: Int = 3,
) {

    private val lock = Any()
    private val activeFile = File(dir, "nullspace.log")
    private val lockFile = File(dir, ".nullspace_log.lock")

    private inline fun <T> withFileLock(block: () -> T): T = synchronized(lock) {
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return runCatching {
            RandomAccessFile(lockFile, "rw").use { raf ->
                raf.channel.lock().use {
                    block()
                }
            }
        }.getOrElse {
            block()
        }
    }

    fun append(entry: String) = withFileLock {
        val bytesToWrite = (entry + "\n").toByteArray(Charsets.UTF_8)
        if (activeFile.exists() && activeFile.length() + bytesToWrite.size > maxFileBytes) {
            rotateLocked()
        }
        activeFile.appendBytes(bytesToWrite)
    }

    private fun rotateLocked() {
        val oldest = File(dir, "nullspace.log.$maxArchives")
        if (oldest.exists()) {
            oldest.delete()
        }
        for (i in maxArchives - 1 downTo 1) {
            val src = File(dir, "nullspace.log.$i")
            if (src.exists()) {
                val dst = File(dir, "nullspace.log.${i + 1}")
                if (dst.exists()) dst.delete()
                src.renameTo(dst)
            }
        }
        if (activeFile.exists()) {
            val firstArchive = File(dir, "nullspace.log.1")
            if (firstArchive.exists()) firstArchive.delete()
            if (!activeFile.renameTo(firstArchive)) {
                activeFile.writeText("", Charsets.UTF_8)
            }
        }
    }

    fun readRecentLines(maxLines: Int = 400): List<String> = withFileLock {
        if (maxLines <= 0) return@withFileLock emptyList()
        val windowBytes = (maxLines * 256L).coerceIn(16_384L, 131_072L)
        val filesNewestFirst = buildList {
            if (activeFile.exists()) add(activeFile)
            for (i in 1..maxArchives) {
                val f = File(dir, "nullspace.log.$i")
                if (f.exists()) add(f)
            }
        }
        val chunksNewestFirst = ArrayList<List<String>>(filesNewestFirst.size)
        var collectedCount = 0
        for (f in filesNewestFirst) {
            val fileLines = runCatching {
                RandomAccessFile(f, "r").use { raf ->
                    val len = raf.length()
                    if (len <= 0L) return@use emptyList()
                    val startOffset = maxOf(0L, len - windowBytes)
                    val toRead = (len - startOffset).toInt()
                    val buf = ByteArray(toRead)
                    raf.seek(startOffset)
                    raf.readFully(buf)
                    val rawText = String(buf, Charsets.UTF_8)
                    val split = rawText.lines()
                    val trimmed = if (startOffset > 0L && split.size > 1) {
                        split.drop(1)
                    } else {
                        split
                    }
                    trimmed.filter { it.isNotBlank() }
                }
            }.getOrDefault(emptyList())

            if (fileLines.isNotEmpty()) {
                chunksNewestFirst.add(fileLines)
                collectedCount += fileLines.size
                if (collectedCount >= maxLines) break
            }
        }

        val result = ArrayList<String>(collectedCount)
        for (i in chunksNewestFirst.size - 1 downTo 0) {
            result.addAll(chunksNewestFirst[i])
        }
        if (result.size > maxLines) {
            result.subList(result.size - maxLines, result.size).toList()
        } else {
            result
        }
    }

    fun clear() = withFileLock {
        if (activeFile.exists()) activeFile.delete()
        for (i in 1..maxArchives) {
            val f = File(dir, "nullspace.log.$i")
            if (f.exists()) f.delete()
        }
    }
}

object NullSpaceLogger {

    private const val MAX_FILE_BYTES = 512L * 1024L
    private const val MAX_ARCHIVES = 3
    private const val NOTIFY_THROTTLE_MS = 150L
    private val safeSessionIdRegex = Regex("^[0-9a-f]{4,6}$")

    private val lastNotifyMs = AtomicLong(0L)
    private val timestampFormat = ThreadLocal.withInitial {
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    }
    private val ioExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "nullspace-log").apply { isDaemon = true }
    }

    @Volatile
    private var cachedWriter: RotatingFileLogWriter? = null

    private fun writer(context: Context): RotatingFileLogWriter {
        cachedWriter?.let { return it }
        synchronized(this) {
            cachedWriter?.let { return it }
            val dir = File(context.applicationContext.filesDir, "logs")
            return RotatingFileLogWriter(dir, MAX_FILE_BYTES, MAX_ARCHIVES).also {
                cachedWriter = it
            }
        }
    }

    fun formatEntry(
        level: LogLevel,
        tag: String,
        message: String,
        params: Map<String, Any?> = emptyMap(),
        throwable: Throwable? = null,
        nowMs: Long = System.currentTimeMillis(),
        threadName: String = Thread.currentThread().name,
    ): String {
        val ts = timestampFormat.get()?.format(Date(nowMs)) ?: "1970-01-01 00:00:00.000"
        val cleanMsg = LogSanitizer.redact(message.replace('\r', ' ').replace('\n', ' ').trim())
        val paramSuffix = if (params.isNotEmpty()) {
            val joined = params.entries.joinToString(" ") { (k, v) ->
                val rawVal = (v?.toString() ?: "null").replace('\r', ' ').replace('\n', ' ').trim()
                if (k == "sid" && safeSessionIdRegex.matches(rawVal)) {
                    "sid=$rawVal"
                } else {
                    LogSanitizer.redact("$k=$rawVal")
                }
            }
            " | $joined"
        } else {
            ""
        }
        val base = "[$ts] [${level.label}] [$tag] [$threadName] $cleanMsg$paramSuffix"
        if (throwable == null) return base

        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val stack = LogSanitizer.redact(sw.toString().trimEnd())
        return "$base\n$stack"
    }

    fun log(
        context: Context,
        level: LogLevel,
        tag: String,
        message: String,
        params: Map<String, Any?> = emptyMap(),
        throwable: Throwable? = null,
    ) {
        val entry = formatEntry(
            level = level,
            tag = tag,
            message = message,
            params = params,
            throwable = throwable,
        )
        if (BuildConfig.DEBUG) {
            runCatching {
                val logTag = "NullSpace/$tag"
                when (level) {
                    LogLevel.DEBUG -> Log.d(logTag, entry)
                    LogLevel.INFO -> Log.i(logTag, entry)
                    LogLevel.WARN -> Log.w(logTag, entry)
                    LogLevel.ERROR -> Log.e(logTag, entry)
                }
            }
        }
        val appCtx = context.applicationContext
        runCatching {
            ioExecutor.execute {
                runCatching { writer(appCtx).append(entry) }
                val now = System.currentTimeMillis()
                val prev = lastNotifyMs.get()
                if (now - prev >= NOTIFY_THROTTLE_MS && lastNotifyMs.compareAndSet(prev, now)) {
                    runCatching { VpnIpc.notifyLogsUpdated(appCtx) }
                }
            }
        }.onFailure {
            runCatching { writer(appCtx).append(entry) }
        }
    }

    fun d(context: Context, tag: String, msg: String, params: Map<String, Any?> = emptyMap()) =
        log(context, LogLevel.DEBUG, tag, msg, params)

    fun i(context: Context, tag: String, msg: String, params: Map<String, Any?> = emptyMap()) =
        log(context, LogLevel.INFO, tag, msg, params)

    fun w(
        context: Context,
        tag: String,
        msg: String,
        params: Map<String, Any?> = emptyMap(),
        throwable: Throwable? = null,
    ) = log(context, LogLevel.WARN, tag, msg, params, throwable)

    fun e(
        context: Context,
        tag: String,
        msg: String,
        params: Map<String, Any?> = emptyMap(),
        throwable: Throwable? = null,
    ) = log(context, LogLevel.ERROR, tag, msg, params, throwable)

    fun eSync(
        context: Context,
        tag: String,
        msg: String,
        params: Map<String, Any?> = emptyMap(),
        throwable: Throwable? = null,
    ) {
        runCatching {
            val entry = formatEntry(
                level = LogLevel.ERROR,
                tag = tag,
                message = msg,
                params = params,
                throwable = throwable,
            )
            if (BuildConfig.DEBUG) {
                runCatching { Log.e("NullSpace/$tag", entry) }
            }
            writer(context).append(entry)
        }
    }

    fun logHealthSnapshot(
        context: Context,
        stage: String,
        sid: String? = null,
    ) {
        runCatching {
            val pssMb = Debug.getPss() / 1024L
            val rt = Runtime.getRuntime()
            val heapMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
            val fdCount = runCatching { File("/proc/self/fd").list()?.size ?: -1 }.getOrDefault(-1)
            val threads = Thread.activeCount()
            val params = LinkedHashMap<String, Any?>(6)
            params["stage"] = stage
            if (!sid.isNullOrBlank()) params["sid"] = sid
            params["pssMb"] = pssMb
            params["heapMb"] = heapMb
            params["fdCount"] = fdCount
            params["threads"] = threads
            i(context, "HEALTH", "Снимок здоровья процесса", params)
        }
    }

    fun readRecentLines(context: Context, maxLines: Int = 400): List<String> {
        val appCtx = context.applicationContext
        return runCatching {
            ioExecutor.submit(Callable { writer(appCtx).readRecentLines(maxLines) }).get()
        }.getOrElse {
            runCatching { writer(appCtx).readRecentLines(maxLines) }.getOrDefault(emptyList())
        }
    }

    fun clear(context: Context) {
        val appCtx = context.applicationContext
        runCatching {
            ioExecutor.submit(Callable { writer(appCtx).clear() }).get()
        }.onFailure {
            runCatching { writer(appCtx).clear() }
        }
        runCatching { VpnIpc.notifyLogsUpdated(appCtx) }
    }
}
