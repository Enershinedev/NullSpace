package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AdaptiveReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Classification of why the VPN service entered a held-TUN state (`socksPort == 0`)
 * in adaptive mode (spec 7.2, 8.2, 08c).
 */
internal enum class HeldReason(
    val allowsHeldSearch: Boolean,
    val adaptiveReason: AdaptiveReason,
) {
    /** Post-adopt switch failed while TUN remained valid and cleanup was confirmed. */
    SWITCH_FAILED(allowsHeldSearch = true, adaptiveReason = AdaptiveReason.CLEANUP),

    /** Local repair deferred with `Repair.WAIT` (no ready link) while TUN remained valid and cleanup was confirmed. */
    REPAIR_WAIT(allowsHeldSearch = true, adaptiveReason = AdaptiveReason.NO_LINK),

    /** Local repair exhausted its budget (`Repair.HOLD`): stay in `BLOCKED_LOCAL`, do not mask HEV fault with server switch. */
    REPAIR_HOLD(allowsHeldSearch = false, adaptiveReason = AdaptiveReason.LOCAL),

    /** Stop/cleanup of the core or HEV was not confirmed: stay in `BLOCKED_LOCAL`, forbid further automatic starts. */
    CLEANUP_UNCONFIRMED(allowsHeldSearch = false, adaptiveReason = AdaptiveReason.CLEANUP),
}

/**
 * Active recovery consumer type for a single VPN operation (spec 5.1).
 * A live operation (`socksPort > 0`) is owned by [MONITOR]; a held-TUN operation
 * (`socksPort == 0`, `trafficHeld == true`) is owned by [HELD_SEARCH].
 * Never run both concurrently for the same operation.
 */
internal enum class RecoveryOwnerKind {
    NONE,
    MONITOR,
    HELD_SEARCH,
}

/**
 * Enforces single-owner handoff between [startConnectionMonitor] and [HeldSearch] (spec 5.1, 08c).
 *
 * Acquiring a new consumer cancels the previous consumer job, closes any previous runtime
 * handle, and increments [AdaptiveSession.ownerEpoch] so stale completions are dropped.
 */
internal class RecoveryOwnerGate(
    private val session: AdaptiveSession,
) {
    private val lock = Any()

    @Volatile
    private var activeKind: RecoveryOwnerKind = RecoveryOwnerKind.NONE

    @Volatile
    private var activeOperationId: Long = -1L

    @Volatile
    private var activeJob: Job? = null

    private var claimSequence: Long = 0L

    val kind: RecoveryOwnerKind
        get() = activeKind

    val operationId: Long
        get() = activeOperationId

    /**
     * Cancels any existing consumer (monitor or held-search), transfers [AdaptiveSession]
     * ownership when [transferAdaptiveEpoch] is true, and registers [launchJob] as the sole owner.
     *
     * Note: [canClaim] is evaluated under [lock] and must only inspect leaf/volatile state
     * (never acquiring `TunnelCommands` or `networkLock`).
     */
    fun claim(
        kind: RecoveryOwnerKind,
        operationId: Long,
        transferAdaptiveEpoch: Boolean,
        expectedSessionEpoch: Long? = null,
        canClaim: () -> Boolean = { true },
        launchJob: (ownerEpoch: Long) -> Job,
    ): Long {
        val previousJob: Job?
        val newOwnerEpoch: Long
        val sequence: Long
        synchronized(lock) {
            if (!canClaim()) return INVALID_OWNER_EPOCH
            if (expectedSessionEpoch != null && session.sessionEpoch != expectedSessionEpoch) {
                return INVALID_OWNER_EPOCH
            }
            previousJob = activeJob
            activeJob = null
            activeKind = kind
            activeOperationId = operationId
            sequence = ++claimSequence
            newOwnerEpoch = if (transferAdaptiveEpoch) {
                session.transferOwnership()
            } else {
                session.ownerEpoch
            }
        }
        previousJob?.cancel()
        val stillEligible = synchronized(lock) {
            val valid = claimSequence == sequence &&
                canClaim() &&
                (expectedSessionEpoch == null || session.sessionEpoch == expectedSessionEpoch)
            if (!valid && claimSequence == sequence) {
                activeKind = RecoveryOwnerKind.NONE
                activeOperationId = -1L
                activeJob = null
            }
            valid
        }
        if (!stillEligible) return INVALID_OWNER_EPOCH
        val job = launchJob(newOwnerEpoch)
        var superseded = false
        synchronized(lock) {
            if (claimSequence == sequence &&
                activeKind == kind &&
                activeOperationId == operationId &&
                activeJob == null &&
                canClaim() &&
                (expectedSessionEpoch == null || session.sessionEpoch == expectedSessionEpoch)
            ) {
                if (job.isCompleted) {
                    activeKind = RecoveryOwnerKind.NONE
                    activeOperationId = -1L
                } else {
                    activeJob = job
                }
            } else {
                // Another claim, release, or session invalidation superseded us while launching.
                if (claimSequence == sequence) {
                    activeKind = RecoveryOwnerKind.NONE
                    activeOperationId = -1L
                    activeJob = null
                }
                superseded = true
            }
        }
        if (superseded) {
            job.cancel()
            return INVALID_OWNER_EPOCH
        }
        return newOwnerEpoch
    }

    /** Cancels and clears the current consumer if any. */
    fun release(expectedJob: Job? = null) {
        val jobToCancel: Job?
        synchronized(lock) {
            if (expectedJob != null && activeJob !== expectedJob) return
            claimSequence++
            jobToCancel = activeJob
            activeJob = null
            activeKind = RecoveryOwnerKind.NONE
            activeOperationId = -1L
        }
        jobToCancel?.cancel()
    }

    companion object {
        const val INVALID_OWNER_EPOCH = -1L
    }
}

/**
 * Single recovery consumer for held-TUN adaptive recovery (`socksPort == 0`, `trafficHeld == true`,
 * valid TUN fd, confirmed cleanup, spec 5.1, 7.2, 8.2, 08c).
 *
 * - Never probes a dead main SOCKS port.
 * - Never runs alongside `startConnectionMonitor` or legacy `HeldTunRecovery`.
 * - Respects link stabilization, unvalidated-link eligibility, Doze, screen-off/power-save quotas,
 *   sliding budgets, backoff pauses, library changes, revoke, and STOP.
 */
internal class HeldSearch(
    private val operationId: Long,
    private val runtime: AdaptiveRuntime,
    private val wakeChannel: Channel<Unit>,
    private val isOperationCurrent: () -> Boolean,
    private val isTunValid: () -> Boolean,
    private val readEnvironment: () -> AdaptiveEnvironmentSnapshot,
    private val nowElapsedMs: () -> Long,
    private val onLoopExit: () -> Unit = {},
    private val maxEnvironmentErrorRetries: Int = DEFAULT_MAX_ENV_ERROR_RETRIES,
    private val environmentErrorRetryDelayMs: Long = DEFAULT_ENV_ERROR_RETRY_DELAY_MS,
    private val onEnvironmentError: (error: Throwable, consecutiveErrors: Int) -> Unit = { _, _ -> },
) {
    /**
     * Runs the held-TUN search loop inside [scope] until the operation is superseded/stopped,
     * TUN becomes invalid, or the adaptive session transitions out of held recovery (e.g.,
     * `OFF`, `BLOCKED_LOCAL`, or `SWITCH` adopted by a successor operation).
     */
    fun start(scope: CoroutineScope): Job {
        val exited = AtomicBoolean(false)
        fun cleanupOnce() {
            if (exited.compareAndSet(false, true)) {
                runtime.closeOwner()
                onLoopExit()
            }
        }
        val job = scope.launch {
            try {
                // Immediate first pass so eligible held links start searching without waiting for a wake.
                var firstPass = true
                var consecutiveEnvErrors = 0
                while (isActive && isOperationCurrent()) {
                    if (!isTunValid()) break

                    val nowSync = nowElapsedMs()
                    val env = try {
                        readEnvironment()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        consecutiveEnvErrors++
                        onEnvironmentError(e, consecutiveEnvErrors)
                        if (consecutiveEnvErrors > maxEnvironmentErrorRetries.coerceAtLeast(0)) {
                            break
                        }
                        if (!isActive || !isOperationCurrent() || !isTunValid()) {
                            break
                        }
                        val retryDelayMs = environmentErrorRetryDelayMs.coerceAtLeast(0L)
                        if (retryDelayMs > 0L) {
                            withTimeoutOrNull(retryDelayMs) {
                                while (isActive && isOperationCurrent() && isTunValid()) {
                                    wakeChannel.receive()
                                    if (!isOperationCurrent() || !isTunValid()) break
                                }
                            }
                        } else {
                            yield()
                        }
                        ensureActive()
                        continue
                    }
                    consecutiveEnvErrors = 0
                    runtime.syncEnvironment(env, nowSync)
                    runtime.drainEvents(nowSync)

                    val state = runtime.currentState
                    if (state.phase == AdaptivePhase.OFF || state.phase == AdaptivePhase.BLOCKED_LOCAL) {
                        break
                    }
                    if (!state.held) {
                        break
                    }
                    if (firstPass) {
                        firstPass = false
                        // Kick off the initial wave or schedule backoff/stability wake from HELD.
                        if (state.phase == AdaptivePhase.HELD && !state.dozing && state.linkUsable) {
                            runtime.triggerTimerWake(nowElapsedMs())
                        }
                    }

                    val postState = runtime.currentState
                    if (postState.phase == AdaptivePhase.OFF ||
                        postState.phase == AdaptivePhase.BLOCKED_LOCAL ||
                        !postState.held
                    ) {
                        break
                    }

                    val waitMs = runtime.nextWaitMs(nowElapsedMs(), Long.MAX_VALUE)
                    if (waitMs == Long.MAX_VALUE) {
                        wakeChannel.receive()
                    } else if (waitMs > 0L) {
                        withTimeoutOrNull(waitMs) { wakeChannel.receive() }
                    }
                    ensureActive()
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                cleanupOnce()
            }
        }
        job.invokeOnCompletion { cleanupOnce() }
        return job
    }

    companion object {
        const val DEFAULT_MAX_ENV_ERROR_RETRIES = 3
        const val DEFAULT_ENV_ERROR_RETRY_DELAY_MS = 2_000L
    }

    /**
     * Deterministic single-step driver for pure JVM simulation tests (e.g. 30-minute outage
     * with virtual clock and no real coroutine sleeps).
     *
     * Returns the next monotonic deadline (`Long.MAX_VALUE` if waiting for an external event),
     * or `null` when the held search has terminated.
     */
    fun stepOnce(env: AdaptiveEnvironmentSnapshot, nowMs: Long): Long? {
        if (!isOperationCurrent() || !isTunValid()) return null
        runtime.syncEnvironment(env, nowMs)
        runtime.drainEvents(nowMs)
        val state = runtime.currentState
        if (state.phase == AdaptivePhase.OFF || state.phase == AdaptivePhase.BLOCKED_LOCAL || !state.held) {
            return null
        }
        if (state.phase == AdaptivePhase.HELD && !state.dozing && state.linkUsable) {
            runtime.triggerTimerWake(nowMs)
        }
        val after = runtime.currentState
        if (after.phase == AdaptivePhase.OFF || after.phase == AdaptivePhase.BLOCKED_LOCAL || !after.held) {
            return null
        }
        val waitMs = runtime.nextWaitMs(nowMs, Long.MAX_VALUE)
        return if (waitMs == Long.MAX_VALUE) Long.MAX_VALUE else nowMs + waitMs
    }
}
