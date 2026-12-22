package com.mirage.vpn.vpn

import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.vpn.adaptive.AdaptiveSession
import com.mirage.vpn.vpn.adaptive.CoordinatorIdentity

/**
 * Immutable context captured BEFORE a monitor HTTPS probe round starts.
 * Re-validated under `networkLock` before ANY consumer (monitor, quality, alerts,
 * profile promoter, strategy history, or AdaptiveRuntime) observes the result.
 */
internal data class MonitorRoundContext(
    val opId: Long,
    val ticket: RecoveryCoordinator.Ticket,
    val coordinatorIdentity: CoordinatorIdentity,
    val bridgeGeneration: Long,
    val sessionEpoch: Long,
    val ownerEpoch: Long,
    val linkEpoch: Long,
    val policyDigest: String?,
    val adaptiveActive: Boolean,
)

internal enum class MonitorRoundRejection {
    COORDINATOR_CHANGED,
    TICKET_INVALID,
    BRIDGE_CHANGED,
    OWNER_CHANGED,
    LINK_EPOCH_CHANGED,
    POLICY_CHANGED,
    PHASE_DISALLOWED,
    COMMAND_SUPERSEDED,
    NOT_RUNNING,
}

internal sealed class MonitorRoundCheck {
    data object Admitted : MonitorRoundCheck()
    data class Rejected(val reason: MonitorRoundRejection) : MonitorRoundCheck() {
        val shouldResetMonitor: Boolean
            get() = reason == MonitorRoundRejection.TICKET_INVALID ||
                reason == MonitorRoundRejection.COORDINATOR_CHANGED ||
                reason == MonitorRoundRejection.LINK_EPOCH_CHANGED ||
                reason == MonitorRoundRejection.BRIDGE_CHANGED
    }
}

/**
 * Single admission gate for a completed main-monitor HTTPS round (card 08b).
 *
 * Ensures that a rejected round (due to network/revision change, pending local fault,
 * bridge change, command/session/owner change, or policy narrowing) produces ZERO side
 * effects in any downstream consumer outside `networkLock`.
 */
internal object MonitorRoundAdmission {
    /**
     * Must be invoked under `networkLock` with no network or disk I/O.
     */
    fun checkLocked(
        context: MonitorRoundContext,
        recovery: RecoveryCoordinator,
        currentBridgeGeneration: Long,
        currentLinkEpoch: Long,
        adaptiveSession: AdaptiveSession,
    ): MonitorRoundCheck {
        if (!context.coordinatorIdentity.matches(recovery)) {
            return MonitorRoundCheck.Rejected(MonitorRoundRejection.COORDINATOR_CHANGED)
        }
        if (!recovery.valid(context.ticket)) {
            return MonitorRoundCheck.Rejected(MonitorRoundRejection.TICKET_INVALID)
        }
        if (currentBridgeGeneration != context.bridgeGeneration) {
            return MonitorRoundCheck.Rejected(MonitorRoundRejection.BRIDGE_CHANGED)
        }
        if (context.adaptiveActive) {
            if (!adaptiveSession.isOwnerCurrent(context.sessionEpoch, context.ownerEpoch)) {
                return MonitorRoundCheck.Rejected(MonitorRoundRejection.OWNER_CHANGED)
            }
            if (currentLinkEpoch != context.linkEpoch) {
                return MonitorRoundCheck.Rejected(MonitorRoundRejection.LINK_EPOCH_CHANGED)
            }
            val currentDigest = adaptiveSession.policy?.effectiveSettingsDigest
            if (currentDigest != context.policyDigest) {
                return MonitorRoundCheck.Rejected(MonitorRoundRejection.POLICY_CHANGED)
            }
            val phase = adaptiveSession.state.phase
            if (phase == AdaptivePhase.OFF ||
                phase == AdaptivePhase.BLOCKED_LOCAL ||
                phase == AdaptivePhase.REPAIR
            ) {
                return MonitorRoundCheck.Rejected(MonitorRoundRejection.PHASE_DISALLOWED)
            }
        }
        return MonitorRoundCheck.Admitted
    }
}
