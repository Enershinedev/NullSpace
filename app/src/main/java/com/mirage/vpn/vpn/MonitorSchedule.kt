package com.mirage.vpn.vpn

internal enum class MonitorPowerState { INTERACTIVE, SCREEN_OFF, DOZE }

/**
 * Reassess at the base interval when passive bidirectional traffic evidence is keeping the
 * deferral active; in screen-off/Doze without traffic evidence, sleep the full remaining
 * interval because screen-on and Doze-exit wake the monitor via BroadcastReceiver.
 */
internal fun adaptiveProbeDelayMs(
    baseMs: Long,
    elapsedSinceVerifiedProbeMs: Long?,
    urgent: Boolean,
    power: MonitorPowerState,
    bidirectionalTraffic: Boolean,
): Long {
    if (urgent || elapsedSinceVerifiedProbeMs == null) return 0L
    val interval = when {
        power == MonitorPowerState.DOZE -> (baseMs * 12).coerceAtMost(180_000L)
        bidirectionalTraffic -> (baseMs * 4).coerceAtMost(120_000L)
        power == MonitorPowerState.SCREEN_OFF -> (baseMs * 4).coerceAtMost(120_000L)
        else -> baseMs
    }.coerceAtLeast(baseMs)
    val remaining = (interval - elapsedSinceVerifiedProbeMs).coerceAtLeast(0L)
    return if (bidirectionalTraffic && power != MonitorPowerState.DOZE) remaining.coerceAtMost(baseMs) else remaining
}

/**
 * Protects against probe storms during rapid screen toggling (`SCREEN_OFF <-> SCREEN_ON`)
 * while preserving immediate wake on outage, unverified tunnel, or after sleeping >= base interval.
 */
internal fun shouldTreatScreenOnAsUrgent(
    hasOutage: Boolean,
    elapsedSinceVerifiedProbeMs: Long?,
    baseIntervalMs: Long,
): Boolean = hasOutage || elapsedSinceVerifiedProbeMs == null || elapsedSinceVerifiedProbeMs >= baseIntervalMs

/**
 * Exponential retry backoff applied only AFTER an outage has already been confirmed and
 * published, preventing continuous 15s HTTPS retry storms during prolonged overnight outages.
 * Returns 0 on the initial detection path (`consecutiveOutageRounds <= 0`).
 */
internal fun outageRetryBackoffMs(
    baseMs: Long,
    consecutiveOutageRounds: Int,
    power: MonitorPowerState,
): Long {
    if (consecutiveOutageRounds <= 0) return 0L
    val maxShift = if (power == MonitorPowerState.INTERACTIVE) 3 else 5
    val shift = (consecutiveOutageRounds - 1).coerceAtMost(maxShift)
    val cap = if (power == MonitorPowerState.INTERACTIVE) 120_000L else 300_000L
    val safeBase = baseMs.coerceAtLeast(1_000L)
    val scaled = safeBase shl shift
    return scaled.coerceIn(safeBase, cap)
}

/**
 * Adaptive polling cadence for `CoreVpnService.startTrafficStatsLoop()`:
 * - 1s while UI observes live traffic;
 * - 2.5s while interactive with adaptive bidirectional traffic tracking (within HevTrafficActivity's 3s window);
 * - 5s while interactive without UI observer;
 * - 15s while screen is off (matches `STALL_CHECK_INTERVAL_MS`);
 * - 30s in Doze.
 */
internal fun statsPollIntervalMs(
    observing: Boolean,
    interactive: Boolean,
    dozing: Boolean,
    adaptiveMonitorActive: Boolean,
    idle: Boolean = false,
): Long = when {
    observing -> 1_000L
    dozing -> 30_000L
    !interactive -> if (idle && adaptiveMonitorActive) 30_000L else 15_000L
    adaptiveMonitorActive -> if (idle) 5_000L else 2_500L
    else -> 5_000L
}

internal data class HevActivityEvidence(
    val sample: HevTrafficSample,
    val stableSinceMs: Long,
    val lastTxMs: Long?,
    val lastRxMs: Long?,
) {
    fun isBidirectional(nowMs: Long, revision: Long, bridgeGeneration: Long): Boolean =
        sample.networkRevision == revision && sample.bridgeGeneration == bridgeGeneration &&
            sample.atMs - stableSinceMs >= 10_000L && nowMs - sample.atMs in 0L..3_000L &&
            lastTxMs != null && nowMs - lastTxMs in 0L..5_000L &&
            lastRxMs != null && nowMs - lastRxMs in 0L..5_000L
}

internal class HevTrafficActivity {
    private var current: HevActivityEvidence? = null

    fun record(sample: HevTrafficSample): HevActivityEvidence? {
        val counters = sample.counters
        if (sample.networkRevision == null || counters == null) {
            current = null
            return null
        }
        val previous = current
        val delta = previous?.let { counters.deltaSince(it.sample.counters) }
        val evidence = if (previous != null && delta != null &&
            previous.sample.networkRevision == sample.networkRevision &&
            previous.sample.bridgeGeneration == sample.bridgeGeneration &&
            sample.atMs - previous.sample.atMs in 1L..3_000L
        ) {
            HevActivityEvidence(
                sample, previous.stableSinceMs,
                if (delta.tx > 0) sample.atMs else previous.lastTxMs,
                if (delta.rx > 0) sample.atMs else previous.lastRxMs,
            )
        } else {
            HevActivityEvidence(sample, sample.atMs, null, null)
        }
        current = evidence
        return evidence
    }
}
