package com.mirage.vpn.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.mirage.vpn.core.PingProbeResult
import com.mirage.vpn.data.PingStatus
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.vpn.AutomaticCandidate
import com.mirage.vpn.vpn.FailoverPingContext
import com.mirage.vpn.vpn.FailoverSelector
import com.mirage.vpn.vpn.NetworkMeasurementBoundary
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

// Confined to the main thread, including selection and dispatch of a claimed request.
internal class AutomaticConnection {
    data class Request(
        val generation: Long,
        val profileId: String,
        val expectedConfigDigest: String? = null,
    )

    @Volatile
    private var generation = 0L

    @Volatile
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

    fun isCurrentThreadSafe(id: Long, currentStopId: Long): Boolean {
        val initialStopId = stopIdAtStart ?: return false
        return id == generation && currentStopId == initialStopId
    }

    suspend fun findFastest(
        id: Long,
        profiles: List<VpnProfile>,
        context: () -> FailoverPingContext,
        test: suspend (List<VpnProfile>) -> Map<String, PingProbeResult>,
        apply: suspend (Map<String, PingProbeResult>, Map<String, VpnProfile>) -> List<VpnProfile>,
    ): VpnProfile? = findFastestCandidate(
        id = id,
        profiles = profiles,
        boundary = { NetworkMeasurementBoundary(context()) },
        test = test,
        apply = apply,
    )?.profile

    suspend fun findFastestCandidate(
        id: Long,
        profiles: List<VpnProfile>,
        boundary: () -> NetworkMeasurementBoundary,
        test: suspend (List<VpnProfile>) -> Map<String, PingProbeResult>,
        apply: suspend (Map<String, PingProbeResult>, Map<String, VpnProfile>) -> List<VpnProfile>,
    ): AutomaticCandidate? {
        val initialBoundary = boundary()
        FailoverSelector.pickFastestReachable(profiles, initialBoundary.pingContext)?.let { cached ->
            return AutomaticCandidate(cached, fromCurrentRun = false, boundary = initialBoundary)
        }
        val candidates = profiles.filter { it.pingStatus != PingStatus.CONFIG_ERROR }
        if (candidates.isEmpty()) return null
        startPing(id)
        val tested = candidates.associateBy { it.id }
        val results = test(candidates)
        currentCoroutineContext().ensureActive()
        if (!isCurrent(id)) return null
        val updated = apply(results, tested)
        currentCoroutineContext().ensureActive()
        if (!isCurrent(id)) return null
        val afterBoundary = boundary()
        if (afterBoundary.pingContext.hy2ViaXray != initialBoundary.pingContext.hy2ViaXray ||
            afterBoundary.pingContext.networkType != initialBoundary.pingContext.networkType ||
            afterBoundary.networkToken != initialBoundary.networkToken
        ) {
            return null
        }
        // Only measurements accepted by the library from this run can qualify.
        val accepted = updated.filter { profile ->
            val result = results[profile.id]
            result?.measurement != null && profile.pingMeasurement == result.measurement &&
                profile.latencyMs == result.delayMs && tested[profile.id]?.hasSameConnectionConfig(profile) == true
        }
        val chosen = FailoverSelector.pickFastestReachable(accepted, afterBoundary.pingContext, fromCurrentRun = true)
            ?: return null
        return AutomaticCandidate(chosen, fromCurrentRun = true, boundary = afterBoundary)
    }

    fun startPing(id: Long) {
        if (isCurrent(id)) isPinging = true
    }

    fun updateTestingProfiles(id: Long, started: Set<String> = emptySet(), finished: Set<String> = emptySet()) {
        if (isCurrent(id)) testingProfileIds = (testingProfileIds + started) - finished
    }

    fun publish(
        id: Long,
        profileId: String,
        expectedConfigDigest: String? = null,
        selectProfile: () -> Unit = {},
    ): Boolean {
        if (!isCurrent(id) || pending != null || claimed != null) return false
        selectProfile()
        pending = Request(id, profileId, expectedConfigDigest)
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
