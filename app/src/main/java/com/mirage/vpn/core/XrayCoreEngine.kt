package com.mirage.vpn.core

import android.content.Context
import com.mirage.vpn.data.NullSpaceLogger
import com.mirage.vpn.parser.NetworkValidators
import go.Seq
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import libXray.DialerController
import libXray.LibXray
import org.json.JSONArray
import org.json.JSONObject

object XrayInvokeCodec {

    fun buildRequest(
        method: String,
        payload: JSONObject? = null,
        apiVersion: Long = LibXray.LibXrayAPIVersion,
    ): String {
        val root = JSONObject()
        root.put("apiVersion", apiVersion)
        root.put("method", method)
        if (payload != null) {
            root.put("payload", payload)
        }
        return root.toString()
    }

    fun buildXrayJsonPayload(xrayJson: String): JSONObject =
        JSONObject().put("xrayJson", xrayJson)

    internal fun buildPingPayload(configs: List<XrayPingTarget>, timeoutSec: Int, url: String): JSONObject {
        require(configs.size in 1..XRAY_PING_BATCH_SIZE)
        val entries = JSONArray()
        configs.forEach { entries.put(buildXrayJsonPayload(it.config).put("outboundTag", it.outboundTag)) }
        return JSONObject().put("configs", entries).put("timeout", timeoutSec).put("url", url)
    }

    internal fun parsePingResults(data: JSONObject, expectedCount: Int): List<PingProbeResult> {
        val results = data.getJSONArray("results")
        require(results.length() == expectedCount) { "Неожиданное число результатов pingBatch" }
        return List(expectedCount) { i ->
            val item = results.getJSONObject(i)
            if (item.getBoolean("success")) {
                val delay = item.optLong("delay", -1)
                if (delay >= 0L) PingProbeResult(delay)
                else PingProbeResult(null, "Некорректная задержка")
            } else {
                PingProbeResult(null, item.optString("error").ifBlank { "Недоступен" })
            }
        }
    }

    fun parseResponse(rawResponse: String): Result<JSONObject> = runCatching {
        val json = JSONObject(rawResponse)
        val success = json.optBoolean("success", false)
        if (!success) {
            val error = json.optString("error", "Unknown libXray error")
            throw IllegalStateException(error.ifBlank { "Unknown libXray error" })
        }
        json.optJSONObject("data") ?: JSONObject()
    }

    fun buildMinimalSmokeConfig(socksPort: Int): String {
        val root = JSONObject()
        root.put(
            "log",
            JSONObject().put("loglevel", "warning"),
        )
        root.put(
            "inbounds",
            JSONArray().put(
                JSONObject()
                    .put("tag", "socks-in")
                    .put("listen", "127.0.0.1")
                    .put("port", socksPort)
                    .put("protocol", "socks")
                    .put(
                        "settings",
                        JSONObject()
                            .put("auth", "noauth")
                            .put("udp", true),
                    ),
            ),
        )
        root.put(
            "outbounds",
            JSONArray().put(
                JSONObject()
                    .put("tag", "direct")
                    .put("protocol", "freedom"),
            ),
        )
        return root.toString()
    }
}

enum class PingFailure { INCONCLUSIVE, CONFIG_ERROR }

data class PingProbeResult(
    val delayMs: Long?,
    val error: String? = null,
    val measurement: com.mirage.vpn.data.PingMeasurement? = null,
    val failure: PingFailure = PingFailure.INCONCLUSIVE,
    val routeStability: PingRouteStability? = null,
    val routeSnapshot: PingRouteSnapshot? = null,
    val outcomeKind: PingOutcomeKind? = null,
    val timedOut: Boolean = false,
    val isRetry: Boolean = false,
)

/**
 * Ограниченный потокобезопасный LRU-кэш результатов `testXray` по SHA-256 конфига.
 * Исключает повторные дорогостоящие JNI-вызовы валидации при массовых/повторных пингах.
 */
internal class ConfigValidationCache(
    private val maxEntries: Int = 2048,
    private val ttlMs: Long = 15L * 60L * 1_000L,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private data class Entry(val result: CoreValidationResult, val storedAtMs: Long)

    private val map = object : LinkedHashMap<String, Entry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean =
            size > maxEntries
    }

    fun get(config: String): CoreValidationResult? {
        val key = sha256(config)
        val now = nowMs()
        synchronized(map) {
            val entry = map[key] ?: return null
            if (now - entry.storedAtMs !in 0L..ttlMs) {
                map.remove(key)
                return null
            }
            return entry.result
        }
    }

    fun put(config: String, result: CoreValidationResult) {
        val key = sha256(config)
        val now = nowMs()
        synchronized(map) {
            map[key] = Entry(result, now)
        }
    }

    fun clear() {
        synchronized(map) { map.clear() }
    }

    internal fun size(): Int = synchronized(map) { map.size }

    private fun sha256(input: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}

internal data class XrayPingTarget(val config: String, val outboundTag: String)

internal suspend fun pingWithSingleFallback(
    targets: List<XrayPingTarget>,
    ping: (List<XrayPingTarget>) -> Result<List<PingProbeResult>>,
    onBatchFailure: () -> Unit,
): List<PingProbeResult> {
    coroutineContext.ensureActive()
    val batch = ping(targets)
    coroutineContext.ensureActive()
    batch.getOrNull()?.let { return it }
    if (targets.size == 1) {
        return listOf(PingProbeResult(null, batch.exceptionOrNull()?.message ?: "Ошибка pingBatch"))
    }
    onBatchFailure()
    return targets.map { target ->
        coroutineContext.ensureActive()
        val result = ping(listOf(target)).getOrElse {
            listOf(PingProbeResult(null, it.message ?: "Ошибка pingBatch"))
        }.single()
        coroutineContext.ensureActive()
        result
    }
}

internal interface XrayNativeBridge {
    fun init(controller: DialerController)
    fun setDns(controller: DialerController, dnsAddr: String)
    fun invoke(requestJson: String): String
}

private class LibXrayNativeBridge(private val appContext: Context) : XrayNativeBridge {
    override fun init(controller: DialerController) {
        Seq.setContext(appContext)
        LibXray.touch()
        LibXray.registerDialerController(controller)
        LibXray.registerListenerController(controller)
    }

    override fun setDns(controller: DialerController, dnsAddr: String) {
        LibXray.setDNS(controller, dnsAddr)
    }

    override fun invoke(requestJson: String): String = LibXray.invoke(requestJson)
}

class XrayCoreEngine internal constructor(
    private val appContext: Context?,
    private val nativeBridge: XrayNativeBridge,
) : ProxyCoreEngine {

    constructor(context: Context) : this(
        appContext = context.applicationContext,
        nativeBridge = LibXrayNativeBridge(context.applicationContext),
    )

    override val name: String = "Xray-core"

    private val mutex = Mutex()
    private val initLock = Any()
    private val validationCache = ConfigValidationCache()

    @Volatile
    private var seqInitialized = false

    @Volatile
    private var activeProtectFd: ((Int) -> Boolean)? = null

    @Volatile
    private var configuredDnsIp: String? = null

    private val nativeController by lazy {
        DialerController { fd ->
            val protect = activeProtectFd ?: return@DialerController true
            if (fd < 0L || fd > Int.MAX_VALUE.toLong()) return@DialerController false
            runCatching { protect(fd.toInt()) }.getOrDefault(false)
        }
    }

    private fun ensureInitialized() {
        if (seqInitialized) return
        synchronized(initLock) {
            if (seqInitialized) return
            nativeBridge.init(nativeController)
            seqInitialized = true
        }
    }

    fun registerDialerController(
        protectFd: ((Int) -> Boolean)?,
        bootstrapDnsIp: String? = null,
    ) {
        ensureInitialized()
        activeProtectFd = protectFd
        if (protectFd != null) {
            applyBootstrapDns(bootstrapDnsIp ?: NetworkValidators.DEFAULT_DNS_STRING)
        }
    }

    fun ensureBootstrapDnsForUiProcess(dnsServer: String = NetworkValidators.DEFAULT_DNS_STRING) {
        ensureInitialized()
        applyBootstrapDns(dnsServer)
    }

    private fun applyBootstrapDns(rawDns: String) {
        val dnsIp = NetworkValidators.sanitizeDns(rawDns)
        if (configuredDnsIp == dnsIp) return
        synchronized(initLock) {
            if (configuredDnsIp == dnsIp) return
            runCatching {
                nativeBridge.setDns(nativeController, "$dnsIp:53")
                configuredDnsIp = dnsIp
            }.onFailure { err ->
                configuredDnsIp = null
                throw IllegalStateException("Xray не смог установить DNS $dnsIp", err)
            }
        }
    }

    private fun invokeMethod(method: String, payload: JSONObject? = null): Result<JSONObject> {
        ensureInitialized()
        val requestJson = XrayInvokeCodec.buildRequest(method = method, payload = payload)
        val rawResponse = nativeBridge.invoke(requestJson)
        return XrayInvokeCodec.parseResponse(rawResponse)
    }

    override suspend fun version(): String = withContext(Dispatchers.IO) {
        mutex.withLock {
            invokeMethod("xrayVersion")
                .map { data -> data.optString("version", "unknown") }
                .getOrElse { error -> "error: ${error.message}" }
        }
    }

    override suspend fun validateConfig(config: String): CoreValidationResult =
        withContext(Dispatchers.IO) {
            validationCache.get(config)?.let { return@withContext it }
            mutex.withLock {
                validationCache.get(config)?.let { return@withLock it }
                val payload = XrayInvokeCodec.buildXrayJsonPayload(config)
                invokeMethod("testXray", payload).fold(
                    onSuccess = {
                        CoreValidationResult(ok = true, message = "Конфиг валиден")
                    },
                    onFailure = { error ->
                        CoreValidationResult(
                            ok = false,
                            message = error.message ?: "Ошибка валидации",
                        )
                    },
                ).also { result ->
                    if (result.ok) validationCache.put(config, result)
                }
            }
        }

    override suspend fun start(config: String, socksPort: Int): Result<Unit> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val payload = XrayInvokeCodec.buildXrayJsonPayload(config)
                invokeMethod("runXray", payload).map { }
            }
        }

    override suspend fun stop(): Result<Unit> = withContext(Dispatchers.IO) {
        mutex.withLock {
            invokeMethod("stopXray").map { }
        }
    }

    internal suspend fun pingBatch(
        targets: List<XrayPingTarget>,
        timeoutSec: Int = 4,
        url: String = LatencyTester.TEST_URL,
        bootstrapDns: String = NetworkValidators.DEFAULT_DNS_STRING,
    ): List<PingProbeResult> = withContext(Dispatchers.IO) {
        coroutineContext.ensureActive()
        ensureBootstrapDnsForUiProcess(bootstrapDns)
        fun ping(items: List<XrayPingTarget>): Result<List<PingProbeResult>> =
            invokeMethod("pingBatch", XrayInvokeCodec.buildPingPayload(items, timeoutSec, url))
                .mapCatching { XrayInvokeCodec.parsePingResults(it, items.size) }

        pingWithSingleFallback(targets, ::ping) {
            appContext?.let { ctx ->
                NullSpaceLogger.w(ctx, "Xray", "Пакетный URL-тест не выполнен, повтор по одному профилю",
                    mapOf("count" to targets.size))
            }
        }
    }

    // A failed state query must not be interpreted as a confirmed shutdown.
    override fun isRunning(): Boolean =
        invokeMethod("getXrayState").getOrThrow().getBoolean("running")
}
