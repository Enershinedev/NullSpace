package com.mirage.vpn.vpn

import kotlin.random.Random

/**
 * Экспоненциальная политика отсрочки повторных попыток восстановления с ограниченным jitter
 * и защитой от бесконечных циклов переподключения (reconnect storm).
 */
internal class ReconnectBackoffPolicy(
    private val baseDelayMs: Long = DEFAULT_BASE_DELAY_MS,
    private val maxDelayMs: Long = DEFAULT_MAX_DELAY_MS,
    private val multiplier: Double = 2.0,
    private val jitterFraction: Double = 0.2,
    private val maxAttemptsInWindow: Int = DEFAULT_MAX_ATTEMPTS_IN_WINDOW,
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val random: () -> Double = { Random.nextDouble() },
) {
    private val attemptTimestampsMs = ArrayDeque<Long>()
    private var consecutiveFailures = 0
    private var nextAllowedAtMs = 0L

    val attemptsInCurrentWindow: Int get() = attemptTimestampsMs.size
    val currentNextAllowedAtMs: Long get() = nextAllowedAtMs

    fun reset() {
        attemptTimestampsMs.clear()
        consecutiveFailures = 0
        nextAllowedAtMs = 0L
    }

    /**
     * Сбрасывает серию задержек при появлении новой физической сети,
     * сохраняя общий счётчик окна для защиты от частых переключений сетей.
     */
    fun onNewNetwork(nowMs: Long) {
        pruneWindow(nowMs)
        consecutiveFailures = 0
        nextAllowedAtMs = 0L
    }

    fun canAttempt(nowMs: Long): Boolean {
        pruneWindow(nowMs)
        if (attemptTimestampsMs.size >= maxAttemptsInWindow) return false
        return nowMs >= nextAllowedAtMs
    }

    fun remainingDelayMs(nowMs: Long): Long {
        pruneWindow(nowMs)
        if (attemptTimestampsMs.size >= maxAttemptsInWindow) return Long.MAX_VALUE
        return (nextAllowedAtMs - nowMs).coerceAtLeast(0L)
    }

    /**
     * Schedules an initial backoff window (e.g. when entering HELD on the same failed link)
     * without debiting an attempt slot from [attemptTimestampsMs] (VPN-05).
     */
    fun armInitialDelay(nowMs: Long): Long? {
        pruneWindow(nowMs)
        if (attemptTimestampsMs.size >= maxAttemptsInWindow) return null
        val exponent = consecutiveFailures
        val base = (baseDelayMs * Math.pow(multiplier, exponent.toDouble()))
            .toLong()
            .coerceIn(baseDelayMs, maxDelayMs)
        val jitterSpread = (base * jitterFraction).toLong()
        val sample = random().coerceIn(0.0, 1.0)
        val delta = ((sample * 2.0 - 1.0) * jitterSpread).toLong()
        val delay = (base + delta).coerceIn(0L, maxDelayMs)
        consecutiveFailures = maxOf(consecutiveFailures, 1)
        nextAllowedAtMs = nowMs + delay
        return delay
    }

    /**
     * Фиксирует попытку восстановления и возвращает следующую отсрочку в миллисекундах.
     * Возвращает `null`, если лимит попыток в скользящем окне исчерпан.
     */
    fun recordAttempt(nowMs: Long): Long? {
        pruneWindow(nowMs)
        if (attemptTimestampsMs.size >= maxAttemptsInWindow) return null
        attemptTimestampsMs.addLast(nowMs)
        val exponent = consecutiveFailures
        consecutiveFailures++
        val base = (baseDelayMs * Math.pow(multiplier, exponent.toDouble()))
            .toLong()
            .coerceIn(baseDelayMs, maxDelayMs)
        val jitterSpread = (base * jitterFraction).toLong()
        val sample = random().coerceIn(0.0, 1.0)
        val delta = ((sample * 2.0 - 1.0) * jitterSpread).toLong()
        val delay = (base + delta).coerceIn(0L, maxDelayMs)
        nextAllowedAtMs = nowMs + delay
        return delay
    }

    private fun pruneWindow(nowMs: Long) {
        while (attemptTimestampsMs.isNotEmpty() && nowMs - attemptTimestampsMs.first() >= windowMs) {
            attemptTimestampsMs.removeFirst()
        }
    }

    companion object {
        internal const val DEFAULT_BASE_DELAY_MS = 1_500L
        internal const val DEFAULT_MAX_DELAY_MS = 30_000L
        internal const val DEFAULT_MAX_ATTEMPTS_IN_WINDOW = 5
        internal const val DEFAULT_WINDOW_MS = 5L * 60L * 1_000L
    }
}
