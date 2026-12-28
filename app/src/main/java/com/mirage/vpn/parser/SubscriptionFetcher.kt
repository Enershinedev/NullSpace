package com.mirage.vpn.parser

import android.content.Context
import com.mirage.vpn.core.Socks5Client
import com.mirage.vpn.data.LogSanitizer
import com.mirage.vpn.data.NullSpaceLogger
import com.mirage.vpn.data.NullSpaceStorage
import com.mirage.vpn.data.SocksCredentials
import com.mirage.vpn.data.SubscriptionInfo
import com.mirage.vpn.data.VpnIpc
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.vpn.VpnStateSync
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLException

internal class RequestCancelHandle {
    private val lock = Any()
    private val cancelledFlag = AtomicBoolean(false)
    private val closers = LinkedHashSet<() -> Unit>()

    val isCancelled: Boolean get() = cancelledFlag.get()

    fun checkCancelled() {
        if (cancelledFlag.get()) {
            throw CancellationException("Загрузка подписки отменена")
        }
    }

    fun register(close: () -> Unit): AutoCloseable {
        val alreadyCancelled = synchronized(lock) {
            if (cancelledFlag.get()) {
                true
            } else {
                closers.add(close)
                false
            }
        }
        if (alreadyCancelled) {
            runCatching(close)
            throw CancellationException("Загрузка подписки отменена")
        }
        return AutoCloseable {
            synchronized(lock) {
                closers.remove(close)
            }
        }
    }

    fun cancel() {
        val toClose = synchronized(lock) {
            cancelledFlag.set(true)
            val copy = closers.toList()
            closers.clear()
            copy
        }
        for (close in toClose) {
            runCatching(close)
        }
    }
}

internal class SafeSubscriptionException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

data class FetchedSubscription(
    val body: String,
    val info: SubscriptionInfo,
)

data class FetchedSubscriptionProfiles(
    val fetched: FetchedSubscription,
    val profiles: List<VpnProfile>,
    val usedUserAgent: String,
)

object SubscriptionFetcher {

    const val DEFAULT_USER_AGENT = "v2rayNG/1.9.0"
    const val MAX_SUBSCRIPTION_BYTES = 8 * 1024 * 1024
    val FALLBACK_USER_AGENTS = listOf("v2rayN/6.60", "HiddifyNext/2.0.5")
    private const val TAG = "Sub"

    internal fun safeUserMessage(err: Throwable, fallback: String = "Не удалось загрузить подписку"): String =
        when (err) {
            is SafeSubscriptionException -> err.message?.takeIf { it.isNotBlank() } ?: fallback
            is SocketTimeoutException -> "Превышено время ожидания ответа сервера"
            is UnknownHostException -> "Не удалось определить адрес сервера подписки"
            is SSLException -> "Ошибка защищённого соединения (TLS)"
            is java.io.IOException -> "Сетевая ошибка при загрузке подписки"
            is IllegalStateException -> {
                val msg = err.message.orEmpty()
                when {
                    msg.startsWith("Обновление подписки отложено") -> msg
                    msg.startsWith("Подписка удалена") -> msg
                    msg.startsWith("Размер ") -> msg
                    msg.startsWith("HTTP ") -> "Ошибка HTTP при загрузке подписки"
                    msg.startsWith("В подписке не найдено") -> msg
                    else -> fallback
                }
            }
            else -> fallback
        }

    internal fun readBoundedUtf8(
        input: InputStream,
        maxBytes: Int = MAX_SUBSCRIPTION_BYTES,
        label: String = "подписки",
        strictUtf8: Boolean = false,
        expectedBytes: Long = -1,
        checkCancelled: () -> Unit = {},
    ): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            checkCancelled()
            val read = input.read(buf, 0, minOf(buf.size, maxBytes - total + 1))
            if (read == -1) break
            total += read
            if (total > maxBytes) {
                throw SafeSubscriptionException("Размер $label превышает лимит (${maxBytes / (1024 * 1024)} МБ)")
            }
            out.write(buf, 0, read)
        }
        if (expectedBytes >= 0 && total.toLong() != expectedBytes) {
            throw SafeSubscriptionException("Неполный ответ сервера подписки")
        }
        val bytes = out.toByteArray()
        return if (strictUtf8) StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        else String(bytes, StandardCharsets.UTF_8)
    }

    internal fun fetchDirect(
        url: String,
        userAgent: String = DEFAULT_USER_AGENT,
        cancelHandle: RequestCancelHandle? = null,
        onConnectionOpen: ((HttpURLConnection) -> Unit)? = null,
        checkCancelled: () -> Unit = {},
    ): FetchedSubscription {
        cancelHandle?.checkCancelled()
        checkCancelled()
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 15_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", userAgent.ifBlank { DEFAULT_USER_AGENT })
            setRequestProperty("Accept", "*/*")
        }
        onConnectionOpen?.invoke(conn)
        val connReg = cancelHandle?.register { conn.disconnect() }
        try {
            cancelHandle?.checkCancelled()
            checkCancelled()
            val code = conn.responseCode
            cancelHandle?.checkCancelled()
            checkCancelled()
            if (code !in 200..299 || code == 206 || conn.getHeaderField("Content-Range") != null) {
                throw SafeSubscriptionException("HTTP $code при загрузке подписки")
            }
            if (conn.contentLengthLong > MAX_SUBSCRIPTION_BYTES) {
                throw SafeSubscriptionException("Размер подписки превышает лимит (${MAX_SUBSCRIPTION_BYTES / (1024 * 1024)} МБ)")
            }
            val body = conn.inputStream.use { stream ->
                val streamReg = cancelHandle?.register { stream.close() }
                try {
                    readBoundedUtf8(stream, expectedBytes = conn.contentLengthLong) {
                        cancelHandle?.checkCancelled()
                        checkCancelled()
                    }
                } finally {
                    streamReg?.close()
                }
            }
            cancelHandle?.checkCancelled()
            checkCancelled()
            val info = parseHeaders(
                url = url,
                userInfoHeader = conn.getHeaderField("subscription-userinfo"),
                titleHeader = conn.getHeaderField("profile-title"),
                updateIntervalHeader = conn.getHeaderField("profile-update-interval"),
            )
            return FetchedSubscription(body = body, info = info)
        } finally {
            connReg?.close()
            runCatching { conn.disconnect() }
        }
    }

    internal fun fetchViaSocks(
        url: String,
        creds: SocksCredentials,
        userAgent: String = DEFAULT_USER_AGENT,
        cancelHandle: RequestCancelHandle? = null,
        checkCancelled: () -> Unit = {},
    ): FetchedSubscription {
        cancelHandle?.checkCancelled()
        checkCancelled()
        val socketRegs = ArrayList<AutoCloseable>(2)
        val resp = try {
            Socks5Client.httpGet(
                rawUrl = url,
                creds = creds,
                headers = mapOf(
                    "User-Agent" to userAgent.ifBlank { DEFAULT_USER_AGENT },
                    "Accept" to "*/*",
                ),
                timeoutMs = 15_000,
                maxBodyBytes = MAX_SUBSCRIPTION_BYTES,
                onSocket = { sock ->
                    cancelHandle?.let { handle ->
                        socketRegs.add(handle.register { sock.close() })
                    }
                },
            )
        } finally {
            for (reg in socketRegs) {
                runCatching { reg.close() }
            }
        }
        cancelHandle?.checkCancelled()
        checkCancelled()
        if (resp.statusCode !in 200..299 || resp.statusCode == 206 || "content-range" in resp.headers) {
            throw SafeSubscriptionException("HTTP ${resp.statusCode} при загрузке подписки через туннель")
        }
        val body = String(resp.body, StandardCharsets.UTF_8)
        val info = parseHeaders(
            url = url,
            userInfoHeader = resp.headers["subscription-userinfo"],
            titleHeader = resp.headers["profile-title"],
            updateIntervalHeader = resp.headers["profile-update-interval"],
        )
        return FetchedSubscription(body = body, info = info)
    }

    private fun SubscriptionRoute.fetchSmart(
        url: String,
        userAgent: String,
        context: Context,
        cancelHandle: RequestCancelHandle? = null,
        onConnectionOpen: ((HttpURLConnection) -> Unit)? = null,
        checkCancelled: () -> Unit = {},
    ): FetchedSubscription {
        cancelHandle?.checkCancelled()
        checkCancelled()
        if (url.trim().startsWith("http://", ignoreCase = true)) {
            throw SafeSubscriptionException("Подписки по незащищённому HTTP не поддерживаются. Используйте HTTPS.")
        }
        val snapshot = NullSpaceStorage.readSubscriptionVpnState(context)
        val livePid = VpnStateSync.findVpnProcessPid(context)
        return fetch(
            snapshot, livePid, NullSpaceStorage.readActiveSocksAuth(context),
            startPending = VpnIpc.subscriptionStartPending(context, snapshot, livePid),
            direct = { SubscriptionFetcher.fetchDirect(url, userAgent, cancelHandle, onConnectionOpen, checkCancelled) },
            viaTunnel = { SubscriptionFetcher.fetchViaSocks(url, it, userAgent, cancelHandle, checkCancelled) },
        )
    }

    suspend fun fetchAndParseCancellable(
        url: String,
        context: Context? = null,
        primaryUserAgent: String = DEFAULT_USER_AGENT,
        fallbackUserAgents: List<String> = FALLBACK_USER_AGENTS,
        fetcher: ((String, String) -> FetchedSubscription)? = null,
    ): FetchedSubscriptionProfiles = fetchAndParseCancellableInternal(
        url = url,
        context = context,
        primaryUserAgent = primaryUserAgent,
        fallbackUserAgents = fallbackUserAgents,
        fetcher = fetcher,
        cancellableFetcher = null,
    )

    internal suspend fun fetchAndParseCancellableInternal(
        url: String,
        context: Context? = null,
        primaryUserAgent: String = DEFAULT_USER_AGENT,
        fallbackUserAgents: List<String> = FALLBACK_USER_AGENTS,
        fetcher: ((String, String) -> FetchedSubscription)? = null,
        cancellableFetcher: ((String, String, RequestCancelHandle) -> FetchedSubscription)? = null,
    ): FetchedSubscriptionProfiles = coroutineScope {
        val ctx = currentCoroutineContext()
        ctx.ensureActive()
        val cancelHandle = RequestCancelHandle()
        val watcher = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                cancelHandle.cancel()
            }
        }
        try {
            fetchAndParse(
                url = url,
                context = context,
                primaryUserAgent = primaryUserAgent,
                fallbackUserAgents = fallbackUserAgents,
                fetcher = fetcher,
                cancellableFetcher = cancellableFetcher,
                cancelHandle = cancelHandle,
                checkCancelled = {
                    cancelHandle.checkCancelled()
                    ctx.ensureActive()
                },
            )
        } catch (err: Throwable) {
            if (cancelHandle.isCancelled || !ctx.isActive) {
                throw (err as? CancellationException) ?: CancellationException("Загрузка подписки отменена", err)
            }
            throw err
        } finally {
            watcher.cancel()
        }
    }

    fun fetchAndParse(
        url: String,
        context: Context? = null,
        primaryUserAgent: String = DEFAULT_USER_AGENT,
        fallbackUserAgents: List<String> = FALLBACK_USER_AGENTS,
        fetcher: ((String, String) -> FetchedSubscription)? = null,
        onConnectionOpen: ((HttpURLConnection) -> Unit)? = null,
        checkCancelled: () -> Unit = {},
    ): FetchedSubscriptionProfiles = fetchAndParse(
        url = url,
        context = context,
        primaryUserAgent = primaryUserAgent,
        fallbackUserAgents = fallbackUserAgents,
        fetcher = fetcher,
        cancellableFetcher = null,
        cancelHandle = null,
        onConnectionOpen = onConnectionOpen,
        checkCancelled = checkCancelled,
    )

    internal fun fetchAndParse(
        url: String,
        context: Context? = null,
        primaryUserAgent: String = DEFAULT_USER_AGENT,
        fallbackUserAgents: List<String> = FALLBACK_USER_AGENTS,
        fetcher: ((String, String) -> FetchedSubscription)? = null,
        cancellableFetcher: ((String, String, RequestCancelHandle) -> FetchedSubscription)? = null,
        cancelHandle: RequestCancelHandle? = null,
        onConnectionOpen: ((HttpURLConnection) -> Unit)? = null,
        checkCancelled: () -> Unit = {},
    ): FetchedSubscriptionProfiles {
        cancelHandle?.checkCancelled()
        checkCancelled()
        val route = SubscriptionRoute()
        val request: (String, String) -> FetchedSubscription = when {
            cancellableFetcher != null -> { u, ua ->
                cancellableFetcher(u, ua, cancelHandle ?: RequestCancelHandle())
            }
            fetcher != null -> fetcher
            else -> { u, ua ->
                route.fetchSmart(u, ua, requireNotNull(context), cancelHandle, onConnectionOpen, checkCancelled)
            }
        }
        val primary = request(url, primaryUserAgent)
        checkCancelled()
        val primaryReport = SubscriptionParser.parseDetailed(primary.body)
        if (primaryReport.profiles.isNotEmpty()) {
            return FetchedSubscriptionProfiles(primary, primaryReport.profiles, primaryUserAgent)
        }
        var bestReason = primaryReport.firstReason

        for (fallbackUa in fallbackUserAgents) {
            checkCancelled()
            if (context != null) {
                NullSpaceLogger.w(
                    context,
                    TAG,
                    "Ответ подписки не в формате подписки, повтор с fallback User-Agent",
                    mapOf("primaryUa" to primaryUserAgent, "fallbackUa" to fallbackUa),
                )
            }
            val retry = try {
                request(url, fallbackUa)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Throwable) {
                checkCancelled()
                if (context != null) {
                    NullSpaceLogger.w(
                        context,
                        TAG,
                        "Fallback User-Agent не сработал",
                        mapOf("fallbackUa" to fallbackUa, "code" to LogSanitizer.classifyFailureCode(err)),
                    )
                }
                null
            } ?: continue
            checkCancelled()
            val retryReport = SubscriptionParser.parseDetailed(retry.body)
            if (retryReport.profiles.isNotEmpty()) {
                if (context != null) {
                    NullSpaceLogger.i(
                        context,
                        TAG,
                        "Подписка загружена через fallback User-Agent",
                        mapOf("userAgent" to fallbackUa, "count" to retryReport.profiles.size),
                    )
                }
                return FetchedSubscriptionProfiles(retry, retryReport.profiles, fallbackUa)
            }
            if (bestReason == null && retryReport.firstReason != null) {
                bestReason = retryReport.firstReason
            }
        }

        throw SafeSubscriptionException(bestReason ?: "В подписке не найдено поддерживаемых профилей")
    }

    fun parseHeaders(
        url: String,
        userInfoHeader: String?,
        titleHeader: String?,
        updateIntervalHeader: String?,
        nowMs: Long = System.currentTimeMillis(),
    ): SubscriptionInfo {
        var upload = 0L
        var download = 0L
        var total = 0L
        var expire = 0L

        if (!userInfoHeader.isNullOrBlank()) {
            userInfoHeader.split(";").forEach { part ->
                val kv = part.trim().split("=", limit = 2)
                if (kv.size == 2) {
                    val v = kv[1].trim().toLongOrNull() ?: 0L
                    when (kv[0].trim().lowercase()) {
                        "upload" -> upload = v
                        "download" -> download = v
                        "total" -> total = v
                        "expire" -> expire = v
                    }
                }
            }
        }

        val title = decodeProfileTitle(titleHeader)
        val interval = updateIntervalHeader?.trim()?.toIntOrNull() ?: 0

        return SubscriptionInfo(
            url = url,
            title = title,
            uploadBytes = upload,
            downloadBytes = download,
            totalBytes = total,
            expireEpochSec = expire,
            updateIntervalHours = interval,
            lastUpdatedMs = nowMs,
        )
    }

    fun decodeProfileTitle(rawTitle: String?): String {
        val value = rawTitle?.trim().orEmpty()
        if (value.isEmpty()) return ""
        if (value.startsWith("base64:", ignoreCase = true)) {
            val b64 = value.substringAfter(":")
            return Base64Helper.decodeLenient(b64)?.trim().orEmpty()
        }
        return ShareLinkParsers.percentDecode(value)
    }
}
