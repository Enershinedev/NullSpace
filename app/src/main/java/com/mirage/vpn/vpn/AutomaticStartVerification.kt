package com.mirage.vpn.vpn

import com.mirage.vpn.core.PingRouteSnapshot
import com.mirage.vpn.core.PingRouteStability
import com.mirage.vpn.data.AppSettings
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
)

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
        if (!current.hasSameConnectionConfig(candidate.profile)) {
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
        if (!candidate.fromCurrentRun) {
            val stillValid = FailoverSelector.pickFastestReachable(
                listOf(current),
                currentBoundary.pingContext,
                fromCurrentRun = false,
            ) != null
            if (!stillValid) {
                return CandidateVerificationResult.Rejected(CandidateRejectionReason.RESULT_STALE)
            }
        } else {
            val hy2Compatible = current.protocol != ProfileProtocol.HYSTERIA2 ||
                current.pingMeasurement?.hy2ViaXray == settings.hy2ViaXray
            val reachable = current.pingStatus == PingStatus.REACHABLE &&
                current.latencyMs != null &&
                current.latencyMs >= 0L &&
                hy2Compatible
            if (!reachable) {
                return CandidateVerificationResult.Rejected(CandidateRejectionReason.RESULT_STALE)
            }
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
    ): CandidateVerificationResult {
        val target = profileId ?: settings.selectedProfileId
            ?: return CandidateVerificationResult.Rejected(CandidateRejectionReason.PROFILE_MISSING)
        val current = profiles.firstOrNull { it.id == target }
            ?: return CandidateVerificationResult.Rejected(CandidateRejectionReason.PROFILE_MISSING)
        if (current.pingStatus == PingStatus.CONFIG_ERROR) {
            return CandidateVerificationResult.Rejected(CandidateRejectionReason.CONFIG_ERROR)
        }
        if (current.connectionConfigDigest(settings.hy2ViaXray) != expectedConfigDigest) {
            return CandidateVerificationResult.Rejected(CandidateRejectionReason.CONFIG_CHANGED)
        }
        return CandidateVerificationResult.Valid(current, expectedConfigDigest)
    }
}
