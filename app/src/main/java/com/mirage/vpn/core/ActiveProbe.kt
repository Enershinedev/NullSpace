package com.mirage.vpn.core

import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

internal enum class ProbeVerdict { SUCCESS, LOCAL, TRANSPORT, TARGET }
internal enum class ProbeDestination { PRIMARY, SECONDARY }
internal enum class ProbeAttemptEvent { STARTED, SUCCESS, TIMEOUT, LOCAL, TRANSPORT, TARGET, CANCELLED }

internal enum class ProbeStage {
    LOCAL, CONNECT, TLS, HTTP;

    fun classify(error: Throwable): ProbeVerdict = when {
        this == LOCAL -> ProbeVerdict.LOCAL
        this == HTTP || error is SSLException || error is UnknownHostException -> ProbeVerdict.TARGET
        this == CONNECT || error is IOException -> ProbeVerdict.TRANSPORT
        else -> ProbeVerdict.TARGET
    }
}

internal data class ProbeAttemptOutcome(
    val destination: ProbeDestination,
    val verdict: ProbeVerdict?,
    val stage: ProbeStage?,
    val timedOut: Boolean,
    val cancelled: Boolean,
    val latencyMs: Long? = null,
) {
    fun attemptEvent(): ProbeAttemptEvent = when {
        cancelled -> ProbeAttemptEvent.CANCELLED
        timedOut -> ProbeAttemptEvent.TIMEOUT
        else -> when (verdict) {
            ProbeVerdict.SUCCESS -> ProbeAttemptEvent.SUCCESS
            ProbeVerdict.LOCAL -> ProbeAttemptEvent.LOCAL
            ProbeVerdict.TRANSPORT -> ProbeAttemptEvent.TRANSPORT
            ProbeVerdict.TARGET, null -> ProbeAttemptEvent.TARGET
        }
    }

    companion object {
        fun cancelled(destination: ProbeDestination) = ProbeAttemptOutcome(
            destination = destination,
            verdict = null,
            stage = null,
            timedOut = false,
            cancelled = true,
            latencyMs = null,
        )
    }
}

internal data class ProbeRoundResult(
    val probe: ActiveProbe,
    val primary: ProbeAttemptOutcome?,
    val secondary: ProbeAttemptOutcome?,
    val startedElapsedMs: Long,
    val finishedElapsedMs: Long,
    val cancelled: Boolean = false,
) {
    val durationMs: Long get() = (finishedElapsedMs - startedElapsedMs).coerceAtLeast(0L)
}

internal data class ActiveProbe(
    val stage: ProbeStage,
    val result: Result<Long>,
    val destination: ProbeDestination? = null,
) {
    val verdict = result.exceptionOrNull()?.let(stage::classify) ?: ProbeVerdict.SUCCESS
    val timedOut: Boolean get() = result.exceptionOrNull() is SocketTimeoutException

    fun attemptEvent(): ProbeAttemptEvent = when {
        timedOut -> ProbeAttemptEvent.TIMEOUT
        else -> when (verdict) {
            ProbeVerdict.SUCCESS -> ProbeAttemptEvent.SUCCESS
            ProbeVerdict.LOCAL -> ProbeAttemptEvent.LOCAL
            ProbeVerdict.TRANSPORT -> ProbeAttemptEvent.TRANSPORT
            ProbeVerdict.TARGET -> ProbeAttemptEvent.TARGET
        }
    }

    fun toAttemptOutcome(destination: ProbeDestination): ProbeAttemptOutcome = ProbeAttemptOutcome(
        destination = destination,
        verdict = verdict,
        stage = stage,
        timedOut = timedOut,
        cancelled = false,
        latencyMs = result.getOrNull(),
    )

    companion object {
        fun failure(stage: ProbeStage, error: Throwable) = ActiveProbe(stage, Result.failure(error))
        fun success(ms: Long) = ActiveProbe(ProbeStage.HTTP, Result.success(ms))
    }
}
