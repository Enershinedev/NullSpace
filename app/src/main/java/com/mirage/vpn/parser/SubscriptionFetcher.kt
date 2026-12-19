package com.mirage.vpn.parser

import android.content.Context
import com.mirage.vpn.core.Socks5Client
import com.mirage.vpn.data.MirageLogger
import com.mirage.vpn.data.MirageStorage
import com.mirage.vpn.data.SocksCredentials
import com.mirage.vpn.data.SubscriptionInfo
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.vpn.VpnStateSync
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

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

    internal fun readBoundedUtf8(
        input: InputStream,
        maxBytes: Int = MAX_SUBSCRIPTION_BYTES,
        label: String = "подписки",
    ): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val read = input.read(buf, 0, minOf(buf.size, maxBytes - total + 1))
            if (read == -1) break
            total += read
            if (total > maxBytes) {
                throw IllegalStateException("Размер $label превышает лимит (${maxBytes / (1024 * 1024)} МБ)")
            }
            out.write(buf, 0, read)
        }
        return String(out.toByteArray(), StandardCharsets.UTF_8)
    }

    fun fetch(url: String, userAgent: String = DEFAULT_USER_AGENT): FetchedSubscription {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 15_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", userAgent.ifBlank { DEFAULT_USER_AGENT })
            setRequestProperty("Accept", "*/*")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code при загрузке подписки")
            }
            if (conn.contentLengthLong > MAX_SUBSCRIPTION_BYTES) {
                throw IllegalStateException("Размер подписки превышает лимит (${MAX_SUBSCRIPTION_BYTES / (1024 * 1024)} МБ)")
            }
            val body = conn.inputStream.use { readBoundedUtf8(it, MAX_SUBSCRIPTION_BYTES) }
            val info = parseHeaders(
                url = url,
                userInfoHeader = conn.getHeaderField("subscription-userinfo"),
                titleHeader = conn.getHeaderField("profile-title"),
                updateIntervalHeader = conn.getHeaderField("profile-update-interval"),
            )
            return FetchedSubscription(body = body, info = info)
        } finally {
            conn.disconnect()
        }
    }

    fun fetchViaSocks(
        url: String,
        creds: SocksCredentials,
        userAgent: String = DEFAULT_USER_AGENT,
    ): FetchedSubscription {
        val resp = Socks5Client.httpGet(
            rawUrl = url,
            creds = creds,
            headers = mapOf(
                "User-Agent" to userAgent.ifBlank { DEFAULT_USER_AGENT },
                "Accept" to "*/*",
            ),
            timeoutMs = 15_000,
            maxBodyBytes = MAX_SUBSCRIPTION_BYTES,
        )
        if (resp.statusCode !in 200..299) {
            throw IllegalStateException("HTTP ${resp.statusCode} при загрузке подписки через туннель")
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

    fun fetchSmart(
        url: String,
        userAgent: String = DEFAULT_USER_AGENT,
        context: Context? = null,
    ): FetchedSubscription {
        if (context != null && url.trim().startsWith("http://", ignoreCase = true)) {
            MirageLogger.w(
                context,
                TAG,
                "Небезопасная загрузка подписки по HTTP без TLS",
                mapOf("url" to url),
            )
        }
        if (context != null) {
            val vpnState = MirageStorage.readVpnState(context)
            val livePid = VpnStateSync.findVpnProcessPid(context)
            val creds = MirageStorage.readActiveSocksAuth(context)
            if (vpnState.state == VpnConnectionState.RUNNING && livePid != null && creds != null) {
                val viaTunnel = runCatching { fetchViaSocks(url, creds, userAgent) }
                if (viaTunnel.isSuccess) {
                    return viaTunnel.getOrThrow()
                }
                MirageLogger.d(
                    context,
                    TAG,
                    "Загрузка через туннель не удалась, fallback на прямой запрос",
                    mapOf("url" to url, "err" to (viaTunnel.exceptionOrNull()?.message ?: "")),
                )
            }
        }
        return fetch(url, userAgent)
    }

    fun fetchAndParse(
        url: String,
        context: Context? = null,
        primaryUserAgent: String = DEFAULT_USER_AGENT,
        fallbackUserAgents: List<String> = FALLBACK_USER_AGENTS,
        fetcher: (String, String) -> FetchedSubscription = { u, ua -> fetchSmart(u, ua, context) },
    ): FetchedSubscriptionProfiles {
        val primary = fetcher(url, primaryUserAgent)
        val primaryParsed = SubscriptionParser.parse(primary.body)
        if (primaryParsed.isNotEmpty()) {
            return FetchedSubscriptionProfiles(primary, primaryParsed, primaryUserAgent)
        }

        for (fallbackUa in fallbackUserAgents) {
            if (context != null) {
                MirageLogger.w(
                    context,
                    TAG,
                    "Ответ подписки не в формате подписки, повтор с fallback User-Agent",
                    mapOf("url" to url, "primaryUa" to primaryUserAgent, "fallbackUa" to fallbackUa),
                )
            }
            val retryResult = runCatching { fetcher(url, fallbackUa) }
            retryResult.onSuccess { retry ->
                val retryParsed = SubscriptionParser.parse(retry.body)
                if (retryParsed.isNotEmpty()) {
                    if (context != null) {
                        MirageLogger.i(
                            context,
                            TAG,
                            "Подписка загружена через fallback User-Agent",
                            mapOf("url" to url, "userAgent" to fallbackUa, "count" to retryParsed.size),
                        )
                    }
                    return FetchedSubscriptionProfiles(retry, retryParsed, fallbackUa)
                }
            }.onFailure { err ->
                if (context != null) {
                    MirageLogger.w(
                        context,
                        TAG,
                        "Fallback User-Agent не сработал",
                        mapOf("url" to url, "fallbackUa" to fallbackUa),
                        err,
                    )
                }
            }
        }

        throw IllegalStateException("В подписке не найдено поддерживаемых профилей")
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
        return runCatching { URLDecoder.decode(value.replace("+", "%2B"), "UTF-8") }.getOrDefault(value)
    }
}
