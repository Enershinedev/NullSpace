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

internal data class ActiveProbe(
    val stage: ProbeStage,
    val result: Result<Long>,
    val destination: ProbeDestination? = null,
) {
    val verdict = result.exceptionOrNull()?.let(stage::classify) ?: ProbeVerdict.SUCCESS

    fun attemptEvent(): ProbeAttemptEvent = when {
        result.exceptionOrNull() is SocketTimeoutException -> ProbeAttemptEvent.TIMEOUT
        else -> when (verdict) {
            ProbeVerdict.SUCCESS -> ProbeAttemptEvent.SUCCESS
            ProbeVerdict.LOCAL -> ProbeAttemptEvent.LOCAL
            ProbeVerdict.TRANSPORT -> ProbeAttemptEvent.TRANSPORT
            ProbeVerdict.TARGET -> ProbeAttemptEvent.TARGET
        }
    }

    companion object {
        fun failure(stage: ProbeStage, error: Throwable) = ActiveProbe(stage, Result.failure(error))
        fun success(ms: Long) = ActiveProbe(ProbeStage.HTTP, Result.success(ms))
    }
}
