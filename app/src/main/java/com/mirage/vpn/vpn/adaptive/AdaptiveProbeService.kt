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
import com.mirage.vpn.BuildConfig
import com.mirage.vpn.core.AdaptivePlanRejectedException
import com.mirage.vpn.core.AdaptiveRouteStaleException
import com.mirage.vpn.core.DeepProbeTypedResult
import com.mirage.vpn.core.DeepProfileProbe
import com.mirage.vpn.core.EnginePlan
import com.mirage.vpn.core.LatencyTester
import com.mirage.vpn.core.ProbeRoundResult
import com.mirage.vpn.core.ProxyCoreEngine
import com.mirage.vpn.core.Socks5Client
import com.mirage.vpn.core.XrayCoreEngine
import com.mirage.vpn.core.adaptive.AdaptivePlan
import com.mirage.vpn.core.adaptive.AdaptivePlanResult
import com.mirage.vpn.core.awaitAuthenticatedSocks
import com.mirage.vpn.core.withSocksPort
import com.mirage.vpn.data.AdaptiveOutcome
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.NullSpaceStorage
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.SocksCredentials
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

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
    private val onExpired: ((Long) -> Unit)? = null,
) {
    private val lock = Object()
    private var armedRequestId: Long? = null
    private var deadlineElapsedMs: Long = 0L
    private var stopped = false
    @Volatile
    private var expired = false

    val hasExpired: Boolean
        get() = expired

    private val workerThread = Thread({
        while (true) {
            val expiredReqId: Long? = synchronized(lock) {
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
                        expired = true
                        return@synchronized reqId
                    }
                }
                null
            }
            if (expiredReqId != null) {
                runCatching { onExpired?.invoke(expiredReqId) }
                val procName = processNameProvider()
                if (procName.endsWith(expectedProcessSuffix)) {
                    onKillSelf()
                }
                continue
            }
            if (synchronized(lock) { stopped }) break
        }
    }, "adaptive-xray-watchdog").apply {
        isDaemon = true
        start()
    }

    fun arm(requestId: Long, timeoutMs: Long) {
        armUntil(requestId, nowElapsedMs() + timeoutMs.coerceAtLeast(0L))
    }

    fun armUntil(requestId: Long, deadlineElapsedMs: Long) {
        synchronized(lock) {
            if (stopped) return
            armedRequestId = requestId
            this.deadlineElapsedMs = deadlineElapsedMs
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

internal interface ProbeReplyTarget {
    fun sendDone(response: ProbeDoneResponse)
    fun linkToDeath(onDied: () -> Unit): AutoCloseable?
}

internal class MessengerProbeReplyTarget(
    private val replyTo: Messenger,
) : ProbeReplyTarget {
    override fun sendDone(response: ProbeDoneResponse) {
        runCatching {
            replyTo.send(ProbeProtocol.encodeDoneMessage(response))
        }
    }

    override fun linkToDeath(onDied: () -> Unit): AutoCloseable? {
        val binder = replyTo.binder
        val recipient = IBinder.DeathRecipient { onDied() }
        return try {
            binder.linkToDeath(recipient, 0)
            AutoCloseable { runCatching { binder.unlinkToDeath(recipient, 0) } }
        } catch (_: RemoteException) {
            null
        }
    }
}

/**
 * Core single-slot worker state machine for [AdaptiveProbeService].
 * Guarantees single-shot finalization and `activeRequestId` release even when cancellation,
 * unbind, destroy, or parent binder death arrives before the coroutine body starts executing.
 */
internal class AdaptiveProbeWorker(
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val nowElapsedMs: () -> Long = SystemClock::elapsedRealtime,
    private val isCleanupFailed: () -> Boolean,
    private val onDisarmWatchdog: (Long) -> Unit,
    private val runProbe: suspend (ProbeRunRequest, Long) -> ProbeDoneResponse,
) {
    private class ActiveRunEntry(
        val requestId: Long,
        val token: Long,
        val job: Job,
        val onEarlyCancel: () -> Unit,
    )

    private val stateLock = Any()
    private var activeRun: ActiveRunEntry? = null
    private var nextRunToken: Long = 1L
    private var destroyed: Boolean = false

    fun activeRequestIdOrNull(): Long? = synchronized(stateLock) { activeRun?.requestId }

    fun handleRun(request: ProbeRunRequest, replyTo: ProbeReplyTarget) {
        val now = nowElapsedMs()
        val validationError = ProbeProtocol.validateRunRequest(request, now)
        if (validationError != null) {
            val outcome = if (validationError == "expired") AdaptiveOutcome.TIMEOUT else AdaptiveOutcome.REJECTED
            replyTo.sendDone(
                ProbeDoneResponse(
                    requestId = request.requestId,
                    outcome = outcome,
                    actualEngine = null,
                    elapsedBucket = 0,
                    finishedElapsedMs = now,
                ),
            )
            return
        }

        val stateQueued = 0
        val stateRunning = 1
        val stateCancelledBeforeStart = 2

        val token: Long
        val entry: ActiveRunEntry?
        val parentDied = AtomicBoolean(false)
        val finalized = AtomicBoolean(false)
        val doneSent = AtomicBoolean(false)
        val runState = AtomicInteger(stateQueued)
        val deathUnlink = AtomicReference<AutoCloseable?>(null)

        fun unlinkDeathOnce() {
            deathUnlink.getAndSet(null)?.let { runCatching { it.close() } }
        }

        fun finalizeOnce(runToken: Long, responseOrNull: ProbeDoneResponse?) {
            if (!finalized.compareAndSet(false, true)) return
            unlinkDeathOnce()
            onDisarmWatchdog(request.requestId)
            synchronized(stateLock) {
                val cur = activeRun
                if (cur != null && cur.token == runToken && cur.requestId == request.requestId) {
                    activeRun = null
                }
            }
            if (!parentDied.get() && doneSent.compareAndSet(false, true)) {
                val response = responseOrNull ?: run {
                    val fin = nowElapsedMs()
                    val outcome = if (isCleanupFailed()) {
                        AdaptiveOutcome.CLEANUP_FAILED
                    } else {
                        AdaptiveOutcome.CANCELLED
                    }
                    ProbeDoneResponse(
                        requestId = request.requestId,
                        outcome = outcome,
                        actualEngine = null,
                        elapsedBucket = ProbeProtocol.elapsedBucketOf(fin - now),
                        finishedElapsedMs = fin,
                    )
                }
                replyTo.sendDone(response)
            }
        }

        var rejectOutcome: AdaptiveOutcome? = null
        synchronized(stateLock) {
            val current = activeRun
            if (destroyed) {
                rejectOutcome = AdaptiveOutcome.LOCAL
                token = 0L
                entry = null
            } else if (isCleanupFailed()) {
                rejectOutcome = AdaptiveOutcome.CLEANUP_FAILED
                token = 0L
                entry = null
            } else if (current != null && !current.job.isCompleted) {
                rejectOutcome = AdaptiveOutcome.BUSY
                token = 0L
                entry = null
            } else {
                token = nextRunToken++
                val job = scope.launch(dispatcher, start = CoroutineStart.LAZY) {
                    if (!runState.compareAndSet(stateQueued, stateRunning)) {
                        return@launch
                    }
                    val execStartedMs = nowElapsedMs()
                    var computedResponse: ProbeDoneResponse? = null
                    try {
                        if (!parentDied.get()) {
                            computedResponse = runProbe(request, execStartedMs)
                        }
                    } catch (_: CancellationException) {
                        val fin = nowElapsedMs()
                        val outcome = if (isCleanupFailed()) {
                            AdaptiveOutcome.CLEANUP_FAILED
                        } else {
                            AdaptiveOutcome.CANCELLED
                        }
                        computedResponse = ProbeDoneResponse(
                            requestId = request.requestId,
                            outcome = outcome,
                            actualEngine = null,
                            elapsedBucket = ProbeProtocol.elapsedBucketOf(fin - execStartedMs),
                            finishedElapsedMs = fin,
                        )
                    } catch (_: Exception) {
                        val fin = nowElapsedMs()
                        val outcome = if (isCleanupFailed()) {
                            AdaptiveOutcome.CLEANUP_FAILED
                        } else {
                            AdaptiveOutcome.LOCAL
                        }
                        computedResponse = ProbeDoneResponse(
                            requestId = request.requestId,
                            outcome = outcome,
                            actualEngine = null,
                            elapsedBucket = ProbeProtocol.elapsedBucketOf(fin - execStartedMs),
                            finishedElapsedMs = fin,
                        )
                    } finally {
                        finalizeOnce(token, computedResponse)
                    }
                }
                val created = ActiveRunEntry(
                    requestId = request.requestId,
                    token = token,
                    job = job,
                    onEarlyCancel = {
                        if (runState.compareAndSet(stateQueued, stateCancelledBeforeStart)) {
                            finalizeOnce(token, null)
                        }
                    },
                )
                activeRun = created
                entry = created
            }
        }

        rejectOutcome?.let { outcome ->
            replyTo.sendDone(
                ProbeDoneResponse(
                    requestId = request.requestId,
                    outcome = outcome,
                    actualEngine = null,
                    elapsedBucket = 0,
                    finishedElapsedMs = now,
                ),
            )
            return
        }

        val active = entry ?: return
        active.job.invokeOnCompletion {
            finalizeOnce(token, null)
        }

        val unlink = replyTo.linkToDeath {
            parentDied.set(true)
            cancelByToken(token, request.requestId, "Parent binder died")
        }
        if (unlink == null) {
            parentDied.set(true)
            active.job.cancel(CancellationException("Parent binder already dead"))
            active.onEarlyCancel()
            return
        }
        deathUnlink.set(unlink)
        if (finalized.get()) {
            unlinkDeathOnce()
            return
        }
        active.job.start()
    }

    fun handleCancel(requestId: Long) {
        val target = synchronized(stateLock) {
            activeRun?.takeIf { it.requestId == requestId }
        } ?: return
        target.job.cancel(CancellationException("Cancelled by parent"))
        target.onEarlyCancel()
    }

    fun cancelActive(reason: String = "Service unbound or destroyed") {
        val target = synchronized(stateLock) { activeRun } ?: return
        target.job.cancel(CancellationException(reason))
        target.onEarlyCancel()
    }

    fun destroy(): Job? {
        val target = synchronized(stateLock) {
            destroyed = true
            activeRun
        }
        target?.job?.cancel(CancellationException("Service destroyed"))
        target?.onEarlyCancel()
        return target?.job
    }

    private fun cancelByToken(runToken: Long, requestId: Long, reason: String) {
        val target = synchronized(stateLock) {
            activeRun?.takeIf { it.token == runToken && it.requestId == requestId }
        } ?: return
        target.job.cancel(CancellationException(reason))
        target.onEarlyCancel()
    }
}

/**
 * Runs a single isolated Xray probe while propagating the shared probe deadline to every
 * blocking JNI call (`isRunning`, bootstrap DNS / `validateConfig`, `start`, `awaitSocks`
 * `checkEngine`, and `stopChecked`) and latching `CLEANUP_FAILED` if cleanup or watchdog expires.
 */
internal suspend fun runAdaptiveXrayProbe(
    requestId: Long,
    expiresElapsedMs: Long,
    deepProbe: DeepProfileProbe,
    engine: ProxyCoreEngine,
    engineKindForXray: EngineKind,
    watchdog: NativeWatchdog,
    preparePlan: suspend (SocksCredentials) -> AdaptivePlanResult,
    authenticateSocks: (SocksCredentials, Int) -> Unit,
    probeRound: suspend (SocksCredentials, Long) -> ProbeRoundResult,
    requireDirectRoute: () -> Unit,
    nowElapsedMs: () -> Long = SystemClock::elapsedRealtime,
    totalProbeTimeoutMs: Long = ProbeProtocol.TOTAL_PROBE_TIMEOUT_MS,
    socksTimeoutMs: Long = ProbeProtocol.SOCKS_TIMEOUT_MS,
    httpTimeoutMs: Long = ProbeProtocol.HTTP_TARGET_TIMEOUT_MS,
    cleanupTimeoutMs: Long = ProbeProtocol.CLEANUP_TIMEOUT_MS,
    openPort: suspend (suspend (SocksCredentials) -> DeepProbeTypedResult) -> DeepProbeTypedResult =
        { start -> withSocksPort(start = start) },
    startedMs: Long = nowElapsedMs(),
    allowNativeFallbackOnStartConfigFailure: Boolean = false,
): ProbeDoneResponse {
    if (deepProbe.isCleanupFailed || watchdog.hasExpired) {
        deepProbe.markCleanupFailed()
        return ProbeDoneResponse(
            requestId = requestId,
            outcome = AdaptiveOutcome.CLEANUP_FAILED,
            actualEngine = null,
            elapsedBucket = 0,
            finishedElapsedMs = startedMs,
        )
    }
    val nowBeforeProbe = nowElapsedMs()
    val remainingBudgetMs = (expiresElapsedMs - nowBeforeProbe)
        .coerceAtMost(totalProbeTimeoutMs)
    if (remainingBudgetMs <= 0L) {
        val fin = nowElapsedMs()
        return ProbeDoneResponse(
            requestId = requestId,
            outcome = AdaptiveOutcome.TIMEOUT,
            actualEngine = null,
            elapsedBucket = ProbeProtocol.elapsedBucketOf(fin - startedMs),
            finishedElapsedMs = fin,
        )
    }
    val probeDeadlineMs = nowBeforeProbe + remainingBudgetMs

    val typedResult = deepProbe.runTyped(
        engine = engine,
        engineKindForXray = engineKindForXray,
        prepare = { auth ->
            val planResult = try {
                watchdog.armUntil(requestId, probeDeadlineMs)
                preparePlan(auth)
            } finally {
                watchdog.disarm(requestId)
            }
            when (planResult) {
                is AdaptivePlanResult.Rejected -> throw AdaptivePlanRejectedException(planResult.reason)
                is AdaptivePlanResult.Ready -> planResult.toEnginePlan()
            }
        },
        awaitSocks = { auth, timeoutMs ->
            val now = nowElapsedMs()
            val socksDeadlineMs = minOf(now + timeoutMs, probeDeadlineMs)
            awaitAuthenticatedSocks(
                timeoutMs = socksDeadlineMs - now,
                nowMs = nowElapsedMs,
                checkEngine = {
                    val running = try {
                        watchdog.armUntil(requestId, socksDeadlineMs)
                        engine.isRunning()
                    } finally {
                        watchdog.disarm(requestId)
                    }
                    check(!deepProbe.isCleanupFailed && !watchdog.hasExpired) { "Истёк срок ожидания JNI Xray" }
                    check(running) { "Временный Xray остановился" }
                },
                authenticate = { authenticateSocks(auth, it) },
            )
        },
        probeRound = probeRound,
        requireDirectRoute = requireDirectRoute,
        nowElapsedMs = nowElapsedMs,
        totalTimeoutMs = remainingBudgetMs,
        socksTimeoutMs = socksTimeoutMs,
        httpTimeoutMs = httpTimeoutMs,
        cleanupTimeoutMs = cleanupTimeoutMs,
        openPort = openPort,
        armNativeWatchdog = { timeoutMs -> watchdog.arm(requestId, timeoutMs) },
        disarmNativeWatchdog = { watchdog.disarm(requestId) },
        allowNativeFallbackOnStartConfigFailure = allowNativeFallbackOnStartConfigFailure,
    )

    val finalOutcome = if (deepProbe.isCleanupFailed || watchdog.hasExpired) {
        deepProbe.markCleanupFailed()
        AdaptiveOutcome.CLEANUP_FAILED
    } else {
        typedResult.outcome
    }

    return ProbeDoneResponse(
        requestId = requestId,
        outcome = finalOutcome,
        actualEngine = typedResult.actualEngine,
        elapsedBucket = ProbeProtocol.elapsedBucketOf(typedResult.elapsedMs),
        finishedElapsedMs = typedResult.finishedElapsedMs,
    )
}

internal sealed class WorkerRunAdmission {
    data class Admitted(
        val profile: VpnProfile,
        val group: SubscriptionGroup?,
        val effectiveSettings: AppSettings,
        val effectivePolicy: AdaptiveEffectivePolicy,
    ) : WorkerRunAdmission()

    data class Rejected(val reason: String) : WorkerRunAdmission()
}

/**
 * Validates a `RUN` request in `:adaptiveN` against fresh disk library and the single
 * [AdaptiveEffectivePolicy] before starting Xray. Any revoked flag or digest mismatch
 * rejects with `STALE` before any probe work begins.
 */
internal fun evaluateWorkerRunAdmission(
    request: ProbeRunRequest,
    subscriptions: List<SubscriptionGroup>,
    profiles: List<VpnProfile>,
    settings: AppSettings,
    isDebugBuild: Boolean = BuildConfig.DEBUG,
    configuredMaxSlots: Int = AdaptiveRuntimeFeatures.maxProbeSlots,
    nativeHy2GateEnabled: Boolean = AdaptiveRuntimeFeatures.automaticNativeHy2Enabled,
    labOverrides: Set<StrategyId> = AdaptiveRuntimeFeatures.activeExperimentalStrategies,
): WorkerRunAdmission {
    val profile = profiles.firstOrNull { it.id == request.profileId }
        ?: return WorkerRunAdmission.Rejected("profile_missing")

    val actualProfileDigest = ProbeDigest.profileConfigDigest(request.nonce, profile)
    if (actualProfileDigest != request.expectedConfigDigest) {
        return WorkerRunAdmission.Rejected("profile_digest_mismatch")
    }

    if (!settings.adaptiveRecovery) return WorkerRunAdmission.Rejected("adaptive_recovery_disabled")
    val admittedSettings = ProbeDigest.admittedSettings(request, settings)
        ?: return WorkerRunAdmission.Rejected("settings_digest_mismatch")
    val effectivePolicy = AdaptiveEffectivePolicy.resolve(
        settings = admittedSettings,
        isDebugBuild = isDebugBuild,
        configuredMaxSlots = configuredMaxSlots,
        nativeHy2GateEnabled = nativeHy2GateEnabled,
    )
    if (!effectivePolicy.adaptiveRecovery) {
        return WorkerRunAdmission.Rejected("adaptive_recovery_disabled")
    }

    if (!effectivePolicy.isStrategyAllowed(
            strategy = request.strategyId,
            isDebugBuild = isDebugBuild,
            labOverrides = labOverrides,
            requireAdaptiveRecovery = true,
        )
    ) {
        return WorkerRunAdmission.Rejected("strategy_not_allowed")
    }

    val group = subscriptions.firstOrNull { it.id == profile.subscriptionId }
    val effectiveSettings = effectivePolicy.applyTo(admittedSettings)
    return WorkerRunAdmission.Admitted(
        profile = profile,
        group = group,
        effectiveSettings = effectiveSettings,
        effectivePolicy = effectivePolicy,
    )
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

    private lateinit var ipcThread: HandlerThread
    private lateinit var messenger: Messenger
    private lateinit var watchdog: NativeWatchdog
    private lateinit var worker: AdaptiveProbeWorker

    override fun onCreate() {
        super.onCreate()
        watchdog = NativeWatchdog(
            expectedProcessSuffix = expectedProcessSuffix,
            onExpired = { deepProbe.markCleanupFailed() },
        )
        worker = AdaptiveProbeWorker(
            scope = scope,
            dispatcher = Dispatchers.IO,
            nowElapsedMs = SystemClock::elapsedRealtime,
            isCleanupFailed = { deepProbe.isCleanupFailed || watchdog.hasExpired },
            onDisarmWatchdog = { reqId -> watchdog.disarm(reqId) },
            runProbe = { req, startedMs -> runProbeOnIo(req, startedMs) },
        )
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
        if (::worker.isInitialized) {
            worker.cancelActive("Service unbound")
        }
        return false
    }

    override fun onDestroy() {
        if (::ipcThread.isInitialized) ipcThread.quitSafely()
        val jobToWatch = if (::worker.isInitialized) worker.destroy() else null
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
        val request = ProbeProtocol.decodeRunMessage(msg) ?: return
        if (!::worker.isInitialized) return
        worker.handleRun(request, MessengerProbeReplyTarget(replyTo))
    }

    private fun handleCancelMessage(msg: Message) {
        val cancelReq = ProbeProtocol.decodeCancelMessage(msg) ?: return
        if (!::worker.isInitialized) return
        worker.handleCancel(cancelReq.requestId)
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

        val admitted = when (
            val admission = evaluateWorkerRunAdmission(
                request = request,
                subscriptions = subscriptions,
                profiles = profiles,
                settings = settings,
            )
        ) {
            is WorkerRunAdmission.Rejected -> {
                val fin = SystemClock.elapsedRealtime()
                return ProbeDoneResponse(
                    requestId = request.requestId,
                    outcome = AdaptiveOutcome.STALE,
                    actualEngine = null,
                    elapsedBucket = ProbeProtocol.elapsedBucketOf(fin - startedMs),
                    finishedElapsedMs = fin,
                )
            }
            is WorkerRunAdmission.Admitted -> admission
        }

        val profile = admitted.profile
        val group = admitted.group
        val effectiveSettings = admitted.effectiveSettings
        val engineKindForXray = if (profile.protocol == ProfileProtocol.HYSTERIA2) {
            EngineKind.XRAY_HY2
        } else {
            EngineKind.XRAY
        }

        return runAdaptiveXrayProbe(
            requestId = request.requestId,
            expiresElapsedMs = request.expiresElapsedMs,
            deepProbe = deepProbe,
            engine = engine,
            engineKindForXray = engineKindForXray,
            watchdog = watchdog,
            preparePlan = { auth ->
                engine.ensureBootstrapDnsForUiProcess(effectiveSettings.dnsServer)
                AdaptivePlan.build(
                    profile = profile,
                    settings = effectiveSettings,
                    auth = auth,
                    strategy = request.strategyId,
                    group = group,
                    isolateControlTargets = true,
                    effectivePolicy = admitted.effectivePolicy,
                    requireAdaptiveRecovery = true,
                    validate = engine::validateConfig,
                )
            },
            authenticateSocks = Socks5Client::checkReady,
            probeRound = { auth, timeoutMs ->
                LatencyTester.probeRound(
                    creds = auth,
                    timeoutMs = timeoutMs.toInt().coerceAtLeast(1),
                    nowElapsedMs = SystemClock::elapsedRealtime,
                )
            },
            requireDirectRoute = { verifyDirectNetwork(request.networkHandle) },
            nowElapsedMs = SystemClock::elapsedRealtime,
            startedMs = startedMs,
            allowNativeFallbackOnStartConfigFailure = request.strategyId == StrategyId.BASE &&
                engineKindForXray == EngineKind.XRAY_HY2,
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
}

class AdaptiveProbeService0 : AdaptiveProbeService() {
    override val expectedProcessSuffix: String = ":adaptive0"
}

class AdaptiveProbeService1 : AdaptiveProbeService() {
    override val expectedProcessSuffix: String = ":adaptive1"
}
