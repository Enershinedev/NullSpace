package com.mirage.vpn.vpn

internal enum class MonitorPowerState { INTERACTIVE, SCREEN_OFF, DOZE }

/** Reassess at the base interval so loss of passive evidence can shorten a deferral. */
internal fun adaptiveProbeDelayMs(
    baseMs: Long,
    elapsedSinceVerifiedProbeMs: Long?,
    urgent: Boolean,
    power: MonitorPowerState,
    bidirectionalTraffic: Boolean,
): Long {
    if (urgent || elapsedSinceVerifiedProbeMs == null) return 0L
    val interval = when {
        power == MonitorPowerState.DOZE -> (baseMs * 8).coerceAtMost(180_000L)
        bidirectionalTraffic -> (baseMs * 4).coerceAtMost(120_000L)
        power == MonitorPowerState.SCREEN_OFF -> (baseMs * 2).coerceAtMost(120_000L)
        else -> baseMs
    }.coerceAtLeast(baseMs)
    return (interval - elapsedSinceVerifiedProbeMs).coerceIn(0L, baseMs)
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
