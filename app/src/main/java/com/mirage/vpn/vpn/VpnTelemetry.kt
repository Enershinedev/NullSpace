package com.mirage.vpn.vpn

import com.mirage.vpn.data.VpnStatusSnapshot

internal class VpnStatePersistence {
    private var persisted: VpnStatusSnapshot? = null

    fun saveIfChanged(snapshot: VpnStatusSnapshot, save: (VpnStatusSnapshot) -> Unit) {
        val state = snapshot.copy(updatedAtMs = 0)
        if (state == persisted) return
        save(snapshot)
        persisted = state
    }
}

/** Renewable subscription. Expiry also handles a UI process that dies without a pause event. */
internal class TrafficObservation {
    private var requestNs = 0L
    private var activeSinceNs: Long? = null

    @Synchronized
    fun update(atNs: Long, active: Boolean, nowNs: Long) {
        if (atNs <= requestNs || atNs > nowNs) return
        activeSinceNs = if (active && nowNs - atNs < LEASE_NS) tokenAt(nowNs) ?: atNs else null
        requestNs = atNs
    }

    @Synchronized
    fun tokenAt(nowNs: Long): Long? =
        activeSinceNs?.takeIf { nowNs - requestNs in 0L until LEASE_NS }

    private companion object {
        const val LEASE_NS = 20_000_000_000L
    }
}

internal class TrafficNotificationUpdates {
    private var checkedAtMs: Long? = null
    private var lastText: String? = null
    private var lastIdle = false

    fun next(nowMs: Long, observing: Boolean, dozing: Boolean, idle: Boolean, text: () -> String): String? {
        val intervalMs = when {
            dozing -> 30_000L
            observing -> 3_000L
            else -> 15_000L
        }
        val lastCheck = checkedAtMs
        val becameIdleInForeground = observing && !dozing && idle && !lastIdle
        if (lastCheck != null && nowMs - lastCheck < intervalMs && !becameIdleInForeground) return null
        checkedAtMs = nowMs
        lastIdle = idle
        val next = text()
        if (lastText == next) return null
        lastText = next
        return next
    }
}
