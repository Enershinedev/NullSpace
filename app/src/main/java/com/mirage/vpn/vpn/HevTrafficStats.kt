package com.mirage.vpn.vpn

import com.mirage.vpn.data.TrafficStatsFormatter
import com.mirage.vpn.data.TrafficStatsSnapshot

internal data class TrafficCounters(val tx: Long, val rx: Long) {
    fun fellSince(previous: TrafficCounters) = tx < previous.tx || rx < previous.rx

    fun deltaSince(previous: TrafficCounters?) =
        if (previous == null || fellSince(previous)) null else TrafficCounters(tx - previous.tx, rx - previous.rx)

    companion object {
        fun fromHev(raw: LongArray?): TrafficCounters? =
            raw?.takeIf { it.size >= 4 && it[1] >= 0 && it[3] >= 0 }?.let { TrafficCounters(it[1], it[3]) }
    }
}

internal data class HevTrafficSample(
    val atMs: Long,
    val bridgeGeneration: Long,
    val networkRevision: Long?,
    val counters: TrafficCounters?,
)

/** Keeps the session totals across in-place repairs of HEV. */
internal class TrafficTelemetry {
    private var previous: HevTrafficSample? = null
    private var totals = TrafficStatsSnapshot()

    fun record(sample: HevTrafficSample): TrafficStatsSnapshot? {
        val counters = sample.counters ?: return null
        val old = previous
        val oldCounters = old?.counters
        val sameBridge = old?.bridgeGeneration == sample.bridgeGeneration
        if (sameBridge && oldCounters == counters && totals.txBytesPerSec == 0L && totals.rxBytesPerSec == 0L) {
            previous = sample
            return totals
        }
        val oldTx = if (sameBridge && oldCounters != null && counters.tx >= oldCounters.tx) oldCounters.tx else 0
        val oldRx = if (sameBridge && oldCounters != null && counters.rx >= oldCounters.rx) oldCounters.rx else 0
        val nextTx = totals.txBytes + (counters.tx - oldTx)
        val nextRx = totals.rxBytes + (counters.rx - oldRx)
        val elapsed = if (old != null && sameBridge && oldCounters != null && !counters.fellSince(oldCounters)) {
            sample.atMs - old.atMs
        } else 0
        val snapshot = TrafficStatsSnapshot(
            txBytes = nextTx,
            rxBytes = nextRx,
            txBytesPerSec = TrafficStatsFormatter.computeRateBytesPerSec(totals.txBytes, nextTx, elapsed),
            rxBytesPerSec = TrafficStatsFormatter.computeRateBytesPerSec(totals.rxBytes, nextRx, elapsed),
        )
        totals = snapshot
        previous = sample
        return snapshot
    }
}

/** Evaluates one full interval on the same validated network and bridge. */
internal class StallTrafficWindow(private val intervalMs: Long) {
    var completedTunDelta: TrafficCounters? = null
        private set
    private var baseline: HevTrafficSample? = null
    private var baselineUid: TrafficCounters? = null
    private var lastHev: TrafficCounters? = null

    fun record(sample: HevTrafficSample, readUid: () -> TrafficCounters?): Boolean {
        completedTunDelta = null
        if (sample.networkRevision == null) {
            baseline = null
            baselineUid = null
            lastHev = null
            return false
        }
        val old = baseline
        val counters = sample.counters
        val previousHev = lastHev
        if (old == null || old.networkRevision != sample.networkRevision ||
            old.bridgeGeneration != sample.bridgeGeneration ||
            (counters != null && previousHev != null && counters.fellSince(previousHev))
        ) {
            baseline = sample
            baselineUid = readUid()
            lastHev = counters
            return false
        }
        if (counters != null) lastHev = counters
        if (sample.atMs - old.atMs < intervalMs) return false

        val uid = readUid()
        val tunDelta = counters?.deltaSince(old.counters)
        completedTunDelta = tunDelta
        val uidDelta = uid?.deltaSince(baselineUid)
        baseline = sample
        baselineUid = uid
        return (tunDelta != null && tunDelta.tx > 4L * 1024 && tunDelta.rx == 0L) ||
            (uidDelta != null && uidDelta.tx > 8L * 1024 && uidDelta.rx == 0L)
    }
}
