package com.mirage.vpn.vpn

import com.mirage.vpn.core.ActiveProbe
import com.mirage.vpn.core.ProbeAttemptOutcome
import com.mirage.vpn.core.ProbeDestination
import com.mirage.vpn.core.ProbeRoundResult
import com.mirage.vpn.core.ProbeStage
import com.mirage.vpn.core.ProbeVerdict
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AdaptiveReason
import com.mirage.vpn.vpn.adaptive.AdaptiveState
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.CandidateKey
import com.mirage.vpn.data.ConnectionHealth
import com.mirage.vpn.data.SocksCredentials
import com.mirage.vpn.vpn.adaptive.AdaptiveRuntime
import com.mirage.vpn.vpn.adaptive.AdaptiveSession
import com.mirage.vpn.vpn.adaptive.CoordinatorIdentity
import com.mirage.vpn.vpn.adaptive.RoundEvidence
import com.mirage.vpn.vpn.adaptive.StableConfirmationTracker
import com.mirage.vpn.vpn.adaptive.StablePathToken
import kotlinx.coroutines.CancellationException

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
    val healthOnly: Boolean = false,
    val roundId: Long? = null,
)

internal enum class MonitorRoundRejection {
    COORDINATOR_CHANGED,
    TICKET_INVALID,
    BRIDGE_CHANGED,
    BRIDGE_LOST,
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
                reason == MonitorRoundRejection.BRIDGE_CHANGED ||
                reason == MonitorRoundRejection.BRIDGE_LOST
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

internal enum class MonitorRoundMode { REGULAR, HEALTH_ONLY, ADAPTIVE, WAIT }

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
    fun planRound(
        settings: AppSettings,
        authorized: Boolean,
        state: AdaptiveState,
        ticket: RecoveryCoordinator.Ticket,
        socksPort: Int,
    ): MonitorRoundMode = when {
        !authorized -> MonitorRoundMode.REGULAR
        isAdaptivePhaseAllowedForMainRound(state.phase) -> MonitorRoundMode.ADAPTIVE
        settings.monitorEnabled && ticket.present && socksPort > 0 && canCheckExistingTunnel(state) ->
            MonitorRoundMode.HEALTH_ONLY
        else -> MonitorRoundMode.WAIT
    }

    // The excluded UID route gates candidate trials, not HTTPS over the running local SOCKS.
    fun canCheckExistingTunnel(state: AdaptiveState): Boolean =
        state.phase == AdaptivePhase.WAIT_LINK && !state.dozing && !state.held &&
            !state.trafficHeld && !state.awaitingVerification &&
            (state.reason == AdaptiveReason.ROUTE_UNKNOWN || state.reason == AdaptiveReason.NO_LINK)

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
     * Phases in which a main-monitor HTTPS round is allowed to advance adaptive state,
     * confirmation tracking, strategy history, or profile promotion.
     * Excludes `OFF`, `WAIT_LINK`, `REPAIR`, `BLOCKED_LOCAL`, `HELD`, `SWITCH`, and `SEARCH`.
     */
    fun isAdaptivePhaseAllowedForMainRound(phase: AdaptivePhase): Boolean =
        phase == AdaptivePhase.WATCH ||
            phase == AdaptivePhase.CONFIRM ||
            phase == AdaptivePhase.VERIFY ||
            phase == AdaptivePhase.BACKOFF

    /**
     * Must be invoked under `networkLock` with no network or disk I/O.
     */
    fun checkLocked(
        context: MonitorRoundContext,
        recovery: RecoveryCoordinator,
        currentBridgeGeneration: Long,
        currentLinkEpoch: Long,
        adaptiveSession: AdaptiveSession,
        bridgeAlive: Boolean = true,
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
        if (!bridgeAlive) {
            return MonitorRoundCheck.Rejected(MonitorRoundRejection.BRIDGE_LOST)
        }
        if (context.adaptiveActive || context.healthOnly) {
            if (!adaptiveSession.isOwnerCurrent(context.sessionEpoch, context.ownerEpoch)) {
                return MonitorRoundCheck.Rejected(MonitorRoundRejection.OWNER_CHANGED)
            }
            if (currentLinkEpoch != context.linkEpoch) {
                return MonitorRoundCheck.Rejected(MonitorRoundRejection.LINK_EPOCH_CHANGED)
            }
            val currentPolicy = adaptiveSession.policy
            if (currentPolicy == null ||
                !currentPolicy.adaptiveRecovery ||
                currentPolicy.effectiveSettingsDigest != context.policyDigest
            ) {
                return MonitorRoundCheck.Rejected(MonitorRoundRejection.POLICY_CHANGED)
            }
            val allowed = if (context.healthOnly) {
                !context.adaptiveActive && context.ticket.present && canCheckExistingTunnel(adaptiveSession.state)
            } else {
                isAdaptivePhaseAllowedForMainRound(adaptiveSession.state.phase)
            }
            if (!allowed) {
                return MonitorRoundCheck.Rejected(MonitorRoundRejection.PHASE_DISALLOWED)
            }
        }
        return MonitorRoundCheck.Admitted
    }

    /**
     * Production main-monitor round applier invoked under `networkLock`.
     * Performs admission validation, re-validates context inside atomic `commands.commit(opId)`
     * before `monitor.sample` and state publication, and prevents false `HEALTHY`/`RESTORED`
     * when the bridge or round context changed before commit.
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
        bridgeAlive: Boolean = true,
        currentBridgeGenerationProvider: () -> Long = { currentBridgeGeneration },
        currentLinkEpochProvider: () -> Long = { currentLinkEpoch },
        roundFinishedMs: Long? = null,
        onBeforeSample: () -> Unit = {},
        onAdmittedSample: (ConnectionHealth) -> Unit = {},
        onConfirmLoss: (ConnectionHealth) -> Unit = {},
        onPublishHealth: (ConnectionHealth) -> Unit = {},
        onRestored: (ConnectionHealth) -> Unit = {},
        onRoamingReport: () -> Unit = {},
        observability: VpnObservabilitySink = NoOpVpnObservabilitySink,
    ): MonitorRoundApplyResult {
        val admissionCheck = checkLocked(
            context = context,
            recovery = recovery,
            currentBridgeGeneration = currentBridgeGenerationProvider(),
            currentLinkEpoch = currentLinkEpochProvider(),
            adaptiveSession = adaptiveSession,
            bridgeAlive = bridgeAlive,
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

        var commitRejected: MonitorRoundApplyResult.Rejected? = null
        var appliedResult: MonitorRoundApplyResult.Applied? = null
        commands.commit(context.opId) {
            if (!isRunning()) return@commit
            val commitCheck = checkLocked(
                context = context,
                recovery = recovery,
                currentBridgeGeneration = currentBridgeGenerationProvider(),
                currentLinkEpoch = currentLinkEpochProvider(),
                adaptiveSession = adaptiveSession,
                bridgeAlive = bridgeAlive,
            )
            if (commitCheck is MonitorRoundCheck.Rejected) {
                if (commitCheck.shouldResetMonitor) {
                    monitor.reset()
                }
                commitRejected = MonitorRoundApplyResult.Rejected(
                    reason = commitCheck.reason,
                    shouldResetMonitor = commitCheck.shouldResetMonitor,
                )
                return@commit
            }
            if (context.roundId != null && !monitor.claimRound(context.roundId)) return@commit
            onBeforeSample()
            val mode = when {
                context.healthOnly -> MonitorRoundMode.HEALTH_ONLY
                context.adaptiveActive -> MonitorRoundMode.ADAPTIVE
                else -> MonitorRoundMode.REGULAR
            }
            val result = monitor.sample(
                revision, recovery.revision, context.ticket.ready, verdict, mode, context.linkEpoch,
            ) ?: return@commit
            onAdmittedSample(result)

            var fault = if (context.healthOnly) null else RecoveryCoordinator.transportFault(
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
                        nextWaitMs = recovery.scheduleConfirmation(context.ticket, roundFinishedMs)
                    }
                    ConnectionHealth.HEALTHY -> {
                        recordVerifiedProbeStart = true
                        promoteSelectedProfile = if (startedAsAdaptive || context.healthOnly) {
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
                        if (!context.healthOnly && !startedAsAdaptive && initialAutoFailoverEnabled && !effectiveAttempted) {
                            failover = FailoverDecision(recovery, context.ticket, profileId, outage.tried)
                        }
                    }
                    else -> Unit
                }
                if (context.ticket.roaming && result != ConnectionHealth.CHECKING && fault == null) {
                    onRoamingReport()
                }
            }

            if (observability !== NoOpVpnObservabilitySink) {
                val roundTag = context.roundId ?: "na"
                val atElapsedMs = roundFinishedMs ?: 0L
                observability.recordEvent(
                    VpnObservabilityEvent(
                        kind = VpnEventKind.OBSERVATION,
                        reason = "${mode.name}:${verdict.name}:${result.name}",
                        operationId = context.opId,
                        revision = revision,
                        roundId = context.roundId,
                        dedupKey = "obs:${context.opId}:$revision:$roundTag:${verdict.name}",
                        atElapsedMs = atElapsedMs,
                    ),
                )
                if (fault != null || result == ConnectionHealth.PATH_UNAVAILABLE || result == ConnectionHealth.LOCAL_ERROR) {
                    val failureReason = fault?.name ?: result.name
                    observability.recordEvent(
                        VpnObservabilityEvent(
                            kind = VpnEventKind.FAILURE_CONFIRMED,
                            reason = failureReason,
                            operationId = context.opId,
                            revision = revision,
                            roundId = context.roundId,
                            dedupKey = "fail:${context.opId}:$revision:$roundTag:$failureReason",
                            atElapsedMs = atElapsedMs,
                        ),
                    )
                }
                if (fault == null && result == ConnectionHealth.HEALTHY) {
                    observability.recordEvent(
                        VpnObservabilityEvent(
                            kind = VpnEventKind.MAIN_PATH_VERIFIED,
                            reason = "HEALTHY",
                            operationId = context.opId,
                            revision = revision,
                            roundId = context.roundId,
                            dedupKey = "verified:${context.opId}:$revision:$roundTag",
                            atElapsedMs = atElapsedMs,
                        ),
                    )
                }
                if (failover != null) {
                    observability.recordEvent(
                        VpnObservabilityEvent(
                            kind = VpnEventKind.PROFILE_SWITCH,
                            reason = "LEGACY_FAILOVER",
                            operationId = context.opId,
                            revision = revision,
                            roundId = context.roundId,
                            dedupKey = "switch:${context.opId}:$revision:$roundTag",
                            atElapsedMs = atElapsedMs,
                        ),
                    )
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
                adaptiveFollowUpAllowed = context.adaptiveActive && fault == null && !commands.hasPendingStart(),
            )
        }
        commitRejected?.let { return it }
        return appliedResult ?: MonitorRoundApplyResult.Skipped
    }

    /**
     * Unified production adaptive follow-up after a main-monitor round has been admitted (K03).
     *
     * Re-checks [isRoundCurrent] (which verifies `commands.isCurrent(opId)` and [checkLocked]
     * under `networkLock` without holding `networkLock` during disk I/O) immediately before every
     * irreversible side effect:
     * - before mutating [stableTracker] on success or failure,
     * - inside `isAuthorized` passed to strategy history writer and profile promoter,
     * - before `recordOwnPromotion`,
     * - immediately before [adaptiveRuntime.onMainRoundCompleted] and `drainEvents`.
     *
     * Returns the updated wait deadline from [adaptiveRuntime.nextWaitMs], or `null` if rejected.
     */
    fun applyAdaptiveFollowUp(
        context: MonitorRoundContext,
        evidence: RoundEvidence,
        activeKey: CandidateKey,
        profileId: String,
        nowRoundMs: Long,
        fallbackWaitMs: Long,
        adaptiveSession: AdaptiveSession,
        adaptiveRuntime: AdaptiveRuntime,
        stableTracker: StableConfirmationTracker,
        isRoundCurrent: () -> Boolean,
        readLiveSettings: () -> AppSettings?,
        onRecordHistorySuccess: (liveSettings: AppSettings, expectedGen: Long, isAuthorized: () -> Boolean) -> Unit,
        onPromoteProfile: (liveSettings: AppSettings, expectedGen: Long, isAuthorized: () -> Boolean) -> Boolean,
        onPromotionRecorded: (promotedFingerprint: String) -> Unit = {},
    ): Long? {
        if (!context.adaptiveActive || !isRoundCurrent()) {
            return null
        }
        val currentPolicy = adaptiveSession.policy ?: return null
        if (!currentPolicy.adaptiveRecovery || currentPolicy.effectiveSettingsDigest != context.policyDigest) {
            return null
        }
        // Always read live settings from disk (outside networkLock) BEFORE any side effects
        // on both SUCCESS and failure rounds, failing closed on unreadable settings or policy narrowing.
        val liveSettings = readLiveSettings() ?: return null
        val liveNarrowed = currentPolicy.narrowWith(liveSettings)
        if (!liveNarrowed.adaptiveRecovery ||
            liveNarrowed.resetGeneration != currentPolicy.resetGeneration ||
            liveNarrowed.effectiveSettingsDigest != context.policyDigest
        ) {
            adaptiveRuntime.applyLivePolicyNarrowing(liveSettings, nowRoundMs)
            return null
        }
        if (liveNarrowed.adaptiveRemember != currentPolicy.adaptiveRemember) {
            adaptiveSession.narrowPolicy(liveSettings)
        }
        // Re-verify AFTER disk read and BEFORE mutating stableTracker or AdaptiveRuntime (K03/A-12 barrier).
        if (!isRoundCurrent()) {
            return null
        }
        val effectiveLiveSettings = liveNarrowed.toEffectiveSettings(liveSettings)
        if (evidence.verdict == ProbeVerdict.SUCCESS) {
            val stableToken = StablePathToken(
                sessionEpoch = context.sessionEpoch,
                opId = context.opId,
                linkEpoch = context.linkEpoch,
                candidateKey = activeKey,
                ownerEpoch = context.ownerEpoch,
                resetGeneration = currentPolicy.resetGeneration,
                policyDigest = currentPolicy.effectiveSettingsDigest,
                revision = context.ticket.revision,
                bridgeGeneration = context.bridgeGeneration,
            )
            if (stableTracker.onSuccess(stableToken, nowRoundMs)) {
                val expectedGen = currentPolicy.resetGeneration
                val sessionAuthorized = currentPolicy.adaptiveRecovery &&
                    effectiveLiveSettings.adaptiveRecovery &&
                    effectiveLiveSettings.adaptiveResetGeneration == expectedGen &&
                    adaptiveSession.isOwnerCurrent(context.sessionEpoch, context.ownerEpoch) &&
                    isRoundCurrent()

                if (sessionAuthorized && effectiveLiveSettings.adaptiveRemember) {
                    val historyAuth: () -> Boolean = {
                        val p = adaptiveSession.policy
                        p != null &&
                            p.adaptiveRecovery &&
                            p.adaptiveRemember &&
                            p.resetGeneration == expectedGen &&
                            p.effectiveSettingsDigest == context.policyDigest &&
                            adaptiveSession.isOwnerCurrent(context.sessionEpoch, context.ownerEpoch) &&
                            isRoundCurrent()
                    }
                    onRecordHistorySuccess(effectiveLiveSettings, expectedGen, historyAuth)
                }

                if (sessionAuthorized &&
                    currentPolicy.autoFailoverEnabled &&
                    effectiveLiveSettings.autoFailoverEnabled &&
                    profileId != (adaptiveSession.expectedSelectedProfileId ?: adaptiveSession.state.rootProfileId) &&
                    !stableTracker.isPromoted(context.opId)
                ) {
                    val promoteAuth: () -> Boolean = {
                        val p = adaptiveSession.policy
                        p != null &&
                            p.adaptiveRecovery &&
                            p.autoFailoverEnabled &&
                            p.resetGeneration == expectedGen &&
                            p.effectiveSettingsDigest == context.policyDigest &&
                            adaptiveSession.isOwnerCurrent(context.sessionEpoch, context.ownerEpoch) &&
                            isRoundCurrent()
                    }
                    if (promoteAuth()) {
                        val promoted = onPromoteProfile(effectiveLiveSettings, expectedGen, promoteAuth)
                        if (promoted && promoteAuth()) {
                            stableTracker.markPromoted(context.opId)
                            if (adaptiveSession.recordOwnPromotion(
                                    expectedSessionEpoch = context.sessionEpoch,
                                    expectedOwnerEpoch = context.ownerEpoch,
                                    promotedProfileId = profileId,
                                    promotedFingerprint = activeKey.fingerprint,
                                )
                            ) {
                                onPromotionRecorded(activeKey.fingerprint)
                            }
                        }
                    }
                }
            }
        } else {
            stableTracker.onFailure()
        }

        // Final re-check immediately before feeding AdaptiveRuntime (K03/A-12 barrier).
        if (!isRoundCurrent()) {
            return null
        }
        adaptiveRuntime.onMainRoundCompleted(evidence, activeKey, nowRoundMs)
        adaptiveRuntime.drainEvents(nowRoundMs)
        return adaptiveRuntime.nextWaitMs(nowRoundMs, fallbackWaitMs)
    }
}

/**
 * Holds back initial post-connect / post-reload / post-repair verification probes until
 * [notBeforeElapsedMs] has elapsed even when `monitorWake` fires early.
 * Local faults (`peek.local`) always bypass the delay so repair runs immediately.
 */
internal class MonitorInitialDelayGate(
    initialNotBeforeElapsedMs: Long = 0L,
) {
    private var notBeforeElapsedMs: Long = initialNotBeforeElapsedMs

    fun arm(notBeforeElapsedMs: Long) {
        this.notBeforeElapsedMs = maxOf(this.notBeforeElapsedMs, notBeforeElapsedMs)
    }

    fun remainingMs(nowElapsedMs: Long): Long {
        val deadline = notBeforeElapsedMs
        if (deadline <= 0L) return 0L
        val remaining = deadline - nowElapsedMs
        if (remaining <= 0L) {
            notBeforeElapsedMs = 0L
            return 0L
        }
        return remaining
    }

    fun resolveWakeLocked(
        recovery: RecoveryCoordinator,
        nowElapsedMs: Long,
    ): Pair<RecoveryCoordinator.Ticket?, Long> {
        val peek = recovery.peek()
        if (peek.local) {
            return recovery.take() to 0L
        }
        val recoveryWait = recovery.delayMs()
        if (recoveryWait in 1L until Long.MAX_VALUE) {
            val initialRemaining = remainingMs(nowElapsedMs)
            return null to maxOf(recoveryWait, initialRemaining)
        }
        if (recoveryWait == Long.MAX_VALUE) {
            return recovery.take() to Long.MAX_VALUE
        }
        val initialRemaining = remainingMs(nowElapsedMs)
        if (initialRemaining > 0L) {
            return null to initialRemaining
        }
        return recovery.take() to 0L
    }
}

/**
 * Executes a tunnel probe round and independently re-verifies the TUN/HEV bridge outside locks
 * after a 204 SOCKS5 response (which bypasses HEV), preventing false `SUCCESS`/`RESTORED`
 * when HEV dies before HTTP 204 completes.
 */
internal suspend fun executeTunnelProbeRound(
    startedElapsedMs: Long,
    nowElapsedMs: () -> Long,
    prepareAuth: suspend () -> SocksCredentials?,
    runProbe: suspend (SocksCredentials) -> ProbeRoundResult,
    checkBridgeAfterSuccess: suspend () -> Boolean,
    onOutcome: ((ProbeAttemptOutcome) -> Unit)? = null,
    onBridgeLostAfterSuccess: (() -> Unit)? = null,
): ProbeRoundResult {
    val auth = prepareAuth()
    if (auth == null) {
        val failure = ActiveProbe.failure(ProbeStage.LOCAL, IllegalStateException("Туннель не готов"))
        val outcome = failure.toAttemptOutcome(ProbeDestination.PRIMARY)
        onOutcome?.invoke(outcome)
        val finishedMs = nowElapsedMs().coerceAtLeast(startedElapsedMs)
        return ProbeRoundResult(
            probe = failure,
            primary = outcome,
            secondary = null,
            startedElapsedMs = startedElapsedMs,
            finishedElapsedMs = finishedMs,
        )
    }
    val result = runProbe(auth)
    if (result.probe.verdict == ProbeVerdict.SUCCESS) {
        val bridgeAlive = try {
            checkBridgeAfterSuccess()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        if (!bridgeAlive) {
            onBridgeLostAfterSuccess?.invoke()
            val failure = ActiveProbe.failure(ProbeStage.LOCAL, IllegalStateException("Мост TUN не запущен"))
            val outcome = failure.toAttemptOutcome(ProbeDestination.PRIMARY)
            onOutcome?.invoke(outcome)
            val finishedMs = nowElapsedMs().coerceAtLeast(result.finishedElapsedMs)
            return ProbeRoundResult(
                probe = failure,
                primary = outcome,
                secondary = null,
                startedElapsedMs = result.startedElapsedMs,
                finishedElapsedMs = finishedMs,
            )
        }
    }
    return result
}
