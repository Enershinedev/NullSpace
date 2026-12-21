package com.mirage.vpn.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.mirage.vpn.data.VpnConnectionState

// Confined to the main thread, including selection and dispatch of a claimed request.
internal class AutomaticConnection {
    data class Request(val generation: Long, val profileId: String)

    private var generation = 0L
    private var stopIdAtStart: Long? = null
    private var startedWithVpn = false

    var pending by mutableStateOf<Request?>(null)
        private set
    var claimed: Request? = null
        private set
    var isPinging by mutableStateOf(false)
        private set
    var testingProfileIds by mutableStateOf<Set<String>>(emptySet())
        private set

    fun begin(state: VpnConnectionState, stopId: Long): Long {
        cancel()
        stopIdAtStart = stopId
        startedWithVpn = state == VpnConnectionState.RUNNING || state == VpnConnectionState.STARTING
        return generation
    }

    fun cancelIfStopped(state: VpnConnectionState, stopId: Long): Boolean {
        val initialStopId = stopIdAtStart ?: return false
        val vpnStopped = startedWithVpn &&
            (state == VpnConnectionState.STOPPING || state == VpnConnectionState.STOPPED)
        return (stopId != initialStopId || vpnStopped) && cancel()
    }

    fun isCurrent(id: Long): Boolean = stopIdAtStart != null && id == generation

    fun startPing(id: Long) {
        if (isCurrent(id)) isPinging = true
    }

    fun updateTestingProfiles(id: Long, started: Set<String> = emptySet(), finished: Set<String> = emptySet()) {
        if (isCurrent(id)) testingProfileIds = (testingProfileIds + started) - finished
    }

    fun publish(id: Long, profileId: String, selectProfile: () -> Unit): Boolean {
        if (!isCurrent(id) || pending != null || claimed != null) return false
        selectProfile()
        pending = Request(id, profileId)
        return true
    }

    fun finishSelection(id: Long) {
        if (!isCurrent(id)) return
        clearProgress()
        if (pending == null && claimed == null) cancel()
    }

    fun claim(request: Request): Boolean {
        if (pending != request) return false
        claimed = request
        pending = null
        return true
    }

    fun finishStart(request: Request): Boolean {
        if (claimed != request) return false
        cancel()
        return true
    }

    fun cancel(): Boolean {
        val wasActive = stopIdAtStart != null
        generation++
        stopIdAtStart = null
        pending = null
        claimed = null
        clearProgress()
        return wasActive
    }

    private fun clearProgress() {
        isPinging = false
        testingProfileIds = emptySet()
    }
}
