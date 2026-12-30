package com.mirage.vpn.vpn

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

internal data class PendingStartToken(
    val pendingId: Long,
    val startId: Int,
    val dispatchedCommandId: Long,
)

/** Admission and final publication are ordered even when commands arrive from different threads. */
internal class TunnelCommands(private val scope: CoroutineScope) {
    private var generation = 0L
    private var pendingSequence = 0L
    private var activePendingId = 0L
    private var pendingJob: Job? = null
    private var closed = false
    private var job: Job? = null
    private var lastStartId = 0
    private var highestCommandId = 0L
    private var highestStopCommandId = 0L

    @Synchronized
    fun registerPendingStart(
        startId: Int,
        dispatchedCommandId: Long,
        onRegistered: () -> Unit = {},
        action: suspend (PendingStartToken) -> Unit,
    ): PendingStartToken? {
        if (closed) return null
        lastStartId = startId
        if (dispatchedCommandId > highestCommandId) {
            highestCommandId = dispatchedCommandId
        }
        val pid = ++pendingSequence
        activePendingId = pid
        pendingJob?.cancel()
        val token = PendingStartToken(pid, startId, dispatchedCommandId)
        val next = scope.launch(start = CoroutineStart.LAZY) { action(token) }
        pendingJob = next
        onRegistered()
        next.start()
        return token
    }

    @Synchronized
    fun isPendingCurrent(token: PendingStartToken): Boolean =
        !closed && activePendingId == token.pendingId

    @Synchronized
    fun hasPendingStart(): Boolean = !closed && activePendingId != 0L

    @Synchronized
    fun isStaleCommandId(commandId: Long): Boolean =
        commandId > 0L && commandId < highestCommandId

    @Synchronized
    fun isDuplicateStopCommandId(commandId: Long): Boolean =
        commandId > 0L && commandId <= highestStopCommandId

    @Synchronized
    fun promotePending(
        token: PendingStartToken,
        commandId: Long? = null,
        onAccepted: () -> Unit = {},
        action: suspend (Long) -> Unit,
    ): Boolean {
        if (closed || activePendingId != token.pendingId) return false
        activePendingId = 0L
        pendingJob = null
        if (commandId != null && commandId > highestCommandId) {
            highestCommandId = commandId
        }
        val id = generation + 1
        val next = scope.launch(start = CoroutineStart.LAZY) { action(id) }
        accept(next, onAccepted)
        next.start()
        return true
    }

    /**
     * Atomically adopts a pending external START that is already executing under the tunnel lock
     * after final admission checks, transferring [operation] ownership without releasing the lock.
     */
    @Synchronized
    fun adoptPending(
        token: PendingStartToken,
        operation: Job,
        commandId: Long? = null,
        onAccepted: () -> Unit = {},
    ): Long? {
        if (closed || activePendingId != token.pendingId) return null
        activePendingId = 0L
        pendingJob = null
        if (commandId != null && commandId > highestCommandId) {
            highestCommandId = commandId
        }
        return accept(operation, onAccepted)
    }

    @Synchronized
    fun promotePendingToStop(
        token: PendingStartToken,
        stopCommandId: Long?,
        onAccepted: () -> Unit = {},
        action: suspend (Long) -> Unit,
    ): Boolean {
        if (closed || activePendingId != token.pendingId) return false
        activePendingId = 0L
        pendingJob = null
        if (stopCommandId != null && stopCommandId > 0L) {
            if (stopCommandId > highestCommandId) highestCommandId = stopCommandId
            if (stopCommandId > highestStopCommandId) highestStopCommandId = stopCommandId
        }
        val id = generation + 1
        val next = scope.launch(start = CoroutineStart.LAZY) { action(id) }
        accept(next, onAccepted)
        next.start()
        return true
    }

    @Synchronized
    fun finishPending(
        token: PendingStartToken,
        onStillCurrent: (latestStartId: Int, hasActiveOperation: Boolean) -> Unit,
    ): Boolean {
        if (closed || activePendingId != token.pendingId) return false
        activePendingId = 0L
        pendingJob = null
        onStillCurrent(lastStartId, job?.isActive == true)
        return true
    }

    @Synchronized
    fun recordIgnoredStartId(
        startId: Int,
        onIdle: (latestStartId: Int) -> Unit,
    ) {
        if (closed) return
        lastStartId = startId
        if (activePendingId == 0L && job?.isActive != true) {
            onIdle(lastStartId)
        }
    }

    @Synchronized
    fun submit(
        startId: Int? = null,
        expected: Long? = null,
        commandId: Long? = null,
        isStop: Boolean = false,
        cancelPendingStarts: Boolean = (expected == null),
        rejectIfPendingStart: Boolean = false,
        onAccepted: () -> Unit = {},
        action: suspend (Long) -> Unit,
    ): Boolean {
        if (closed || (expected != null && generation != expected)) return false
        if (rejectIfPendingStart && activePendingId != 0L) return false
        if (startId != null) lastStartId = startId
        if (commandId != null && commandId > 0L) {
            if (commandId > highestCommandId) highestCommandId = commandId
            if (isStop && commandId > highestStopCommandId) highestStopCommandId = commandId
        }
        if (cancelPendingStarts) {
            activePendingId = 0L
            pendingJob?.cancel()
            pendingJob = null
        }
        val id = generation + 1
        val next = scope.launch(start = CoroutineStart.LAZY) { action(id) }
        accept(next, onAccepted)
        next.start()
        return true
    }

    /** Adopt an operation that has finished preparing under the tunnel mutex. */
    @Synchronized
    fun adopt(expected: Long, operation: Job, onAccepted: () -> Unit): Long? =
        adopt(
            expected = expected,
            operation = operation,
            rejectIfPendingStart = false,
            canAccept = { true },
            onAccepted = onAccepted,
        )

    /** Adopt an operation with optional pending-start and atomic state predicates. */
    @Synchronized
    fun adopt(
        expected: Long,
        operation: Job,
        rejectIfPendingStart: Boolean = false,
        canAccept: () -> Boolean = { true },
        onAccepted: () -> Unit,
    ): Long? {
        if (!isCurrent(expected)) return null
        if (rejectIfPendingStart && activePendingId != 0L) return null
        if (!canAccept()) return null
        return accept(operation, onAccepted)
    }

    private fun accept(next: Job, onAccepted: () -> Unit): Long {
        val id = ++generation
        job?.cancel()
        onAccepted()
        job = next
        return id
    }

    @Synchronized
    fun isCurrent(id: Long) = !closed && generation == id

    @Synchronized
    fun commit(id: Long, action: (Int) -> Unit): Boolean {
        if (!isCurrent(id)) return false
        action(lastStartId)
        return true
    }

    @Synchronized
    fun commitStop(
        id: Long,
        onStopped: () -> Unit,
        onIdleStopSelf: (latestStartId: Int) -> Unit,
    ): Boolean {
        if (!isCurrent(id)) return false
        onStopped()
        if (activePendingId == 0L) {
            onIdleStopSelf(lastStartId)
        }
        return true
    }

    @Synchronized
    fun close() {
        closed = true
        activePendingId = 0L
        pendingJob?.cancel()
        pendingJob = null
        job?.cancel()
    }
}

// Coroutine cancellation cannot interrupt a blocking JNI call. Keep the final watchdog
// independent of Dispatchers.IO and let cooperative timeouts unwind first.
private val deadlines = ScheduledThreadPoolExecutor(1) { task ->
    Thread(task, "vpn-deadline").apply { isDaemon = true }
}.apply { removeOnCancelPolicy = true }

private class NativeDeadline(
    val expiresAt: Long,
    val onStuck: () -> Unit,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<NativeDeadline>
}

internal suspend fun <T : Any> withTunnelDeadline(
    timeoutMs: Long,
    onStuck: () -> Unit,
    graceMs: Long = 2_000,
    action: suspend () -> T,
): T? {
    val expiry = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs + graceMs)
    return withTimeoutOrNull(timeoutMs) {
        withContext(NativeDeadline(expiry, onStuck)) {
            val result = action()
            ensureActive()
            result
        }
    }
}

// Queueing, storage and ordinary coroutine delays only use the cooperative timeout.
// Arm the independent alarm solely while native work owns the tunnel lock.
internal suspend fun <T> nativeCall(action: suspend () -> T): T {
    val deadline = checkNotNull(coroutineContext[NativeDeadline])
    val lock = Any()
    var finished = false
    val remaining = deadline.expiresAt - System.nanoTime()
    check(remaining > 0) { "Истекло время операции VPN" }
    val alarm = deadlines.schedule({
        synchronized(lock) {
            if (!finished) deadline.onStuck()
        }
    }, remaining, TimeUnit.NANOSECONDS)
    return try {
        action()
    } finally {
        // A late alarm must never target a successor that already acquired stateMutex.
        synchronized(lock) { finished = true }
        alarm.cancel(false)
    }
}
