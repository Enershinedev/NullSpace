package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.core.ActiveProbe
import com.mirage.vpn.core.ProbeAttemptEvent
import com.mirage.vpn.core.ProbeAttemptOutcome
import com.mirage.vpn.core.ProbeDestination
import com.mirage.vpn.core.ProbeRoundResult
import com.mirage.vpn.core.ProbeVerdict
import java.util.concurrent.atomic.AtomicReference

/**
 * Immutable per-round probe evidence for both HTTPS destinations.
 * Never retains exception messages or sensitive endpoint strings.
 */
internal data class RoundEvidence(
    val roundId: Long,
    val operationId: Long,
    val revision: Long,
    val primary: ProbeAttemptOutcome?,
    val secondary: ProbeAttemptOutcome?,
    val startedElapsedMs: Long,
    val finishedElapsedMs: Long,
    val probe: ActiveProbe?,
    val cancelled: Boolean,
) {
    val durationMs: Long get() = (finishedElapsedMs - startedElapsedMs).coerceAtLeast(0L)
    val verdict: ProbeVerdict? get() = if (cancelled) null else probe?.verdict
    val bothTransportFailures: Boolean
        get() = !cancelled &&
            primary?.cancelled == false &&
            secondary?.cancelled == false &&
            primary.verdict == ProbeVerdict.TRANSPORT &&
            secondary.verdict == ProbeVerdict.TRANSPORT

    override fun toString(): String =
        "RoundEvidence(roundId=$roundId, op=$operationId, rev=$revision, verdict=$verdict, " +
            "primary=${primary?.verdict}/${primary?.stage}/to=${primary?.timedOut}/c=${primary?.cancelled}, " +
            "secondary=${secondary?.verdict}/${secondary?.stage}/to=${secondary?.timedOut}/c=${secondary?.cancelled}, " +
            "durationMs=$durationMs, cancelled=$cancelled)"

    companion object {
        fun fromRoundResult(
            roundId: Long,
            operationId: Long,
            revision: Long,
            result: ProbeRoundResult,
        ): RoundEvidence = RoundEvidence(
            roundId = roundId,
            operationId = operationId,
            revision = revision,
            primary = result.primary,
            secondary = result.secondary,
            startedElapsedMs = result.startedElapsedMs,
            finishedElapsedMs = result.finishedElapsedMs,
            probe = result.probe,
            cancelled = result.cancelled,
        )
    }
}

/**
 * Thread-safe collector for a single monitor probe round.
 * Works on all builds; optionally mirrors attempt events to debug timing hooks.
 */
internal class RoundEvidenceCollector(
    private val roundId: Long,
    private val operationId: Long,
    private val revision: Long,
    private val startedElapsedMs: Long,
    private val debugAttemptHook: ((ProbeDestination, ProbeAttemptEvent) -> Unit)? = null,
) {
    private val primaryRef = AtomicReference<ProbeAttemptOutcome?>(null)
    private val secondaryRef = AtomicReference<ProbeAttemptOutcome?>(null)

    fun onAttemptEvent(destination: ProbeDestination, event: ProbeAttemptEvent) {
        if (event == ProbeAttemptEvent.CANCELLED) {
            recordOutcome(ProbeAttemptOutcome.cancelled(destination))
        }
        debugAttemptHook?.invoke(destination, event)
    }

    fun recordOutcome(outcome: ProbeAttemptOutcome) {
        val target = if (outcome.destination == ProbeDestination.PRIMARY) primaryRef else secondaryRef
        target.compareAndSet(null, outcome)
    }

    fun finish(result: ProbeRoundResult): RoundEvidence {
        result.primary?.let(::recordOutcome)
        result.secondary?.let(::recordOutcome)
        val start = result.startedElapsedMs.coerceAtMost(startedElapsedMs)
        val end = result.finishedElapsedMs.coerceAtLeast(start)
        return RoundEvidence(
            roundId = roundId,
            operationId = operationId,
            revision = revision,
            primary = primaryRef.get(),
            secondary = secondaryRef.get(),
            startedElapsedMs = start,
            finishedElapsedMs = end,
            probe = result.probe,
            cancelled = result.cancelled,
        )
    }

    fun finishCancelled(finishedElapsedMs: Long): RoundEvidence = RoundEvidence(
        roundId = roundId,
        operationId = operationId,
        revision = revision,
        primary = primaryRef.get(),
        secondary = secondaryRef.get(),
        startedElapsedMs = startedElapsedMs,
        finishedElapsedMs = finishedElapsedMs.coerceAtLeast(startedElapsedMs),
        probe = null,
        cancelled = true,
    )
}
