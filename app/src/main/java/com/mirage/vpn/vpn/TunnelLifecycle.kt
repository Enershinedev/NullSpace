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

/** Admission and final publication are ordered even when commands arrive from different threads. */
internal class TunnelCommands(private val scope: CoroutineScope) {
    private var generation = 0L
    private var closed = false
    private var job: Job? = null
    private var lastStartId = 0

    @Synchronized
    fun submit(
        startId: Int? = null,
        expected: Long? = null,
        onAccepted: () -> Unit = {},
        action: suspend (Long) -> Unit,
    ): Boolean {
        if (closed || (expected != null && generation != expected)) return false
        if (startId != null) lastStartId = startId
        val id = generation + 1
        val next = scope.launch(start = CoroutineStart.LAZY) { action(id) }
        accept(next, onAccepted)
        next.start()
        return true
    }

    /** Adopt an operation that has finished preparing under the tunnel mutex. */
    @Synchronized
    fun adopt(expected: Long, operation: Job, onAccepted: () -> Unit): Long? {
        if (!isCurrent(expected)) return null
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
    fun close() {
        closed = true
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
