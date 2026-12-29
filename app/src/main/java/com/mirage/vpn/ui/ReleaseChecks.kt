package com.mirage.vpn.ui

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import com.mirage.vpn.core.Socks5Client
import com.mirage.vpn.data.NullSpaceStorage
import com.mirage.vpn.data.VpnIpc
import com.mirage.vpn.parser.SubscriptionRoute
import com.mirage.vpn.vpn.VpnStateSync
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URL
import javax.net.ssl.HttpsURLConnection

private const val REPO = "Enershinedev/NullSpace"
private const val API = "https://api.github.com/repos/$REPO/releases"
private const val MAX_BYTES = 128 * 1024
private const val DAY_MS = 86_400_000L
private const val HOUR_MS = 3_600_000L
private val stable = Regex("""(0|[1-9]\d{0,5})\.(0|[1-9]\d{0,5})\.(0|[1-9]\d{0,5})""")

// Informational only. A matching asset name and digest are NOT proof of APK authorship.
internal data class ReleaseInfo(val version: String, val notes: String) {
    fun newerThan(installed: String): Boolean {
        fun parts(value: String) = stable.matchEntire(value)?.groupValues?.drop(1)?.map(String::toInt)
        val current = parts(installed) ?: return false
        val remote = parts(version) ?: return false
        val index = remote.indices.firstOrNull { remote[it] != current[it] } ?: return false
        return remote[index] > current[index]
    }

    companion object {
        fun parse(body: String): ReleaseInfo {
            val json = JSONObject(body)
            require(json.get("prerelease") == false && json.get("draft") == false)
            val tag = json.getString("tag_name")
            require(tag.startsWith("v") && stable.matches(tag.drop(1)))
            require(json.getString("url") == "$API/${json.getLong("id")}")
            val url = "https://github.com/$REPO/releases/download/$tag/NullSpace-arm64.apk"
            val assets = json.getJSONArray("assets")
            val apk = (0 until assets.length()).map { assets.getJSONObject(it) }
                .single { it.getString("name") == "NullSpace-arm64.apk" }
            require(apk.getString("browser_download_url") == url && apk.getString("state") == "uploaded")
            require(apk.getLong("size") > 0 && apk.getString("digest").matches(Regex("sha256:[a-f0-9]{64}")))
            val summary = json.optString("body").take(2048).replace(Regex("""[\p{Cc}\p{Cf}\s]+"""), " ")
                .trim().take(240)
            return ReleaseInfo(tag.drop(1), summary)
        }
    }
}

internal data class ReleaseReply(
    val status: Int,
    val json: String = "",
    val etag: String? = null,
    val failure: String? = null,
) {
    fun problem(): String = failure ?: when (status) {
        200 -> "GitHub вернул неполные или неподходящие сведения о выпуске."
        304 -> "Нет сохранённой версии для сравнения."
        403, 429 -> "GitHub ограничил доступ. Повторите через час."
        in 300..399 -> "GitHub перенаправил запрос. Проверьте источник выпуска."
        in 400..599 -> "GitHub недоступен (HTTP $status). Повторите позже."
        else -> "Нет ответа от GitHub. Проверьте подключение."
    }

    companion object {
        fun failed(error: Exception): ReleaseReply = ReleaseReply(0, failure = when (error) {
            is java.net.UnknownHostException -> "Не удалось получить адрес GitHub. Проверьте DNS."
            is javax.net.ssl.SSLException -> "Не удалось подтвердить защищённое соединение с GitHub."
            is java.net.SocketTimeoutException -> "GitHub не ответил вовремя. Повторите позже."
            is java.net.ConnectException -> "Не удалось подключиться к GitHub. Повторите после подключения VPN."
            is IllegalArgumentException -> "Некорректный ответ GitHub."
            else -> null
        })
    }
}

internal data class ReleaseCache(
    val release: ReleaseInfo? = null,
    val etag: String? = null,
    val checked: Long = 0,
    val attempted: Long = 0,
    val limited: Boolean = false,
) {
    fun due(now: Long, manual: Boolean): Boolean {
        fun recent(at: Long, interval: Long) = at > 0 && now - at in 0 until interval
        if (recent(attempted, if (limited) HOUR_MS else 60_000L)) return false
        return manual || (!recent(checked, DAY_MS) && !recent(attempted, HOUR_MS))
    }

    fun accept(reply: ReleaseReply, now: Long): ReleaseCache {
        val attemptedCheck = copy(attempted = now, limited = reply.status in listOf(403, 429))
        return when (reply.status) {
            200 -> {
                val parsed = runCatching { ReleaseInfo.parse(reply.json) }.getOrNull() ?: return attemptedCheck
                val validator = reply.etag?.takeIf { it.length in 1..160 && it.all { c -> c in ' '..'~' } }
                attemptedCheck.copy(release = parsed, etag = validator, checked = now)
            }
            304 -> if (release != null && etag != null) attemptedCheck.copy(checked = now) else attemptedCheck
            else -> attemptedCheck
        }
    }
}

internal fun releaseHeaders(etag: String?): Map<String, String> = buildMap {
    put("Accept", "application/vnd.github+json")
    put("User-Agent", "NullSpace-Android")
    if (etag != null && etag.length in 1..160 && etag.all { it in ' '..'~' }) put("If-None-Match", etag)
}

private suspend fun fetchRelease(context: Context, etag: String?): ReleaseReply {
    val snapshot = NullSpaceStorage.readSubscriptionVpnState(context)
    val pid = VpnStateSync.findVpnProcessPid(context)
    val auth = NullSpaceStorage.readActiveSocksAuth(context)
    val pending = VpnIpc.subscriptionStartPending(context, snapshot, pid)
    val headers = releaseHeaders(etag)
    val request = currentCoroutineContext()
    request.ensureActive()
    // Like a subscription refresh, never retry outside an active or held tunnel.
    return SubscriptionRoute().fetch(snapshot, pid, auth, pending,
        direct = { fetchDirect(headers, request) },
        viaTunnel = { credentials ->
            val response = Socks5Client.httpGet(
                rawUrl = "$API/latest",
                creds = credentials,
                headers = headers,
                maxBodyBytes = MAX_BYTES,
                timeoutMs = 5_000,
                followRedirects = false,
                onStage = { request.ensureActive() },
            )
            request.ensureActive()
            require("content-range" !in response.headers)
            ReleaseReply(response.statusCode, response.body.toString(Charsets.UTF_8), response.headers["etag"])
        },
    )
}

private fun fetchDirect(headers: Map<String, String>, request: kotlin.coroutines.CoroutineContext): ReleaseReply {
    val connection = URL("$API/latest").openConnection() as HttpsURLConnection
    try {
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.connectTimeout = 5_000
        connection.readTimeout = 5_000
        headers.forEach { (key, value) -> connection.setRequestProperty(key, value) }
        val code = connection.responseCode
        if (code != 200) return ReleaseReply(code)
        require(connection.contentLengthLong <= MAX_BYTES && connection.getHeaderField("Content-Range") == null)
        val out = ByteArrayOutputStream()
        connection.inputStream.use { input ->
            val buffer = ByteArray(4096)
            while (true) {
                request.ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                require(out.size() + count <= MAX_BYTES)
                out.write(buffer, 0, count)
            }
        }
        return ReleaseReply(code, out.toString("UTF-8"), connection.getHeaderField("ETag"))
    } finally {
        connection.disconnect()
    }
}

// Foreground only. The opt-in is local to this installation, outside subscription backups.
internal class ReleaseChecks(private val context: Context, private val scope: CoroutineScope) {
    private val prefs by lazy { context.getSharedPreferences("release-check", Context.MODE_PRIVATE) }
    var cache by mutableStateOf(ReleaseCache())
        private set
    var automatic by mutableStateOf(false)
        private set
    var loaded by mutableStateOf(false)
        private set
    var busy by mutableStateOf(false)
        private set
    var message by mutableStateOf<String?>(null)
        private set
    private var request: Job? = null

    init {
        scope.launch {
            val (enabled, saved) = withContext(Dispatchers.IO) {
                val release = prefs.getString("version", null)?.let { ReleaseInfo(it, prefs.getString("notes", "").orEmpty()) }
                prefs.getBoolean("daily", false) to ReleaseCache(release, prefs.getString("etag", null),
                    prefs.getLong("checked", 0), prefs.getLong("attempted", 0), prefs.getBoolean("limited", false))
            }
            automatic = enabled
            cache = saved
            loaded = true
            check(manual = false)
        }
    }

    fun setDaily(value: Boolean) {
        automatic = value
        prefs.edit { putBoolean("daily", value) }
        if (value) check(manual = false)
    }

    fun cancel() {
        request?.cancel()
        message = "Проверка отменена"
    }

    fun check(manual: Boolean) {
        if (!loaded || busy || (!manual && !automatic)) return
        val now = System.currentTimeMillis()
        if (!cache.due(now, manual)) {
            if (manual) message = if (cache.limited) "Лимит GitHub. Повторите через час." else "Повторите через минуту."
            return
        }
        busy = true
        message = null
        cache = cache.copy(attempted = now)
        prefs.edit { putLong("attempted", now) }
        request = scope.launch {
            try {
                val (next, messageAfterCheck) = withContext(Dispatchers.IO) {
                    val reply = try {
                        withTimeoutOrNull(12_000) { fetchRelease(context, cache.etag) } ?: ReleaseReply(0)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        ReleaseReply.failed(e)
                    }
                    val result = cache.accept(reply, now)
                    result to if (result.checked == now) null else reply.problem()
                }
                ensureActive()
                cache = next
                prefs.edit {
                    putLong("checked", next.checked)
                    putBoolean("limited", next.limited)
                    putString("version", next.release?.version)
                    putString("notes", next.release?.notes)
                    putString("etag", next.etag)
                }
                message = messageAfterCheck
            } finally {
                busy = false
            }
        }
    }
}
