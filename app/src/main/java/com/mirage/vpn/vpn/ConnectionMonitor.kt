package com.mirage.vpn.vpn

import com.mirage.vpn.data.ConnectionHealth
import com.mirage.vpn.data.VpnProfile

/** A round covers both HTTPS destinations. Never combine different links or failure causes. */
internal class ConnectionMonitor {
    private val failures = ProbeFailures()
    private var lastValidated: Boolean? = null

    fun reset() {
        failures.reset()
        lastValidated = null
    }

    fun sample(
        revision: Long,
        currentRevision: Long,
        validated: Boolean,
        success: Boolean,
    ): ConnectionHealth? {
        if (revision != currentRevision) {
            reset()
            return null
        }
        if (lastValidated != validated) failures.reset()
        lastValidated = validated
        val count = failures.record(revision, currentRevision, success, eligible = true)
        return when {
            success -> ConnectionHealth.HEALTHY
            count < 2 -> ConnectionHealth.CHECKING
            !validated -> ConnectionHealth.OFFLINE
            else -> ConnectionHealth.SERVER_DOWN
        }
    }
}

/** Serialized by TunnelCommands. Survives internal starts, never a manual START or STOP. */
internal class Outage {
    private var repairedStall = false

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
        if (failure == cause || (failure == ConnectionHealth.EXHAUSTED && cause == ConnectionHealth.SERVER_DOWN)) {
            return false
        }
        failure = cause
        return true
    }

    fun switched(ids: Set<String>) {
        tried = ids
    }

    fun recovered(): Boolean {
        val wasDown = failure != null
        repairedStall = false
        failure = null
        tried = emptySet()
        return wasDown
    }

    companion object {
        // Cap a single outage even for subscriptions with hundreds of profiles.
        fun next(profiles: List<VpnProfile>, active: String, tried: Set<String>): VpnProfile? =
            if (tried.size >= 3) null
            else FailoverSelector.pickNextFailoverCandidate(profiles, tried + active)
    }
}
