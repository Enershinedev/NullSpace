package com.mirage.vpn.vpn

/**
 * Пассивный детектор частично работающего соединения:
 * короткий HTTP 204 проходит, но активная передача пользовательских данных зависает (TX растёт, RX = 0).
 *
 * Инварианты безопасности и экономии трафика:
 *  - отсутствие трафика (TX == 0) никогда не считается сбоем;
 *  - активная проверка полезной нагрузки разрешается не чаще 1 раза в [minActiveIntervalMs] (по умолчанию 5 мин)
 *    и только при подтверждённом пассивном признаке одностороннего трафика + успешном 204;
 *  - не отправляет пользовательские данные и не включает экспериментальный флаг E6.
 */
internal class PartialConnectivityDetector(
    private val minActiveIntervalMs: Long = MIN_ACTIVE_PAYLOAD_INTERVAL_MS,
    private val partialResetAfterMs: Long = PARTIAL_RESET_AFTER_MS,
    private val maxActivePayloadBytes: Int = MAX_ACTIVE_PAYLOAD_BYTES,
) {
    private var previous: HevTrafficSample? = null
    private var lastRevision: Long? = null
    private var lastStallAtMs: Long? = null
    private var lastSmallProbeOkAtMs: Long? = null
    private var lastActivePayloadAtMs: Long? = null
    private var partialConfirmed = false
    private var activePayloadStatus: DiagnosticCheckStatus = DiagnosticCheckStatus.UNKNOWN

    val isPartial: Boolean get() = partialConfirmed
    val payloadStatus: DiagnosticCheckStatus get() = activePayloadStatus
    val payloadBudgetBytes: Int get() = maxActivePayloadBytes

    fun reset() {
        previous = null
        lastRevision = null
        lastStallAtMs = null
        lastSmallProbeOkAtMs = null
        lastActivePayloadAtMs = null
        partialConfirmed = false
        activePayloadStatus = DiagnosticCheckStatus.UNKNOWN
    }

    fun observeHev(sample: HevTrafficSample, window: TrafficCounters?) {
        val old = previous
        val revision = sample.networkRevision
        if (revision == null || old?.bridgeGeneration != sample.bridgeGeneration ||
            old.networkRevision != revision ||
            (old.counters != null && sample.counters?.fellSince(old.counters) == true)
        ) {
            reset()
            previous = sample
            return
        }
        previous = sample
        val received = sample.counters?.deltaSince(old.counters)?.rx ?: 0L
        val sent = window?.tx ?: 0L
        observeTraffic(revision, sample.atMs, sent, maxOf(received, window?.rx ?: 0L),
            stallSignal = sent > 4L * 1024 && window?.rx == 0L)
    }

    private fun alignRevision(revision: Long) {
        if (lastRevision != revision) {
            lastRevision = revision
            lastStallAtMs = null
            lastSmallProbeOkAtMs = null
            partialConfirmed = false
            activePayloadStatus = DiagnosticCheckStatus.UNKNOWN
        }
    }

    /**
     * Пассивное наблюдение трафика. Нулевой исходящий трафик игнорируется (пользователь не пользуется сетью).
     */
    fun observeTraffic(
        revision: Long,
        nowMs: Long,
        txBytesDelta: Long,
        rxBytesDelta: Long,
        stallSignal: Boolean,
    ) {
        alignRevision(revision)
        if (rxBytesDelta > 0L) {
            // Получены входящие данные — признак зависания снимается.
            lastStallAtMs = null
            partialConfirmed = false
            if (activePayloadStatus == DiagnosticCheckStatus.FAILED) {
                activePayloadStatus = DiagnosticCheckStatus.OK
            }
            return
        }
        if (txBytesDelta > 0L && stallSignal) {
            lastStallAtMs = nowMs
        }
        updatePartialFlag(nowMs)
    }

    /**
     * Фиксирует успешный короткий HTTP 204 запрос.
     */
    fun observeSmallProbeSuccess(revision: Long, nowMs: Long) {
        alignRevision(revision)
        lastSmallProbeOkAtMs = nowMs
        updatePartialFlag(nowMs)
    }

    /**
     * Определяет, допустимо ли выполнить ограниченную активную пробу полезной нагрузки.
     */
    fun shouldRunActivePayloadProbe(revision: Long, nowMs: Long): Boolean {
        alignRevision(revision)
        updatePartialFlag(nowMs)
        if (!partialConfirmed) return false
        val last = lastActivePayloadAtMs
        if (last != null && nowMs - last in 0L until minActiveIntervalMs) return false
        lastActivePayloadAtMs = nowMs
        return true
    }

    fun recordActivePayloadOutcome(revision: Long, nowMs: Long, success: Boolean) {
        alignRevision(revision)
        activePayloadStatus = if (success) DiagnosticCheckStatus.OK else DiagnosticCheckStatus.FAILED
        if (success) {
            lastStallAtMs = null
            partialConfirmed = false
        } else {
            partialConfirmed = true
            lastStallAtMs = nowMs
        }
    }

    private fun updatePartialFlag(nowMs: Long) {
        val stall = lastStallAtMs
        val smallOk = lastSmallProbeOkAtMs
        partialConfirmed = stall != null && smallOk != null &&
            nowMs - stall in 0L..partialResetAfterMs &&
            nowMs - smallOk in 0L..partialResetAfterMs
        if (!partialConfirmed && activePayloadStatus == DiagnosticCheckStatus.FAILED) {
            activePayloadStatus = DiagnosticCheckStatus.UNKNOWN
        }
    }

    companion object {
        internal const val MIN_ACTIVE_PAYLOAD_INTERVAL_MS = 5L * 60L * 1_000L
        internal const val PARTIAL_RESET_AFTER_MS = 90L * 1_000L
        internal const val MAX_ACTIVE_PAYLOAD_BYTES = 64 * 1024
    }
}
