package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.data.AdaptiveOutcome
import com.mirage.vpn.data.CandidateKey

internal data class KeyPenalty(
    val blockedUntilElapsedMs: Long,
    val transportFailures: Int = 0,
    val permanentlyRejected: Boolean = false,
    val networkScoped: Boolean = true,
) {
    fun isBlockedAt(nowElapsedMs: Long): Boolean =
        permanentlyRejected || nowElapsedMs < blockedUntilElapsedMs
}

/**
 * Immutable search budget, per-key cooldown, and pass-tracking ledger.
 * All timestamps are monotonic `elapsedRealtime` milliseconds.
 */
internal data class SearchLedger(
    val attemptedThisPass: Set<CandidateKey> = emptySet(),
    val penalties: Map<CandidateKey, KeyPenalty> = emptyMap(),
    val probeStarts: List<Long> = emptyList(),
    val reservedLaunches: Map<Long, CandidateKey> = emptyMap(),
    val committedLaunchIds: Set<Long> = emptySet(),
    val switchTimes: List<Long> = emptyList(),
    val consecutiveEmptyWaves: Int = 0,
    val nextWaveAtElapsedMs: Long = 0L,
    val lastEmptyWaveAtElapsedMs: Long = 0L,
    val lastEmptyWaveJitterFraction: Double = 0.0,
    val nextGroupIndex: Int = 0,
    val nativeFallbackFingerprints: Set<String> = emptySet(),
) {
    fun isAttemptedThisPass(key: CandidateKey): Boolean = key in attemptedThisPass

    fun isBlocked(key: CandidateKey, nowElapsedMs: Long): Boolean =
        penalties[key]?.isBlockedAt(nowElapsedMs) == true

    fun earliestPenaltyUnblockAt(keys: Collection<CandidateKey>, nowElapsedMs: Long): Long? =
        keys.mapNotNull { key ->
            val p = penalties[key] ?: return@mapNotNull null
            if (p.permanentlyRejected || p.blockedUntilElapsedMs <= nowElapsedMs) null else p.blockedUntilElapsedMs
        }.minOrNull()

    fun nextProbeAllowedAt(nowElapsedMs: Long, screenOffOrPowerSave: Boolean): Long {
        val pruned = probeStarts.filter { nowElapsedMs - it < PROBE_WINDOW_LONG_MS }.sorted()
        var due = nowElapsedMs

        val recent2m = pruned.filter { nowElapsedMs - it < PROBE_WINDOW_SHORT_MS }
        if (recent2m.size >= MAX_PROBES_2M) {
            due = maxOf(due, recent2m[recent2m.size - MAX_PROBES_2M] + PROBE_WINDOW_SHORT_MS)
        }
        if (pruned.size >= MAX_PROBES_30M) {
            due = maxOf(due, pruned[pruned.size - MAX_PROBES_30M] + PROBE_WINDOW_LONG_MS)
        }
        if (screenOffOrPowerSave) {
            val recent15m = pruned.filter { nowElapsedMs - it < PROBE_WINDOW_SCREEN_OFF_MS }
            if (recent15m.size >= MAX_PROBES_SCREEN_OFF_15M) {
                due = maxOf(due, recent15m[recent15m.size - MAX_PROBES_SCREEN_OFF_15M] + PROBE_WINDOW_SCREEN_OFF_MS)
            }
        }
        return due
    }

    fun nextSwitchAllowedAt(nowElapsedMs: Long): Long {
        val pruned = switchTimes.filter { nowElapsedMs - it < SWITCH_WINDOW_LONG_MS }.sorted()
        var due = nowElapsedMs

        pruned.lastOrNull()?.let { last ->
            if (nowElapsedMs - last < MIN_SWITCH_SPACING_MS) {
                due = maxOf(due, last + MIN_SWITCH_SPACING_MS)
            }
        }
        val recent2m = pruned.filter { nowElapsedMs - it < SWITCH_WINDOW_SHORT_MS }
        if (recent2m.size >= MAX_SWITCHES_2M) {
            due = maxOf(due, recent2m[recent2m.size - MAX_SWITCHES_2M] + SWITCH_WINDOW_SHORT_MS)
        }
        if (pruned.size >= MAX_SWITCHES_30M) {
            due = maxOf(due, pruned[pruned.size - MAX_SWITCHES_30M] + SWITCH_WINDOW_LONG_MS)
        }
        return due
    }

    fun remainingProbeBudget(nowElapsedMs: Long, screenOffOrPowerSave: Boolean): Int {
        if (nextSwitchAllowedAt(nowElapsedMs) > nowElapsedMs) return 0
        val pruned = probeStarts.filter { nowElapsedMs - it < PROBE_WINDOW_LONG_MS }
        val recent2m = pruned.count { nowElapsedMs - it < PROBE_WINDOW_SHORT_MS }
        var remaining = minOf(
            (MAX_PROBES_2M - recent2m).coerceAtLeast(0),
            (MAX_PROBES_30M - pruned.size).coerceAtLeast(0),
        )
        if (screenOffOrPowerSave) {
            val recent15m = pruned.count { nowElapsedMs - it < PROBE_WINDOW_SCREEN_OFF_MS }
            remaining = minOf(remaining, (MAX_PROBES_SCREEN_OFF_15M - recent15m).coerceAtLeast(0))
        }
        return (remaining - reservedLaunches.size).coerceAtLeast(0)
    }

    fun canLaunchProbe(nowElapsedMs: Long, screenOffOrPowerSave: Boolean): Boolean =
        remainingProbeBudget(nowElapsedMs, screenOffOrPowerSave) > 0

    fun canSwitch(nowElapsedMs: Long): Boolean =
        nextSwitchAllowedAt(nowElapsedMs) <= nowElapsedMs

    fun reserveProbeLaunch(requestId: Long, key: CandidateKey): SearchLedger = copy(
        reservedLaunches = reservedLaunches + (requestId to key),
    )

    fun commitProbeLaunch(requestId: Long, key: CandidateKey?, startedElapsedMs: Long): SearchLedger {
        if (requestId in committedLaunchIds) {
            return releaseProbeReservation(requestId)
        }
        val cutoffBase = maxOf(startedElapsedMs, probeStarts.maxOrNull() ?: startedElapsedMs)
        val pruned = probeStarts.filter { cutoffBase - it < PROBE_WINDOW_LONG_MS }
        return copy(
            attemptedThisPass = if (key != null) attemptedThisPass + key else attemptedThisPass,
            probeStarts = (pruned + startedElapsedMs).sorted(),
            reservedLaunches = reservedLaunches - requestId,
            committedLaunchIds = committedLaunchIds + requestId,
        )
    }

    fun releaseProbeReservation(requestId: Long): SearchLedger =
        if (requestId !in reservedLaunches) this else copy(reservedLaunches = reservedLaunches - requestId)

    fun clearProbeReservations(): SearchLedger =
        if (reservedLaunches.isEmpty()) this else copy(reservedLaunches = emptyMap())

    fun recordProbeLaunch(key: CandidateKey, nowElapsedMs: Long): SearchLedger {
        val pruned = probeStarts.filter { nowElapsedMs - it < PROBE_WINDOW_LONG_MS }
        return copy(
            attemptedThisPass = attemptedThisPass + key,
            probeStarts = (pruned + nowElapsedMs).sorted(),
        )
    }

    fun recordSwitchAdmitted(nowElapsedMs: Long): SearchLedger {
        val pruned = switchTimes.filter { nowElapsedMs - it < SWITCH_WINDOW_LONG_MS }
        return copy(
            switchTimes = pruned + nowElapsedMs,
            consecutiveEmptyWaves = 0,
            nextWaveAtElapsedMs = 0L,
            lastEmptyWaveAtElapsedMs = 0L,
            lastEmptyWaveJitterFraction = 0.0,
        )
    }

    fun recordOutcome(
        key: CandidateKey,
        outcome: AdaptiveOutcome,
        nowElapsedMs: Long,
        cancelledByWinner: Boolean = false,
    ): SearchLedger {
        return when (outcome) {
            AdaptiveOutcome.VERIFIED -> copy(
                penalties = penalties - key,
            )
            AdaptiveOutcome.STALE, AdaptiveOutcome.BUSY -> copy(
                attemptedThisPass = attemptedThisPass - key,
            )
            AdaptiveOutcome.CANCELLED -> if (cancelledByWinner) {
                copy(attemptedThisPass = attemptedThisPass - key)
            } else {
                this
            }
            AdaptiveOutcome.TRANSPORT -> {
                val prev = penalties[key]
                val failures = (prev?.transportFailures ?: 0) + 1
                val cooldownMs = when (failures) {
                    1 -> COOLDOWN_TRANSPORT_1_MS
                    2 -> COOLDOWN_TRANSPORT_2_MS
                    else -> COOLDOWN_TRANSPORT_3_MS
                }
                copy(
                    penalties = penalties + (key to KeyPenalty(
                        blockedUntilElapsedMs = nowElapsedMs + cooldownMs,
                        transportFailures = failures,
                        permanentlyRejected = false,
                        networkScoped = true,
                    )),
                )
            }
            AdaptiveOutcome.TARGET -> copy(
                penalties = penalties + (key to KeyPenalty(
                    blockedUntilElapsedMs = nowElapsedMs + COOLDOWN_TARGET_MS,
                    transportFailures = penalties[key]?.transportFailures ?: 0,
                    permanentlyRejected = false,
                    networkScoped = true,
                )),
            )
            AdaptiveOutcome.TIMEOUT -> copy(
                penalties = penalties + (key to KeyPenalty(
                    blockedUntilElapsedMs = nowElapsedMs + COOLDOWN_TIMEOUT_MS,
                    transportFailures = penalties[key]?.transportFailures ?: 0,
                    permanentlyRejected = false,
                    networkScoped = true,
                )),
            )
            AdaptiveOutcome.REJECTED -> copy(
                penalties = penalties + (key to KeyPenalty(
                    blockedUntilElapsedMs = Long.MAX_VALUE,
                    transportFailures = penalties[key]?.transportFailures ?: 0,
                    permanentlyRejected = true,
                    networkScoped = false,
                )),
            )
            AdaptiveOutcome.NEEDS_NATIVE -> {
                val updatedPenalties = penalties + (key to KeyPenalty(
                    blockedUntilElapsedMs = Long.MAX_VALUE,
                    transportFailures = penalties[key]?.transportFailures ?: 0,
                    permanentlyRejected = true,
                    networkScoped = false,
                ))
                val updatedFallbacks = if (key.strategyId == com.mirage.vpn.data.StrategyId.BASE &&
                    key.engineKind == com.mirage.vpn.data.EngineKind.XRAY_HY2
                ) {
                    nativeFallbackFingerprints + key.fingerprint
                } else {
                    nativeFallbackFingerprints
                }
                copy(
                    penalties = updatedPenalties,
                    nativeFallbackFingerprints = updatedFallbacks,
                )
            }
            AdaptiveOutcome.LOCAL, AdaptiveOutcome.CLEANUP_FAILED -> this
        }
    }

    fun recordAbandonedOrUnconfirmedKey(key: CandidateKey, nowElapsedMs: Long): SearchLedger {
        val existing = penalties[key]
        val until = maxOf(existing?.blockedUntilElapsedMs ?: 0L, nowElapsedMs + COOLDOWN_ABANDONED_MS)
        return copy(
            penalties = penalties + (key to KeyPenalty(
                blockedUntilElapsedMs = until,
                transportFailures = existing?.transportFailures ?: 0,
                permanentlyRejected = existing?.permanentlyRejected ?: false,
                networkScoped = true,
            )),
        )
    }

    fun nextWaveAllowedAt(screenOffOrPowerSave: Boolean): Long {
        if (consecutiveEmptyWaves <= 0 || lastEmptyWaveAtElapsedMs <= 0L) {
            return nextWaveAtElapsedMs
        }
        val idx = (consecutiveEmptyWaves - 1).coerceIn(0, WAVE_BACKOFF_SCHEDULE_MS.lastIndex)
        var base = WAVE_BACKOFF_SCHEDULE_MS[idx]
        if (screenOffOrPowerSave) base = maxOf(base, SCREEN_OFF_MIN_BACKOFF_MS)
        val jitterMs = (base * 0.10 * lastEmptyWaveJitterFraction.coerceIn(0.0, 1.0)).toLong()
        return lastEmptyWaveAtElapsedMs + base + jitterMs
    }

    fun clearWaveBackoff(): SearchLedger = copy(
        consecutiveEmptyWaves = 0,
        nextWaveAtElapsedMs = 0L,
        lastEmptyWaveAtElapsedMs = 0L,
        lastEmptyWaveJitterFraction = 0.0,
    )

    fun recordEmptyWave(
        nowElapsedMs: Long,
        screenOffOrPowerSave: Boolean,
        jitterFraction: Double,
    ): SearchLedger {
        val idx = consecutiveEmptyWaves.coerceIn(0, WAVE_BACKOFF_SCHEDULE_MS.lastIndex)
        var base = WAVE_BACKOFF_SCHEDULE_MS[idx]
        if (screenOffOrPowerSave) base = maxOf(base, SCREEN_OFF_MIN_BACKOFF_MS)
        val clampedJitter = jitterFraction.coerceIn(0.0, 1.0)
        val jitterMs = (base * 0.10 * clampedJitter).toLong()
        return copy(
            consecutiveEmptyWaves = (consecutiveEmptyWaves + 1).coerceAtMost(WAVE_BACKOFF_SCHEDULE_MS.size),
            nextWaveAtElapsedMs = nowElapsedMs + base + jitterMs,
            lastEmptyWaveAtElapsedMs = nowElapsedMs,
            lastEmptyWaveJitterFraction = clampedJitter,
        )
    }

    fun clearPassOnly(nextGroupIndex: Int = this.nextGroupIndex): SearchLedger = copy(
        attemptedThisPass = emptySet(),
        nextGroupIndex = nextGroupIndex,
    )

    fun onNetworkChanged(): SearchLedger = copy(
        attemptedThisPass = emptySet(),
        penalties = penalties.filterValues { !it.networkScoped },
        consecutiveEmptyWaves = 0,
        nextWaveAtElapsedMs = 0L,
        lastEmptyWaveAtElapsedMs = 0L,
        lastEmptyWaveJitterFraction = 0.0,
    )

    fun onLibraryChanged(changedFingerprints: Set<String>): SearchLedger {
        if (changedFingerprints.isEmpty()) {
            return copy(
                attemptedThisPass = emptySet(),
                penalties = penalties.filterValues { !it.permanentlyRejected },
                nativeFallbackFingerprints = emptySet(),
            )
        }
        return copy(
            attemptedThisPass = attemptedThisPass.filterNotTo(LinkedHashSet()) { it.fingerprint in changedFingerprints },
            penalties = penalties.filterKeys { it.fingerprint !in changedFingerprints },
            nativeFallbackFingerprints = nativeFallbackFingerprints - changedFingerprints,
        )
    }

    companion object {
        const val PROBE_WINDOW_SHORT_MS = 120_000L
        const val PROBE_WINDOW_LONG_MS = 1_800_000L
        const val PROBE_WINDOW_SCREEN_OFF_MS = 900_000L
        const val MAX_PROBES_2M = 6
        const val MAX_PROBES_30M = 18
        const val MAX_PROBES_SCREEN_OFF_15M = 4

        const val SWITCH_WINDOW_SHORT_MS = 120_000L
        const val SWITCH_WINDOW_LONG_MS = 1_800_000L
        const val MIN_SWITCH_SPACING_MS = 15_000L
        const val MAX_SWITCHES_2M = 2
        const val MAX_SWITCHES_30M = 4

        const val COOLDOWN_TRANSPORT_1_MS = 60_000L
        const val COOLDOWN_TRANSPORT_2_MS = 300_000L
        const val COOLDOWN_TRANSPORT_3_MS = 900_000L
        const val COOLDOWN_TARGET_MS = 60_000L
        const val COOLDOWN_TIMEOUT_MS = 30_000L
        const val COOLDOWN_ABANDONED_MS = 120_000L
        const val SCREEN_OFF_MIN_BACKOFF_MS = 60_000L
        const val EMPTY_LIBRARY_RECHECK_MS = 300_000L

        val WAVE_BACKOFF_SCHEDULE_MS = longArrayOf(
            5_000L,
            15_000L,
            30_000L,
            60_000L,
            120_000L,
            300_000L,
        )
    }
}
