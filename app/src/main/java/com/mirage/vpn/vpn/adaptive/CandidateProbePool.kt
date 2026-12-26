package com.mirage.vpn.vpn.adaptive

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.os.SystemClock
import com.mirage.vpn.core.Hysteria2XrayConverter
import com.mirage.vpn.core.NativeCandidateProbe
import com.mirage.vpn.core.ProbeAdmission
import com.mirage.vpn.data.AdaptiveFeatures
import com.mirage.vpn.data.AdaptiveOutcome
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.VpnProfile
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal enum class ProbeCleanupState {
    CLEAN,
    BUSY,
    UNCONFIRMED_CLEANUP,
}

/**
 * Thread-safe lazy holder for a single shared [CandidateProbePool] instance.
 * Preserves active/closing generations and any late unconfirmed-cleanup state
 * across close/recreate so recreating the pool can never bypass an in-flight
 * probe or an unconfirmed native/worker cleanup.
 */
internal class ProbePoolHolder(
    private val factory: () -> CandidateProbePool,
) {
    private val lock = Any()

    @Volatile
    private var instance: CandidateProbePool? = null

    private val retiringPools = CopyOnWriteArrayList<CandidateProbePool>()

    private val unconfirmedCleanupSticky = AtomicBoolean(false)

    private val onStateChangedListeners = CopyOnWriteArrayList<() -> Unit>()

    fun addOnStateChangedListener(listener: () -> Unit): AutoCloseable {
        onStateChangedListeners.add(listener)
        return AutoCloseable { onStateChangedListeners.remove(listener) }
    }

    private fun notifyStateChanged() {
        for (listener in onStateChangedListeners) {
            runCatching { listener() }
        }
    }

    fun getOrNull(): CandidateProbePool? = instance

    internal fun latchUnconfirmedCleanup() {
        val newlyLatched = unconfirmedCleanupSticky.compareAndSet(false, true)
        instance?.markUnconfirmedCleanupLocal()
        if (newlyLatched) {
            notifyStateChanged()
        }
    }

    internal fun onPoolSlotReleased(pool: CandidateProbePool) {
        if (pool.localHasUnconfirmedCleanup()) {
            latchUnconfirmedCleanup()
        }
        notifyStateChanged()
    }

    internal fun onPoolDrained(pool: CandidateProbePool) {
        if (pool.localHasUnconfirmedCleanup()) {
            latchUnconfirmedCleanup()
        }
        if (pool.isClosedAndDrained() && retiringPools.remove(pool)) {
            notifyStateChanged()
        }
    }

    internal fun otherPoolsCleanupState(except: CandidateProbePool): ProbeCleanupState {
        if (unconfirmedCleanupSticky.get()) return ProbeCleanupState.UNCONFIRMED_CLEANUP
        var anyBusy = false
        val current = instance
        if (current != null && current !== except) {
            if (current.localHasUnconfirmedCleanup()) {
                latchUnconfirmedCleanup()
                return ProbeCleanupState.UNCONFIRMED_CLEANUP
            }
            if (current.localCleanupState() == ProbeCleanupState.BUSY) {
                anyBusy = true
            }
        }
        for (retiring in retiringPools) {
            if (retiring === except) continue
            if (retiring.localHasUnconfirmedCleanup()) {
                latchUnconfirmedCleanup()
                return ProbeCleanupState.UNCONFIRMED_CLEANUP
            }
            if (!retiring.isClosedAndDrained()) {
                anyBusy = true
            }
        }
        return if (anyBusy) ProbeCleanupState.BUSY else ProbeCleanupState.CLEAN
    }

    fun hasUnconfirmedCleanup(): Boolean {
        if (unconfirmedCleanupSticky.get()) return true
        if (instance?.localHasUnconfirmedCleanup() == true) {
            latchUnconfirmedCleanup()
            return true
        }
        for (retiring in retiringPools) {
            if (retiring.localHasUnconfirmedCleanup()) {
                latchUnconfirmedCleanup()
                return true
            }
        }
        return false
    }

    fun isAllSlotsClean(): Boolean = cleanupState() == ProbeCleanupState.CLEAN

    fun cleanupState(): ProbeCleanupState {
        if (hasUnconfirmedCleanup()) return ProbeCleanupState.UNCONFIRMED_CLEANUP
        var anyBusy = false
        val currentState = instance?.localCleanupState()
        if (currentState == ProbeCleanupState.UNCONFIRMED_CLEANUP) {
            latchUnconfirmedCleanup()
            return ProbeCleanupState.UNCONFIRMED_CLEANUP
        }
        if (currentState == ProbeCleanupState.BUSY) {
            anyBusy = true
        }
        for (retiring in retiringPools) {
            if (retiring.localHasUnconfirmedCleanup()) {
                latchUnconfirmedCleanup()
                return ProbeCleanupState.UNCONFIRMED_CLEANUP
            }
            if (!retiring.isClosedAndDrained()) {
                anyBusy = true
            }
        }
        return if (anyBusy) ProbeCleanupState.BUSY else ProbeCleanupState.CLEAN
    }

    fun getOrCreate(): CandidateProbePool {
        instance?.let { return it }
        return synchronized(lock) {
            instance?.let { return@synchronized it }
            for (retiring in retiringPools) {
                if (retiring.localHasUnconfirmedCleanup()) {
                    unconfirmedCleanupSticky.set(true)
                }
            }
            factory().also { created ->
                created.attachToHolder(this)
                if (unconfirmedCleanupSticky.get()) {
                    created.markUnconfirmedCleanupLocal()
                }
                instance = created
                if (unconfirmedCleanupSticky.get()) {
                    created.markUnconfirmedCleanupLocal()
                }
            }
        }
    }

    fun closeAndClear() {
        val pool = synchronized(lock) {
            for (retiring in retiringPools) {
                if (retiring.localHasUnconfirmedCleanup()) {
                    unconfirmedCleanupSticky.set(true)
                }
            }
            val current = instance
            if (current != null) {
                if (current.localHasUnconfirmedCleanup()) {
                    unconfirmedCleanupSticky.set(true)
                }
                if (!retiringPools.contains(current)) {
                    retiringPools.add(current)
                }
                instance = null
            }
            current
        }
        if (pool != null) {
            pool.close()
            onPoolDrained(pool)
        } else {
            for (retiring in retiringPools) {
                if (retiring.isClosedAndDrained() || retiring.localHasUnconfirmedCleanup()) {
                    onPoolDrained(retiring)
                }
            }
        }
    }
}

internal interface ProbeSlotBackend {
    suspend fun executeXray(request: ProbeRunRequest): ProbeDoneResponse
    fun hasUnconfirmedCleanup(): Boolean
    fun close()
}

internal interface ProbeBoundEndpoint {
    fun linkToDeath(onDied: () -> Unit): AutoCloseable?
    fun sendRun(request: ProbeRunRequest)
    fun sendCancel(requestId: Long)
}

internal interface ProbeBinderCallbacks {
    fun onConnected(endpoint: ProbeBoundEndpoint)
    fun onServiceDisconnected()
    fun onBindingDied()
    fun onNullBinding()
    fun onDone(response: ProbeDoneResponse)
}

internal interface ProbeBinderTransport {
    fun bind(callbacks: ProbeBinderCallbacks): AutoCloseable?
    fun close() {}
}

/**
 * Production Binder/Messenger slot state machine.
 * Distinguishes:
 * 1) Work never started (bind failure, null binding, disconnect/timeout/cancel before RUN) -> clean.
 * 2) Confirmed termination (matching DONE != CLEANUP_FAILED, or DeathRecipient on the bound IBinder) -> clean.
 * 3) Confirmed cleanup failure (DONE == CLEANUP_FAILED) -> unconfirmed cleanup.
 * 4) Unknown state after RUN dispatch (onServiceDisconnected/onBindingDied/send error without DeathRecipient,
 *    or cleanup timeout) -> unconfirmed cleanup; never grants switch admission.
 */
internal class BoundProbeSlotBackend(
    private val transport: ProbeBinderTransport,
    private val nowElapsedMs: () -> Long = SystemClock::elapsedRealtime,
    private val bindTimeoutMs: Long = ProbeProtocol.BIND_TIMEOUT_MS,
    private val cleanupTimeoutMs: Long = ProbeProtocol.CLEANUP_TIMEOUT_MS,
) : ProbeSlotBackend {

    private val cleanupFailed = AtomicBoolean(false)

    override fun hasUnconfirmedCleanup(): Boolean = cleanupFailed.get()

    override fun close() {
        transport.close()
    }

    private sealed class WaitOutcome {
        data class Done(val response: ProbeDoneResponse) : WaitOutcome()
        object BinderDied : WaitOutcome()
        object ConnectionLost : WaitOutcome()
        object TimedOut : WaitOutcome()
    }

    private sealed class CleanupOutcome {
        data class Done(val response: ProbeDoneResponse) : CleanupOutcome()
        object BinderDied : CleanupOutcome()
        object Unconfirmed : CleanupOutcome()
    }

    override suspend fun executeXray(request: ProbeRunRequest): ProbeDoneResponse {
        val startedMs = nowElapsedMs()
        if (cleanupFailed.get()) {
            return ProbeDoneResponse(
                requestId = request.requestId,
                outcome = AdaptiveOutcome.CLEANUP_FAILED,
                actualEngine = null,
                elapsedBucket = 0,
                finishedElapsedMs = startedMs,
            )
        }
        if (startedMs >= request.expiresElapsedMs) {
            return ProbeDoneResponse(
                requestId = request.requestId,
                outcome = AdaptiveOutcome.TIMEOUT,
                actualEngine = null,
                elapsedBucket = 0,
                finishedElapsedMs = startedMs,
            )
        }

        val connected = CompletableDeferred<ProbeBoundEndpoint>()
        val bindFailed = CompletableDeferred<Unit>()
        val binderDeathConfirmed = CompletableDeferred<Unit>()
        val connectionLost = CompletableDeferred<Unit>()
        val doneDeferred = CompletableDeferred<ProbeDoneResponse>()
        val runDispatched = AtomicBoolean(false)
        val deathUnlink = AtomicReference<AutoCloseable?>(null)
        val unbindHandle = AtomicReference<AutoCloseable?>(null)

        fun cleanupBindingOnce() {
            deathUnlink.getAndSet(null)?.let { runCatching { it.close() } }
            unbindHandle.getAndSet(null)?.let { runCatching { it.close() } }
        }

        val callbacks = object : ProbeBinderCallbacks {
            override fun onConnected(endpoint: ProbeBoundEndpoint) {
                connected.complete(endpoint)
            }

            override fun onServiceDisconnected() {
                // Service disconnect alone does NOT prove death of the specific bound IBinder.
                connectionLost.complete(Unit)
            }

            override fun onBindingDied() {
                // Binding death alone does NOT prove death of the worker process after RUN.
                bindFailed.complete(Unit)
                connectionLost.complete(Unit)
            }

            override fun onNullBinding() {
                bindFailed.complete(Unit)
            }

            override fun onDone(response: ProbeDoneResponse) {
                if (response.protocolVersion != ProbeProtocol.VERSION) return
                if (response.requestId != request.requestId) return
                if (!runDispatched.get()) return
                doneDeferred.complete(response)
            }
        }

        val handle = try {
            transport.bind(callbacks)
        } catch (_: Exception) {
            null
        }
        if (handle == null) {
            val fin = nowElapsedMs()
            return ProbeDoneResponse(
                requestId = request.requestId,
                outcome = AdaptiveOutcome.LOCAL,
                actualEngine = null,
                elapsedBucket = ProbeProtocol.elapsedBucketOf(fin - startedMs),
                finishedElapsedMs = fin,
            )
        }
        unbindHandle.set(handle)

        try {
            val remainingForBind = minOf(bindTimeoutMs, (request.expiresElapsedMs - nowElapsedMs()).coerceAtLeast(1L))
            val endpoint = try {
                withTimeoutOrNull(remainingForBind) {
                    select<ProbeBoundEndpoint?> {
                        connected.onAwait { it }
                        bindFailed.onAwait { null }
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            }

            if (endpoint == null) {
                val fin = nowElapsedMs()
                val outcome = if (bindFailed.isCompleted) {
                    AdaptiveOutcome.LOCAL
                } else {
                    AdaptiveOutcome.TIMEOUT
                }
                return ProbeDoneResponse(
                    requestId = request.requestId,
                    outcome = outcome,
                    actualEngine = null,
                    elapsedBucket = ProbeProtocol.elapsedBucketOf(fin - startedMs),
                    finishedElapsedMs = fin,
                )
            }

            val unlink = endpoint.linkToDeath {
                binderDeathConfirmed.complete(Unit)
            }
            if (unlink == null) {
                val fin = nowElapsedMs()
                return ProbeDoneResponse(
                    requestId = request.requestId,
                    outcome = AdaptiveOutcome.LOCAL,
                    actualEngine = null,
                    elapsedBucket = ProbeProtocol.elapsedBucketOf(fin - startedMs),
                    finishedElapsedMs = fin,
                )
            }
            deathUnlink.set(unlink)

            if (nowElapsedMs() >= request.expiresElapsedMs) {
                val fin = nowElapsedMs()
                return ProbeDoneResponse(
                    requestId = request.requestId,
                    outcome = AdaptiveOutcome.TIMEOUT,
                    actualEngine = null,
                    elapsedBucket = ProbeProtocol.elapsedBucketOf(fin - startedMs),
                    finishedElapsedMs = fin,
                )
            }

            runDispatched.set(true)
            val sendRunError = runCatching { endpoint.sendRun(request) }.exceptionOrNull()
            if (sendRunError != null) {
                if (binderDeathConfirmed.isCompleted) {
                    val fin = nowElapsedMs()
                    return ProbeDoneResponse(
                        requestId = request.requestId,
                        outcome = AdaptiveOutcome.LOCAL,
                        actualEngine = null,
                        elapsedBucket = ProbeProtocol.elapsedBucketOf(fin - startedMs),
                        finishedElapsedMs = fin,
                    )
                }
                // Unknown whether worker accepted RUN; require confirmed termination or death.
                return when (val cleanup = awaitConfirmedCleanup(endpoint, request.requestId, sendCancel = false, doneDeferred, binderDeathConfirmed)) {
                    is CleanupOutcome.Done -> cleanup.response
                    CleanupOutcome.BinderDied -> {
                        val fin = nowElapsedMs()
                        ProbeDoneResponse(
                            requestId = request.requestId,
                            outcome = AdaptiveOutcome.LOCAL,
                            actualEngine = null,
                            elapsedBucket = ProbeProtocol.elapsedBucketOf(fin - startedMs),
                            finishedElapsedMs = fin,
                        )
                    }
                    CleanupOutcome.Unconfirmed -> {
                        val fin = nowElapsedMs()
                        ProbeDoneResponse(
                            requestId = request.requestId,
                            outcome = AdaptiveOutcome.CLEANUP_FAILED,
                            actualEngine = null,
                            elapsedBucket = ProbeProtocol.elapsedBucketOf(fin - startedMs),
                            finishedElapsedMs = fin,
                        )
                    }
                }
            }

            val waitMs = minOf(
                ProbeProtocol.TOTAL_PROBE_TIMEOUT_MS,
                (request.expiresElapsedMs - nowElapsedMs()).coerceAtLeast(1L),
            )
            val waitOutcome = try {
                withTimeoutOrNull(waitMs) {
                    select<WaitOutcome> {
                        doneDeferred.onAwait { WaitOutcome.Done(it) }
                        binderDeathConfirmed.onAwait { WaitOutcome.BinderDied }
                        connectionLost.onAwait { WaitOutcome.ConnectionLost }
                    }
                } ?: WaitOutcome.TimedOut
            } catch (cancel: CancellationException) {
                awaitConfirmedCleanup(endpoint, request.requestId, sendCancel = true, doneDeferred, binderDeathConfirmed)
                throw cancel
            }

            return when (waitOutcome) {
                is WaitOutcome.Done -> {
                    if (waitOutcome.response.outcome == AdaptiveOutcome.CLEANUP_FAILED) {
                        cleanupFailed.set(true)
                    }
                    waitOutcome.response
                }
                WaitOutcome.BinderDied -> {
                    // Confirmed death of the bound worker IBinder -> OS terminated the worker process.
                    val fin = nowElapsedMs()
                    ProbeDoneResponse(
                        requestId = request.requestId,
                        outcome = AdaptiveOutcome.LOCAL,
                        actualEngine = null,
                        elapsedBucket = ProbeProtocol.elapsedBucketOf(fin - startedMs),
                        finishedElapsedMs = fin,
                    )
                }
                WaitOutcome.ConnectionLost -> {
                    // Disconnection/binding loss without DeathRecipient: wait for confirmed DONE or binder death.
                    when (val cleanup = awaitConfirmedCleanup(endpoint, request.requestId, sendCancel = true, doneDeferred, binderDeathConfirmed)) {
                        is CleanupOutcome.Done -> cleanup.response
                        CleanupOutcome.BinderDied -> {
                            val fin = nowElapsedMs()
                            ProbeDoneResponse(
                                requestId = request.requestId,
                                outcome = AdaptiveOutcome.LOCAL,
                                actualEngine = null,
                                elapsedBucket = ProbeProtocol.elapsedBucketOf(fin - startedMs),
                                finishedElapsedMs = fin,
                            )
                        }
                        CleanupOutcome.Unconfirmed -> {
                            val fin = nowElapsedMs()
                            ProbeDoneResponse(
                                requestId = request.requestId,
                                outcome = AdaptiveOutcome.CLEANUP_FAILED,
                                actualEngine = null,
                                elapsedBucket = ProbeProtocol.elapsedBucketOf(fin - startedMs),
                                finishedElapsedMs = fin,
                            )
                        }
                    }
                }
                WaitOutcome.TimedOut -> {
                    val cleanup = awaitConfirmedCleanup(endpoint, request.requestId, sendCancel = true, doneDeferred, binderDeathConfirmed)
                    val fin = nowElapsedMs()
                    val outcome = if (cleanup is CleanupOutcome.Unconfirmed) {
                        AdaptiveOutcome.CLEANUP_FAILED
                    } else {
                        AdaptiveOutcome.TIMEOUT
                    }
                    ProbeDoneResponse(
                        requestId = request.requestId,
                        outcome = outcome,
                        actualEngine = null,
                        elapsedBucket = ProbeProtocol.elapsedBucketOf(fin - startedMs),
                        finishedElapsedMs = fin,
                    )
                }
            }
        } finally {
            withContext(NonCancellable) {
                cleanupBindingOnce()
            }
        }
    }

    private suspend fun awaitConfirmedCleanup(
        endpoint: ProbeBoundEndpoint,
        requestId: Long,
        sendCancel: Boolean,
        doneDeferred: CompletableDeferred<ProbeDoneResponse>,
        binderDeathConfirmed: CompletableDeferred<Unit>,
    ): CleanupOutcome = withContext(NonCancellable) {
        if (sendCancel) {
            // Failure to send CANCEL does NOT prove worker death on its own.
            runCatching { endpoint.sendCancel(requestId) }
        }
        if (binderDeathConfirmed.isCompleted) {
            return@withContext CleanupOutcome.BinderDied
        }
        if (doneDeferred.isCompleted) {
            val done = doneDeferred.await()
            if (done.outcome == AdaptiveOutcome.CLEANUP_FAILED) {
                cleanupFailed.set(true)
                return@withContext CleanupOutcome.Unconfirmed
            }
            return@withContext CleanupOutcome.Done(done)
        }
        val outcome = withTimeoutOrNull(cleanupTimeoutMs) {
            select<CleanupOutcome> {
                doneDeferred.onAwait { done ->
                    if (done.outcome == AdaptiveOutcome.CLEANUP_FAILED) {
                        CleanupOutcome.Unconfirmed
                    } else {
                        CleanupOutcome.Done(done)
                    }
                }
                binderDeathConfirmed.onAwait { CleanupOutcome.BinderDied }
            }
        } ?: CleanupOutcome.Unconfirmed

        if (outcome is CleanupOutcome.Unconfirmed) {
            cleanupFailed.set(true)
        }
        outcome
    }
}

internal class AndroidMessengerBinderTransport(
    context: Context,
    private val serviceClass: Class<out AdaptiveProbeService>,
) : ProbeBinderTransport {
    private val appContext = context.applicationContext
    private val replyThread = HandlerThread("adaptive-pool-reply").apply { start() }

    override fun bind(callbacks: ProbeBinderCallbacks): AutoCloseable? {
        val replyHandler = object : Handler(replyThread.looper) {
            override fun handleMessage(msg: Message) {
                val decoded = ProbeProtocol.decodeDoneMessage(msg) ?: return
                callbacks.onDone(decoded)
            }
        }
        val replyMessenger = Messenger(replyHandler)
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (service == null) {
                    callbacks.onNullBinding()
                    return
                }
                val remoteMessenger = Messenger(service)
                callbacks.onConnected(
                    object : ProbeBoundEndpoint {
                        override fun linkToDeath(onDied: () -> Unit): AutoCloseable? {
                            val recipient = IBinder.DeathRecipient { onDied() }
                            return try {
                                service.linkToDeath(recipient, 0)
                                AutoCloseable { runCatching { service.unlinkToDeath(recipient, 0) } }
                            } catch (_: RemoteException) {
                                null
                            }
                        }

                        override fun sendRun(request: ProbeRunRequest) {
                            remoteMessenger.send(ProbeProtocol.encodeRunMessage(request, replyMessenger))
                        }

                        override fun sendCancel(requestId: Long) {
                            remoteMessenger.send(ProbeProtocol.encodeCancelMessage(requestId))
                        }
                    },
                )
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                callbacks.onServiceDisconnected()
            }

            override fun onBindingDied(name: ComponentName?) {
                callbacks.onBindingDied()
            }

            override fun onNullBinding(name: ComponentName?) {
                callbacks.onNullBinding()
            }
        }

        val intent = Intent(appContext, serviceClass)
        val bound = try {
            appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        } catch (_: Exception) {
            false
        }
        if (!bound) {
            runCatching { appContext.unbindService(connection) }
            return null
        }
        return AutoCloseable {
            runCatching { appContext.unbindService(connection) }
        }
    }

    override fun close() {
        replyThread.quitSafely()
    }
}

/**
 * Single-slot Messenger client for `:adaptiveN` (`AdaptiveProbeService0` / `AdaptiveProbeService1`).
 * Delegates protocol and cleanup state machine to [BoundProbeSlotBackend].
 */
internal class MessengerProbeSlotBackend(
    context: Context,
    serviceClass: Class<out AdaptiveProbeService> = AdaptiveProbeService0::class.java,
    nowElapsedMs: () -> Long = SystemClock::elapsedRealtime,
    bindTimeoutMs: Long = ProbeProtocol.BIND_TIMEOUT_MS,
    cleanupTimeoutMs: Long = ProbeProtocol.CLEANUP_TIMEOUT_MS,
) : ProbeSlotBackend {
    private val delegate = BoundProbeSlotBackend(
        transport = AndroidMessengerBinderTransport(context, serviceClass),
        nowElapsedMs = nowElapsedMs,
        bindTimeoutMs = bindTimeoutMs,
        cleanupTimeoutMs = cleanupTimeoutMs,
    )

    override suspend fun executeXray(request: ProbeRunRequest): ProbeDoneResponse =
        delegate.executeXray(request)

    override fun hasUnconfirmedCleanup(): Boolean = delegate.hasUnconfirmedCleanup()

    override fun close() = delegate.close()
}

/**
 * Coordinates temporary candidate probes in `:vpn` using [ProbeAdmission], up to two Xray slots
 * (`:adaptive0`, `:adaptive1`) and one isolated [NativeCandidateProbe] for native Hysteria 2.
 *
 * Enforces a single shared concurrency limit across X+X and X+H (`maxConcurrentSlots`, 1..2),
 * at most one native Hy2 probe at a time, and a single shared [ProbeAdmission.ProbeLease] across
 * concurrent probes in the same wave.
 */
internal class CandidateProbePool(
    private val admission: ProbeAdmission,
    private val xrayBackends: List<ProbeSlotBackend>,
    private val nativeProbe: NativeCandidateProbe? = null,
    private val nativeHy2Allowed: () -> Boolean = { AdaptiveRuntimeFeatures.automaticNativeHy2Enabled },
    private val maxConcurrentSlots: () -> Int = { AdaptiveRuntimeFeatures.maxProbeSlots },
    private val nowElapsedMs: () -> Long = SystemClock::elapsedRealtime,
) {
    constructor(
        admission: ProbeAdmission,
        xrayBackend: ProbeSlotBackend,
        nativeProbe: NativeCandidateProbe? = null,
        nativeHy2Allowed: () -> Boolean = { AdaptiveRuntimeFeatures.automaticNativeHy2Enabled },
        nowElapsedMs: () -> Long = SystemClock::elapsedRealtime,
    ) : this(
        admission = admission,
        xrayBackends = listOf(xrayBackend),
        nativeProbe = nativeProbe,
        nativeHy2Allowed = nativeHy2Allowed,
        maxConcurrentSlots = { 1 },
        nowElapsedMs = nowElapsedMs,
    )

    init {
        require(xrayBackends.isNotEmpty()) { "CandidateProbePool requires at least one Xray backend" }
    }

    private val poolLock = Any()
    private val xraySlotBusy = BooleanArray(xrayBackends.size)
    private val xraySlotTokens = LongArray(xrayBackends.size)
    private var nativeSlotBusy = false
    private var nativeSlotToken = 0L
    private var nextSlotToken = 1L
    private var activeCount = 0
    private var waveSessionCount = 0
    private var sharedLease: ProbeAdmission.ProbeLease? = null
    private var closed = false
    private var backendsCloseClaimed = false
    private var backendsFinishedClosing = false
    private val backendsClosed = AtomicBoolean(false)
    private val stickyUnconfirmedCleanup = AtomicBoolean(false)
    @Volatile
    private var attachedHolder: ProbePoolHolder? = null
    private val onSlotReleasedListeners = CopyOnWriteArrayList<() -> Unit>()
    private val onSlotAcquiredListeners = CopyOnWriteArrayList<(requestId: Long, startedElapsedMs: Long) -> Unit>()

    internal fun attachToHolder(holder: ProbePoolHolder) {
        attachedHolder = holder
    }

    fun addOnSlotReleasedListener(listener: () -> Unit): AutoCloseable {
        onSlotReleasedListeners.add(listener)
        return AutoCloseable { onSlotReleasedListeners.remove(listener) }
    }

    fun addOnSlotAcquiredListener(listener: (requestId: Long, startedElapsedMs: Long) -> Unit): AutoCloseable {
        onSlotAcquiredListeners.add(listener)
        return AutoCloseable { onSlotAcquiredListeners.remove(listener) }
    }

    private fun notifySlotReleased() {
        for (listener in onSlotReleasedListeners) {
            runCatching { listener() }
        }
    }

    private fun notifySlotAcquired(requestId: Long, startedElapsedMs: Long) {
        for (listener in onSlotAcquiredListeners) {
            runCatching { listener(requestId, startedElapsedMs) }
        }
    }

    internal inner class WaveSession internal constructor() : AutoCloseable {
        private val closed = AtomicBoolean(false)

        suspend fun runXray(
            request: ProbeRunRequest,
            onSlotAcquired: ((requestId: Long, startedElapsedMs: Long) -> Unit)? = null,
        ): ProbeDoneResponse {
            check(!closed.get()) { "WaveSession already closed" }
            return executeOnXraySlot(request, requireLease = false, onSlotAcquired = onSlotAcquired)
        }

        suspend fun runNativeHy2(
            requestId: Long,
            binaryFile: File,
            cacheDir: File,
            rawConfigJson: String,
            expiresElapsedMs: Long,
            requireDirectRoute: () -> Unit = {},
            runner: (suspend (NativeCandidateProbe, Long) -> com.mirage.vpn.core.NativeProbeTypedResult)? = null,
            onSlotAcquired: ((requestId: Long, startedElapsedMs: Long) -> Unit)? = null,
        ): ProbeDoneResponse {
            check(!closed.get()) { "WaveSession already closed" }
            return executeNativeHy2(
                requestId = requestId,
                binaryFile = binaryFile,
                cacheDir = cacheDir,
                rawConfigJson = rawConfigJson,
                expiresElapsedMs = expiresElapsedMs,
                requireDirectRoute = requireDirectRoute,
                runner = runner,
                requireLease = false,
                onSlotAcquired = onSlotAcquired,
            )
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                releaseWaveSession()
            }
        }
    }

    internal fun markUnconfirmedCleanupLocal() {
        stickyUnconfirmedCleanup.set(true)
    }

    fun markUnconfirmedCleanup() {
        stickyUnconfirmedCleanup.set(true)
        attachedHolder?.latchUnconfirmedCleanup()
    }

    internal fun localHasUnconfirmedCleanup(): Boolean =
        stickyUnconfirmedCleanup.get() ||
            xrayBackends.any { it.hasUnconfirmedCleanup() } ||
            (nativeProbe?.hasPendingStops() == true)

    fun hasUnconfirmedCleanup(): Boolean {
        if (localHasUnconfirmedCleanup()) {
            stickyUnconfirmedCleanup.set(true)
            attachedHolder?.latchUnconfirmedCleanup()
            return true
        }
        return attachedHolder?.otherPoolsCleanupState(this) == ProbeCleanupState.UNCONFIRMED_CLEANUP
    }

    internal fun localCleanupState(): ProbeCleanupState = synchronized(poolLock) {
        when {
            localHasUnconfirmedCleanup() -> ProbeCleanupState.UNCONFIRMED_CLEANUP
            activeCount > 0 || waveSessionCount > 0 || xraySlotBusy.any { it } || nativeSlotBusy -> ProbeCleanupState.BUSY
            closed && !backendsFinishedClosing -> ProbeCleanupState.BUSY
            else -> ProbeCleanupState.CLEAN
        }
    }

    internal fun isClosedAndDrained(): Boolean = synchronized(poolLock) {
        closed &&
            activeCount == 0 &&
            waveSessionCount == 0 &&
            xraySlotBusy.none { it } &&
            !nativeSlotBusy &&
            backendsFinishedClosing
    }

    fun isAllSlotsClean(): Boolean = cleanupState() == ProbeCleanupState.CLEAN

    fun cleanupState(): ProbeCleanupState {
        val local = localCleanupState()
        if (local == ProbeCleanupState.UNCONFIRMED_CLEANUP) {
            stickyUnconfirmedCleanup.set(true)
            attachedHolder?.latchUnconfirmedCleanup()
            return ProbeCleanupState.UNCONFIRMED_CLEANUP
        }
        val external = attachedHolder?.otherPoolsCleanupState(this) ?: ProbeCleanupState.CLEAN
        return when {
            external == ProbeCleanupState.UNCONFIRMED_CLEANUP -> ProbeCleanupState.UNCONFIRMED_CLEANUP
            local == ProbeCleanupState.BUSY || external == ProbeCleanupState.BUSY -> ProbeCleanupState.BUSY
            else -> ProbeCleanupState.CLEAN
        }
    }

    fun activeSlotCount(): Int = synchronized(poolLock) { activeCount }

    fun openWave(): WaveSession? {
        synchronized(poolLock) {
            if (closed) return null
            val external = attachedHolder?.otherPoolsCleanupState(this) ?: ProbeCleanupState.CLEAN
            if (localHasUnconfirmedCleanup() || external != ProbeCleanupState.CLEAN) return null
            if (sharedLease == null) {
                val lease = admission.tryAcquire() ?: return null
                sharedLease = lease
            }
            waveSessionCount++
            return WaveSession()
        }
    }

    private fun releaseWaveSession() {
        var closeBackendsNow = false
        var unconfirmedBeforeRelease = false
        val leaseToClose = synchronized(poolLock) {
            if (localHasUnconfirmedCleanup()) {
                stickyUnconfirmedCleanup.set(true)
                unconfirmedBeforeRelease = true
            }
            if (waveSessionCount > 0) waveSessionCount--
            if (waveSessionCount == 0 && activeCount == 0) {
                if (closed && !backendsCloseClaimed) {
                    backendsCloseClaimed = true
                    closeBackendsNow = true
                }
                val l = sharedLease
                sharedLease = null
                l
            } else {
                null
            }
        }
        finishReleaseOrClose(
            released = false,
            closeBackendsNow = closeBackendsNow,
            leaseToClose = leaseToClose,
            unconfirmedBeforeRelease = unconfirmedBeforeRelease,
        )
    }

    suspend fun runSingleXrayProbe(
        request: ProbeRunRequest,
        onSlotAcquired: ((requestId: Long, startedElapsedMs: Long) -> Unit)? = null,
    ): ProbeDoneResponse =
        executeOnXraySlot(request, requireLease = true, onSlotAcquired = onSlotAcquired)

    suspend fun runSingleNativeHy2Probe(
        requestId: Long,
        binaryFile: File,
        cacheDir: File,
        rawConfigJson: String,
        expiresElapsedMs: Long,
        requireDirectRoute: () -> Unit = {},
        runner: (suspend (NativeCandidateProbe, Long) -> com.mirage.vpn.core.NativeProbeTypedResult)? = null,
        onSlotAcquired: ((requestId: Long, startedElapsedMs: Long) -> Unit)? = null,
    ): ProbeDoneResponse = executeNativeHy2(
        requestId = requestId,
        binaryFile = binaryFile,
        cacheDir = cacheDir,
        rawConfigJson = rawConfigJson,
        expiresElapsedMs = expiresElapsedMs,
        requireDirectRoute = requireDirectRoute,
        runner = runner,
        requireLease = true,
        onSlotAcquired = onSlotAcquired,
    )

    private sealed class SlotAcquireResult {
        data class Acquired(val slotIndex: Int, val token: Long) : SlotAcquireResult()
        data class Failed(val outcome: AdaptiveOutcome) : SlotAcquireResult()
    }

    private sealed class NativeAcquireResult {
        data class Acquired(val token: Long) : NativeAcquireResult()
        data class Failed(val outcome: AdaptiveOutcome) : NativeAcquireResult()
    }

    private fun tryAcquireXraySlot(requireLease: Boolean): SlotAcquireResult = synchronized(poolLock) {
        if (closed) return SlotAcquireResult.Failed(AdaptiveOutcome.BUSY)
        val external = attachedHolder?.otherPoolsCleanupState(this) ?: ProbeCleanupState.CLEAN
        if (localHasUnconfirmedCleanup() || external == ProbeCleanupState.UNCONFIRMED_CLEANUP) {
            stickyUnconfirmedCleanup.set(true)
            return SlotAcquireResult.Failed(AdaptiveOutcome.CLEANUP_FAILED)
        }
        if (external == ProbeCleanupState.BUSY) {
            return SlotAcquireResult.Failed(AdaptiveOutcome.BUSY)
        }
        val limit = maxConcurrentSlots().coerceIn(0, xrayBackends.size.coerceAtMost(2))
        if (limit <= 0 || activeCount >= limit) return SlotAcquireResult.Failed(AdaptiveOutcome.BUSY)
        val freeIdx = (0 until minOf(limit, xrayBackends.size)).firstOrNull { !xraySlotBusy[it] }
            ?: return SlotAcquireResult.Failed(AdaptiveOutcome.BUSY)
        if (requireLease && sharedLease == null) {
            val lease = admission.tryAcquire() ?: return SlotAcquireResult.Failed(AdaptiveOutcome.BUSY)
            sharedLease = lease
        }
        val token = nextSlotToken++
        xraySlotBusy[freeIdx] = true
        xraySlotTokens[freeIdx] = token
        activeCount++
        SlotAcquireResult.Acquired(freeIdx, token)
    }

    private fun releaseXraySlot(slotIndex: Int, token: Long) {
        var released = false
        var closeBackendsNow = false
        var unconfirmedBeforeRelease = false
        val leaseToClose = synchronized(poolLock) {
            if (localHasUnconfirmedCleanup()) {
                stickyUnconfirmedCleanup.set(true)
                unconfirmedBeforeRelease = true
            }
            if (slotIndex in xraySlotBusy.indices && xraySlotBusy[slotIndex] && xraySlotTokens[slotIndex] == token) {
                xraySlotBusy[slotIndex] = false
                xraySlotTokens[slotIndex] = 0L
                if (activeCount > 0) activeCount--
                released = true
            }
            if (activeCount == 0 && waveSessionCount == 0) {
                if (closed && !backendsCloseClaimed) {
                    backendsCloseClaimed = true
                    closeBackendsNow = true
                }
                val l = sharedLease
                sharedLease = null
                l
            } else {
                null
            }
        }
        finishReleaseOrClose(
            released = released,
            closeBackendsNow = closeBackendsNow,
            leaseToClose = leaseToClose,
            unconfirmedBeforeRelease = unconfirmedBeforeRelease,
        )
    }

    private fun tryAcquireNativeSlot(requireLease: Boolean): NativeAcquireResult = synchronized(poolLock) {
        if (closed) return NativeAcquireResult.Failed(AdaptiveOutcome.BUSY)
        val external = attachedHolder?.otherPoolsCleanupState(this) ?: ProbeCleanupState.CLEAN
        if (localHasUnconfirmedCleanup() || external == ProbeCleanupState.UNCONFIRMED_CLEANUP) {
            stickyUnconfirmedCleanup.set(true)
            return NativeAcquireResult.Failed(AdaptiveOutcome.CLEANUP_FAILED)
        }
        if (external == ProbeCleanupState.BUSY) {
            return NativeAcquireResult.Failed(AdaptiveOutcome.BUSY)
        }
        val limit = maxConcurrentSlots().coerceIn(0, 2)
        if (limit <= 0 || activeCount >= limit || nativeSlotBusy) return NativeAcquireResult.Failed(AdaptiveOutcome.BUSY)
        if (requireLease && sharedLease == null) {
            val lease = admission.tryAcquire() ?: return NativeAcquireResult.Failed(AdaptiveOutcome.BUSY)
            sharedLease = lease
        }
        val token = nextSlotToken++
        nativeSlotBusy = true
        nativeSlotToken = token
        activeCount++
        NativeAcquireResult.Acquired(token)
    }

    private fun releaseNativeSlot(token: Long) {
        var released = false
        var closeBackendsNow = false
        var unconfirmedBeforeRelease = false
        val leaseToClose = synchronized(poolLock) {
            if (localHasUnconfirmedCleanup()) {
                stickyUnconfirmedCleanup.set(true)
                unconfirmedBeforeRelease = true
            }
            if (nativeSlotBusy && nativeSlotToken == token) {
                nativeSlotBusy = false
                nativeSlotToken = 0L
                if (activeCount > 0) activeCount--
                released = true
            }
            if (activeCount == 0 && waveSessionCount == 0) {
                if (closed && !backendsCloseClaimed) {
                    backendsCloseClaimed = true
                    closeBackendsNow = true
                }
                val l = sharedLease
                sharedLease = null
                l
            } else {
                null
            }
        }
        finishReleaseOrClose(
            released = released,
            closeBackendsNow = closeBackendsNow,
            leaseToClose = leaseToClose,
            unconfirmedBeforeRelease = unconfirmedBeforeRelease,
        )
    }

    private suspend fun executeOnXraySlot(
        request: ProbeRunRequest,
        requireLease: Boolean,
        onSlotAcquired: ((requestId: Long, startedElapsedMs: Long) -> Unit)? = null,
    ): ProbeDoneResponse {
        val acquired = tryAcquireXraySlot(requireLease)
        if (acquired is SlotAcquireResult.Failed) {
            return ProbeDoneResponse(
                requestId = request.requestId,
                outcome = acquired.outcome,
                actualEngine = null,
                elapsedBucket = 0,
                finishedElapsedMs = nowElapsedMs(),
                slotAcquired = false,
                startedElapsedMs = null,
            )
        }
        val slot = acquired as SlotAcquireResult.Acquired
        val startedAtMs = nowElapsedMs()
        return try {
            onSlotAcquired?.let { runCatching { it(request.requestId, startedAtMs) } }
            notifySlotAcquired(request.requestId, startedAtMs)
            val response = xrayBackends[slot.slotIndex].executeXray(request).copy(
                slotAcquired = true,
                startedElapsedMs = startedAtMs,
            )
            if (response.outcome == AdaptiveOutcome.CLEANUP_FAILED) {
                markUnconfirmedCleanup()
            }
            response
        } finally {
            releaseXraySlot(slot.slotIndex, slot.token)
        }
    }

    private suspend fun executeNativeHy2(
        requestId: Long,
        binaryFile: File,
        cacheDir: File,
        rawConfigJson: String,
        expiresElapsedMs: Long,
        requireDirectRoute: () -> Unit,
        runner: (suspend (NativeCandidateProbe, Long) -> com.mirage.vpn.core.NativeProbeTypedResult)?,
        requireLease: Boolean,
        onSlotAcquired: ((requestId: Long, startedElapsedMs: Long) -> Unit)? = null,
    ): ProbeDoneResponse {
        if (hasUnconfirmedCleanup()) {
            return ProbeDoneResponse(
                requestId = requestId,
                outcome = AdaptiveOutcome.CLEANUP_FAILED,
                actualEngine = EngineKind.NATIVE_HY2,
                elapsedBucket = 0,
                finishedElapsedMs = nowElapsedMs(),
                slotAcquired = false,
                startedElapsedMs = null,
            )
        }
        if (!nativeHy2Allowed()) {
            return ProbeDoneResponse(
                requestId = requestId,
                outcome = AdaptiveOutcome.REJECTED,
                actualEngine = EngineKind.NATIVE_HY2,
                elapsedBucket = 0,
                finishedElapsedMs = nowElapsedMs(),
                slotAcquired = false,
                startedElapsedMs = null,
            )
        }
        if (runner == null && !com.mirage.vpn.core.isHy2GuardAvailable(binaryFile)) {
            return ProbeDoneResponse(
                requestId = requestId,
                outcome = AdaptiveOutcome.REJECTED,
                actualEngine = EngineKind.NATIVE_HY2,
                elapsedBucket = 0,
                finishedElapsedMs = nowElapsedMs(),
                slotAcquired = false,
                startedElapsedMs = null,
            )
        }
        val probe = nativeProbe ?: return ProbeDoneResponse(
            requestId = requestId,
            outcome = AdaptiveOutcome.REJECTED,
            actualEngine = EngineKind.NATIVE_HY2,
            elapsedBucket = 0,
            finishedElapsedMs = nowElapsedMs(),
            slotAcquired = false,
            startedElapsedMs = null,
        )
        val acquired = tryAcquireNativeSlot(requireLease)
        if (acquired is NativeAcquireResult.Failed) {
            return ProbeDoneResponse(
                requestId = requestId,
                outcome = acquired.outcome,
                actualEngine = EngineKind.NATIVE_HY2,
                elapsedBucket = 0,
                finishedElapsedMs = nowElapsedMs(),
                slotAcquired = false,
                startedElapsedMs = null,
            )
        }
        val token = (acquired as NativeAcquireResult.Acquired).token
        val startedAtMs = nowElapsedMs()
        return try {
            onSlotAcquired?.let { runCatching { it(requestId, startedAtMs) } }
            notifySlotAcquired(requestId, startedAtMs)
            val remainingMs = (expiresElapsedMs - nowElapsedMs())
                .coerceAtMost(ProbeProtocol.TOTAL_PROBE_TIMEOUT_MS)
            val typed = if (runner != null) {
                runner(probe, remainingMs)
            } else {
                probe.runTyped(
                    binaryFile = binaryFile,
                    cacheDir = cacheDir,
                    rawConfigJson = rawConfigJson,
                    totalTimeoutMs = remainingMs,
                    socksTimeoutMs = ProbeProtocol.SOCKS_TIMEOUT_MS,
                    httpTimeoutMs = ProbeProtocol.HTTP_TARGET_TIMEOUT_MS,
                    nowElapsedMs = nowElapsedMs,
                    requireDirectRoute = requireDirectRoute,
                )
            }
            val response = ProbeDoneResponse(
                requestId = requestId,
                outcome = typed.outcome,
                actualEngine = EngineKind.NATIVE_HY2,
                elapsedBucket = ProbeProtocol.elapsedBucketOf(typed.elapsedMs),
                finishedElapsedMs = typed.finishedElapsedMs,
                slotAcquired = true,
                startedElapsedMs = startedAtMs,
            )
            if (response.outcome == AdaptiveOutcome.CLEANUP_FAILED) {
                markUnconfirmedCleanup()
            }
            response
        } finally {
            releaseNativeSlot(token)
        }
    }

    fun close() {
        var closeBackendsNow = false
        var unconfirmedBeforeClose = false
        val leaseToClose = synchronized(poolLock) {
            if (localHasUnconfirmedCleanup()) {
                stickyUnconfirmedCleanup.set(true)
                unconfirmedBeforeClose = true
            }
            closed = true
            if (activeCount == 0 && waveSessionCount == 0) {
                if (!backendsCloseClaimed) {
                    backendsCloseClaimed = true
                    closeBackendsNow = true
                }
                val l = sharedLease
                sharedLease = null
                l
            } else {
                null
            }
        }
        finishReleaseOrClose(
            released = false,
            closeBackendsNow = closeBackendsNow,
            leaseToClose = leaseToClose,
            unconfirmedBeforeRelease = unconfirmedBeforeClose,
        )
    }

    private fun finishReleaseOrClose(
        released: Boolean,
        closeBackendsNow: Boolean,
        leaseToClose: ProbeAdmission.ProbeLease?,
        unconfirmedBeforeRelease: Boolean,
    ) {
        if (unconfirmedBeforeRelease || localHasUnconfirmedCleanup()) {
            stickyUnconfirmedCleanup.set(true)
            attachedHolder?.latchUnconfirmedCleanup()
        }
        leaseToClose?.let { runCatching { it.close() } }
        if (closeBackendsNow) {
            closeBackendsOnce()
            if (localHasUnconfirmedCleanup()) {
                stickyUnconfirmedCleanup.set(true)
                attachedHolder?.latchUnconfirmedCleanup()
            }
            attachedHolder?.onPoolDrained(this)
        }
        if (released) {
            notifySlotReleased()
            attachedHolder?.onPoolSlotReleased(this)
        }
        if (closeBackendsNow) {
            onSlotReleasedListeners.clear()
            onSlotAcquiredListeners.clear()
        }
    }

    private fun closeBackendsOnce() {
        if (backendsClosed.compareAndSet(false, true)) {
            try {
                xrayBackends.forEach { runCatching { it.close() } }
            } finally {
                synchronized(poolLock) {
                    backendsFinishedClosing = true
                }
            }
        }
    }

    companion object {
        /**
         * Determines whether a candidate must route directly to native Hysteria 2
         * without invoking an Xray (`:adaptive0`) probe (e.g., `hy2ViaXray=false`, Gecko BASE, or ECH).
         * Strategy-specific Xray projections (`GECKO_XRAY`, XH `HY2_NO_PARROT`) never route directly to native.
         */
        fun shouldRouteDirectlyToNativeHy2(
            profile: VpnProfile,
            settings: AppSettings,
            strategy: com.mirage.vpn.data.StrategyId = com.mirage.vpn.data.StrategyId.BASE,
        ): Boolean {
            if (profile.protocol != ProfileProtocol.HYSTERIA2) return false
            if (strategy == com.mirage.vpn.data.StrategyId.GECKO_XRAY) return false
            if (!settings.hy2ViaXray) return true
            if (strategy == com.mirage.vpn.data.StrategyId.HY2_NO_PARROT) return false
            return Hysteria2XrayConverter.toXrayOutboundConfig(profile.configJson).isFailure
        }
    }
}
