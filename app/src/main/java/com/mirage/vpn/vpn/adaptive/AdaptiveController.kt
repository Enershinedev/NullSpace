package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.core.ProbeVerdict
import com.mirage.vpn.data.AdaptiveOutcome
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AdaptiveReason
import com.mirage.vpn.data.CandidateKey
import com.mirage.vpn.data.StrategyId

internal data class PendingWinner(
    val candidate: PlannedCandidate,
    val requestId: Long,
    val finishedElapsedMs: Long,
    val launchContext: TrialLaunchContext? = null,
)

internal data class FirstFailureRecord(
    val linkEpoch: Long,
    val activeKey: CandidateKey,
    val finishedElapsedMs: Long,
    val confirmAtElapsedMs: Long,
)

internal data class ActiveTrial(
    val requestId: Long,
    val candidate: PlannedCandidate,
    val cancelling: Boolean = false,
    val launchCommitted: Boolean = false,
    val cancelledByWinner: Boolean = false,
)

internal data class AdaptiveState(
    val phase: AdaptivePhase = AdaptivePhase.OFF,
    val reason: AdaptiveReason = AdaptiveReason.NONE,
    val strategy: StrategyId = StrategyId.BASE,
    val sessionEpoch: Long = 0L,
    val ownerEpoch: Long = 0L,
    val rootProfileId: String = "",
    val rootGroupId: String = "",
    val activeProfileId: String = "",
    val activeKey: CandidateKey? = null,
    val adaptiveAllowed: Boolean = false,
    val linkUsable: Boolean = false,
    val linkValidated: Boolean = false,
    val linkEpoch: Long = 0L,
    val linkStableAtElapsedMs: Long = 0L,
    val dozing: Boolean = false,
    val screenOffOrPowerSave: Boolean = false,
    val held: Boolean = false,
    val trafficHeld: Boolean = false,
    val awaitingVerification: Boolean = false,
    val firstFailure: FirstFailureRecord? = null,
    val controlProbeRequestId: Long? = null,
    val controlConfirmedFailure: Boolean = false,
    val inFlight: Map<Long, ActiveTrial> = emptyMap(),
    val pendingWinner: PendingWinner? = null,
    val awaitingCleanupForAdmit: Boolean = false,
    val waveHadNeedsNative: Boolean = false,
    val waveIndex: Int = 0,
    val attemptCount: Int = 0,
    val nextRetryAtElapsedMs: Long = 0L,
    val nextRequestId: Long = 1L,
    val ledger: SearchLedger = SearchLedger(),
    val preSwitchLedger: SearchLedger? = null,
) {
    val active: Boolean
        get() = phase != AdaptivePhase.OFF
}

internal sealed class AdaptiveEvent {
    data class StartSession(
        val sessionEpoch: Long,
        val ownerEpoch: Long,
        val rootProfileId: String,
        val rootGroupId: String,
        val activeProfileId: String,
        val activeKey: CandidateKey,
        val adaptiveAllowed: Boolean,
        val linkUsable: Boolean,
        val linkValidated: Boolean,
        val linkEpoch: Long,
        val linkStableAtElapsedMs: Long,
        val screenOffOrPowerSave: Boolean = false,
    ) : AdaptiveEvent()

    data object StopOrManualStart : AdaptiveEvent()

    data class PolicyNarrowed(
        val adaptiveAllowed: Boolean,
        val resetHistory: Boolean = false,
    ) : AdaptiveEvent()

    data class LinkChanged(
        val usable: Boolean,
        val validated: Boolean,
        val reason: AdaptiveReason,
        val linkEpoch: Long,
        val stableAtElapsedMs: Long,
    ) : AdaptiveEvent()

    data class DozeChanged(val dozing: Boolean) : AdaptiveEvent()

    data class PowerStateChanged(val screenOffOrPowerSave: Boolean) : AdaptiveEvent()

    data class LocalFault(
        val cleanupConfirmed: Boolean = true,
    ) : AdaptiveEvent()

    data class RepairFinished(
        val repaired: Boolean,
        val heldWithCleanStop: Boolean = false,
        val blockedLocal: Boolean = false,
    ) : AdaptiveEvent()

    data class MainRoundCompleted(
        val evidence: RoundEvidence,
        val activeKey: CandidateKey,
    ) : AdaptiveEvent()

    data class ControlProbeCompleted(
        val requestId: Long,
        val evidence: RoundEvidence,
    ) : AdaptiveEvent()

    data class TrialSlotAcquired(
        val requestId: Long,
        val startedElapsedMs: Long,
    ) : AdaptiveEvent()

    data class TrialCompleted(
        val requestId: Long,
        val outcome: AdaptiveOutcome,
        val finishedElapsedMs: Long,
        val slotAcquired: Boolean = (outcome != AdaptiveOutcome.BUSY &&
            outcome != AdaptiveOutcome.STALE &&
            outcome != AdaptiveOutcome.CANCELLED),
        val startedElapsedMs: Long? = null,
        val launchContext: TrialLaunchContext? = null,
    ) : AdaptiveEvent()

    data class AllTrialsCleaned(val waveIndex: Int? = null) : AdaptiveEvent()

    data class CleanupFailed(val waveIndex: Int? = null) : AdaptiveEvent()

    data class SwitchResult(
        val succeeded: Boolean,
        val tunAlive: Boolean,
        val cleanupConfirmed: Boolean,
        val newActiveProfileId: String? = null,
        val newActiveKey: CandidateKey? = null,
    ) : AdaptiveEvent()

    data class AdmitRejected(
        val reason: AdaptiveReason = AdaptiveReason.NONE,
    ) : AdaptiveEvent()

    data class LibraryChanged(
        val changedFingerprints: Set<String> = emptySet(),
    ) : AdaptiveEvent()

    data object TimerWake : AdaptiveEvent()

    data object SearchInvalidated : AdaptiveEvent()
}

internal sealed class AdaptiveEffect {
    data class ProbeCurrent(val requestId: Long, val isControlProbe: Boolean) : AdaptiveEffect()
    data class LaunchTrial(val candidate: PlannedCandidate, val requestId: Long, val delayMs: Long) : AdaptiveEffect()
    data class CancelTrial(val requestId: Long, val reason: String) : AdaptiveEffect()
    data class Admit(
        val candidate: PlannedCandidate,
        val requestId: Long,
        val trialFinishedElapsedMs: Long = 0L,
        val launchContext: TrialLaunchContext? = null,
    ) : AdaptiveEffect()
    data class WouldSwitch(val candidate: PlannedCandidate, val requestId: Long) : AdaptiveEffect()
    data class Hold(val reason: AdaptiveReason) : AdaptiveEffect()
    data object RequestLocalRepair : AdaptiveEffect()
    data class WakeAt(val atElapsedMs: Long) : AdaptiveEffect()
    data class Publish(
        val phase: AdaptivePhase,
        val reason: AdaptiveReason,
        val strategy: StrategyId,
        val attemptCount: Int,
        val nextRetryAtElapsedMs: Long,
        val trafficHeld: Boolean,
    ) : AdaptiveEffect()
}

internal data class AdaptiveTransition(
    val state: AdaptiveState,
    val effects: List<AdaptiveEffect>,
    val activeVerified: Boolean = false,
)

/**
 * Pure Kotlin state machine for adaptive recovery (sections 7.1–7.3).
 * No Android framework classes, no coroutines, no I/O, no Service references.
 */
internal class AdaptiveController(
    private val planWave: (AdaptiveState, Long) -> PlannedWave,
    private val jitter: () -> Double = { 0.0 },
    private val dryRunSwitch: Boolean = false,
) {
    fun reduce(
        state: AdaptiveState,
        event: AdaptiveEvent,
        nowElapsedMs: Long,
    ): AdaptiveTransition {
        val raw = reduceInternal(state, event, nowElapsedMs)
        return if (raw.state.inFlight.isEmpty() && raw.state.ledger.reservedLaunches.isNotEmpty()) {
            raw.copy(state = raw.state.copy(ledger = raw.state.ledger.clearProbeReservations()))
        } else {
            raw
        }
    }

    private fun reduceInternal(
        state: AdaptiveState,
        event: AdaptiveEvent,
        nowElapsedMs: Long,
    ): AdaptiveTransition {
        // 1. Highest priority: STOP / revoke / destroy / new manual START.
        if (event is AdaptiveEvent.StopOrManualStart) {
            return terminateToOff(state, AdaptiveReason.NONE)
        }

        if (event is AdaptiveEvent.StartSession) {
            val initialPhase = when {
                !event.adaptiveAllowed -> AdaptivePhase.OFF
                !event.linkUsable -> AdaptivePhase.WAIT_LINK
                else -> AdaptivePhase.WATCH
            }
            val initialReason = if (initialPhase == AdaptivePhase.WAIT_LINK) AdaptiveReason.NO_LINK else AdaptiveReason.NONE
            val next = AdaptiveState(
                phase = initialPhase,
                reason = initialReason,
                strategy = StrategyId.BASE,
                sessionEpoch = event.sessionEpoch,
                ownerEpoch = event.ownerEpoch,
                rootProfileId = event.rootProfileId,
                rootGroupId = event.rootGroupId,
                activeProfileId = event.activeProfileId,
                activeKey = event.activeKey,
                adaptiveAllowed = event.adaptiveAllowed,
                linkUsable = event.linkUsable,
                linkValidated = event.linkValidated,
                linkEpoch = event.linkEpoch,
                linkStableAtElapsedMs = event.linkStableAtElapsedMs,
                screenOffOrPowerSave = event.screenOffOrPowerSave,
            )
            return AdaptiveTransition(next, listOf(publishEffect(next)))
        }

        // Record confirmed physical slot acquisition even if phase already moved to OFF/BLOCKED_LOCAL
        // or inFlight was revoked within the same session (N09).
        if (event is AdaptiveEvent.TrialSlotAcquired) {
            return handleTrialSlotAcquired(state, event)
        }

        if (state.phase == AdaptivePhase.OFF) {
            return AdaptiveTransition(state, emptyList())
        }

        // 2. Policy narrowed -> revoke active search authority synchronously and transition safely.
        if (event is AdaptiveEvent.PolicyNarrowed) {
            if (!event.adaptiveAllowed) {
                return terminateToOff(state, AdaptiveReason.POLICY_CHANGED, preserveHeld = true)
            }
            return handlePolicyNarrowed(state, nowElapsedMs)
        }

        // 3. Blocked local stays blocked until manual STOP/START (confirmed stop).
        if (state.phase == AdaptivePhase.BLOCKED_LOCAL) {
            return when (event) {
                is AdaptiveEvent.PowerStateChanged -> AdaptiveTransition(
                    state.copy(screenOffOrPowerSave = event.screenOffOrPowerSave),
                    emptyList(),
                )
                is AdaptiveEvent.DozeChanged -> AdaptiveTransition(
                    state.copy(dozing = event.dozing),
                    emptyList(),
                )
                is AdaptiveEvent.LinkChanged -> AdaptiveTransition(
                    state.copy(
                        linkUsable = event.usable,
                        linkValidated = event.validated,
                        linkEpoch = event.linkEpoch,
                        linkStableAtElapsedMs = event.stableAtElapsedMs,
                    ),
                    emptyList(),
                )
                else -> AdaptiveTransition(state, emptyList())
            }
        }

        // 4. Local fault from any live state -> REPAIR or BLOCKED_LOCAL.
        if (event is AdaptiveEvent.LocalFault) {
            val cancels = cancelAllTrials(state, "local_fault")
            val nextPhase = if (event.cleanupConfirmed) AdaptivePhase.REPAIR else AdaptivePhase.BLOCKED_LOCAL
            val next = state.copy(
                phase = nextPhase,
                reason = AdaptiveReason.LOCAL,
                awaitingVerification = false,
                firstFailure = null,
                controlProbeRequestId = null,
                controlConfirmedFailure = false,
                inFlight = emptyMap(),
                pendingWinner = null,
                awaitingCleanupForAdmit = false,
                waveHadNeedsNative = false,
                nextRetryAtElapsedMs = 0L,
            )
            return AdaptiveTransition(next, cancels + publishEffect(next))
        }

        // 5. Power state update (screen off / battery saver).
        if (event is AdaptiveEvent.PowerStateChanged) {
            return handlePowerStateChanged(state, event.screenOffOrPowerSave, nowElapsedMs)
        }

        // 6. Doze transition.
        if (event is AdaptiveEvent.DozeChanged) {
            return handleDozeChanged(state, event.dozing, nowElapsedMs)
        }

        // 7. Link change.
        if (event is AdaptiveEvent.LinkChanged) {
            return handleLinkChanged(state, event, nowElapsedMs)
        }

        // 8. Library mutation.
        if (event is AdaptiveEvent.LibraryChanged) {
            val nextLedger = state.ledger.onLibraryChanged(event.changedFingerprints)
            val next = state.copy(ledger = nextLedger)
            return if (next.phase == AdaptivePhase.BACKOFF || next.phase == AdaptivePhase.HELD) {
                tryStartWaveOrWait(next, nowElapsedMs, emptyList())
            } else {
                AdaptiveTransition(next, emptyList())
            }
        }

        return when (event) {
            is AdaptiveEvent.RepairFinished -> handleRepairFinished(state, event, nowElapsedMs)
            is AdaptiveEvent.MainRoundCompleted -> handleMainRound(state, event, nowElapsedMs)
            is AdaptiveEvent.ControlProbeCompleted -> handleControlProbe(state, event, nowElapsedMs)
            is AdaptiveEvent.TrialSlotAcquired -> handleTrialSlotAcquired(state, event)
            is AdaptiveEvent.TrialCompleted -> handleTrialCompleted(state, event, nowElapsedMs)
            is AdaptiveEvent.AllTrialsCleaned -> handleAllTrialsCleaned(state, event, nowElapsedMs)
            is AdaptiveEvent.CleanupFailed -> handleCleanupFailed(state, event)
            is AdaptiveEvent.SwitchResult -> handleSwitchResult(state, event, nowElapsedMs)
            is AdaptiveEvent.AdmitRejected -> handleAdmitRejected(state, event, nowElapsedMs)
            is AdaptiveEvent.TimerWake -> handleTimerWake(state, nowElapsedMs)
            AdaptiveEvent.SearchInvalidated -> handleSearchInvalidated(state, nowElapsedMs)
            is AdaptiveEvent.StartSession,
            AdaptiveEvent.StopOrManualStart,
            is AdaptiveEvent.PolicyNarrowed,
            is AdaptiveEvent.LocalFault,
            is AdaptiveEvent.PowerStateChanged,
            is AdaptiveEvent.DozeChanged,
            is AdaptiveEvent.LinkChanged,
            is AdaptiveEvent.LibraryChanged -> AdaptiveTransition(state, emptyList())
        }
    }

    private fun terminateToOff(
        state: AdaptiveState,
        reason: AdaptiveReason,
        preserveHeld: Boolean = false,
    ): AdaptiveTransition {
        val cancels = cancelAllTrials(state, if (preserveHeld) "policy_narrowed" else "stop")
        val next = state.copy(
            phase = AdaptivePhase.OFF,
            reason = reason,
            adaptiveAllowed = if (preserveHeld) false else state.adaptiveAllowed,
            awaitingVerification = false,
            firstFailure = null,
            controlProbeRequestId = null,
            controlConfirmedFailure = false,
            inFlight = emptyMap(),
            pendingWinner = null,
            awaitingCleanupForAdmit = false,
            waveHadNeedsNative = false,
            nextRetryAtElapsedMs = 0L,
            trafficHeld = if (preserveHeld) state.trafficHeld else false,
            held = if (preserveHeld) state.held else false,
        )
        return AdaptiveTransition(next, cancels + publishEffect(next))
    }

    private fun handlePolicyNarrowed(
        state: AdaptiveState,
        nowElapsedMs: Long,
    ): AdaptiveTransition {
        val cancels = cancelAllTrials(state, "policy_narrowed")
        val nextLedger = state.ledger.onLibraryChanged(emptySet())
        val revoked = state.copy(
            controlProbeRequestId = null,
            controlConfirmedFailure = false,
            inFlight = emptyMap(),
            pendingWinner = null,
            awaitingCleanupForAdmit = false,
            waveHadNeedsNative = false,
            ledger = nextLedger,
        )
        return when (state.phase) {
            AdaptivePhase.BLOCKED_LOCAL,
            AdaptivePhase.REPAIR,
            AdaptivePhase.VERIFY,
            AdaptivePhase.SWITCH -> {
                AdaptiveTransition(revoked, cancels)
            }
            AdaptivePhase.WAIT_LINK -> {
                val next = revoked.copy(firstFailure = null, nextRetryAtElapsedMs = 0L)
                AdaptiveTransition(next, cancels)
            }
            else -> {
                if (!state.linkUsable || state.dozing) {
                    val next = revoked.copy(
                        phase = AdaptivePhase.WAIT_LINK,
                        reason = if (state.dozing) AdaptiveReason.IDLE else AdaptiveReason.NO_LINK,
                        firstFailure = null,
                        nextRetryAtElapsedMs = 0L,
                    )
                    AdaptiveTransition(next, cancels + publishEffect(next))
                } else if (state.held) {
                    val next = revoked.copy(
                        phase = AdaptivePhase.HELD,
                        reason = AdaptiveReason.POLICY_CHANGED,
                        firstFailure = null,
                        nextRetryAtElapsedMs = 0L,
                    )
                    tryStartWaveOrWait(next, nowElapsedMs, cancels + publishEffect(next))
                } else {
                    val next = revoked.copy(
                        phase = AdaptivePhase.WATCH,
                        reason = AdaptiveReason.POLICY_CHANGED,
                        firstFailure = null,
                        nextRetryAtElapsedMs = 0L,
                    )
                    AdaptiveTransition(next, cancels + publishEffect(next))
                }
            }
        }
    }

    private fun handleDozeChanged(
        state: AdaptiveState,
        dozing: Boolean,
        nowElapsedMs: Long,
    ): AdaptiveTransition {
        if (state.dozing == dozing) return AdaptiveTransition(state, emptyList())
        if (dozing) {
            val cancels = cancelAllTrials(state, "doze")
            val nextPhase = when (state.phase) {
                AdaptivePhase.SEARCH, AdaptivePhase.BACKOFF, AdaptivePhase.HELD, AdaptivePhase.VERIFY -> AdaptivePhase.WAIT_LINK
                else -> state.phase
            }
            val next = state.copy(
                phase = nextPhase,
                reason = if (nextPhase == AdaptivePhase.WAIT_LINK) AdaptiveReason.IDLE else state.reason,
                dozing = true,
                awaitingVerification = state.awaitingVerification || state.phase == AdaptivePhase.VERIFY,
                controlProbeRequestId = null,
                controlConfirmedFailure = false,
                inFlight = emptyMap(),
                pendingWinner = null,
                awaitingCleanupForAdmit = false,
                waveHadNeedsNative = false,
                nextRetryAtElapsedMs = 0L,
            )
            return AdaptiveTransition(next, cancels + publishEffect(next))
        }
        // Exiting Doze: keep confirmation lower bound, resume from WAIT_LINK if link is usable.
        val resumed = state.copy(dozing = false)
        if (resumed.phase == AdaptivePhase.WAIT_LINK && resumed.linkUsable) {
            val nextPhase = when {
                resumed.held -> AdaptivePhase.HELD
                resumed.awaitingVerification -> AdaptivePhase.VERIFY
                else -> AdaptivePhase.WATCH
            }
            val next = resumed.copy(
                phase = nextPhase,
                reason = if (resumed.linkValidated) AdaptiveReason.NONE else AdaptiveReason.UNVALIDATED,
            )
            return when (nextPhase) {
                AdaptivePhase.HELD -> tryStartWaveOrWait(next, nowElapsedMs, listOf(publishEffect(next)))
                AdaptivePhase.VERIFY -> AdaptiveTransition(
                    next,
                    listOf(AdaptiveEffect.WakeAt(nowElapsedMs + VERIFY_INITIAL_DELAY_MS), publishEffect(next)),
                )
                else -> AdaptiveTransition(next, listOf(publishEffect(next)))
            }
        }
        return AdaptiveTransition(resumed, emptyList())
    }

    private fun handleSearchInvalidated(
        state: AdaptiveState,
        nowElapsedMs: Long,
    ): AdaptiveTransition {
        if (state.phase != AdaptivePhase.SEARCH &&
            state.inFlight.isEmpty() &&
            state.controlProbeRequestId == null
        ) {
            return AdaptiveTransition(state, emptyList())
        }
        val cancels = cancelAllTrials(state, "invalidated")
        val nextPhase = when {
            state.phase != AdaptivePhase.SEARCH -> state.phase
            !state.linkUsable || state.dozing -> AdaptivePhase.WAIT_LINK
            state.held -> AdaptivePhase.HELD
            state.awaitingVerification -> AdaptivePhase.VERIFY
            else -> AdaptivePhase.WATCH
        }
        val nextReason = when {
            nextPhase == AdaptivePhase.WAIT_LINK && state.dozing -> AdaptiveReason.IDLE
            nextPhase == AdaptivePhase.WAIT_LINK -> AdaptiveReason.NO_LINK
            state.phase == AdaptivePhase.SEARCH && nextPhase == AdaptivePhase.WATCH ->
                if (state.linkValidated) AdaptiveReason.NONE else AdaptiveReason.UNVALIDATED
            else -> state.reason
        }
        val next = state.copy(
            phase = nextPhase,
            reason = nextReason,
            controlProbeRequestId = null,
            controlConfirmedFailure = false,
            inFlight = emptyMap(),
            pendingWinner = null,
            awaitingCleanupForAdmit = false,
            waveHadNeedsNative = false,
            nextRetryAtElapsedMs = if (state.phase == AdaptivePhase.SEARCH) 0L else state.nextRetryAtElapsedMs,
        )
        return if (state.phase == AdaptivePhase.SEARCH && nextPhase == AdaptivePhase.HELD) {
            tryStartWaveOrWait(next, nowElapsedMs, cancels + publishEffect(next))
        } else {
            AdaptiveTransition(next, cancels + publishEffect(next))
        }
    }

    private fun handleLinkChanged(
        state: AdaptiveState,
        event: AdaptiveEvent.LinkChanged,
        nowElapsedMs: Long,
    ): AdaptiveTransition {
        if (state.phase == AdaptivePhase.BLOCKED_LOCAL) {
            return AdaptiveTransition(
                state.copy(
                    linkUsable = event.usable,
                    linkValidated = event.validated,
                    linkEpoch = event.linkEpoch,
                    linkStableAtElapsedMs = event.stableAtElapsedMs,
                ),
                emptyList(),
            )
        }
        val cancels = cancelAllTrials(state, "link_changed")
        val updatedLedger = if (event.linkEpoch != state.linkEpoch) {
            state.ledger.onNetworkChanged()
        } else {
            state.ledger
        }
        val stillAwaitingVerify = state.awaitingVerification || state.phase == AdaptivePhase.VERIFY

        if (!event.usable || state.dozing) {
            val next = state.copy(
                phase = AdaptivePhase.WAIT_LINK,
                reason = if (state.dozing) AdaptiveReason.IDLE else event.reason,
                linkUsable = event.usable,
                linkValidated = event.validated,
                linkEpoch = event.linkEpoch,
                linkStableAtElapsedMs = event.stableAtElapsedMs,
                awaitingVerification = stillAwaitingVerify,
                firstFailure = null,
                controlProbeRequestId = null,
                controlConfirmedFailure = false,
                inFlight = emptyMap(),
                pendingWinner = null,
                awaitingCleanupForAdmit = false,
                waveHadNeedsNative = false,
                nextRetryAtElapsedMs = 0L,
                ledger = updatedLedger,
            )
            return AdaptiveTransition(next, cancels + publishEffect(next))
        }

        // Usable link returned or changed.
        // Preserve VERIFY when the physical/excluded-UID link did not actually change (card 08c).
        if (state.phase == AdaptivePhase.VERIFY &&
            event.usable &&
            state.linkUsable &&
            event.linkEpoch == state.linkEpoch &&
            event.validated == state.linkValidated &&
            !state.dozing
        ) {
            return AdaptiveTransition(state, emptyList())
        }
        val nextPhase = when {
            state.held -> AdaptivePhase.HELD
            stillAwaitingVerify -> AdaptivePhase.VERIFY
            else -> AdaptivePhase.WATCH
        }
        val next = state.copy(
            phase = nextPhase,
            reason = if (event.validated) AdaptiveReason.NONE else AdaptiveReason.UNVALIDATED,
            linkUsable = true,
            linkValidated = event.validated,
            linkEpoch = event.linkEpoch,
            linkStableAtElapsedMs = event.stableAtElapsedMs,
            awaitingVerification = nextPhase == AdaptivePhase.VERIFY,
            firstFailure = null,
            controlProbeRequestId = null,
            controlConfirmedFailure = false,
            inFlight = emptyMap(),
            pendingWinner = null,
            awaitingCleanupForAdmit = false,
            waveHadNeedsNative = false,
            nextRetryAtElapsedMs = 0L,
            ledger = updatedLedger,
        )
        return when (nextPhase) {
            AdaptivePhase.HELD -> tryStartWaveOrWait(next, nowElapsedMs, cancels + publishEffect(next))
            AdaptivePhase.VERIFY -> AdaptiveTransition(
                next,
                cancels + listOf(AdaptiveEffect.WakeAt(nowElapsedMs + VERIFY_INITIAL_DELAY_MS), publishEffect(next)),
            )
            else -> AdaptiveTransition(next, cancels + publishEffect(next))
        }
    }

    private fun handleRepairFinished(
        state: AdaptiveState,
        event: AdaptiveEvent.RepairFinished,
        nowElapsedMs: Long,
    ): AdaptiveTransition {
        if (event.blockedLocal) {
            val next = state.copy(
                phase = AdaptivePhase.BLOCKED_LOCAL,
                reason = AdaptiveReason.LOCAL,
                nextRetryAtElapsedMs = 0L,
            )
            return AdaptiveTransition(next, listOf(publishEffect(next)))
        }
        if (event.repaired) {
            val next = state.copy(
                phase = AdaptivePhase.VERIFY,
                reason = AdaptiveReason.NONE,
                held = false,
                trafficHeld = false,
                awaitingVerification = true,
                nextRetryAtElapsedMs = 0L,
            )
            return AdaptiveTransition(
                next,
                listOf(AdaptiveEffect.WakeAt(nowElapsedMs + VERIFY_INITIAL_DELAY_MS), publishEffect(next)),
            )
        }
        if (event.heldWithCleanStop) {
            val nextPhase = if (state.linkUsable && !state.dozing) AdaptivePhase.HELD else AdaptivePhase.WAIT_LINK
            val next = state.copy(
                phase = nextPhase,
                reason = if (nextPhase == AdaptivePhase.HELD) AdaptiveReason.LOCAL else AdaptiveReason.NO_LINK,
                held = true,
                trafficHeld = true,
                nextRetryAtElapsedMs = 0L,
            )
            val baseEffects = listOf(AdaptiveEffect.Hold(AdaptiveReason.LOCAL), publishEffect(next))
            return if (nextPhase == AdaptivePhase.HELD) {
                tryStartWaveOrWait(next, nowElapsedMs, baseEffects)
            } else {
                AdaptiveTransition(next, baseEffects)
            }
        }
        val next = state.copy(phase = AdaptivePhase.WATCH, reason = AdaptiveReason.NONE)
        return AdaptiveTransition(next, listOf(publishEffect(next)))
    }

    private fun handleMainRound(
        state: AdaptiveState,
        event: AdaptiveEvent.MainRoundCompleted,
        nowElapsedMs: Long,
    ): AdaptiveTransition {
        if (state.phase != AdaptivePhase.WATCH &&
            state.phase != AdaptivePhase.CONFIRM &&
            state.phase != AdaptivePhase.VERIFY &&
            state.phase != AdaptivePhase.BACKOFF
        ) {
            return AdaptiveTransition(state, emptyList())
        }
        val evidence = event.evidence
        if (evidence.cancelled) return AdaptiveTransition(state, emptyList())

        val verdict = evidence.verdict ?: return AdaptiveTransition(state, emptyList())

        if (verdict == ProbeVerdict.LOCAL) {
            return reduce(state, AdaptiveEvent.LocalFault(cleanupConfirmed = true), nowElapsedMs)
        }

        if (verdict == ProbeVerdict.SUCCESS) {
            val cancels = cancelAllTrials(state, "active_recovered")
            // Cancel without penalizing in-flight candidates (section 7.3.6).
            var updatedLedger = state.ledger
            for (trial in state.inFlight.values) {
                updatedLedger = updatedLedger.recordOutcome(
                    key = trial.candidate.key,
                    outcome = AdaptiveOutcome.CANCELLED,
                    nowElapsedMs = nowElapsedMs,
                    cancelledByWinner = true,
                )
            }
            val verifiedNow = state.phase == AdaptivePhase.VERIFY
            val next = state.copy(
                phase = AdaptivePhase.WATCH,
                reason = if (state.linkValidated) AdaptiveReason.NONE else AdaptiveReason.UNVALIDATED,
                awaitingVerification = false,
                firstFailure = null,
                controlProbeRequestId = null,
                controlConfirmedFailure = false,
                inFlight = emptyMap(),
                pendingWinner = null,
                awaitingCleanupForAdmit = false,
                waveHadNeedsNative = false,
                nextRetryAtElapsedMs = 0L,
                ledger = updatedLedger.clearWaveBackoff(),
            )
            return AdaptiveTransition(next, cancels + publishEffect(next), activeVerified = verifiedNow)
        }

        // Only recovery, a local fault or the scheduled wake may end a timed backoff.
        if (state.phase == AdaptivePhase.BACKOFF && state.nextRetryAtElapsedMs > 0L) {
            return AdaptiveTransition(state, listOf(AdaptiveEffect.WakeAt(state.nextRetryAtElapsedMs)))
        }

        // Mixed TARGET/TRANSPORT or incomplete round -> clear pair, drop winner, no switch.
        if (!state.linkUsable || !evidence.bothTransportFailures) {
            val nextPhase = if (state.phase == AdaptivePhase.VERIFY) AdaptivePhase.BACKOFF else AdaptivePhase.WATCH
            val reason = if (verdict == ProbeVerdict.TARGET) AdaptiveReason.TARGET else AdaptiveReason.NONE
            val next = state.copy(
                phase = nextPhase,
                reason = reason,
                awaitingVerification = false,
                firstFailure = null,
                pendingWinner = null,
                awaitingCleanupForAdmit = false,
            )
            return AdaptiveTransition(next, listOf(publishEffect(next)))
        }

        // Both targets failed with TRANSPORT on an eligible link.
        val first = state.firstFailure
        val matchesFirst = first != null &&
            first.linkEpoch == state.linkEpoch &&
            first.activeKey == event.activeKey

        if (!matchesFirst) {
            val confirmAt = evidence.finishedElapsedMs + CONFIRM_MIN_DELAY_MS
            val next = state.copy(
                phase = AdaptivePhase.CONFIRM,
                reason = AdaptiveReason.PATH_FAILURE,
                awaitingVerification = false,
                firstFailure = FirstFailureRecord(
                    linkEpoch = state.linkEpoch,
                    activeKey = event.activeKey,
                    finishedElapsedMs = evidence.finishedElapsedMs,
                    confirmAtElapsedMs = confirmAt,
                ),
                nextRetryAtElapsedMs = confirmAt,
            )
            return AdaptiveTransition(next, listOf(AdaptiveEffect.WakeAt(confirmAt), publishEffect(next)))
        }

        // Confirming probe must START no earlier than confirmAtElapsedMs (3000 ms after first failure).
        if (evidence.startedElapsedMs < first.confirmAtElapsedMs || nowElapsedMs < first.confirmAtElapsedMs) {
            return AdaptiveTransition(state, listOf(AdaptiveEffect.WakeAt(first.confirmAtElapsedMs)))
        }

        // If more than 30 s elapsed since first failure, restart pair from this round.
        if (evidence.finishedElapsedMs - first.finishedElapsedMs > CONFIRM_MAX_WINDOW_MS) {
            val confirmAt = evidence.finishedElapsedMs + CONFIRM_MIN_DELAY_MS
            val next = state.copy(
                phase = AdaptivePhase.CONFIRM,
                reason = AdaptiveReason.PATH_FAILURE,
                firstFailure = FirstFailureRecord(
                    linkEpoch = state.linkEpoch,
                    activeKey = event.activeKey,
                    finishedElapsedMs = evidence.finishedElapsedMs,
                    confirmAtElapsedMs = confirmAt,
                ),
                nextRetryAtElapsedMs = confirmAt,
            )
            return AdaptiveTransition(next, listOf(AdaptiveEffect.WakeAt(confirmAt), publishEffect(next)))
        }

        // Confirmed double transport failure! Enter SEARCH or wait for budget/backoff.
        val confirmedState = state.copy(
            firstFailure = null,
            reason = AdaptiveReason.PATH_FAILURE,
        )
        return tryStartWaveOrWait(confirmedState, nowElapsedMs, emptyList())
    }

    private fun handleControlProbe(
        state: AdaptiveState,
        event: AdaptiveEvent.ControlProbeCompleted,
        nowElapsedMs: Long,
    ): AdaptiveTransition {
        if (state.phase != AdaptivePhase.SEARCH || state.controlProbeRequestId != event.requestId) {
            return AdaptiveTransition(state, emptyList())
        }
        val evidence = event.evidence
        if (evidence.cancelled) {
            val cancels = cancelAllTrials(state, "control_probe_cancelled")
            var updatedLedger = state.ledger
            for (trial in state.inFlight.values) {
                updatedLedger = updatedLedger.recordOutcome(
                    key = trial.candidate.key,
                    outcome = AdaptiveOutcome.CANCELLED,
                    nowElapsedMs = nowElapsedMs,
                    cancelledByWinner = true,
                )
            }
            val nextPhase = when {
                !state.linkUsable || state.dozing -> AdaptivePhase.WAIT_LINK
                state.held -> AdaptivePhase.HELD
                else -> AdaptivePhase.WATCH
            }
            val nextReason = when (nextPhase) {
                AdaptivePhase.WAIT_LINK -> if (state.dozing) AdaptiveReason.IDLE else AdaptiveReason.NO_LINK
                AdaptivePhase.WATCH -> if (state.linkValidated) AdaptiveReason.NONE else AdaptiveReason.UNVALIDATED
                else -> state.reason
            }
            val next = state.copy(
                phase = nextPhase,
                reason = nextReason,
                controlProbeRequestId = null,
                controlConfirmedFailure = false,
                inFlight = emptyMap(),
                pendingWinner = null,
                awaitingCleanupForAdmit = false,
                waveHadNeedsNative = false,
                nextRetryAtElapsedMs = 0L,
                ledger = updatedLedger,
            )
            return AdaptiveTransition(next, cancels + publishEffect(next))
        }
        val verdict = evidence.verdict
        if (verdict == ProbeVerdict.LOCAL) {
            val transition = reduce(state, AdaptiveEvent.LocalFault(cleanupConfirmed = true), nowElapsedMs)
            val effects = if (transition.state.phase == AdaptivePhase.REPAIR) {
                transition.effects + AdaptiveEffect.RequestLocalRepair
            } else {
                transition.effects
            }
            return transition.copy(effects = effects)
        }
        if (verdict == ProbeVerdict.SUCCESS) {
            val cancels = cancelAllTrials(state, "control_probe_success")
            var updatedLedger = state.ledger
            for (trial in state.inFlight.values) {
                updatedLedger = updatedLedger.recordOutcome(
                    key = trial.candidate.key,
                    outcome = AdaptiveOutcome.CANCELLED,
                    nowElapsedMs = nowElapsedMs,
                    cancelledByWinner = true,
                )
            }
            val next = state.copy(
                phase = AdaptivePhase.WATCH,
                reason = if (state.linkValidated) AdaptiveReason.NONE else AdaptiveReason.UNVALIDATED,
                controlProbeRequestId = null,
                controlConfirmedFailure = false,
                inFlight = emptyMap(),
                pendingWinner = null,
                awaitingCleanupForAdmit = false,
                waveHadNeedsNative = false,
                nextRetryAtElapsedMs = 0L,
                ledger = updatedLedger.clearWaveBackoff(),
            )
            return AdaptiveTransition(next, cancels + publishEffect(next))
        }
        if (!evidence.bothTransportFailures) {
            // TARGET or incomplete control probe: drop pending winner, cancel trials, return to WATCH.
            val cancels = cancelAllTrials(state, "control_probe_non_transport")
            var updatedLedger = state.ledger
            for (trial in state.inFlight.values) {
                updatedLedger = updatedLedger.recordOutcome(
                    key = trial.candidate.key,
                    outcome = AdaptiveOutcome.CANCELLED,
                    nowElapsedMs = nowElapsedMs,
                    cancelledByWinner = true,
                )
            }
            val next = state.copy(
                phase = AdaptivePhase.WATCH,
                reason = if (verdict == ProbeVerdict.TARGET) AdaptiveReason.TARGET else AdaptiveReason.NONE,
                controlProbeRequestId = null,
                controlConfirmedFailure = false,
                inFlight = emptyMap(),
                pendingWinner = null,
                awaitingCleanupForAdmit = false,
                waveHadNeedsNative = false,
                nextRetryAtElapsedMs = 0L,
                ledger = updatedLedger,
            )
            return AdaptiveTransition(next, cancels + publishEffect(next))
        }

        // Control probe confirmed BOTH_TRANSPORT!
        val updated = state.copy(
            controlProbeRequestId = null,
            controlConfirmedFailure = true,
        )
        return checkWinnerOrWaveCompletion(updated, nowElapsedMs, emptyList())
    }

    private fun handleTrialSlotAcquired(
        state: AdaptiveState,
        event: AdaptiveEvent.TrialSlotAcquired,
    ): AdaptiveTransition {
        if (event.requestId in state.ledger.committedLaunchIds) {
            return AdaptiveTransition(state, emptyList())
        }
        val trial = state.inFlight[event.requestId]
        val updatedLedger = if (trial != null) {
            state.ledger.commitProbeLaunch(
                requestId = event.requestId,
                key = trial.candidate.key,
                startedElapsedMs = event.startedElapsedMs,
            )
        } else {
            state.ledger.commitProbeLaunch(
                requestId = event.requestId,
                key = null,
                startedElapsedMs = event.startedElapsedMs,
            )
        }
        val updatedInFlight = if (trial != null && !trial.launchCommitted) {
            state.inFlight + (event.requestId to trial.copy(launchCommitted = true))
        } else {
            state.inFlight
        }
        val updatedPreSwitchLedger = state.preSwitchLedger?.commitProbeLaunch(
            requestId = event.requestId,
            key = null,
            startedElapsedMs = event.startedElapsedMs,
        )
        return AdaptiveTransition(
            state.copy(
                inFlight = updatedInFlight,
                ledger = updatedLedger,
                preSwitchLedger = updatedPreSwitchLedger,
            ),
            emptyList(),
        )
    }

    private fun handleTrialCompleted(
        state: AdaptiveState,
        event: AdaptiveEvent.TrialCompleted,
        nowElapsedMs: Long,
    ): AdaptiveTransition {
        val trial = state.inFlight[event.requestId] ?: return AdaptiveTransition(state, emptyList())
        val remainingInFlight = state.inFlight - event.requestId
        val cancelledByWinner = trial.cancelledByWinner || (trial.cancelling && state.pendingWinner != null)
        val alreadyCommitted = trial.launchCommitted || event.requestId in state.ledger.committedLaunchIds
        val ledgerAfterLaunch = if (alreadyCommitted) {
            state.ledger.releaseProbeReservation(event.requestId)
        } else if (event.slotAcquired) {
            state.ledger.commitProbeLaunch(
                requestId = event.requestId,
                key = trial.candidate.key,
                startedElapsedMs = event.startedElapsedMs ?: nowElapsedMs,
            )
        } else {
            state.ledger.releaseProbeReservation(event.requestId)
        }
        val updatedLedger = ledgerAfterLaunch.recordOutcome(
            key = trial.candidate.key,
            outcome = event.outcome,
            nowElapsedMs = nowElapsedMs,
            cancelledByWinner = cancelledByWinner,
        )

        var winner = state.pendingWinner?.takeIf { isWinnerFresh(it, nowElapsedMs) }
        if (event.outcome == AdaptiveOutcome.VERIFIED && state.phase == AdaptivePhase.SEARCH) {
            val fresh = nowElapsedMs - event.finishedElapsedMs <= WINNER_FRESHNESS_MS &&
                (trial.candidate.expiresElapsedMs == null || nowElapsedMs < trial.candidate.expiresElapsedMs)
            if (fresh) {
                val candidateWinner = PendingWinner(
                    candidate = trial.candidate,
                    requestId = event.requestId,
                    finishedElapsedMs = event.finishedElapsedMs,
                    launchContext = event.launchContext,
                )
                winner = when {
                    winner == null -> candidateWinner
                    candidateWinner.candidate.ordinal < winner.candidate.ordinal -> candidateWinner
                    else -> winner
                }
            }
        }

        val nextWaveHadNeedsNative = state.waveHadNeedsNative ||
            (event.outcome == AdaptiveOutcome.NEEDS_NATIVE &&
                state.phase == AdaptivePhase.SEARCH &&
                trial.candidate.key.strategyId == StrategyId.BASE &&
                trial.candidate.key.engineKind == com.mirage.vpn.data.EngineKind.XRAY_HY2)

        val next = state.copy(
            inFlight = remainingInFlight,
            pendingWinner = winner,
            waveHadNeedsNative = nextWaveHadNeedsNative,
            ledger = updatedLedger,
        )

        if (event.outcome == AdaptiveOutcome.CLEANUP_FAILED) {
            val cancels = cancelAllTrials(next, "cleanup_failed")
            val blocked = next.copy(
                phase = AdaptivePhase.BLOCKED_LOCAL,
                reason = AdaptiveReason.CLEANUP,
                controlProbeRequestId = null,
                controlConfirmedFailure = false,
                inFlight = emptyMap(),
                pendingWinner = null,
                awaitingCleanupForAdmit = false,
                waveHadNeedsNative = false,
                nextRetryAtElapsedMs = 0L,
            )
            return AdaptiveTransition(blocked, cancels + publishEffect(blocked))
        }

        return checkWinnerOrWaveCompletion(next, nowElapsedMs, emptyList())
    }

    private fun handleAllTrialsCleaned(
        state: AdaptiveState,
        event: AdaptiveEvent.AllTrialsCleaned,
        nowElapsedMs: Long,
    ): AdaptiveTransition {
        if (!state.awaitingCleanupForAdmit || state.phase != AdaptivePhase.SEARCH) {
            return AdaptiveTransition(state, emptyList())
        }
        if (event.waveIndex != null && event.waveIndex != state.waveIndex) {
            return AdaptiveTransition(state, emptyList())
        }
        var updatedLedger = state.ledger
        for ((reqId, trial) in state.inFlight) {
            updatedLedger = updatedLedger
                .releaseProbeReservation(reqId)
                .recordOutcome(
                    key = trial.candidate.key,
                    outcome = AdaptiveOutcome.CANCELLED,
                    nowElapsedMs = nowElapsedMs,
                    cancelledByWinner = true,
                )
        }
        val cleaned = state.copy(
            inFlight = emptyMap(),
            awaitingCleanupForAdmit = false,
            ledger = updatedLedger,
        )
        return tryAdmitPendingWinner(cleaned, nowElapsedMs, emptyList())
    }

    private fun handleCleanupFailed(
        state: AdaptiveState,
        event: AdaptiveEvent.CleanupFailed,
    ): AdaptiveTransition {
        if (event.waveIndex != null && event.waveIndex != state.waveIndex) {
            return AdaptiveTransition(state, emptyList())
        }
        val cancels = cancelAllTrials(state, "cleanup_failed")
        val blocked = state.copy(
            phase = AdaptivePhase.BLOCKED_LOCAL,
            reason = AdaptiveReason.CLEANUP,
            controlProbeRequestId = null,
            controlConfirmedFailure = false,
            inFlight = emptyMap(),
            pendingWinner = null,
            awaitingCleanupForAdmit = false,
            waveHadNeedsNative = false,
            nextRetryAtElapsedMs = 0L,
        )
        return AdaptiveTransition(blocked, cancels + publishEffect(blocked))
    }

    private fun handleSwitchResult(
        state: AdaptiveState,
        event: AdaptiveEvent.SwitchResult,
        nowElapsedMs: Long,
    ): AdaptiveTransition {
        if (state.phase != AdaptivePhase.SWITCH) return AdaptiveTransition(state, emptyList())
        if (event.succeeded) {
            val oldKey = state.activeKey
            var updatedLedger = state.ledger
            if (oldKey != null && oldKey != event.newActiveKey) {
                updatedLedger = updatedLedger.recordAbandonedOrUnconfirmedKey(oldKey, nowElapsedMs)
            }
            val next = state.copy(
                phase = AdaptivePhase.VERIFY,
                reason = AdaptiveReason.NONE,
                activeProfileId = event.newActiveProfileId ?: state.activeProfileId,
                activeKey = event.newActiveKey ?: state.activeKey,
                strategy = event.newActiveKey?.strategyId ?: StrategyId.BASE,
                held = false,
                trafficHeld = false,
                awaitingVerification = true,
                nextRetryAtElapsedMs = 0L,
                ledger = updatedLedger,
                preSwitchLedger = null,
            )
            return AdaptiveTransition(
                next,
                listOf(AdaptiveEffect.WakeAt(nowElapsedMs + VERIFY_INITIAL_DELAY_MS), publishEffect(next)),
            )
        }

        if (!event.cleanupConfirmed) {
            val next = state.copy(
                phase = AdaptivePhase.BLOCKED_LOCAL,
                reason = AdaptiveReason.CLEANUP,
                nextRetryAtElapsedMs = 0L,
                preSwitchLedger = null,
            )
            return AdaptiveTransition(next, listOf(publishEffect(next)))
        }

        // Failed switch with live TUN & confirmed cleanup -> HELD.
        var updatedLedger = state.ledger
        event.newActiveKey?.let { failedKey ->
            updatedLedger = updatedLedger.recordAbandonedOrUnconfirmedKey(failedKey, nowElapsedMs)
        }
        val nextPhase = if (event.tunAlive) {
            if (state.linkUsable && !state.dozing) AdaptivePhase.HELD else AdaptivePhase.WAIT_LINK
        } else {
            AdaptivePhase.OFF
        }
        val next = state.copy(
            phase = nextPhase,
            reason = AdaptiveReason.CLEANUP,
            held = event.tunAlive,
            trafficHeld = event.tunAlive,
            nextRetryAtElapsedMs = 0L,
            ledger = updatedLedger,
            preSwitchLedger = null,
        )
        val baseEffects = buildList {
            if (event.tunAlive) add(AdaptiveEffect.Hold(AdaptiveReason.CLEANUP))
            add(publishEffect(next))
        }
        return if (nextPhase == AdaptivePhase.HELD) {
            tryStartWaveOrWait(next, nowElapsedMs, baseEffects)
        } else {
            AdaptiveTransition(next, baseEffects)
        }
    }

    private fun handleAdmitRejected(
        state: AdaptiveState,
        event: AdaptiveEvent.AdmitRejected,
        nowElapsedMs: Long,
    ): AdaptiveTransition {
        if (state.phase != AdaptivePhase.SWITCH) return AdaptiveTransition(state, emptyList())
        val restoredLedger = state.preSwitchLedger ?: state.ledger
        val nextPhase = if (state.held) {
            if (state.linkUsable && !state.dozing) AdaptivePhase.HELD else AdaptivePhase.WAIT_LINK
        } else {
            AdaptivePhase.WATCH
        }
        val nextReason = when {
            event.reason != AdaptiveReason.NONE -> event.reason
            state.linkValidated -> AdaptiveReason.NONE
            else -> AdaptiveReason.UNVALIDATED
        }
        val retryAt = if (nextPhase == AdaptivePhase.HELD) nowElapsedMs + HELD_ADMIT_REJECT_RETRY_MS else 0L
        val next = state.copy(
            phase = nextPhase,
            reason = nextReason,
            nextRetryAtElapsedMs = retryAt,
            ledger = restoredLedger,
            preSwitchLedger = null,
        )
        val effects = buildList {
            if (retryAt > 0L) add(AdaptiveEffect.WakeAt(retryAt))
            add(publishEffect(next))
        }
        return AdaptiveTransition(next, effects)
    }

    private fun handlePowerStateChanged(
        state: AdaptiveState,
        screenOffOrPowerSave: Boolean,
        nowElapsedMs: Long,
    ): AdaptiveTransition {
        val waveDue = state.ledger.nextWaveAllowedAt(screenOffOrPowerSave)
        val updatedLedger = if (waveDue != state.ledger.nextWaveAtElapsedMs) {
            state.ledger.copy(nextWaveAtElapsedMs = waveDue)
        } else {
            state.ledger
        }
        if (state.phase != AdaptivePhase.BACKOFF) {
            return AdaptiveTransition(
                state.copy(
                    screenOffOrPowerSave = screenOffOrPowerSave,
                    ledger = updatedLedger,
                ),
                emptyList(),
            )
        }
        val prevWaveDue = state.ledger.nextWaveAllowedAt(state.screenOffOrPowerSave)
        val prevProbeDue = state.ledger.nextProbeAllowedAt(nowElapsedMs, state.screenOffOrPowerSave)
        val switchDue = state.ledger.nextSwitchAllowedAt(nowElapsedMs)
        val probeDue = state.ledger.nextProbeAllowedAt(nowElapsedMs, screenOffOrPowerSave)
        val prevBaseline = maxOf(prevWaveDue, prevProbeDue, switchDue, state.linkStableAtElapsedMs)
        val nextBaseline = maxOf(waveDue, probeDue, switchDue, state.linkStableAtElapsedMs)
        val recomputedRetryAt = if (state.nextRetryAtElapsedMs <= prevBaseline) {
            nextBaseline
        } else {
            maxOf(state.nextRetryAtElapsedMs, nextBaseline)
        }
        val nextReason = when {
            switchDue > nowElapsedMs || probeDue > nowElapsedMs -> AdaptiveReason.BUDGET
            state.reason == AdaptiveReason.BUDGET -> AdaptiveReason.PATH_FAILURE
            else -> state.reason
        }
        val next = state.copy(
            screenOffOrPowerSave = screenOffOrPowerSave,
            reason = nextReason,
            nextRetryAtElapsedMs = recomputedRetryAt,
            ledger = updatedLedger,
        )
        val effects = if (recomputedRetryAt != state.nextRetryAtElapsedMs || nextReason != state.reason) {
            buildList {
                if (recomputedRetryAt > 0L) add(AdaptiveEffect.WakeAt(recomputedRetryAt))
                add(publishEffect(next))
            }
        } else {
            emptyList()
        }
        return AdaptiveTransition(next, effects)
    }

    private fun handleTimerWake(
        state: AdaptiveState,
        nowElapsedMs: Long,
    ): AdaptiveTransition {
        if (!state.linkUsable || state.dozing) return AdaptiveTransition(state, emptyList())
        return when (state.phase) {
            AdaptivePhase.HELD -> {
                if (state.nextRetryAtElapsedMs > 0L && nowElapsedMs < state.nextRetryAtElapsedMs) {
                    AdaptiveTransition(state, listOf(AdaptiveEffect.WakeAt(state.nextRetryAtElapsedMs)))
                } else {
                    tryStartWaveOrWait(state.copy(nextRetryAtElapsedMs = 0L), nowElapsedMs, emptyList())
                }
            }
            AdaptivePhase.BACKOFF -> {
                val waveDue = state.ledger.nextWaveAllowedAt(state.screenOffOrPowerSave)
                val probeDue = state.ledger.nextProbeAllowedAt(nowElapsedMs, state.screenOffOrPowerSave)
                val switchDue = state.ledger.nextSwitchAllowedAt(nowElapsedMs)
                val effectiveDue = maxOf(
                    state.nextRetryAtElapsedMs,
                    waveDue,
                    probeDue,
                    switchDue,
                    state.linkStableAtElapsedMs,
                )
                if (nowElapsedMs < effectiveDue) {
                    val updatedLedger = if (waveDue != state.ledger.nextWaveAtElapsedMs) {
                        state.ledger.copy(nextWaveAtElapsedMs = waveDue)
                    } else {
                        state.ledger
                    }
                    val nextReason = if (switchDue > nowElapsedMs || probeDue > nowElapsedMs) {
                        AdaptiveReason.BUDGET
                    } else {
                        state.reason
                    }
                    val next = state.copy(
                        reason = nextReason,
                        nextRetryAtElapsedMs = effectiveDue,
                        ledger = updatedLedger,
                    )
                    val effects = if (next != state) {
                        listOf(AdaptiveEffect.WakeAt(effectiveDue), publishEffect(next))
                    } else {
                        listOf(AdaptiveEffect.WakeAt(effectiveDue))
                    }
                    AdaptiveTransition(next, effects)
                } else if (state.held) {
                    tryStartWaveOrWait(state.copy(nextRetryAtElapsedMs = 0L), nowElapsedMs, emptyList())
                } else {
                    // On live path, after backoff must re-confirm failure via normal monitor.
                    val next = state.copy(
                        phase = AdaptivePhase.WATCH,
                        reason = if (state.linkValidated) AdaptiveReason.NONE else AdaptiveReason.UNVALIDATED,
                        nextRetryAtElapsedMs = 0L,
                    )
                    AdaptiveTransition(next, listOf(publishEffect(next)))
                }
            }
            AdaptivePhase.SEARCH -> checkWinnerOrWaveCompletion(state, nowElapsedMs, emptyList())
            else -> AdaptiveTransition(state, emptyList())
        }
    }

    private fun isWinnerFresh(winner: PendingWinner, nowElapsedMs: Long): Boolean =
        nowElapsedMs - winner.finishedElapsedMs <= WINNER_FRESHNESS_MS &&
            (winner.candidate.expiresElapsedMs == null || nowElapsedMs < winner.candidate.expiresElapsedMs)

    private fun checkWinnerOrWaveCompletion(
        state: AdaptiveState,
        nowElapsedMs: Long,
        prefixEffects: List<AdaptiveEffect>,
    ): AdaptiveTransition {
        // Drop expired winner and release stale admit-cleanup wait.
        val validWinner = state.pendingWinner?.takeIf { isWinnerFresh(it, nowElapsedMs) }
        val current = if (validWinner !== state.pendingWinner) {
            state.copy(
                pendingWinner = validWinner,
                awaitingCleanupForAdmit = if (validWinner == null) false else state.awaitingCleanupForAdmit,
            )
        } else {
            state
        }

        val canUseWinner = validWinner != null && (current.held || current.controlConfirmedFailure)
        if (canUseWinner) {
            if (current.inFlight.isNotEmpty()) {
                val toCancel = current.inFlight.filterValues { !it.cancelling }
                val cancels = toCancel.keys.map { reqId -> AdaptiveEffect.CancelTrial(reqId, "winner_ready") }
                val marked = current.inFlight.mapValues { (_, v) ->
                    v.copy(cancelling = true, cancelledByWinner = true)
                }
                val waiting = current.copy(
                    inFlight = marked,
                    awaitingCleanupForAdmit = true,
                )
                return AdaptiveTransition(waiting, prefixEffects + cancels)
            }
            return tryAdmitPendingWinner(current, nowElapsedMs, prefixEffects)
        }

        // Spec 7.3(4): if a verified winner is already ready while waiting on control probe,
        // cancel any remaining in-flight/staggered trials without penalizing them.
        if (validWinner != null && current.inFlight.values.any { !it.cancelling }) {
            val toCancel = current.inFlight.filterValues { !it.cancelling }
            val cancels = toCancel.keys.map { reqId -> AdaptiveEffect.CancelTrial(reqId, "winner_ready") }
            val marked = current.inFlight.mapValues { (_, v) ->
                v.copy(cancelling = true, cancelledByWinner = true)
            }
            return AdaptiveTransition(current.copy(inFlight = marked), prefixEffects + cancels)
        }

        // Still waiting on trials or control probe.
        if (current.inFlight.isNotEmpty() || current.controlProbeRequestId != null) {
            return AdaptiveTransition(current, prefixEffects)
        }

        // B-11: NEEDS_NATIVE after confirmed Xray cleanup requires a separate verified native attempt
        // with fresh policy, network, and budget checks (and H+H exclusion via CandidatePlanner).
        if (current.waveHadNeedsNative &&
            (current.held || current.controlConfirmedFailure) &&
            current.linkUsable &&
            !current.dozing
        ) {
            val followUpState = current.copy(
                waveHadNeedsNative = false,
                controlConfirmedFailure = false,
                pendingWinner = null,
                awaitingCleanupForAdmit = false,
            )
            return tryStartWaveOrWait(followUpState, nowElapsedMs, prefixEffects)
        }

        // Wave finished with no usable winner -> BACKOFF.
        val nextLedger = current.ledger.recordEmptyWave(
            nowElapsedMs = nowElapsedMs,
            screenOffOrPowerSave = current.screenOffOrPowerSave,
            jitterFraction = jitter(),
        )
        val eligibleAt = maxOf(
            nextLedger.nextWaveAtElapsedMs,
            nextLedger.nextProbeAllowedAt(nowElapsedMs, current.screenOffOrPowerSave),
            nextLedger.nextSwitchAllowedAt(nowElapsedMs),
        )
        val reason = if (!nextLedger.canSwitch(nowElapsedMs) ||
            !nextLedger.canLaunchProbe(nowElapsedMs, current.screenOffOrPowerSave)
        ) {
            AdaptiveReason.BUDGET
        } else {
            AdaptiveReason.PATH_FAILURE
        }
        val next = current.copy(
            phase = AdaptivePhase.BACKOFF,
            reason = reason,
            controlConfirmedFailure = false,
            pendingWinner = null,
            awaitingCleanupForAdmit = false,
            waveHadNeedsNative = false,
            nextRetryAtElapsedMs = eligibleAt,
            ledger = nextLedger,
        )
        return AdaptiveTransition(
            next,
            prefixEffects + listOf(AdaptiveEffect.WakeAt(eligibleAt), publishEffect(next)),
        )
    }

    private fun tryAdmitPendingWinner(
        state: AdaptiveState,
        nowElapsedMs: Long,
        prefixEffects: List<AdaptiveEffect>,
    ): AdaptiveTransition {
        val winner = state.pendingWinner
        if (winner == null ||
            nowElapsedMs - winner.finishedElapsedMs > WINNER_FRESHNESS_MS ||
            (winner.candidate.expiresElapsedMs != null && nowElapsedMs >= winner.candidate.expiresElapsedMs)
        ) {
            val dropped = state.copy(pendingWinner = null, awaitingCleanupForAdmit = false)
            return checkWinnerOrWaveCompletion(dropped, nowElapsedMs, prefixEffects)
        }

        val switchDue = state.ledger.nextSwitchAllowedAt(nowElapsedMs)
        if (switchDue > nowElapsedMs) {
            val next = state.copy(
                phase = AdaptivePhase.BACKOFF,
                reason = AdaptiveReason.BUDGET,
                pendingWinner = null,
                awaitingCleanupForAdmit = false,
                waveHadNeedsNative = false,
                nextRetryAtElapsedMs = switchDue,
            )
            return AdaptiveTransition(
                next,
                prefixEffects + listOf(AdaptiveEffect.WakeAt(switchDue), publishEffect(next)),
            )
        }

        if (dryRunSwitch) {
            val nextLedger = state.ledger.recordEmptyWave(
                nowElapsedMs = nowElapsedMs,
                screenOffOrPowerSave = state.screenOffOrPowerSave,
                jitterFraction = jitter(),
            )
            val eligibleAt = maxOf(
                nextLedger.nextWaveAtElapsedMs,
                nextLedger.nextProbeAllowedAt(nowElapsedMs, state.screenOffOrPowerSave),
                nextLedger.nextSwitchAllowedAt(nowElapsedMs),
            )
            val next = state.copy(
                phase = AdaptivePhase.BACKOFF,
                reason = AdaptiveReason.PATH_FAILURE,
                pendingWinner = null,
                awaitingCleanupForAdmit = false,
                waveHadNeedsNative = false,
                controlProbeRequestId = null,
                controlConfirmedFailure = false,
                nextRetryAtElapsedMs = eligibleAt,
                ledger = nextLedger,
            )
            return AdaptiveTransition(
                next,
                prefixEffects + listOf(
                    AdaptiveEffect.WouldSwitch(winner.candidate, winner.requestId),
                    AdaptiveEffect.WakeAt(eligibleAt),
                    publishEffect(next),
                ),
            )
        }

        val updatedLedger = state.ledger.recordSwitchAdmitted(nowElapsedMs)
        val next = state.copy(
            phase = AdaptivePhase.SWITCH,
            reason = AdaptiveReason.NONE,
            pendingWinner = null,
            awaitingCleanupForAdmit = false,
            waveHadNeedsNative = false,
            controlProbeRequestId = null,
            controlConfirmedFailure = false,
            nextRetryAtElapsedMs = 0L,
            ledger = updatedLedger,
            preSwitchLedger = state.ledger,
        )
        return AdaptiveTransition(
            next,
            prefixEffects + listOf(
                AdaptiveEffect.Admit(winner.candidate, winner.requestId, winner.finishedElapsedMs, winner.launchContext),
                publishEffect(next),
            ),
        )
    }

    private fun tryStartWaveOrWait(
        state: AdaptiveState,
        nowElapsedMs: Long,
        prefixEffects: List<AdaptiveEffect>,
    ): AdaptiveTransition {
        if (!state.linkUsable || state.dozing) {
            val next = state.copy(
                phase = AdaptivePhase.WAIT_LINK,
                reason = if (state.dozing) AdaptiveReason.IDLE else AdaptiveReason.NO_LINK,
                nextRetryAtElapsedMs = 0L,
            )
            return AdaptiveTransition(next, prefixEffects + publishEffect(next))
        }

        val waveDue = state.ledger.nextWaveAllowedAt(state.screenOffOrPowerSave)
        val probeDue = state.ledger.nextProbeAllowedAt(nowElapsedMs, state.screenOffOrPowerSave)
        val switchDue = state.ledger.nextSwitchAllowedAt(nowElapsedMs)
        val eligibleAt = maxOf(
            waveDue,
            probeDue,
            switchDue,
            state.linkStableAtElapsedMs,
        )
        if (nowElapsedMs < eligibleAt) {
            val reason = if (switchDue > nowElapsedMs || probeDue > nowElapsedMs) {
                AdaptiveReason.BUDGET
            } else {
                state.reason
            }
            val updatedLedger = if (waveDue != state.ledger.nextWaveAtElapsedMs) {
                state.ledger.copy(nextWaveAtElapsedMs = waveDue)
            } else {
                state.ledger
            }
            val next = state.copy(
                phase = AdaptivePhase.BACKOFF,
                reason = reason,
                nextRetryAtElapsedMs = eligibleAt,
                ledger = updatedLedger,
            )
            return AdaptiveTransition(
                next,
                prefixEffects + listOf(AdaptiveEffect.WakeAt(eligibleAt), publishEffect(next)),
            )
        }

        var workingLedger = state.ledger
        var wave = planWave(state, nowElapsedMs)
        if (wave.passExhausted) {
            // Clear only pass set, keep penalties, budgets and group pointer, then re-plan.
            workingLedger = workingLedger.clearPassOnly(wave.nextGroupIndex)
            wave = planWave(state.copy(ledger = workingLedger), nowElapsedMs)
        } else {
            workingLedger = workingLedger.copy(nextGroupIndex = wave.nextGroupIndex)
        }

        if (wave.candidates.isEmpty()) {
            val workingWaveDue = workingLedger.nextWaveAllowedAt(state.screenOffOrPowerSave)
            val wakeAt = if (!wave.anyEligibleInScope) {
                nowElapsedMs + SearchLedger.EMPTY_LIBRARY_RECHECK_MS
            } else {
                val baseWait = wave.earliestUnblockAtMs ?: (nowElapsedMs + SearchLedger.EMPTY_LIBRARY_RECHECK_MS)
                maxOf(baseWait, workingWaveDue, probeDue, switchDue)
            }
            val reason = wave.failureReason
                ?: if (!wave.anyEligibleInScope) AdaptiveReason.NO_CANDIDATES else AdaptiveReason.BUDGET
            val next = state.copy(
                phase = AdaptivePhase.BACKOFF,
                reason = reason,
                nextRetryAtElapsedMs = wakeAt,
                ledger = workingLedger,
            )
            return AdaptiveTransition(
                next,
                prefixEffects + listOf(AdaptiveEffect.WakeAt(wakeAt), publishEffect(next)),
            )
        }

        var reqId = state.nextRequestId
        val effects = mutableListOf<AdaptiveEffect>()
        effects.addAll(prefixEffects)

        var controlReqId: Long? = null
        if (!state.held) {
            controlReqId = reqId++
            effects.add(AdaptiveEffect.ProbeCurrent(controlReqId, isControlProbe = true))
        }

        val remainingBudget = workingLedger.remainingProbeBudget(nowElapsedMs, state.screenOffOrPowerSave)
        if (remainingBudget <= 0) {
            val workingWaveDue = workingLedger.nextWaveAllowedAt(state.screenOffOrPowerSave)
            val wakeAt = maxOf(probeDue, switchDue, workingWaveDue)
            val next = state.copy(
                phase = AdaptivePhase.BACKOFF,
                reason = AdaptiveReason.BUDGET,
                nextRetryAtElapsedMs = wakeAt,
                ledger = workingLedger,
            )
            return AdaptiveTransition(
                next,
                prefixEffects + listOf(AdaptiveEffect.WakeAt(wakeAt), publishEffect(next)),
            )
        }
        val boundedCandidates = wave.candidates.take(remainingBudget)
        val inFlight = LinkedHashMap<Long, ActiveTrial>()
        var attempts = state.attemptCount
        boundedCandidates.forEachIndexed { idx, candidate ->
            val trialReqId = reqId++
            workingLedger = workingLedger.reserveProbeLaunch(trialReqId, candidate.key)
            inFlight[trialReqId] = ActiveTrial(trialReqId, candidate)
            attempts++
            val staggerMs = if (idx == 0) 0L else SECOND_SLOT_STAGGER_MS
            effects.add(AdaptiveEffect.LaunchTrial(candidate, trialReqId, staggerMs))
        }

        val next = state.copy(
            phase = AdaptivePhase.SEARCH,
            reason = if (state.held) AdaptiveReason.PATH_FAILURE else state.reason,
            controlProbeRequestId = controlReqId,
            controlConfirmedFailure = false,
            inFlight = inFlight,
            pendingWinner = null,
            awaitingCleanupForAdmit = false,
            waveHadNeedsNative = false,
            waveIndex = state.waveIndex + 1,
            attemptCount = attempts,
            nextRetryAtElapsedMs = 0L,
            nextRequestId = reqId,
            ledger = workingLedger,
        )
        effects.add(publishEffect(next))
        return AdaptiveTransition(next, effects)
    }

    private fun cancelAllTrials(state: AdaptiveState, reason: String): List<AdaptiveEffect> =
        state.inFlight.keys.map { reqId -> AdaptiveEffect.CancelTrial(reqId, reason) }

    private fun publishEffect(state: AdaptiveState) = AdaptiveEffect.Publish(
        phase = state.phase,
        reason = state.reason,
        strategy = state.strategy,
        attemptCount = state.attemptCount,
        nextRetryAtElapsedMs = state.nextRetryAtElapsedMs,
        trafficHeld = state.trafficHeld,
    )

    companion object {
        const val CONFIRM_MIN_DELAY_MS = 3_000L
        const val CONFIRM_MAX_WINDOW_MS = 30_000L
        const val VERIFY_INITIAL_DELAY_MS = 1_500L
        const val WINNER_FRESHNESS_MS = 8_000L
        const val SECOND_SLOT_STAGGER_MS = 400L
        const val HELD_ADMIT_REJECT_RETRY_MS = 1_000L
    }
}
