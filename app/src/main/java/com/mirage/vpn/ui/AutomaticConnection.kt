package com.mirage.vpn.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.mirage.vpn.core.PingOutcomeKind
import com.mirage.vpn.core.PingProbeResult
import com.mirage.vpn.core.PingRouteObserver
import com.mirage.vpn.core.PingRouteStability
import com.mirage.vpn.core.resolvedOutcomeKind
import com.mirage.vpn.data.PingStatus
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.vpn.AutomaticCandidate
import com.mirage.vpn.vpn.AutomaticStartExpectation
import com.mirage.vpn.vpn.FailoverPingContext
import com.mirage.vpn.vpn.FailoverSelector
import com.mirage.vpn.vpn.NetworkMeasurementBoundary
import com.mirage.vpn.vpn.SelectionReason
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal sealed interface AutomaticFindResult {
    data class Selected(
        val candidate: AutomaticCandidate,
        val partialSearch: Boolean = false,
        val checkedCount: Int = 0,
        val totalCount: Int = 0,
        val decisionReason: SelectionReason? = candidate.decisionReason,
        val hasSufficientHistory: Boolean = candidate.hasSufficientHistory,
    ) : AutomaticFindResult
    data object NetworkChanged : AutomaticFindResult
    data object Offline : AutomaticFindResult
    data object NoReachable : AutomaticFindResult
    data object Cancelled : AutomaticFindResult
}

// Confined to the main thread, including selection and dispatch of a claimed request.
internal class AutomaticConnection {
    private fun VpnProfile.matchesMeasuredProfile(current: VpnProfile) =
        subscriptionId == current.subscriptionId && hasSameConnectionConfig(current)

    data class Request(
        val generation: Long,
        val profileId: String,
        val expectedConfigDigest: String? = null,
        val candidate: AutomaticCandidate? = null,
        val expectation: AutomaticStartExpectation? = null,
    )

    private data class BoundRouteTracker(
        val generation: Long,
        val observer: PingRouteObserver,
        val closer: AutoCloseable,
    )

    @Volatile
    private var generation = 0L

    @Volatile
    private var stopIdAtStart: Long? = null
    private var startedWithVpn = false

    @Volatile
    private var activeRouteTracker: BoundRouteTracker? = null

    fun attachRouteTracker(id: Long, observer: PingRouteObserver, closer: AutoCloseable): Boolean {
        if (!isCurrent(id)) {
            runCatching { closer.close() }
            return false
        }
        closeRouteTracker()
        activeRouteTracker = BoundRouteTracker(id, observer, closer)
        return true
    }

    fun currentRouteObserver(id: Long): PingRouteObserver? =
        if (isCurrent(id)) activeRouteTracker?.takeIf { it.generation == id }?.observer else null

    fun currentRouteObserverThreadSafe(id: Long, currentStopId: Long): PingRouteObserver? =
        if (isCurrentThreadSafe(id, currentStopId)) {
            activeRouteTracker?.takeIf { it.generation == id }?.observer
        } else {
            null
        }

    private fun closeRouteTracker() {
        val prev = activeRouteTracker
        activeRouteTracker = null
        if (prev != null) runCatching { prev.closer.close() }
    }

    var pending by mutableStateOf<Request?>(null)
        private set

    @Volatile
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

    fun isClaimedCurrentThreadSafe(request: Request, currentStopId: Long): Boolean =
        isCurrentThreadSafe(request.generation, currentStopId) && claimed == request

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
    ): AutomaticCandidate? = (findFastestResult(id, profiles, boundary, test, apply) as? AutomaticFindResult.Selected)?.candidate

    suspend fun findFastestResult(
        id: Long,
        profiles: List<VpnProfile>,
        boundary: () -> NetworkMeasurementBoundary,
        test: suspend (List<VpnProfile>) -> Map<String, PingProbeResult>,
        apply: suspend (Map<String, PingProbeResult>, Map<String, VpnProfile>) -> List<VpnProfile>,
    ): AutomaticFindResult {
        val initialBoundary = boundary()
        if (initialBoundary.pingContext.routeStability == PingRouteStability.ROUTE_CHANGED) {
            return AutomaticFindResult.NetworkChanged
        }
        FailoverSelector.pickFastestReachableWithReason(profiles, initialBoundary.pingContext)?.let { cached ->
            return AutomaticFindResult.Selected(
                AutomaticCandidate(
                    profile = cached.profile,
                    fromCurrentRun = false,
                    boundary = initialBoundary,
                    decisionReason = cached.reason,
                    hasSufficientHistory = cached.hasSufficientHistory,
                ),
            )
        }
        val candidates = profiles.filter { it.pingStatus != PingStatus.CONFIG_ERROR }
        if (candidates.isEmpty()) return AutomaticFindResult.NoReachable
        startPing(id)
        val tested = candidates.associateBy { it.id }
        val results = test(candidates)
        currentCoroutineContext().ensureActive()
        if (!isCurrent(id)) return AutomaticFindResult.Cancelled
        val afterTestBoundary = boundary()
        val updated = apply(results, tested)
        currentCoroutineContext().ensureActive()
        if (!isCurrent(id)) return AutomaticFindResult.Cancelled
        val afterBoundary = boundary()
        if (!initialBoundary.isSameRouteAs(afterTestBoundary) ||
            !initialBoundary.isSameRouteAs(afterBoundary) ||
            afterTestBoundary.pingContext.routeStability == PingRouteStability.ROUTE_CHANGED ||
            afterBoundary.pingContext.routeStability == PingRouteStability.ROUTE_CHANGED
        ) {
            return AutomaticFindResult.NetworkChanged
        }
        val hadRouteChangeInResults = results.values.any { it.routeStability == PingRouteStability.ROUTE_CHANGED }
        // Only measurements accepted by the library from this run on the same route can qualify.
        val accepted = updated.filter { profile ->
            val result = results[profile.id] ?: return@filter false
            if (result.routeStability == PingRouteStability.ROUTE_CHANGED) return@filter false
            val resultSnap = result.routeSnapshot
            val boundarySnap = afterBoundary.routeSnapshot
            if (resultSnap != null && boundarySnap != null && !resultSnap.isSameRouteAs(boundarySnap)) {
                return@filter false
            }
            result.measurement != null && profile.pingMeasurement == result.measurement &&
                profile.latencyMs == result.delayMs && tested[profile.id]?.matchesMeasuredProfile(profile) == true
        }
        val selectionContext = afterBoundary.pingContext.copy(
            routeStability = when {
                afterBoundary.pingContext.routeStability == PingRouteStability.ROUTE_CHANGED ->
                    PingRouteStability.ROUTE_CHANGED
                afterBoundary.pingContext.networkType != null -> PingRouteStability.STABLE_KNOWN
                else -> PingRouteStability.STABLE_UNKNOWN
            },
        )
        val chosen = FailoverSelector.pickFastestReachableWithReason(accepted, selectionContext, fromCurrentRun = true)
            ?: return if (hadRouteChangeInResults) AutomaticFindResult.NetworkChanged else AutomaticFindResult.NoReachable
        return AutomaticFindResult.Selected(
            AutomaticCandidate(
                profile = chosen.profile,
                fromCurrentRun = true,
                boundary = afterBoundary,
                decisionReason = chosen.reason,
                hasSufficientHistory = chosen.hasSufficientHistory,
            ),
        )
    }

    /**
     * Волновой поиск быстрого рабочего сервера:
     * проверяет ограниченный набор перспективных кандидатов волнами (K1=10, K2=20, остаток),
     * чтобы не ждать полного тестирования 200+ серверов при наличии доступных кандидатов.
     */
    suspend fun findFastestTieredResult(
        id: Long,
        profiles: List<VpnProfile>,
        boundary: () -> NetworkMeasurementBoundary,
        waveSizes: List<Int> = listOf(10, 20),
        qualityScorer: com.mirage.vpn.vpn.ServerQualityScorer? = null,
        test: suspend (List<VpnProfile>) -> Map<String, PingProbeResult>,
        apply: suspend (Map<String, PingProbeResult>, Map<String, VpnProfile>) -> List<VpnProfile>,
    ): AutomaticFindResult {
        val initialBoundary = boundary()
        if (initialBoundary.pingContext.routeStability == PingRouteStability.ROUTE_CHANGED) {
            return AutomaticFindResult.NetworkChanged
        }
        require(waveSizes.all { it > 0 })
        val context = initialBoundary.pingContext
        val cached = withContext(Dispatchers.Default) {
            FailoverSelector.pickFastestReachableWithReason(profiles, context, qualityScorer = qualityScorer)
        }
        if (!isCurrent(id)) return AutomaticFindResult.Cancelled
        if (cached != null) {
            return AutomaticFindResult.Selected(
                candidate = AutomaticCandidate(
                    profile = cached.profile,
                    fromCurrentRun = false,
                    boundary = initialBoundary,
                    decisionReason = cached.reason,
                    hasSufficientHistory = cached.hasSufficientHistory,
                ),
                totalCount = profiles.size,
            )
        }
        val candidates = withContext(Dispatchers.Default) {
            com.mirage.vpn.core.PingOrderPlanner.prioritize(
                profiles = profiles.filter { it.pingStatus != PingStatus.CONFIG_ERROR },
                currentNetwork = context.networkType,
                nowMs = context.nowMs,
                qualityScoreOf = { profile -> qualityScorer?.selectionScore(profile, context) },
            )
        }
        if (candidates.isEmpty()) return AutomaticFindResult.NoReachable

        startPing(id)
        var offset = 0
        var waveIndex = 0
        var totalChecked = 0
        var hadRouteChange = false

        while (offset < candidates.size) {
            currentCoroutineContext().ensureActive()
            if (!isCurrent(id)) return AutomaticFindResult.Cancelled
            val waveSize = waveSizes.getOrNull(waveIndex) ?: (candidates.size - offset)
            val end = offset + waveSize.coerceAtMost(candidates.size - offset)
            val wave = candidates.subList(offset, end)
            offset = end
            waveIndex++

            val tested = wave.associateBy { it.id }
            val results = test(wave)
            currentCoroutineContext().ensureActive()
            if (!isCurrent(id)) return AutomaticFindResult.Cancelled
            val offline = results.values.count { it.resolvedOutcomeKind() == PingOutcomeKind.NO_INTERNET }
            totalChecked += results.size - offline

            val afterTestBoundary = boundary()
            val updated = apply(results, tested)
            currentCoroutineContext().ensureActive()
            if (!isCurrent(id)) return AutomaticFindResult.Cancelled
            val afterBoundary = boundary()
            if (!initialBoundary.isSameRouteAs(afterTestBoundary) ||
                !initialBoundary.isSameRouteAs(afterBoundary) ||
                afterTestBoundary.pingContext.routeStability == PingRouteStability.ROUTE_CHANGED ||
                afterBoundary.pingContext.routeStability == PingRouteStability.ROUTE_CHANGED
            ) {
                return AutomaticFindResult.NetworkChanged
            }
            if (results.values.any { it.routeStability == PingRouteStability.ROUTE_CHANGED }) {
                hadRouteChange = true
            }
            if (offline == wave.size) return AutomaticFindResult.Offline
            val accepted = withContext(Dispatchers.Default) {
                updated.filter { profile ->
                    val result = results[profile.id] ?: return@filter false
                    if (result.routeStability == PingRouteStability.ROUTE_CHANGED) return@filter false
                    val resultSnap = result.routeSnapshot
                    val boundarySnap = afterBoundary.routeSnapshot
                    if (resultSnap != null && boundarySnap != null && !resultSnap.isSameRouteAs(boundarySnap)) {
                        return@filter false
                    }
                    result.measurement != null && profile.pingMeasurement == result.measurement &&
                        profile.latencyMs == result.delayMs && tested[profile.id]?.matchesMeasuredProfile(profile) == true
                }
            }
            val selectionContext = afterBoundary.pingContext.copy(
                routeStability = when {
                    afterBoundary.pingContext.routeStability == PingRouteStability.ROUTE_CHANGED ->
                        PingRouteStability.ROUTE_CHANGED
                    afterBoundary.pingContext.networkType != null -> PingRouteStability.STABLE_KNOWN
                    else -> PingRouteStability.STABLE_UNKNOWN
                },
            )
            val chosen = withContext(Dispatchers.Default) {
                FailoverSelector.pickFastestReachableWithReason(
                    accepted,
                    selectionContext,
                    fromCurrentRun = true,
                    qualityScorer = qualityScorer,
                )
            }
            if (!isCurrent(id)) return AutomaticFindResult.Cancelled
            if (chosen != null) {
                return AutomaticFindResult.Selected(
                    candidate = AutomaticCandidate(
                        profile = chosen.profile,
                        fromCurrentRun = true,
                        boundary = afterBoundary,
                        decisionReason = chosen.reason,
                        hasSufficientHistory = chosen.hasSufficientHistory,
                    ),
                    partialSearch = totalChecked < candidates.size,
                    checkedCount = totalChecked,
                    totalCount = candidates.size,
                )
            }
        }
        return if (hadRouteChange) AutomaticFindResult.NetworkChanged else AutomaticFindResult.NoReachable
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
        candidate: AutomaticCandidate? = null,
        expectation: AutomaticStartExpectation? = null,
        selectProfile: () -> Unit = {},
    ): Boolean {
        if (!isCurrent(id) || pending != null || claimed != null) return false
        selectProfile()
        pending = Request(id, profileId, expectedConfigDigest, candidate, expectation)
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
        closeRouteTracker()
        return wasActive
    }

    private fun clearProgress() {
        isPinging = false
        testingProfileIds = emptySet()
    }
}
