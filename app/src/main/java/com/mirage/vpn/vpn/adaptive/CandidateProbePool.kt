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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

internal enum class ProbeCleanupState {
    CLEAN,
    BUSY,
    UNCONFIRMED_CLEANUP,
}

/**
 * Thread-safe lazy holder for a single shared [CandidateProbePool] instance.
 */
internal class ProbePoolHolder(
    private val factory: () -> CandidateProbePool,
) {
    private val lock = Any()

    @Volatile
    private var instance: CandidateProbePool? = null

    fun getOrNull(): CandidateProbePool? = instance

    fun getOrCreate(): CandidateProbePool {
        instance?.let { return it }
        return synchronized(lock) {
            instance?.let { return@synchronized it }
            factory().also { instance = it }
        }
    }

    fun closeAndClear() {
        val pool = synchronized(lock) {
            instance.also { instance = null }
        }
        pool?.close()
    }
}

internal interface ProbeSlotBackend {
    suspend fun executeXray(request: ProbeRunRequest): ProbeDoneResponse
    fun hasUnconfirmedCleanup(): Boolean
    fun close()
}

/**
 * Single-slot (slot 0) Messenger client for `:adaptive0` (`AdaptiveProbeService0`).
 * Binds explicitly only for the duration of an execution, enforces bind/total/cleanup deadlines,
 * links binder death, and unbinds exactly once on every exit path.
 */
internal class MessengerProbeSlotBackend(
    context: Context,
    private val serviceClass: Class<out AdaptiveProbeService> = AdaptiveProbeService0::class.java,
    private val nowElapsedMs: () -> Long = SystemClock::elapsedRealtime,
    private val bindTimeoutMs: Long = ProbeProtocol.BIND_TIMEOUT_MS,
    private val cleanupTimeoutMs: Long = ProbeProtocol.CLEANUP_TIMEOUT_MS,
) : ProbeSlotBackend {

    private val appContext = context.applicationContext
    private val cleanupFailed = AtomicBoolean(false)
    private val replyThread = HandlerThread("adaptive-pool-reply").apply { start() }

    override fun hasUnconfirmedCleanup(): Boolean = cleanupFailed.get()

    override fun close() {
        replyThread.quitSafely()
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

        val connected = CompletableDeferred<IBinder>()
        val binderDied = CompletableDeferred<Unit>()
        val doneDeferred = CompletableDeferred<ProbeDoneResponse>()
        val unbound = AtomicBoolean(false)
        val unlinked = AtomicBoolean(false)
        var boundBinder: IBinder? = null

        val deathRecipient = IBinder.DeathRecipient {
            binderDied.complete(Unit)
            doneDeferred.completeExceptionally(RemoteException("Worker binder died"))
        }

        val replyHandler = object : Handler(replyThread.looper) {
            override fun handleMessage(msg: Message) {
                val decoded = ProbeProtocol.decodeDoneMessage(msg) ?: return
                if (decoded.protocolVersion != ProbeProtocol.VERSION) return
                if (decoded.requestId != request.requestId) return
                doneDeferred.complete(decoded)
            }
        }
        val replyMessenger = Messenger(replyHandler)

        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (service == null) {
                    connected.completeExceptionally(IllegalStateException("Null binder"))
                    return
                }
                connected.complete(service)
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                binderDied.complete(Unit)
                doneDeferred.completeExceptionally(RemoteException("Service disconnected"))
            }

            override fun onBindingDied(name: ComponentName?) {
                binderDied.complete(Unit)
                connected.completeExceptionally(RemoteException("Binding died"))
                doneDeferred.completeExceptionally(RemoteException("Binding died"))
            }

            override fun onNullBinding(name: ComponentName?) {
                connected.completeExceptionally(IllegalStateException("Null binding"))
            }
        }

        fun unbindOnce() {
            if (unlinked.compareAndSet(false, true)) {
                boundBinder?.let { runCatching { it.unlinkToDeath(deathRecipient, 0) } }
            }
            if (unbound.compareAndSet(false, true)) {
                runCatching { appContext.unbindService(connection) }
            }
        }

        val intent = Intent(appContext, serviceClass)
        val bindRequested = try {
            appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        } catch (_: Exception) {
            false
        }
        if (!bindRequested) {
            unbindOnce()
            val fin = nowElapsedMs()
            return ProbeDoneResponse(
                requestId = request.requestId,
                outcome = AdaptiveOutcome.LOCAL,
                actualEngine = null,
                elapsedBucket = ProbeProtocol.elapsedBucketOf(fin - startedMs),
                finishedElapsedMs = fin,
            )
        }

        try {
            val remainingForBind = minOf(bindTimeoutMs, (request.expiresElapsedMs - nowElapsedMs()).coerceAtLeast(1L))
            val serviceBinder = try {
                withTimeoutOrNull(remainingForBind) { connected.await() }
            } catch (_: CancellationException) {
                throw CancellationException("Cancelled during bind")
            } catch (_: Exception) {
                null
            }

            if (serviceBinder == null) {
                val fin = nowElapsedMs()
                val outcome = if (connected.isCompleted && !connected.isCancelled) {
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

            boundBinder = serviceBinder
            try {
                serviceBinder.linkToDeath(deathRecipient, 0)
            } catch (_: RemoteException) {
                val fin = nowElapsedMs()
                return ProbeDoneResponse(
                    requestId = request.requestId,
                    outcome = AdaptiveOutcome.LOCAL,
                    actualEngine = null,
                    elapsedBucket = ProbeProtocol.elapsedBucketOf(fin - startedMs),
                    finishedElapsedMs = fin,
                )
            }

            val remoteMessenger = Messenger(serviceBinder)
            try {
                remoteMessenger.send(ProbeProtocol.encodeRunMessage(request, replyMessenger))
            } catch (_: RemoteException) {
                val fin = nowElapsedMs()
                return ProbeDoneResponse(
                    requestId = request.requestId,
                    outcome = AdaptiveOutcome.LOCAL,
                    actualEngine = null,
                    elapsedBucket = ProbeProtocol.elapsedBucketOf(fin - startedMs),
                    finishedElapsedMs = fin,
                )
            }

            val waitMs = minOf(
                ProbeProtocol.TOTAL_PROBE_TIMEOUT_MS,
                (request.expiresElapsedMs - nowElapsedMs()).coerceAtLeast(1L),
            )
            val result = try {
                withTimeoutOrNull(waitMs) { doneDeferred.await() }
            } catch (cancel: CancellationException) {
                awaitCancelOrDeath(remoteMessenger, request.requestId, doneDeferred, binderDied)
                throw cancel
            } catch (_: RemoteException) {
                // Worker process died -> slot is clean (no leaked Xray process).
                val fin = nowElapsedMs()
                return ProbeDoneResponse(
                    requestId = request.requestId,
                    outcome = AdaptiveOutcome.LOCAL,
                    actualEngine = null,
                    elapsedBucket = ProbeProtocol.elapsedBucketOf(fin - startedMs),
                    finishedElapsedMs = fin,
                )
            }

            if (result != null) {
                if (result.outcome == AdaptiveOutcome.CLEANUP_FAILED) {
                    cleanupFailed.set(true)
                }
                return result
            }

            // Timed out waiting for DONE: send CANCEL and wait for confirmed cleanup or binder death.
            val cleaned = awaitCancelOrDeath(remoteMessenger, request.requestId, doneDeferred, binderDied)
            val fin = nowElapsedMs()
            val outcome = if (!cleaned) {
                AdaptiveOutcome.CLEANUP_FAILED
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
        } finally {
            withContext(NonCancellable) {
                unbindOnce()
            }
        }
    }

    private suspend fun awaitCancelOrDeath(
        remoteMessenger: Messenger,
        requestId: Long,
        doneDeferred: CompletableDeferred<ProbeDoneResponse>,
        binderDied: CompletableDeferred<Unit>,
    ): Boolean = withContext(NonCancellable) {
        val cancelSent = runCatching {
            remoteMessenger.send(ProbeProtocol.encodeCancelMessage(requestId))
        }.isSuccess
        if (!cancelSent && binderDied.isCompleted) {
            return@withContext true
        }
        val confirmed = withTimeoutOrNull(cleanupTimeoutMs) {
            try {
                val done = doneDeferred.await()
                done.outcome != AdaptiveOutcome.CLEANUP_FAILED
            } catch (_: Exception) {
                binderDied.isCompleted
            }
        } ?: binderDied.isCompleted

        if (!confirmed) {
            cleanupFailed.set(true)
        }
        confirmed
    }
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
    private val nativeHy2Allowed: () -> Boolean = { AdaptiveFeatures.automaticNativeHy2Enabled },
    private val maxConcurrentSlots: () -> Int = { AdaptiveFeatures.maxProbeSlots },
    private val nowElapsedMs: () -> Long = SystemClock::elapsedRealtime,
) {
    constructor(
        admission: ProbeAdmission,
        xrayBackend: ProbeSlotBackend,
        nativeProbe: NativeCandidateProbe? = null,
        nativeHy2Allowed: () -> Boolean = { AdaptiveFeatures.automaticNativeHy2Enabled },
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
    private val onSlotReleasedListeners = CopyOnWriteArrayList<() -> Unit>()

    fun addOnSlotReleasedListener(listener: () -> Unit): AutoCloseable {
        onSlotReleasedListeners.add(listener)
        return AutoCloseable { onSlotReleasedListeners.remove(listener) }
    }

    private fun notifySlotReleased() {
        for (listener in onSlotReleasedListeners) {
            runCatching { listener() }
        }
    }

    internal inner class WaveSession internal constructor() : AutoCloseable {
        private val closed = AtomicBoolean(false)

        suspend fun runXray(request: ProbeRunRequest): ProbeDoneResponse {
            check(!closed.get()) { "WaveSession already closed" }
            return executeOnXraySlot(request, requireLease = false)
        }

        suspend fun runNativeHy2(
            requestId: Long,
            binaryFile: File,
            cacheDir: File,
            rawConfigJson: String,
            expiresElapsedMs: Long,
            requireDirectRoute: () -> Unit = {},
            runner: (suspend (NativeCandidateProbe, Long) -> com.mirage.vpn.core.NativeProbeTypedResult)? = null,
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
            )
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                releaseWaveSession()
            }
        }
    }

    fun hasUnconfirmedCleanup(): Boolean =
        xrayBackends.any { it.hasUnconfirmedCleanup() } || (nativeProbe?.hasPendingStops() == true)

    fun isAllSlotsClean(): Boolean = synchronized(poolLock) {
        activeCount == 0 && xraySlotBusy.none { it } && !nativeSlotBusy && !hasUnconfirmedCleanup()
    }

    fun cleanupState(): ProbeCleanupState = synchronized(poolLock) {
        when {
            hasUnconfirmedCleanup() -> ProbeCleanupState.UNCONFIRMED_CLEANUP
            activeCount > 0 || xraySlotBusy.any { it } || nativeSlotBusy -> ProbeCleanupState.BUSY
            else -> ProbeCleanupState.CLEAN
        }
    }

    fun activeSlotCount(): Int = synchronized(poolLock) { activeCount }

    fun openWave(): WaveSession? {
        synchronized(poolLock) {
            if (closed || hasUnconfirmedCleanup()) return null
            if (sharedLease == null) {
                val lease = admission.tryAcquire() ?: return null
                sharedLease = lease
            }
            waveSessionCount++
            return WaveSession()
        }
    }

    private fun releaseWaveSession() {
        val leaseToClose = synchronized(poolLock) {
            if (waveSessionCount > 0) waveSessionCount--
            if (waveSessionCount == 0 && activeCount == 0) {
                val l = sharedLease
                sharedLease = null
                l
            } else {
                null
            }
        }
        leaseToClose?.close()
    }

    suspend fun runSingleXrayProbe(request: ProbeRunRequest): ProbeDoneResponse =
        executeOnXraySlot(request, requireLease = true)

    suspend fun runSingleNativeHy2Probe(
        requestId: Long,
        binaryFile: File,
        cacheDir: File,
        rawConfigJson: String,
        expiresElapsedMs: Long,
        requireDirectRoute: () -> Unit = {},
        runner: (suspend (NativeCandidateProbe, Long) -> com.mirage.vpn.core.NativeProbeTypedResult)? = null,
    ): ProbeDoneResponse = executeNativeHy2(
        requestId = requestId,
        binaryFile = binaryFile,
        cacheDir = cacheDir,
        rawConfigJson = rawConfigJson,
        expiresElapsedMs = expiresElapsedMs,
        requireDirectRoute = requireDirectRoute,
        runner = runner,
        requireLease = true,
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
        if (hasUnconfirmedCleanup()) return SlotAcquireResult.Failed(AdaptiveOutcome.CLEANUP_FAILED)
        val limit = maxConcurrentSlots().coerceIn(1, xrayBackends.size.coerceAtMost(2))
        if (activeCount >= limit) return SlotAcquireResult.Failed(AdaptiveOutcome.BUSY)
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
        val leaseToClose = synchronized(poolLock) {
            if (slotIndex in xraySlotBusy.indices && xraySlotBusy[slotIndex] && xraySlotTokens[slotIndex] == token) {
                xraySlotBusy[slotIndex] = false
                xraySlotTokens[slotIndex] = 0L
                if (activeCount > 0) activeCount--
                released = true
            }
            if (activeCount == 0 && waveSessionCount == 0) {
                val l = sharedLease
                sharedLease = null
                l
            } else {
                null
            }
        }
        leaseToClose?.close()
        if (released) {
            notifySlotReleased()
        }
    }

    private fun tryAcquireNativeSlot(requireLease: Boolean): NativeAcquireResult = synchronized(poolLock) {
        if (closed) return NativeAcquireResult.Failed(AdaptiveOutcome.BUSY)
        if (hasUnconfirmedCleanup()) return NativeAcquireResult.Failed(AdaptiveOutcome.CLEANUP_FAILED)
        val limit = maxConcurrentSlots().coerceIn(1, 2)
        if (activeCount >= limit || nativeSlotBusy) return NativeAcquireResult.Failed(AdaptiveOutcome.BUSY)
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
        val leaseToClose = synchronized(poolLock) {
            if (nativeSlotBusy && nativeSlotToken == token) {
                nativeSlotBusy = false
                nativeSlotToken = 0L
                if (activeCount > 0) activeCount--
                released = true
            }
            if (activeCount == 0 && waveSessionCount == 0) {
                val l = sharedLease
                sharedLease = null
                l
            } else {
                null
            }
        }
        leaseToClose?.close()
        if (released) {
            notifySlotReleased()
        }
    }

    private suspend fun executeOnXraySlot(
        request: ProbeRunRequest,
        requireLease: Boolean,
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
            xrayBackends[slot.slotIndex].executeXray(request).copy(
                slotAcquired = true,
                startedElapsedMs = startedAtMs,
            )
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
    ): ProbeDoneResponse {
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
            ProbeDoneResponse(
                requestId = requestId,
                outcome = typed.outcome,
                actualEngine = EngineKind.NATIVE_HY2,
                elapsedBucket = ProbeProtocol.elapsedBucketOf(typed.elapsedMs),
                finishedElapsedMs = typed.finishedElapsedMs,
                slotAcquired = true,
                startedElapsedMs = startedAtMs,
            )
        } finally {
            releaseNativeSlot(token)
        }
    }

    fun close() {
        val leaseToClose = synchronized(poolLock) {
            closed = true
            val l = sharedLease
            sharedLease = null
            l
        }
        onSlotReleasedListeners.clear()
        leaseToClose?.close()
        xrayBackends.forEach { it.close() }
    }

    companion object {
        /**
         * Determines whether a BASE candidate must route directly to native Hysteria 2
         * without invoking an Xray (`:adaptive0`) probe (e.g., `hy2ViaXray=false`, Gecko, or ECH).
         */
        fun shouldRouteDirectlyToNativeHy2(profile: VpnProfile, settings: AppSettings): Boolean {
            if (profile.protocol != ProfileProtocol.HYSTERIA2) return false
            if (!settings.hy2ViaXray) return true
            return Hysteria2XrayConverter.toXrayOutboundConfig(profile.configJson).isFailure
        }
    }
}
