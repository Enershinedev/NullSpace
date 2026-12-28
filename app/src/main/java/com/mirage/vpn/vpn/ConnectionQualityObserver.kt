package com.mirage.vpn.vpn

import com.mirage.vpn.core.ProbeDestination
import com.mirage.vpn.core.ProbeVerdict

internal enum class QualityMilestone { VERIFIED, PATH_UNAVAILABLE, RECOVERED }
internal enum class QualityWarning { RTT_RISE, TRANSPORT_MISS, TRAFFIC_STALL }

internal data class QualityObservation(
    val milestone: QualityMilestone? = null,
    val durationMs: Long? = null,
    val warning: QualityWarning? = null,
    val recoverySucceeded: Boolean? = null,
)

/** Only validated, admitted rounds from one command may affect future selection. */
internal class ConnectionQualityObserver(private val connectStartedMs: Long? = null) {
    private var revision: Long? = null
    private var initialLink = true
    private var verifiedSinceMs: Long? = null
    private var failedSinceMs: Long? = null
    private var lastLatencyMs: Long? = null
    private val baseline = mutableMapOf<ProbeDestination, ArrayDeque<Long>>()
    private val warnedAt = mutableMapOf<QualityWarning, Long>()
    private var slowDestination: ProbeDestination? = null
    private var slowRounds = 0

    // Never persist an unfinished attempt. Dropping this observer (stop, revoke,
    // settings change or a new operation) implicitly abandons its pending result.
    private var verifyingRepair = false

    fun verifyRepair(currentRevision: Long) {
        useRevision(currentRevision)
        resetLatency()
        verifyingRepair = true
    }

    fun resetLatency() {
        baseline.clear()
        lastLatencyMs = null
        clearSlowRounds()
    }

    private fun useRevision(current: Long) {
        if (revision == current) return
        if (revision != null) initialLink = false
        revision = current
        verifyingRepair = false
        verifiedSinceMs = null
        failedSinceMs = null
        resetLatency()
    }

    fun observeStall(revision: Long, nowMs: Long): QualityWarning? {
        useRevision(revision)
        if (verifiedSinceMs == null || failedSinceMs != null) return null
        return warn(QualityWarning.TRAFFIC_STALL, nowMs)
    }

    fun observeRound(
        revision: Long,
        nowMs: Long,
        verdict: ProbeVerdict,
        transportConfirmed: Boolean,
        roaming: Boolean,
        destination: ProbeDestination?,
        responseMs: Long?,
    ): QualityObservation {
        useRevision(revision)
        if (roaming) verifyingRepair = false
        val recovery = when {
            !verifyingRepair -> null
            verdict == ProbeVerdict.SUCCESS -> true
            verdict == ProbeVerdict.TRANSPORT && transportConfirmed -> false
            else -> null
        }
        if (recovery != null) verifyingRepair = false
        val observation = when (verdict) {
            ProbeVerdict.SUCCESS -> {
                val failedSince = failedSinceMs
                val milestone = when {
                    failedSince != null -> QualityMilestone.RECOVERED
                    verifiedSinceMs == null -> QualityMilestone.VERIFIED
                    else -> null
                }
                if (milestone != null) verifiedSinceMs = nowMs
                failedSinceMs = null
                val warning = if (destination != null && responseMs != null) {
                    observeLatency(destination, responseMs, nowMs)
                } else null
                val duration = when {
                    failedSince != null -> nowMs - failedSince
                    milestone == QualityMilestone.VERIFIED && initialLink && !roaming ->
                        connectStartedMs?.let { nowMs - it }
                    else -> null
                }
                QualityObservation(milestone, duration, warning)
            }
            ProbeVerdict.TRANSPORT -> {
                clearSlowRounds()
                if (transportConfirmed && failedSinceMs == null) {
                    failedSinceMs = nowMs
                    resetLatency()
                    QualityObservation(QualityMilestone.PATH_UNAVAILABLE, verifiedSinceMs?.let { nowMs - it })
                } else {
                    val warning = if (!transportConfirmed && !roaming && failedSinceMs == null && verifiedSinceMs != null) {
                        warn(QualityWarning.TRANSPORT_MISS, nowMs)
                    } else null
                    QualityObservation(warning = warning)
                }
            }
            ProbeVerdict.LOCAL, ProbeVerdict.TARGET -> {
                if (verdict == ProbeVerdict.LOCAL) resetLatency() else clearSlowRounds()
                QualityObservation()
            }
        }
        return if (recovery == null) observation else observation.copy(recoverySucceeded = recovery)
    }

    private fun observeLatency(destination: ProbeDestination, responseMs: Long, nowMs: Long): QualityWarning? {
        if (lastLatencyMs?.let { nowMs - it > 300_000L } == true) resetLatency()
        lastLatencyMs = nowMs
        val samples = baseline.getOrPut(destination) { ArrayDeque() }
        val median = if (samples.size >= 3) samples.sorted()[samples.size / 2] else null
        if (median != null && responseMs >= median * 2 && responseMs - median >= 150) {
            if (slowDestination != destination) slowRounds = 0
            slowDestination = destination
            slowRounds = (slowRounds + 1).coerceAtMost(2)
            return if (slowRounds == 2) warn(QualityWarning.RTT_RISE, nowMs) else null
        }
        clearSlowRounds()
        if (samples.size == 7) samples.removeFirst()
        samples.addLast(responseMs)
        return null
    }

    private fun clearSlowRounds() {
        slowDestination = null
        slowRounds = 0
    }

    private fun warn(warning: QualityWarning, nowMs: Long): QualityWarning? {
        val last = warnedAt[warning]
        if (last != null && nowMs - last < 60_000L) return null
        warnedAt[warning] = nowMs
        return warning
    }
}
