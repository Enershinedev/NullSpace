package com.mirage.vpn.vpn

/**
 * Управляет восстановлением удержанного TUN при возврате валидированной сети.
 * Сохраняет обратную совместимость с legacy одноразовым режимом ([maxAttemptsPerNetwork] = 1,
 * [allowRetryOnNewNetwork] = false) и поддерживает безопасный backoff-режим с безусловным
 * приоритетом ручного STOP ([cancelByManualStop]).
 */
internal class HeldTunRecovery(
    private val failedValidatedNetwork: String?,
    private val maxAttemptsPerNetwork: Int = 1,
    private val allowRetryOnNewNetwork: Boolean = false,
    private val backoff: ReconnectBackoffPolicy = ReconnectBackoffPolicy(),
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private var lostValidation = false
    private var consumed = false
    @Volatile private var stoppedByUser = false
    private var initialDelayArmed = false
    private var activeNetworkKey: String? = failedValidatedNetwork
    private var attemptsOnActiveNetwork = 0

    val isCancelledByUser: Boolean get() = stoppedByUser

    @Synchronized
    fun cancelByManualStop() {
        stoppedByUser = true
        consumed = true
        backoff.reset()
    }

    fun claim(network: String?, validated: Boolean): Boolean =
        canClaimAt(network, validated, nowMs())

    // Called on every physical link callback, including re-registration after
    // a failed internal start. Duplicate callbacks must not push the deadline out.
    @Synchronized
    fun retryDelayMs(network: String?, validated: Boolean): Long? {
        if (stoppedByUser) return null
        if (network == null || !validated) {
            lostValidation = true
            return null
        }
        if (network != activeNetworkKey) return 0L
        if (attemptsOnActiveNetwork >= maxAttemptsPerNetwork) return null
        val now = nowMs()
        if (!initialDelayArmed && attemptsOnActiveNetwork == 0 &&
            !lostValidation && network == failedValidatedNetwork
        ) {
            backoff.armInitialDelay(now) ?: return null
            initialDelayArmed = true
        }
        return backoff.remainingDelayMs(now).takeUnless { it == Long.MAX_VALUE }
    }

    @Synchronized
    fun canClaimAt(network: String?, validated: Boolean, currentNowMs: Long): Boolean {
        if (stoppedByUser) return false
        if (!allowRetryOnNewNetwork && maxAttemptsPerNetwork <= 1) {
            if (consumed) return false
            if (network == null || !validated) {
                lostValidation = true
                return false
            }
            if (!lostValidation && network == failedValidatedNetwork) return false
            consumed = true
            return true
        }

        if (network == null || !validated) {
            lostValidation = true
            return false
        }
        val isSameFailedInitially = !initialDelayArmed && !lostValidation && network == failedValidatedNetwork && attemptsOnActiveNetwork == 0
        if (isSameFailedInitially) return false

        if (network != activeNetworkKey) {
            if (!allowRetryOnNewNetwork && activeNetworkKey != null && attemptsOnActiveNetwork > 0) {
                return false
            }
            activeNetworkKey = network
            attemptsOnActiveNetwork = 0
            backoff.onNewNetwork(currentNowMs)
        } else if (attemptsOnActiveNetwork >= maxAttemptsPerNetwork) {
            return false
        }

        if (!backoff.canAttempt(currentNowMs)) return false
        backoff.recordAttempt(currentNowMs) ?: return false
        attemptsOnActiveNetwork++
        consumed = attemptsOnActiveNetwork >= maxAttemptsPerNetwork && !allowRetryOnNewNetwork
        return true
    }
}
