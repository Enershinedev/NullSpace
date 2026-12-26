package com.mirage.vpn.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.net.ConnectException

private const val EARLY_RETRY_WINDOW_MS = 100L
private const val EARLY_RETRY_MS = 20L
private const val REGULAR_RETRY_MS = 100L

/** Briefly retry refused loopback connections faster while the listener is coming up. */
internal suspend fun awaitAuthenticatedSocks(
    timeoutMs: Long,
    nowMs: () -> Long,
    checkEngine: suspend () -> Unit,
    authenticate: () -> Unit,
    pause: suspend (Long) -> Unit = { delay(it) },
) {
    val startMs = nowMs()
    while (nowMs() - startMs < timeoutMs) {
        currentCoroutineContext().ensureActive()
        checkEngine()
        currentCoroutineContext().ensureActive()
        if (nowMs() - startMs >= timeoutMs) break
        val failure = try {
            authenticate()
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e
        }
        currentCoroutineContext().ensureActive()
        if (failure == null) {
            if (nowMs() - startMs >= timeoutMs) break
            return
        }

        val elapsedMs = nowMs() - startMs
        val remainingMs = timeoutMs - elapsedMs
        if (remainingMs <= 0L) break
        val earlyRemainingMs = EARLY_RETRY_WINDOW_MS - elapsedMs
        val retryMs = if (failure is ConnectException && earlyRemainingMs > 0L) {
            minOf(EARLY_RETRY_MS, earlyRemainingMs)
        } else {
            REGULAR_RETRY_MS
        }
        pause(minOf(retryMs, remainingMs))
    }
    error("SOCKS5 не подтвердил авторизацию за ${timeoutMs} мс")
}
