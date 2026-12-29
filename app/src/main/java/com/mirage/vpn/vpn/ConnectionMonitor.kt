package com.mirage.vpn.vpn

import com.mirage.vpn.core.ProbeVerdict
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.ConnectionHealth
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.data.VpnStatusSnapshot

internal fun AppSettings.runsRegularProbes(
    failoverActive: Boolean,
    adaptiveActive: Boolean = false,
) = monitorEnabled || failoverActive || adaptiveActive

// Keep the incident for the next successful HTTPS round, even when its warning is retired.
internal fun VpnStatusSnapshot.healthWithoutRegularProbes(
    physicalNetworkPresent: Boolean,
    failure: ConnectionHealth?,
): ConnectionHealth = when {
    state != VpnConnectionState.RUNNING || socksPort == 0 -> health
    health == ConnectionHealth.LOCAL_ERROR || failure == ConnectionHealth.LOCAL_ERROR -> ConnectionHealth.LOCAL_ERROR
    !physicalNetworkPresent -> ConnectionHealth.OFFLINE
    health == ConnectionHealth.HEALTHY || health == ConnectionHealth.RESTORED -> health
    adaptiveActive && adaptivePhase == AdaptivePhase.WAIT_LINK -> ConnectionHealth.CHECKING
    else -> ConnectionHealth.UNVERIFIED
}

/** A round covers both HTTPS destinations. Never combine different links or failure causes. */
internal class ConnectionMonitor {
    // Sequence belongs to this monitor's lifetime. Resetting failure evidence (including
    // on success) must not make an older completion admissible again.
    private var lastAppliedRound = 0L

    fun claimRound(roundId: Long): Boolean {
        if (roundId <= lastAppliedRound) return false
        lastAppliedRound = roundId
        return true
    }

    private val failures = ProbeFailures()
    private var lastMode: MonitorRoundMode? = null
    private var lastLinkEpoch = 0L
    private var lastFailure: Pair<ProbeVerdict, ConnectionHealth>? = null
    var checkingHealth = ConnectionHealth.CHECKING
        private set

    fun reset() {
        failures.reset()
        lastMode = null
        lastFailure = null
        checkingHealth = ConnectionHealth.CHECKING
    }

    fun sample(
        revision: Long,
        currentRevision: Long,
        validated: Boolean,
        verdict: ProbeVerdict,
        mode: MonitorRoundMode = MonitorRoundMode.REGULAR,
        linkEpoch: Long = 0L,
    ): ConnectionHealth? {
        if (revision != currentRevision) {
            reset()
            return null
        }
        // Ordinary rounds only have the physical revision. UID epochs belong
        // to the adaptive owner and must not split an OFF confirmation pair.
        if (lastMode != mode || (mode != MonitorRoundMode.REGULAR && lastLinkEpoch != linkEpoch)) reset()
        lastMode = mode
        lastLinkEpoch = linkEpoch
        val cause = when {
            verdict == ProbeVerdict.SUCCESS -> {
                reset()
                return ConnectionHealth.HEALTHY
            }
            verdict == ProbeVerdict.LOCAL -> ConnectionHealth.LOCAL_ERROR
            verdict == ProbeVerdict.TARGET -> ConnectionHealth.PROBE_ERROR
            !validated -> ConnectionHealth.PROBE_ERROR
            else -> ConnectionHealth.PATH_UNAVAILABLE
        }
        val failure = verdict to cause
        // Alternating causes cannot justify a repair, but access is still unverified.
        val count = failures.record(revision, currentRevision, success = false, eligible = true)
        val confirmed = count >= 2 && lastFailure == failure
        checkingHealth = if (count >= 2) ConnectionHealth.PROBE_ERROR else ConnectionHealth.CHECKING
        lastFailure = failure
        return if (confirmed) cause else ConnectionHealth.CHECKING
    }
}

/** Serialized by TunnelCommands. Survives internal starts, never a manual START or STOP. */
internal class Outage {
    private var repairedStall = false
    private var repairedLocal = false

    fun claimLocalRepair(): Boolean {
        if (repairedLocal) return false
        repairedLocal = true
        return true
    }

    fun claimStallRepair(): Boolean {
        if (repairedStall) return false
        repairedStall = true
        return true
    }

    var failure: ConnectionHealth? = null
        private set
    var tried = emptySet<String>()
        private set

    fun confirm(cause: ConnectionHealth): Boolean {
        require(cause.failed)
        val pathFailure = cause == ConnectionHealth.SERVER_DOWN || cause == ConnectionHealth.PATH_UNAVAILABLE
        if (failure == cause || (failure == ConnectionHealth.EXHAUSTED && pathFailure)) {
            return false
        }
        failure = cause
        return true
    }

    fun beginRepair(fault: Fault) {
        val external = fault == Fault.ROAMING || fault == Fault.STALL
        confirm(if (external) ConnectionHealth.PATH_UNAVAILABLE else ConnectionHealth.LOCAL_ERROR)
    }

    fun verifiedHealth() = if (recovered()) ConnectionHealth.RESTORED else ConnectionHealth.HEALTHY

    fun switched(ids: Set<String>) {
        tried = ids
    }

    // The selection can already have changed in the UI when a queued backup reads settings.
    fun canPromote(selected: String?, verified: String) =
        tried.isNotEmpty() && verified !in tried && (selected == null || selected in tried)

    fun recovered(): Boolean {
        val wasDown = failure != null
        repairedStall = false
        repairedLocal = false
        failure = null
        tried = emptySet()
        return wasDown
    }

    // Two external failures do not identify a faulty server. Try at most one
    // different profile until a successful round confirms recovery.
    fun canTryAlternative() = tried.isEmpty()

    companion object {
        // Cap a single outage even for subscriptions with hundreds of profiles.
        fun next(
            profiles: List<VpnProfile>,
            active: String,
            tried: Set<String>,
            pingContext: FailoverPingContext = FailoverPingContext(),
            qualityScorer: ServerQualityScorer? = null,
        ): VpnProfile? {
            if (tried.size >= 3) return null
            return FailoverSelector.pickDistinctBackup(profiles, tried + active, pingContext, qualityScorer)
        }
    }
}
