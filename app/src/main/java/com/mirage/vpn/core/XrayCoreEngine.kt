package com.mirage.vpn.core

import android.content.Context
import com.mirage.vpn.data.MirageLogger
import com.mirage.vpn.parser.NetworkValidators
import go.Seq
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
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

data class PingProbeResult(
    val delayMs: Long?,
    val error: String? = null,
)

class XrayCoreEngine(context: Context) : ProxyCoreEngine {

    companion object {
        const val MAX_PING_BATCH_SIZE = 5
    }

    override val name: String = "Xray-core"

    private val appContext = context.applicationContext
    private val mutex = Mutex()
    private val initLock = Any()

    @Volatile
    private var seqInitialized = false

    @Volatile
    private var activeProtectFd: ((Int) -> Boolean)? = null

    @Volatile
    private var configuredDnsIp: String? = null

    private val nativeController by lazy {
        DialerController { fd ->
            activeProtectFd?.invoke(fd.toInt()) ?: true
        }
    }

    private fun ensureInitialized() {
        if (seqInitialized) return
        synchronized(initLock) {
            if (seqInitialized) return
            Seq.setContext(appContext)
            LibXray.touch()
            LibXray.registerDialerController(nativeController)
            LibXray.registerListenerController(nativeController)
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
                LibXray.setDNS(nativeController, "$dnsIp:53")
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
        val rawResponse = LibXray.invoke(requestJson)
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
            mutex.withLock {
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
                )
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

    suspend fun pingBatch(
        configs: List<Pair<String, String>>,
        timeoutSec: Int = 5,
        url: String = "https://www.gstatic.com/generate_204",
        bootstrapDns: String = NetworkValidators.DEFAULT_DNS_STRING,
    ): List<Long?> = pingBatchDetailed(configs, timeoutSec, url, bootstrapDns).map { it.delayMs }

    suspend fun pingSingle(
        xrayJson: String,
        outboundTag: String,
        timeoutSec: Int = 4,
        url: String = "https://www.gstatic.com/generate_204",
        bootstrapDns: String = NetworkValidators.DEFAULT_DNS_STRING,
    ): PingProbeResult = withContext(Dispatchers.IO) {
        coroutineContext.ensureActive()
        ensureBootstrapDnsForUiProcess(bootstrapDns)
        val payload = JSONObject()
            .put(
                "configs",
                JSONArray().put(
                    JSONObject()
                        .put("xrayJson", xrayJson)
                        .put("outboundTag", outboundTag),
                ),
            )
            .put("timeout", timeoutSec)
            .put("url", url)

        invokeMethod("pingBatch", payload).fold(
            onSuccess = { data ->
                val item = data.optJSONArray("results")?.optJSONObject(0)
                if (item != null && item.optBoolean("success", false)) {
                    val delay = item.optLong("delay", -1L)
                    if (delay >= 0L) {
                        PingProbeResult(delayMs = delay, error = null)
                    } else {
                        PingProbeResult(delayMs = null, error = "Некорректная задержка")
                    }
                } else {
                    val errText = item?.optString("error").orEmpty().ifBlank { "Недоступен" }
                    PingProbeResult(delayMs = null, error = errText)
                }
            },
            onFailure = { err ->
                val msg = err.message ?: "Ошибка pingBatch"
                MirageLogger.w(appContext, "Xray", "Ошибка pingSingle", throwable = err)
                PingProbeResult(delayMs = null, error = msg)
            },
        )
    }

    suspend fun pingBatchDetailed(
        configs: List<Pair<String, String>>,
        timeoutSec: Int = 4,
        url: String = "https://www.gstatic.com/generate_204",
        bootstrapDns: String = NetworkValidators.DEFAULT_DNS_STRING,
    ): List<PingProbeResult> = withContext(Dispatchers.IO) {
        if (configs.isEmpty()) return@withContext emptyList()
        ensureBootstrapDnsForUiProcess(bootstrapDns)
        val sem = Semaphore(10)
        coroutineScope {
            configs.map { (xrayJson, tag) ->
                async {
                    sem.withPermit {
                        coroutineContext.ensureActive()
                        pingSingle(
                            xrayJson = xrayJson,
                            outboundTag = tag,
                            timeoutSec = timeoutSec,
                            url = url,
                            bootstrapDns = bootstrapDns,
                        )
                    }
                }
            }.awaitAll()
        }
    }

    // A failed state query must not be interpreted as a confirmed shutdown.
    override fun isRunning(): Boolean =
        invokeMethod("getXrayState").getOrThrow().getBoolean("running")
}
