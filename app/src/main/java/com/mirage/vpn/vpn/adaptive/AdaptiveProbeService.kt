package com.mirage.vpn.vpn.adaptive

import android.app.Application
import android.app.Service
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.RemoteException
import android.os.SystemClock
import com.mirage.vpn.core.AdaptivePlanRejectedException
import com.mirage.vpn.core.AdaptiveRouteStaleException
import com.mirage.vpn.core.DeepProfileProbe
import com.mirage.vpn.core.EnginePlan
import com.mirage.vpn.core.LatencyTester
import com.mirage.vpn.core.Socks5Client
import com.mirage.vpn.core.XrayCoreEngine
import com.mirage.vpn.core.adaptive.AdaptivePlan
import com.mirage.vpn.core.adaptive.AdaptivePlanResult
import com.mirage.vpn.core.awaitAuthenticatedSocks
import com.mirage.vpn.data.AdaptiveOutcome
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.NullSpaceStorage
import com.mirage.vpn.data.ProfileProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Independent watchdog thread guarding JNI libXray calls that might outlive coroutine timeouts.
 * Only terminates the current process if its process name ends with [expectedProcessSuffix]
 * and the armed [requestId] is still active when the deadline expires.
 */
internal class NativeWatchdog(
    private val expectedProcessSuffix: String,
    private val processNameProvider: () -> String = { runCatching { Application.getProcessName() }.getOrDefault("") },
    private val nowElapsedMs: () -> Long = SystemClock::elapsedRealtime,
    private val onKillSelf: () -> Unit = { Process.killProcess(Process.myPid()) },
) {
    private val lock = Object()
    private var armedRequestId: Long? = null
    private var deadlineElapsedMs: Long = 0L
    private var stopped = false

    private val workerThread = Thread({
        synchronized(lock) {
            while (!stopped) {
                val reqId = armedRequestId
                if (reqId == null) {
                    runCatching { lock.wait() }
                    continue
                }
                val remaining = deadlineElapsedMs - nowElapsedMs()
                if (remaining > 0L) {
                    runCatching { lock.wait(remaining) }
                    continue
                }
                if (armedRequestId == reqId) {
                    armedRequestId = null
                    val procName = processNameProvider()
                    if (procName.endsWith(expectedProcessSuffix)) {
                        onKillSelf()
                    }
                }
            }
        }
    }, "adaptive-xray-watchdog").apply {
        isDaemon = true
        start()
    }

    fun arm(requestId: Long, timeoutMs: Long) {
        synchronized(lock) {
            if (stopped) return
            armedRequestId = requestId
            deadlineElapsedMs = nowElapsedMs() + timeoutMs.coerceAtLeast(100L)
            lock.notifyAll()
        }
    }

    fun disarm(requestId: Long) {
        synchronized(lock) {
            if (armedRequestId == requestId) {
                armedRequestId = null
                lock.notifyAll()
            }
        }
    }

    fun shutdown() {
        synchronized(lock) {
            stopped = true
            armedRequestId = null
            lock.notifyAll()
        }
        workerThread.interrupt()
    }
}

internal fun shutdownWatchdogAfterJob(job: Job?, shutdown: () -> Unit) {
    if (job == null || job.isCompleted) {
        shutdown()
    } else {
        job.invokeOnCompletion { shutdown() }
    }
}

/**
 * Bound service running temporary Xray candidate probes in an isolated `:adaptiveN` process.
 * Holds exactly one [XrayCoreEngine] and allows at most one active `RUN` request at a time.
 */
open class AdaptiveProbeService : Service() {

    protected open val expectedProcessSuffix: String = ":adaptive0"

    private val engine by lazy { XrayCoreEngine(applicationContext) }
    private val deepProbe = DeepProfileProbe()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateLock = Any()

    @Volatile
    private var activeRequestId: Long? = null

    @Volatile
    private var activeJob: Job? = null

    private lateinit var ipcThread: HandlerThread
    private lateinit var messenger: Messenger
    private lateinit var watchdog: NativeWatchdog

    override fun onCreate() {
        super.onCreate()
        watchdog = NativeWatchdog(expectedProcessSuffix = expectedProcessSuffix)
        ipcThread = HandlerThread("adaptive-probe-ipc").apply { start() }
        val handler = object : Handler(ipcThread.looper) {
            override fun handleMessage(msg: Message) {
                onIncomingMessage(msg)
            }
        }
        messenger = Messenger(handler)
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onUnbind(intent: Intent?): Boolean {
        cancelActiveRun()
        return false
    }

    override fun onDestroy() {
        if (::ipcThread.isInitialized) ipcThread.quitSafely()
        val jobToWatch = synchronized(stateLock) {
            val job = activeJob
            job?.cancel(CancellationException("Service destroyed"))
            job
        }
        scope.cancel()
        if (::watchdog.isInitialized) {
            shutdownWatchdogAfterJob(jobToWatch) { watchdog.shutdown() }
        }
        super.onDestroy()
    }

    private fun onIncomingMessage(msg: Message) {
        if (!ProbeProtocol.isSendingUidAllowed(msg.sendingUid, Process.myUid())) {
            return
        }
        when (msg.what) {
            ProbeProtocol.MSG_RUN -> handleRunMessage(msg)
            ProbeProtocol.MSG_CANCEL -> handleCancelMessage(msg)
        }
    }

    private fun handleRunMessage(msg: Message) {
        val replyTo = msg.replyTo ?: return
        val now = SystemClock.elapsedRealtime()
        val request = ProbeProtocol.decodeRunMessage(msg)
        if (request == null) {
            return
        }
        val validationError = ProbeProtocol.validateRunRequest(request, now)
        if (validationError != null) {
            val outcome = if (validationError == "expired") AdaptiveOutcome.TIMEOUT else AdaptiveOutcome.REJECTED
            sendDone(
                replyTo = replyTo,
                response = ProbeDoneResponse(
                    requestId = request.requestId,
                    outcome = outcome,
                    actualEngine = null,
                    elapsedBucket = 0,
                    finishedElapsedMs = now,
                ),
            )
            return
        }

        synchronized(stateLock) {
            if (activeRequestId != null || activeJob?.isCompleted == false) {
                sendDone(
                    replyTo = replyTo,
                    response = ProbeDoneResponse(
                        requestId = request.requestId,
                        outcome = AdaptiveOutcome.BUSY,
                        actualEngine = null,
                        elapsedBucket = 0,
                        finishedElapsedMs = now,
                    ),
                )
                return
            }
            activeRequestId = request.requestId
            activeJob = scope.launch(Dispatchers.IO) {
                executeRun(request, replyTo)
            }
        }
    }

    private fun handleCancelMessage(msg: Message) {
        val cancelReq = ProbeProtocol.decodeCancelMessage(msg) ?: return
        synchronized(stateLock) {
            if (activeRequestId == cancelReq.requestId) {
                activeJob?.cancel(CancellationException("Cancelled by parent"))
            }
        }
    }

    private fun cancelActiveRun() {
        synchronized(stateLock) {
            activeJob?.cancel(CancellationException("Service unbound or destroyed"))
        }
    }

    private suspend fun executeRun(request: ProbeRunRequest, replyTo: Messenger) {
        val startedMs = SystemClock.elapsedRealtime()
        val binder = replyTo.binder
        var deathRecipient: IBinder.DeathRecipient? = null
        var parentDied = false

        val response: ProbeDoneResponse = try {
            val recipient = IBinder.DeathRecipient {
                parentDied = true
                synchronized(stateLock) {
                    if (activeRequestId == request.requestId) {
                        activeJob?.cancel(CancellationException("Parent binder died"))
                    }
                }
            }
            try {
                binder.linkToDeath(recipient, 0)
                deathRecipient = recipient
            } catch (_: RemoteException) {
                parentDied = true
                return
            }

            runProbeOnIo(request, startedMs)
        } catch (_: CancellationException) {
            val fin = SystemClock.elapsedRealtime()
            val outcome = if (deepProbe.isCleanupFailed) {
                AdaptiveOutcome.CLEANUP_FAILED
            } else {
                AdaptiveOutcome.CANCELLED
            }
            ProbeDoneResponse(
                requestId = request.requestId,
                outcome = outcome,
                actualEngine = null,
                elapsedBucket = ProbeProtocol.elapsedBucketOf(fin - startedMs),
                finishedElapsedMs = fin,
            )
        } catch (_: Exception) {
            val fin = SystemClock.elapsedRealtime()
            val outcome = if (deepProbe.isCleanupFailed) {
                AdaptiveOutcome.CLEANUP_FAILED
            } else {
                AdaptiveOutcome.LOCAL
            }
            ProbeDoneResponse(
                requestId = request.requestId,
                outcome = outcome,
                actualEngine = null,
                elapsedBucket = ProbeProtocol.elapsedBucketOf(fin - startedMs),
                finishedElapsedMs = fin,
            )
        } finally {
            deathRecipient?.let { runCatching { binder.unlinkToDeath(it, 0) } }
            watchdog.disarm(request.requestId)
            synchronized(stateLock) {
                if (activeRequestId == request.requestId) {
                    activeRequestId = null
                    activeJob = null
                }
            }
        }

        if (!parentDied) {
            sendDone(replyTo, response)
        }
    }

    private suspend fun runProbeOnIo(request: ProbeRunRequest, startedMs: Long): ProbeDoneResponse {
        if (deepProbe.isCleanupFailed) {
            return ProbeDoneResponse(
                requestId = request.requestId,
                outcome = AdaptiveOutcome.CLEANUP_FAILED,
                actualEngine = null,
                elapsedBucket = 0,
                finishedElapsedMs = startedMs,
            )
        }

        val (subscriptions, profiles, settings) = try {
            NullSpaceStorage.readLibrary(applicationContext)
        } catch (_: Exception) {
            val fin = SystemClock.elapsedRealtime()
            return ProbeDoneResponse(
                requestId = request.requestId,
                outcome = AdaptiveOutcome.STALE,
                actualEngine = null,
                elapsedBucket = ProbeProtocol.elapsedBucketOf(fin - startedMs),
                finishedElapsedMs = fin,
            )
        }

        val profile = profiles.firstOrNull { it.id == request.profileId }
        if (profile == null) {
            val fin = SystemClock.elapsedRealtime()
            return ProbeDoneResponse(
                requestId = request.requestId,
                outcome = AdaptiveOutcome.STALE,
                actualEngine = null,
                elapsedBucket = ProbeProtocol.elapsedBucketOf(fin - startedMs),
                finishedElapsedMs = fin,
            )
        }

        val actualProfileDigest = ProbeDigest.profileConfigDigest(request.nonce, profile)
        val actualSettingsDigest = ProbeDigest.settingsDigest(request.nonce, settings)
        if (actualProfileDigest != request.expectedConfigDigest || actualSettingsDigest != request.settingsDigest) {
            val fin = SystemClock.elapsedRealtime()
            return ProbeDoneResponse(
                requestId = request.requestId,
                outcome = AdaptiveOutcome.STALE,
                actualEngine = null,
                elapsedBucket = ProbeProtocol.elapsedBucketOf(fin - startedMs),
                finishedElapsedMs = fin,
            )
        }

        val group = subscriptions.firstOrNull { it.id == profile.subscriptionId }
        val engineKindForXray = if (profile.protocol == ProfileProtocol.HYSTERIA2) {
            EngineKind.XRAY_HY2
        } else {
            EngineKind.XRAY
        }

        val remainingBudgetMs = (request.expiresElapsedMs - SystemClock.elapsedRealtime())
            .coerceAtMost(ProbeProtocol.TOTAL_PROBE_TIMEOUT_MS)
        if (remainingBudgetMs <= 0L) {
            val fin = SystemClock.elapsedRealtime()
            return ProbeDoneResponse(
                requestId = request.requestId,
                outcome = AdaptiveOutcome.TIMEOUT,
                actualEngine = null,
                elapsedBucket = ProbeProtocol.elapsedBucketOf(fin - startedMs),
                finishedElapsedMs = fin,
            )
        }

        val typedResult = deepProbe.runTyped(
            engine = engine,
            engineKindForXray = engineKindForXray,
            prepare = { auth ->
                engine.ensureBootstrapDnsForUiProcess(settings.dnsServer)
                val planResult = try {
                    watchdog.arm(request.requestId, remainingBudgetMs + ProbeProtocol.CLEANUP_TIMEOUT_MS)
                    AdaptivePlan.build(
                        profile = profile,
                        settings = settings,
                        auth = auth,
                        strategy = request.strategyId,
                        group = group,
                        isolateControlTargets = true,
                        validate = engine::validateConfig,
                    )
                } finally {
                    watchdog.disarm(request.requestId)
                }
                when (planResult) {
                    is AdaptivePlanResult.Rejected -> throw AdaptivePlanRejectedException(planResult.reason)
                    is AdaptivePlanResult.Ready -> EnginePlan(
                        config = planResult.config,
                        nativeHy2 = planResult.engineKind == EngineKind.NATIVE_HY2,
                        fallbackReason = planResult.fallbackReason,
                    )
                }
            },
            awaitSocks = { auth, timeoutMs ->
                awaitAuthenticatedSocks(
                    timeoutMs = timeoutMs,
                    nowMs = SystemClock::elapsedRealtime,
                    checkEngine = { check(engine.isRunning()) { "Временный Xray остановился" } },
                    authenticate = { Socks5Client.checkReady(auth) },
                )
            },
            probeRound = { auth, timeoutMs ->
                LatencyTester.probeRound(
                    creds = auth,
                    timeoutMs = timeoutMs.toInt().coerceAtLeast(1),
                    nowElapsedMs = SystemClock::elapsedRealtime,
                )
            },
            requireDirectRoute = { verifyDirectNetwork(request.networkHandle) },
            nowElapsedMs = SystemClock::elapsedRealtime,
            totalTimeoutMs = remainingBudgetMs,
            socksTimeoutMs = ProbeProtocol.SOCKS_TIMEOUT_MS,
            httpTimeoutMs = ProbeProtocol.HTTP_TARGET_TIMEOUT_MS,
            cleanupTimeoutMs = ProbeProtocol.CLEANUP_TIMEOUT_MS,
            armNativeWatchdog = { timeoutMs -> watchdog.arm(request.requestId, timeoutMs) },
            disarmNativeWatchdog = { watchdog.disarm(request.requestId) },
        )

        return ProbeDoneResponse(
            requestId = request.requestId,
            outcome = typedResult.outcome,
            actualEngine = typedResult.actualEngine,
            elapsedBucket = ProbeProtocol.elapsedBucketOf(typedResult.elapsedMs),
            finishedElapsedMs = typedResult.finishedElapsedMs,
        )
    }

    private fun verifyDirectNetwork(expectedHandle: Long) {
        val manager = getSystemService(ConnectivityManager::class.java)
            ?: throw AdaptiveRouteStaleException("No ConnectivityManager")
        val active = manager.activeNetwork
            ?: throw AdaptiveRouteStaleException("No active network")
        if (expectedHandle != 0L && active.networkHandle != expectedHandle) {
            throw AdaptiveRouteStaleException("Network handle mismatch")
        }
        val caps = manager.getNetworkCapabilities(active)
            ?: throw AdaptiveRouteStaleException("No network capabilities")
        val usable = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
        if (!usable) {
            throw AdaptiveRouteStaleException("Direct network unavailable")
        }
    }

    private fun sendDone(replyTo: Messenger, response: ProbeDoneResponse) {
        runCatching {
            replyTo.send(ProbeProtocol.encodeDoneMessage(response))
        }
    }
}

class AdaptiveProbeService0 : AdaptiveProbeService() {
    override val expectedProcessSuffix: String = ":adaptive0"
}

class AdaptiveProbeService1 : AdaptiveProbeService() {
    override val expectedProcessSuffix: String = ":adaptive1"
}
