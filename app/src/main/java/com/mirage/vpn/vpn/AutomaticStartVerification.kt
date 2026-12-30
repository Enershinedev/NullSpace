package com.mirage.vpn.vpn

import com.mirage.vpn.core.PingRouteSnapshot
import com.mirage.vpn.core.PingRouteStability
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.PingMethod
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.PingStatus
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.VpnProfile

/**
 * Единая проверяемая граница контекста сети для автовыбора и различения стабильной/сменившейся сети.
 */
internal data class NetworkMeasurementBoundary(
    val pingContext: FailoverPingContext,
    val networkToken: String? = null,
    val routeSnapshot: PingRouteSnapshot? = null,
) {
    fun isSameRouteAs(other: NetworkMeasurementBoundary): Boolean {
        if (pingContext.hy2ViaXray != other.pingContext.hy2ViaXray) return false
        if (pingContext.networkType != other.pingContext.networkType) return false
        if (networkToken != other.networkToken) return false
        if (routeSnapshot != null || other.routeSnapshot != null) {
            if (routeSnapshot == null || other.routeSnapshot == null) return false
            if (!routeSnapshot.isSameRouteAs(other.routeSnapshot)) return false
        }
        return true
    }

    companion object {
        fun fromSnapshot(
            snapshot: PingRouteSnapshot,
            hy2ViaXray: Boolean?,
            nowMs: Long = System.currentTimeMillis(),
            routeStability: PingRouteStability? = if (snapshot.type != null && snapshot.validated) {
                PingRouteStability.STABLE_KNOWN
            } else {
                PingRouteStability.STABLE_UNKNOWN
            },
        ): NetworkMeasurementBoundary = NetworkMeasurementBoundary(
            pingContext = FailoverPingContext(
                networkType = snapshot.type,
                hy2ViaXray = hy2ViaXray,
                nowMs = nowMs,
                routeStability = routeStability,
            ),
            networkToken = snapshot.ephemeralToken,
            routeSnapshot = snapshot,
        )
    }
}

internal data class AutomaticCandidate(
    val profile: VpnProfile,
    val fromCurrentRun: Boolean,
    val boundary: NetworkMeasurementBoundary,
    val decisionReason: SelectionReason? = null,
    val hasSufficientHistory: Boolean = false,
)

/**
 * Неизменяемые ожидания автовыбора (включая поколение и ревизию/хендл сети),
 * передаваемые через IPC в `:vpn` для проверки актуальности перед запуском.
 */
internal data class AutomaticStartExpectation(
    val expectedConfigDigest: String,
    val expectedNetworkType: PingNetworkType? = null,
    val fromCurrentRun: Boolean = false,
    val expectedMeasuredAtMs: Long? = null,
    val expectedMethod: PingMethod? = null,
    val hasNetworkExpectation: Boolean = false,
    val selectionGeneration: Long = 0L,
    val expectedNetworkRevision: Long? = null,
    val expectedNetworkHandle: Long? = null,
    val expectedSubscriptionId: String? = null,
) {
    companion object {
        fun fromCandidate(
            candidate: AutomaticCandidate,
            configDigest: String,
            selectionGeneration: Long = 0L,
        ): AutomaticStartExpectation =
            AutomaticStartExpectation(
                expectedConfigDigest = configDigest,
                expectedSubscriptionId = candidate.profile.subscriptionId,
                expectedNetworkType = candidate.boundary.pingContext.networkType,
                fromCurrentRun = candidate.fromCurrentRun,
                expectedMeasuredAtMs = candidate.profile.pingMeasurement?.measuredAtMs,
                expectedMethod = candidate.profile.pingMeasurement?.method,
                hasNetworkExpectation = true,
                selectionGeneration = selectionGeneration,
                expectedNetworkRevision = candidate.boundary.routeSnapshot?.revision,
                expectedNetworkHandle = candidate.boundary.routeSnapshot?.networkHandle,
            )
    }
}

internal enum class CandidateRejectionReason {
    PROFILE_MISSING,
    CONFIG_CHANGED,
    CONFIG_ERROR,
    HY2_MODE_CHANGED,
    NETWORK_CHANGED,
    RESULT_STALE,
}

internal sealed interface CandidateVerificationResult {
    data class Valid(val profile: VpnProfile, val configDigest: String) : CandidateVerificationResult
    data class Rejected(val reason: CandidateRejectionReason) : CandidateVerificationResult
}

internal sealed interface AutomaticSelectOutcome {
    data class Committed(
        val settings: AppSettings,
        val profile: VpnProfile,
        val configDigest: String,
    ) : AutomaticSelectOutcome

    data object Cancelled : AutomaticSelectOutcome
    data class Rejected(val reason: CandidateRejectionReason) : AutomaticSelectOutcome
    data class Failed(val error: Throwable) : AutomaticSelectOutcome
}

internal object AutomaticStartVerification {

    fun verifyForSelection(
        profiles: List<VpnProfile>,
        settings: AppSettings,
        candidate: AutomaticCandidate,
        currentBoundary: NetworkMeasurementBoundary,
    ): CandidateVerificationResult {
        val current = profiles.firstOrNull { it.id == candidate.profile.id }
            ?: return CandidateVerificationResult.Rejected(CandidateRejectionReason.PROFILE_MISSING)
        if (current.pingStatus == PingStatus.CONFIG_ERROR) {
            return CandidateVerificationResult.Rejected(CandidateRejectionReason.CONFIG_ERROR)
        }
        val selected = settings.selectedProfileId?.let { id -> profiles.firstOrNull { it.id == id } }
        val groupMismatch = when (settings.selectionMode) {
            com.mirage.vpn.data.ServerSelectionMode.AUTO ->
                settings.autoSelectGroupId != null && current.subscriptionId != settings.autoSelectGroupId
            com.mirage.vpn.data.ServerSelectionMode.MANUAL ->
                selected != null && selected.subscriptionId != current.subscriptionId
        }
        if (current.subscriptionId != candidate.profile.subscriptionId ||
            groupMismatch ||
            !current.hasSameConnectionConfig(candidate.profile)
        ) {
            return CandidateVerificationResult.Rejected(CandidateRejectionReason.CONFIG_CHANGED)
        }
        if (settings.hy2ViaXray != candidate.boundary.pingContext.hy2ViaXray) {
            return CandidateVerificationResult.Rejected(CandidateRejectionReason.HY2_MODE_CHANGED)
        }
        if (!currentBoundary.isSameRouteAs(candidate.boundary) ||
            currentBoundary.pingContext.routeStability == PingRouteStability.ROUTE_CHANGED ||
            candidate.boundary.pingContext.routeStability == PingRouteStability.ROUTE_CHANGED
        ) {
            return CandidateVerificationResult.Rejected(CandidateRejectionReason.NETWORK_CHANGED)
        }
        val expectedMeasuredAt = candidate.profile.pingMeasurement?.measuredAtMs
        val currentMeasuredAt = current.pingMeasurement?.measuredAtMs
        if (expectedMeasuredAt != null && expectedMeasuredAt > 0L &&
            (currentMeasuredAt == null || currentMeasuredAt < expectedMeasuredAt)
        ) {
            return CandidateVerificationResult.Rejected(CandidateRejectionReason.RESULT_STALE)
        }
        val stillValid = FailoverSelector.pickFastestReachable(
            listOf(current),
            currentBoundary.pingContext,
            fromCurrentRun = candidate.fromCurrentRun,
        ) != null
        if (!stillValid) {
            return CandidateVerificationResult.Rejected(CandidateRejectionReason.RESULT_STALE)
        }
        return CandidateVerificationResult.Valid(
            profile = current,
            configDigest = current.connectionConfigDigest(settings.hy2ViaXray),
        )
    }

    fun verifyForServiceStart(
        profiles: List<VpnProfile>,
        settings: AppSettings,
        profileId: String?,
        expectedConfigDigest: String,
        expectation: AutomaticStartExpectation? = null,
        currentNetworkType: PingNetworkType? = null,
        checkCurrentNetwork: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
        currentNetworkHandle: Long? = null,
    ): CandidateVerificationResult {
        if (expectedConfigDigest.isBlank()) {
            return CandidateVerificationResult.Rejected(CandidateRejectionReason.CONFIG_CHANGED)
        }
        val target = profileId ?: settings.selectedProfileId
            ?: return CandidateVerificationResult.Rejected(CandidateRejectionReason.PROFILE_MISSING)
        val current = profiles.firstOrNull { it.id == target }
            ?: return CandidateVerificationResult.Rejected(CandidateRejectionReason.PROFILE_MISSING)
        if (profileId != null && settings.selectedProfileId != null && settings.selectedProfileId != current.id) {
            return CandidateVerificationResult.Rejected(CandidateRejectionReason.CONFIG_CHANGED)
        }
        if (current.pingStatus == PingStatus.CONFIG_ERROR) {
            return CandidateVerificationResult.Rejected(CandidateRejectionReason.CONFIG_ERROR)
        }
        if (expectation?.expectedSubscriptionId != null && current.subscriptionId != expectation.expectedSubscriptionId) {
            return CandidateVerificationResult.Rejected(CandidateRejectionReason.CONFIG_CHANGED)
        }
        if (current.connectionConfigDigest(settings.hy2ViaXray) != expectedConfigDigest) {
            return CandidateVerificationResult.Rejected(CandidateRejectionReason.CONFIG_CHANGED)
        }
        if (current.pingStatus != PingStatus.REACHABLE || current.latencyMs == null || current.latencyMs < 0L) {
            return CandidateVerificationResult.Rejected(CandidateRejectionReason.RESULT_STALE)
        }
        val measurement = current.pingMeasurement
        if (current.protocol == ProfileProtocol.HYSTERIA2 && measurement?.hy2ViaXray != settings.hy2ViaXray) {
            return CandidateVerificationResult.Rejected(CandidateRejectionReason.HY2_MODE_CHANGED)
        }
        if (measurement == null) {
            return CandidateVerificationResult.Rejected(CandidateRejectionReason.RESULT_STALE)
        }
        if (measurement.measuredAtMs <= 0L ||
            measurement.measuredAtMs > nowMs ||
            nowMs - measurement.measuredAtMs >= FailoverSelector.PING_FRESH_MS
        ) {
            return CandidateVerificationResult.Rejected(CandidateRejectionReason.RESULT_STALE)
        }
        val minMeasuredAt = expectation?.expectedMeasuredAtMs
        if (minMeasuredAt != null && minMeasuredAt > 0L && measurement.measuredAtMs < minMeasuredAt) {
            return CandidateVerificationResult.Rejected(CandidateRejectionReason.RESULT_STALE)
        }
        if (expectation != null && expectation.hasNetworkExpectation) {
            val expectedNet = expectation.expectedNetworkType
            if (expectedNet != null) {
                if (measurement.networkType != expectedNet) {
                    return CandidateVerificationResult.Rejected(CandidateRejectionReason.NETWORK_CHANGED)
                }
                if (checkCurrentNetwork && currentNetworkType != expectedNet) {
                    return CandidateVerificationResult.Rejected(CandidateRejectionReason.NETWORK_CHANGED)
                }
            } else {
                if (!expectation.fromCurrentRun) {
                    return CandidateVerificationResult.Rejected(CandidateRejectionReason.NETWORK_CHANGED)
                }
                if (measurement.networkType != null) {
                    return CandidateVerificationResult.Rejected(CandidateRejectionReason.NETWORK_CHANGED)
                }
                if (checkCurrentNetwork && currentNetworkType != null) {
                    return CandidateVerificationResult.Rejected(CandidateRejectionReason.NETWORK_CHANGED)
                }
            }
            val expectedHandle = expectation.expectedNetworkHandle
            if (checkCurrentNetwork && expectedHandle != null && currentNetworkHandle != expectedHandle) {
                return CandidateVerificationResult.Rejected(CandidateRejectionReason.NETWORK_CHANGED)
            }
        }
        return CandidateVerificationResult.Valid(current, expectedConfigDigest)
    }
}
