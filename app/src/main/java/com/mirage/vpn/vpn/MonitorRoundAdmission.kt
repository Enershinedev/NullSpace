package com.mirage.vpn.vpn

import com.mirage.vpn.core.ProbeVerdict
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.ConnectionHealth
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

internal sealed class MonitorRoundApplyResult {
    data class Rejected(
        val reason: MonitorRoundRejection,
        val shouldResetMonitor: Boolean,
    ) : MonitorRoundApplyResult()

    data object Skipped : MonitorRoundApplyResult()

    data class Applied(
        val sample: ConnectionHealth,
        val fault: Fault?,
        val promoteSelectedProfile: Boolean,
        val failover: FailoverDecision?,
        val nextWaitMs: Long?,
        val recordVerifiedProbeStart: Boolean,
        val resetAttempted: Boolean,
        val markAttempted: Boolean,
        val resetStall: Boolean,
        val resetVerify: Boolean,
        val adaptiveFollowUpAllowed: Boolean,
    ) : MonitorRoundApplyResult()
}

/**
 * Single admission gate and production round applier for a completed main-monitor HTTPS round
 * (cards 08b, 06a, 06b).
 *
 * Ensures that:
 * - A rejected round (due to network/revision change, pending local fault, bridge change,
 *   command/session/owner change, or policy narrowing) produces ZERO side effects in any consumer.
 * - After mid-session `adaptiveRecovery = false` (OFF after BASE), fresh regular monitor rounds
 *   run with `adaptiveActive = false`, continue updating health/incidents/restoration within
 *   regular monitor settings, keep legacy failover suppressed (`startedAsAdaptive = true`),
 *   and never invoke adaptive search, promotion, or history consumers.
 */
internal object MonitorRoundAdmission {
    /**
     * Resolves whether regular periodic probes should run, strictly separating:
     * - historical session origin (`startedAsAdaptive`) — suppresses legacy failover after BASE,
     * - active adaptive search authority (`adaptiveSearchAuthorized`),
     * - regular user monitor setting (`settings.monitorEnabled`).
     */
    fun shouldRunRegularProbes(
        settings: AppSettings,
        initialAutoFailoverEnabled: Boolean,
        startedAsAdaptive: Boolean,
        adaptiveSearchAuthorized: Boolean,
    ): Boolean = settings.runsRegularProbes(
        failoverActive = if (startedAsAdaptive) false else initialAutoFailoverEnabled,
        adaptiveActive = startedAsAdaptive && adaptiveSearchAuthorized,
    )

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

    /**
     * Production main-monitor round applier invoked under `networkLock`.
     * Performs admission validation, `monitor.sample`, and atomic `commands.commit(opId)` state update.
     */
    fun applyLocked(
        context: MonitorRoundContext,
        recovery: RecoveryCoordinator,
        currentBridgeGeneration: Long,
        currentLinkEpoch: Long,
        adaptiveSession: AdaptiveSession,
        monitor: ConnectionMonitor,
        outage: Outage,
        budget: RecoveryBudget,
        commands: TunnelCommands,
        verdict: ProbeVerdict,
        revision: Long,
        regular: Boolean,
        initialAutoFailoverEnabled: Boolean,
        initialSelectedProfileId: String?,
        profileId: String,
        startedAsAdaptive: Boolean,
        stall: Boolean,
        attempted: Boolean,
        isRunning: () -> Boolean,
        currentHealth: () -> ConnectionHealth,
        onBeforeSample: () -> Unit = {},
        onAdmittedSample: (ConnectionHealth) -> Unit = {},
        onConfirmLoss: (ConnectionHealth) -> Unit = {},
        onPublishHealth: (ConnectionHealth) -> Unit = {},
        onRestored: (ConnectionHealth) -> Unit = {},
        onRoamingReport: () -> Unit = {},
    ): MonitorRoundApplyResult {
        val admissionCheck = checkLocked(
            context = context,
            recovery = recovery,
            currentBridgeGeneration = currentBridgeGeneration,
            currentLinkEpoch = currentLinkEpoch,
            adaptiveSession = adaptiveSession,
        )
        if (admissionCheck is MonitorRoundCheck.Rejected) {
            if (admissionCheck.shouldResetMonitor) {
                monitor.reset()
            }
            return MonitorRoundApplyResult.Rejected(
                reason = admissionCheck.reason,
                shouldResetMonitor = admissionCheck.shouldResetMonitor,
            )
        }
        onBeforeSample()
        val result = monitor.sample(revision, recovery.revision, context.ticket.ready, verdict)
            ?: return MonitorRoundApplyResult.Skipped

        var appliedResult: MonitorRoundApplyResult.Applied? = null
        commands.commit(context.opId) {
            if (!isRunning()) return@commit
            onAdmittedSample(result)

            var fault = RecoveryCoordinator.transportFault(
                context.ticket,
                verdict,
                stall && !initialAutoFailoverEnabled,
                result == ConnectionHealth.PATH_UNAVAILABLE,
            )
            var promoteSelectedProfile = false
            var failover: FailoverDecision? = null
            var nextWaitMs: Long? = null
            var recordVerifiedProbeStart = false
            var resetAttempted = false
            var markAttempted = false
            var resetStall = false
            var resetVerify = false

            if (fault != null) {
                if (regular) onConfirmLoss(result)
            } else {
                when (result) {
                    ConnectionHealth.CHECKING -> {
                        if (regular && monitor.checkingHealth == ConnectionHealth.PROBE_ERROR) {
                            onConfirmLoss(ConnectionHealth.PROBE_ERROR)
                        } else if (outage.failure == null && currentHealth() != result) {
                            onPublishHealth(result)
                        }
                        nextWaitMs = recovery.scheduleConfirmation(context.ticket)
                    }
                    ConnectionHealth.HEALTHY -> {
                        recordVerifiedProbeStart = true
                        promoteSelectedProfile = if (startedAsAdaptive) {
                            false
                        } else {
                            outage.canPromote(initialSelectedProfileId, profileId)
                        }
                        val health = outage.verifiedHealth()
                        if (currentHealth() != health) onPublishHealth(health)
                        if (health == ConnectionHealth.RESTORED) {
                            onRestored(health)
                        }
                        budget.verified()
                        resetAttempted = true
                        resetStall = true
                        resetVerify = true
                    }
                    ConnectionHealth.LOCAL_ERROR -> {
                        onConfirmLoss(result)
                        fault = Fault.SOCKS
                    }
                    ConnectionHealth.PROBE_ERROR, ConnectionHealth.OFFLINE -> {
                        if (regular) onConfirmLoss(result)
                        resetStall = true
                        resetVerify = true
                    }
                    ConnectionHealth.PATH_UNAVAILABLE -> {
                        resetVerify = true
                        var effectiveAttempted = attempted
                        if (!outage.canTryAlternative()) {
                            markAttempted = true
                            effectiveAttempted = true
                        }
                        if (regular) onConfirmLoss(result)
                        if (!startedAsAdaptive && initialAutoFailoverEnabled && !effectiveAttempted) {
                            failover = FailoverDecision(recovery, context.ticket, profileId, outage.tried)
                        }
                    }
                    else -> Unit
                }
                if (context.ticket.roaming && result != ConnectionHealth.CHECKING && fault == null) {
                    onRoamingReport()
                }
            }

            appliedResult = MonitorRoundApplyResult.Applied(
                sample = result,
                fault = fault,
                promoteSelectedProfile = promoteSelectedProfile,
                failover = failover,
                nextWaitMs = nextWaitMs,
                recordVerifiedProbeStart = recordVerifiedProbeStart,
                resetAttempted = resetAttempted,
                markAttempted = markAttempted,
                resetStall = resetStall,
                resetVerify = resetVerify,
                adaptiveFollowUpAllowed = context.adaptiveActive && fault == null,
            )
        }
        return appliedResult ?: MonitorRoundApplyResult.Skipped
    }
}
