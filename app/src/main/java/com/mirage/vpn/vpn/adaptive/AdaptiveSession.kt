package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.BuildConfig
import com.mirage.vpn.data.ADAPTIVE_CONSENT_SCHEMA_VERSION
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AdaptiveReason
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.CandidateKey
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.hasAutoNativeHy2Consent
import com.mirage.vpn.data.hasDualSlotConsent
import com.mirage.vpn.data.hasExperimentsConsent
import com.mirage.vpn.vpn.SelectionScope

/**
 * Immutable snapshot of adaptive policy captured on manual START.
 * Expansions never apply mid-session; narrowing applies immediately (spec 5.2).
 */
internal data class AdaptivePolicySnapshot(
    val adaptiveRecovery: Boolean,
    val autoFailoverEnabled: Boolean,
    val adaptiveOtherGroups: Boolean,
    val adaptiveExperiments: Boolean,
    val hy2ViaXray: Boolean,
    val resetGeneration: Long,
    val effectiveSettingsDigest: String,
    val adaptiveRemember: Boolean = true,
    val adaptiveCarrierHint: Boolean = false,
    val dualSlotConsent: Boolean = false,
    val autoNativeHy2Consent: Boolean = false,
    val selectionScope: SelectionScope = SelectionScope(),
) {
    fun narrowWith(current: AppSettings): AdaptivePolicySnapshot {
        val nextRecovery = adaptiveRecovery && current.adaptiveRecovery
        val nextFailover = autoFailoverEnabled && current.autoFailoverEnabled
        val nextOtherGroups = adaptiveOtherGroups && current.adaptiveOtherGroups && nextFailover
        val nextExperiments = nextRecovery && adaptiveExperiments && current.hasExperimentsConsent()
        val nextDualSlot = nextRecovery && dualSlotConsent && current.hasDualSlotConsent()
        val nextAutoNativeHy2 = nextRecovery && autoNativeHy2Consent && current.hasAutoNativeHy2Consent()
        val nextRemember = adaptiveRemember && current.adaptiveRemember
        val nextCarrierHint = adaptiveCarrierHint && current.adaptiveCarrierHint && nextRemember
        val anyConsent = nextExperiments || nextDualSlot || nextAutoNativeHy2
        val effective = current.copy(
            adaptiveRecovery = nextRecovery,
            autoFailoverEnabled = nextFailover,
            adaptiveOtherGroups = nextOtherGroups,
            adaptiveExperiments = nextExperiments,
            adaptiveConsentVersion = if (anyConsent) ADAPTIVE_CONSENT_SCHEMA_VERSION else 0,
            adaptiveDualSlotConsent = nextDualSlot,
            adaptiveAutoNativeHy2Consent = nextAutoNativeHy2,
            adaptiveExperimentsConsent = nextExperiments,
            adaptiveRemember = nextRemember,
            adaptiveCarrierHint = nextCarrierHint,
        )
        return AdaptivePolicySnapshot(
            adaptiveRecovery = nextRecovery,
            autoFailoverEnabled = nextFailover,
            adaptiveOtherGroups = nextOtherGroups,
            adaptiveExperiments = nextExperiments,
            hy2ViaXray = hy2ViaXray,
            resetGeneration = current.adaptiveResetGeneration,
            effectiveSettingsDigest = AttemptToken.settingsDigest(effective),
            adaptiveRemember = nextRemember,
            adaptiveCarrierHint = nextCarrierHint,
            dualSlotConsent = nextDualSlot,
            autoNativeHy2Consent = nextAutoNativeHy2,
            selectionScope = selectionScope,
        )
    }

    fun toEffectiveSettings(current: AppSettings): AppSettings {
        val nextRecovery = adaptiveRecovery && current.adaptiveRecovery
        val nextFailover = autoFailoverEnabled && current.autoFailoverEnabled
        val nextOtherGroups = adaptiveOtherGroups && current.adaptiveOtherGroups && nextFailover
        val nextExperiments = nextRecovery && adaptiveExperiments && current.hasExperimentsConsent()
        val nextDualSlot = nextRecovery && dualSlotConsent && current.hasDualSlotConsent()
        val nextAutoNativeHy2 = nextRecovery && autoNativeHy2Consent && current.hasAutoNativeHy2Consent()
        val nextRemember = adaptiveRemember && current.adaptiveRemember
        val nextCarrierHint = adaptiveCarrierHint && current.adaptiveCarrierHint && nextRemember
        val anyConsent = nextExperiments || nextDualSlot || nextAutoNativeHy2
        return current.copy(
            adaptiveRecovery = nextRecovery,
            autoFailoverEnabled = nextFailover,
            adaptiveOtherGroups = nextOtherGroups,
            adaptiveExperiments = nextExperiments,
            adaptiveConsentVersion = if (anyConsent) ADAPTIVE_CONSENT_SCHEMA_VERSION else 0,
            adaptiveDualSlotConsent = nextDualSlot,
            adaptiveAutoNativeHy2Consent = nextAutoNativeHy2,
            adaptiveExperimentsConsent = nextExperiments,
            hy2ViaXray = hy2ViaXray,
            adaptiveRemember = nextRemember,
            adaptiveCarrierHint = nextCarrierHint,
        )
    }

    fun toEffectivePolicy(
        isDebugBuild: Boolean = BuildConfig.DEBUG,
        configuredMaxSlots: Int = AdaptiveRuntimeFeatures.maxProbeSlots,
        nativeHy2GateEnabled: Boolean = AdaptiveRuntimeFeatures.automaticNativeHy2Enabled,
        nativeNonBaseGateEnabled: Boolean = AdaptiveRuntimeFeatures.automaticNativeNonBaseEnabled,
    ): AdaptiveEffectivePolicy {
        val recoveryAllowed = com.mirage.vpn.data.AdaptiveFeatures.enabled && adaptiveRecovery
        val failover = autoFailoverEnabled
        val otherGroups = failover && adaptiveOtherGroups
        val remember = adaptiveRemember
        val carrierHint = remember && adaptiveCarrierHint
        val experiments = recoveryAllowed &&
            (isDebugBuild || com.mirage.vpn.data.AdaptiveFeatures.approvedExperiments.isNotEmpty()) &&
            adaptiveExperiments
        val dualSlot = isDebugBuild && recoveryAllowed && configuredMaxSlots >= 2 && dualSlotConsent
        val autoNativeHy2 = isDebugBuild && recoveryAllowed && nativeHy2GateEnabled && autoNativeHy2Consent
        val autoNativeNonBase = autoNativeHy2 && isDebugBuild && nativeNonBaseGateEnabled
        val effectiveMaxSlots = if (dualSlot) configuredMaxSlots.coerceIn(1, 2) else 1
        return AdaptiveEffectivePolicy(
            adaptiveRecovery = recoveryAllowed,
            autoFailoverEnabled = failover,
            adaptiveOtherGroups = otherGroups,
            adaptiveRemember = remember,
            adaptiveCarrierHint = carrierHint,
            experimentsAllowed = experiments,
            dualSlotAllowed = dualSlot,
            autoNativeHy2Allowed = autoNativeHy2,
            autoNativeNonBaseAllowed = autoNativeNonBase,
            hy2ViaXray = hy2ViaXray,
            resetGeneration = resetGeneration,
            maxProbeSlots = effectiveMaxSlots,
        )
    }

    companion object {
        fun capture(settings: AppSettings): AdaptivePolicySnapshot {
            val recovery = settings.adaptiveRecovery
            val failover = settings.autoFailoverEnabled
            val otherGroups = failover && settings.adaptiveOtherGroups
            val experiments = recovery && settings.hasExperimentsConsent()
            val dualSlot = recovery && settings.hasDualSlotConsent()
            val autoNativeHy2 = recovery && settings.hasAutoNativeHy2Consent()
            val remember = settings.adaptiveRemember
            val carrierHint = remember && settings.adaptiveCarrierHint
            val anyConsent = experiments || dualSlot || autoNativeHy2
            val effective = settings.copy(
                adaptiveRecovery = recovery,
                autoFailoverEnabled = failover,
                adaptiveOtherGroups = otherGroups,
                adaptiveExperiments = experiments,
                adaptiveConsentVersion = if (anyConsent) ADAPTIVE_CONSENT_SCHEMA_VERSION else 0,
                adaptiveDualSlotConsent = dualSlot,
                adaptiveAutoNativeHy2Consent = autoNativeHy2,
                adaptiveExperimentsConsent = experiments,
                adaptiveRemember = remember,
                adaptiveCarrierHint = carrierHint,
            )
            return AdaptivePolicySnapshot(
                adaptiveRecovery = recovery,
                autoFailoverEnabled = failover,
                adaptiveOtherGroups = otherGroups,
                adaptiveExperiments = experiments,
                hy2ViaXray = effective.hy2ViaXray,
                resetGeneration = effective.adaptiveResetGeneration,
                effectiveSettingsDigest = AttemptToken.settingsDigest(effective),
                adaptiveRemember = remember,
                adaptiveCarrierHint = carrierHint,
                dualSlotConsent = dualSlot,
                autoNativeHy2Consent = autoNativeHy2,
                selectionScope = SelectionScope(settings),
            )
        }
    }
}

internal data class PolicyNarrowOutcome(
    val policy: AdaptivePolicySnapshot,
    val narrowed: Boolean,
    val disabledNow: Boolean,
    val scopeNarrowed: Boolean = false,
    val resetChanged: Boolean = false,
)

internal data class WouldSwitchRecord(
    val sessionEpoch: Long,
    val ownerEpoch: Long,
    val activeProfileId: String,
    val candidate: PlannedCandidate,
    val requestId: Long,
    val decidedAtElapsedMs: Long,
) {
    override fun toString(): String =
        "WouldSwitchRecord(session=$sessionEpoch, owner=$ownerEpoch, req=$requestId, candidate=$candidate)"
}

internal data class AdaptivePublishedStatus(
    val active: Boolean,
    val phase: AdaptivePhase,
    val reason: AdaptiveReason,
    val strategy: StrategyId,
    val attemptCount: Int,
    val nextRetryAtElapsedMs: Long,
    val trafficHeld: Boolean,
)

/**
 * Holds immutable adaptive state snapshots across internal reconnects while
 * strictly isolating manual START / STOP boundaries and consumer ownership epochs (spec 5.1, 5.2).
 */
internal class AdaptiveSession {
    private val lock = Any()

    @Volatile
    private var currentSessionEpoch: Long = 0L

    @Volatile
    private var currentOwnerEpoch: Long = 0L

    @Volatile
    private var currentPolicyRevision: Long = 0L

    @Volatile
    private var currentResetRevision: Long = 0L

    @Volatile
    private var startedAsAdaptive: Boolean = false

    @Volatile
    private var policySnapshot: AdaptivePolicySnapshot? = null

    @Volatile
    private var currentState: AdaptiveState = AdaptiveState()

    @Volatile
    private var recordedWouldSwitches: List<WouldSwitchRecord> = emptyList()

    @Volatile
    private var currentExpectedSelectedId: String? = null

    @Volatile
    private var currentExpectedSourceFp: String = ""

    private data class CommittedSlotLaunch(
        val requestId: Long,
        val startedElapsedMs: Long,
    )

    private val sessionCommittedLaunches = LinkedHashMap<Long, CommittedSlotLaunch>()

    val sessionEpoch: Long
        get() = currentSessionEpoch

    val ownerEpoch: Long
        get() = currentOwnerEpoch

    val policyRevision: Long
        get() = currentPolicyRevision

    val resetRevision: Long
        get() = currentResetRevision

    /**
     * True if the current VPN session was started in adaptive mode.
     * Remains true even if the user later narrows `adaptiveRecovery` to false mid-session,
     * preventing legacy failover from activating mid-incident (spec 5.2).
     */
    val isSessionAdaptive: Boolean
        get() = startedAsAdaptive

    /**
     * True only while the session originated as adaptive AND search authority has not
     * been revoked mid-session (`adaptiveRecovery == true` and phase != `OFF`).
     * Once false, regular monitoring may continue applying fresh rounds according to
     * its own settings while legacy failover remains suppressed (N05 / spec 5.2).
     */
    val isSearchAuthorized: Boolean
        get() = synchronized(lock) {
            startedAsAdaptive &&
                policySnapshot?.adaptiveRecovery == true &&
                currentState.phase != AdaptivePhase.OFF
        }

    val policy: AdaptivePolicySnapshot?
        get() = policySnapshot

    val state: AdaptiveState
        get() = currentState

    val wouldSwitches: List<WouldSwitchRecord>
        get() = recordedWouldSwitches

    val expectedSelectedProfileId: String?
        get() = currentExpectedSelectedId

    val expectedSourceFingerprint: String
        get() = currentExpectedSourceFp

    fun startManualSession(
        rootProfileId: String,
        rootGroupId: String,
        activeProfileId: String,
        activeKey: CandidateKey,
        settings: AppSettings,
        linkUsable: Boolean,
        linkValidated: Boolean,
        linkEpoch: Long,
        linkStableAtElapsedMs: Long,
        screenOffOrPowerSave: Boolean = false,
        controller: AdaptiveController = AdaptiveController(planWave = { _, _ ->
            PlannedWave(emptyList(), 0, false, null, false)
        }),
        nowElapsedMs: Long = 0L,
        initialSelectedProfileId: String? = settings.selectedProfileId ?: rootProfileId,
        initialSourceFingerprint: String = activeKey.fingerprint,
    ): AdaptiveState = synchronized(lock) {
        currentSessionEpoch++
        currentOwnerEpoch++
        currentPolicyRevision++
        currentResetRevision = 0L
        val captured = AdaptivePolicySnapshot.capture(settings)
        startedAsAdaptive = captured.adaptiveRecovery
        policySnapshot = captured
        recordedWouldSwitches = emptyList()
        sessionCommittedLaunches.clear()
        currentExpectedSelectedId = initialSelectedProfileId
        currentExpectedSourceFp = initialSourceFingerprint
        val transition = controller.reduce(
            state = AdaptiveState(),
            event = AdaptiveEvent.StartSession(
                sessionEpoch = currentSessionEpoch,
                ownerEpoch = currentOwnerEpoch,
                rootProfileId = rootProfileId,
                rootGroupId = rootGroupId,
                activeProfileId = activeProfileId,
                activeKey = activeKey,
                adaptiveAllowed = captured.adaptiveRecovery,
                linkUsable = linkUsable,
                linkValidated = linkValidated,
                linkEpoch = linkEpoch,
                linkStableAtElapsedMs = linkStableAtElapsedMs,
                screenOffOrPowerSave = screenOffOrPowerSave,
            ),
            nowElapsedMs = nowElapsedMs,
        )
        currentState = transition.state
        transition.state
    }

    /**
     * Transfers consumer ownership (e.g., new `startConnectionMonitor` after internal start).
     * Increments `ownerEpoch` and clears any active search/control requests owned by the previous
     * consumer so the new owner never stalls on orphaned in-flight state.
     */
    fun transferOwnership(): Long = synchronized(lock) {
        currentOwnerEpoch++
        val prev = currentState
        val wasSearch = prev.phase == AdaptivePhase.SEARCH
        val nextPhase = if (wasSearch) {
            when {
                !prev.linkUsable || prev.dozing -> AdaptivePhase.WAIT_LINK
                prev.held -> AdaptivePhase.HELD
                prev.awaitingVerification -> AdaptivePhase.VERIFY
                else -> AdaptivePhase.WATCH
            }
        } else {
            prev.phase
        }
        val nextReason = when {
            wasSearch && nextPhase == AdaptivePhase.WAIT_LINK ->
                if (prev.dozing) AdaptiveReason.IDLE else AdaptiveReason.NO_LINK
            wasSearch && nextPhase == AdaptivePhase.WATCH ->
                if (prev.linkValidated) AdaptiveReason.NONE else AdaptiveReason.UNVALIDATED
            else -> prev.reason
        }
        val clearedLedger = if (prev.ledger.reservedLaunches.isNotEmpty()) {
            prev.ledger.clearProbeReservations()
        } else {
            prev.ledger
        }
        currentState = prev.copy(
            phase = nextPhase,
            reason = nextReason,
            ownerEpoch = currentOwnerEpoch,
            controlProbeRequestId = null,
            controlConfirmedFailure = false,
            inFlight = emptyMap(),
            pendingWinner = null,
            awaitingCleanupForAdmit = false,
            nextRetryAtElapsedMs = if (wasSearch) 0L else prev.nextRetryAtElapsedMs,
            ledger = clearedLedger,
        )
        currentOwnerEpoch
    }

    fun isOwnerCurrent(sessionEpoch: Long, ownerEpoch: Long): Boolean = synchronized(lock) {
        this.currentSessionEpoch == sessionEpoch && this.currentOwnerEpoch == ownerEpoch
    }

    fun updateState(expectedSessionEpoch: Long, expectedOwnerEpoch: Long, next: AdaptiveState): Boolean =
        commitState(expectedSessionEpoch, expectedOwnerEpoch, next) != null

    /**
     * Atomically commits [next] while preserving any physical slot acquisitions recorded
     * concurrently between `reduce()` and `updateState()` under the same `sessionEpoch`.
     * Returns the actually persisted state, or `null` if ownership/session changed.
     */
    fun commitState(
        expectedSessionEpoch: Long,
        expectedOwnerEpoch: Long,
        next: AdaptiveState,
    ): AdaptiveState? = synchronized(lock) {
        if (currentSessionEpoch != expectedSessionEpoch || currentOwnerEpoch != expectedOwnerEpoch) {
            return null
        }
        var merged = next
        for ((reqId, launch) in sessionCommittedLaunches) {
            if (reqId !in merged.ledger.committedLaunchIds) {
                val trial = merged.inFlight[reqId]
                merged = applyCommittedLaunchLocked(
                    st = merged,
                    requestId = reqId,
                    key = trial?.candidate?.key,
                    startedElapsedMs = launch.startedElapsedMs,
                )
            }
        }
        for (reqId in merged.ledger.committedLaunchIds) {
            if (reqId !in sessionCommittedLaunches) {
                val ts = merged.ledger.probeStarts.lastOrNull() ?: 0L
                sessionCommittedLaunches[reqId] = CommittedSlotLaunch(reqId, ts)
            }
        }
        currentState = merged
        merged
    }

    /**
     * Atomically records a confirmed physical slot acquisition for [requestId] in [expectedSessionEpoch].
     *
     * - Rejects stale callbacks from any prior session (`sessionEpoch` mismatch).
     * - Idempotent per `requestId` (`committedLaunchIds`) so duplicate signals or later `TrialCompleted`
     *   never double-debit the budget.
     * - Preserves launch cost in the same session even if `inFlight` was already revoked by cancellation,
     *   policy narrowing, or `ownerEpoch` transfer, without assigning a false candidate penalty.
     * - Serialized with [commitState] / [updateState] via [lock] and [sessionCommittedLaunches] so a
     *   concurrent `reduce() -> updateState()` never overwrites a confirmed debit.
     */
    fun recordSlotAcquired(
        expectedSessionEpoch: Long,
        requestId: Long,
        candidateKey: CandidateKey?,
        startedElapsedMs: Long,
    ): Boolean = synchronized(lock) {
        if (currentSessionEpoch != expectedSessionEpoch) return false
        val st = currentState
        if (requestId in sessionCommittedLaunches || requestId in st.ledger.committedLaunchIds) {
            return false
        }
        val trial = st.inFlight[requestId]
        val effectiveKey = trial?.candidate?.key
        sessionCommittedLaunches[requestId] = CommittedSlotLaunch(requestId, startedElapsedMs)
        currentState = applyCommittedLaunchLocked(st, requestId, effectiveKey, startedElapsedMs)
        true
    }

    private fun applyCommittedLaunchLocked(
        st: AdaptiveState,
        requestId: Long,
        key: CandidateKey?,
        startedElapsedMs: Long,
    ): AdaptiveState {
        val nextLedger = st.ledger.commitProbeLaunch(requestId, key, startedElapsedMs)
        val trial = st.inFlight[requestId]
        val nextInFlight = if (trial != null && !trial.launchCommitted) {
            st.inFlight + (requestId to trial.copy(launchCommitted = true))
        } else {
            st.inFlight
        }
        val nextPreSwitchLedger = st.preSwitchLedger?.commitProbeLaunch(
            requestId = requestId,
            key = null,
            startedElapsedMs = startedElapsedMs,
        )
        return st.copy(
            inFlight = nextInFlight,
            ledger = nextLedger,
            preSwitchLedger = nextPreSwitchLedger,
        )
    }

    fun narrowPolicy(currentSettings: AppSettings): PolicyNarrowOutcome? = synchronized(lock) {
        val prev = policySnapshot ?: return null
        val next = prev.narrowWith(currentSettings)
        val disabledNow = prev.adaptiveRecovery && !next.adaptiveRecovery
        val scopeNarrowed = next.autoFailoverEnabled != prev.autoFailoverEnabled ||
            next.adaptiveOtherGroups != prev.adaptiveOtherGroups ||
            next.adaptiveExperiments != prev.adaptiveExperiments ||
            next.dualSlotConsent != prev.dualSlotConsent ||
            next.autoNativeHy2Consent != prev.autoNativeHy2Consent
        val rememberNarrowed = next.adaptiveRemember != prev.adaptiveRemember ||
            next.adaptiveCarrierHint != prev.adaptiveCarrierHint
        val resetChanged = next.resetGeneration != prev.resetGeneration
        val narrowed = disabledNow || scopeNarrowed || resetChanged
        if (narrowed || rememberNarrowed) {
            policySnapshot = next
        }
        if (narrowed) {
            currentPolicyRevision++
            if (resetChanged) {
                currentResetRevision++
            }
        }
        PolicyNarrowOutcome(
            policy = next,
            narrowed = narrowed,
            disabledNow = disabledNow,
            scopeNarrowed = scopeNarrowed,
            resetChanged = resetChanged,
        )
    }

    fun recordWouldSwitch(record: WouldSwitchRecord): Boolean = synchronized(lock) {
        if (currentSessionEpoch != record.sessionEpoch || currentOwnerEpoch != record.ownerEpoch) {
            return false
        }
        recordedWouldSwitches = recordedWouldSwitches + record
        true
    }

    /**
     * Atomically debits the switch budget and transfers ownership when `commands.adopt` succeeds,
     * invalidating all previous consumer requests and late callbacks (spec 5.1, 8.2).
     */
    fun markSwitchAdopted(
        expectedSessionEpoch: Long,
        expectedOwnerEpoch: Long,
        nowElapsedMs: Long,
    ): Long? = synchronized(lock) {
        if (currentSessionEpoch != expectedSessionEpoch || currentOwnerEpoch != expectedOwnerEpoch) {
            return null
        }
        currentOwnerEpoch++
        val baseLedger = currentState.preSwitchLedger ?: currentState.ledger
        val debitedLedger = if (currentState.preSwitchLedger != null) {
            baseLedger.recordSwitchAdmitted(nowElapsedMs)
        } else {
            currentState.ledger
        }
        currentState = currentState.copy(
            phase = AdaptivePhase.SWITCH,
            reason = AdaptiveReason.NONE,
            ownerEpoch = currentOwnerEpoch,
            pendingWinner = null,
            awaitingCleanupForAdmit = false,
            controlProbeRequestId = null,
            controlConfirmedFailure = false,
            inFlight = emptyMap(),
            nextRetryAtElapsedMs = 0L,
            ledger = debitedLedger,
            preSwitchLedger = null,
        )
        currentOwnerEpoch
    }

    /**
     * Transitions the session out of REPAIR into VERIFY after a full profile reconnect
     * (`Repair.PROFILE` -> `isInternalReconnect = true`) succeeds on the existing session.
     */
    fun markRepairSucceeded(
        expectedSessionEpoch: Long,
        nowElapsedMs: Long,
    ): AdaptiveState? = synchronized(lock) {
        if (currentSessionEpoch != expectedSessionEpoch) return null
        if (currentState.phase != AdaptivePhase.REPAIR) return currentState
        val controller = AdaptiveController(planWave = { _, _ ->
            PlannedWave(emptyList(), 0, false, null, false)
        })
        val transition = controller.reduce(
            state = currentState,
            event = AdaptiveEvent.RepairFinished(repaired = true),
            nowElapsedMs = nowElapsedMs,
        )
        currentState = transition.state
        transition.state
    }

    /**
     * Transitions the session from SWITCH to VERIFY after the new core and HEV bridge start
     * while preserving the existing TUN fd (spec 7.2, 8.2).
     */
    fun markSwitchSucceeded(
        expectedSessionEpoch: Long,
        newActiveProfileId: String,
        newActiveKey: CandidateKey,
        nowElapsedMs: Long,
    ): AdaptiveState? = synchronized(lock) {
        if (currentSessionEpoch != expectedSessionEpoch) return null
        val controller = AdaptiveController(planWave = { _, _ ->
            PlannedWave(emptyList(), 0, false, null, false)
        })
        val transition = controller.reduce(
            state = currentState,
            event = AdaptiveEvent.SwitchResult(
                succeeded = true,
                tunAlive = true,
                cleanupConfirmed = true,
                newActiveProfileId = newActiveProfileId,
                newActiveKey = newActiveKey,
            ),
            nowElapsedMs = nowElapsedMs,
        )
        currentState = transition.state
        transition.state
    }

    /**
     * Transitions the session out of SWITCH when the post-adopt start fails (spec 8.2, 08b, 08c).
     * Does not run candidate planning here; [HeldSearch] owns wave execution once started.
     */
    fun markSwitchFailed(
        expectedSessionEpoch: Long,
        tunAlive: Boolean,
        cleanupConfirmed: Boolean,
        failedKey: CandidateKey?,
        nowElapsedMs: Long,
    ): AdaptiveState? = synchronized(lock) {
        if (currentSessionEpoch != expectedSessionEpoch) return null
        val prev = currentState
        val updatedLedger = if (failedKey != null) {
            prev.ledger.recordAbandonedOrUnconfirmedKey(failedKey, nowElapsedMs)
        } else {
            prev.ledger
        }
        val next = when {
            !cleanupConfirmed -> prev.copy(
                phase = AdaptivePhase.BLOCKED_LOCAL,
                reason = AdaptiveReason.CLEANUP,
                held = false,
                trafficHeld = false,
                firstFailure = null,
                controlProbeRequestId = null,
                controlConfirmedFailure = false,
                inFlight = emptyMap(),
                pendingWinner = null,
                awaitingCleanupForAdmit = false,
                nextRetryAtElapsedMs = 0L,
                ledger = updatedLedger,
                preSwitchLedger = null,
            )
            !tunAlive -> prev.copy(
                phase = AdaptivePhase.OFF,
                reason = AdaptiveReason.CLEANUP,
                held = false,
                trafficHeld = false,
                firstFailure = null,
                controlProbeRequestId = null,
                controlConfirmedFailure = false,
                inFlight = emptyMap(),
                pendingWinner = null,
                awaitingCleanupForAdmit = false,
                nextRetryAtElapsedMs = 0L,
                ledger = updatedLedger,
                preSwitchLedger = null,
            )
            else -> {
                val searchAllowed = policySnapshot?.adaptiveRecovery == true && prev.phase != AdaptivePhase.OFF
                val nextPhase = when {
                    !searchAllowed -> AdaptivePhase.OFF
                    prev.linkUsable && !prev.dozing -> AdaptivePhase.HELD
                    else -> AdaptivePhase.WAIT_LINK
                }
                val nextReason = if (!searchAllowed) AdaptiveReason.POLICY_CHANGED else AdaptiveReason.CLEANUP
                prev.copy(
                    phase = nextPhase,
                    reason = nextReason,
                    held = true,
                    trafficHeld = true,
                    firstFailure = null,
                    controlProbeRequestId = null,
                    controlConfirmedFailure = false,
                    inFlight = emptyMap(),
                    pendingWinner = null,
                    awaitingCleanupForAdmit = false,
                    nextRetryAtElapsedMs = 0L,
                    ledger = updatedLedger,
                    preSwitchLedger = null,
                )
            }
        }
        currentState = next
        next
    }

    /**
     * Transitions the session into held-TUN recovery or `BLOCKED_LOCAL` after `repair` calls `holdOrStop`
     * (spec 7.2, 8.2, 08c). Distinguishes clean `REPAIR_WAIT` (eligible for [HeldSearch]) from
     * `REPAIR_HOLD` (local budget exhausted) and unconfirmed cleanup (`BLOCKED_LOCAL`).
     */
    fun markRepairHeld(
        expectedSessionEpoch: Long,
        reason: HeldReason,
        tunAlive: Boolean,
        cleanupConfirmed: Boolean,
    ): AdaptiveState? = synchronized(lock) {
        if (currentSessionEpoch != expectedSessionEpoch) return null
        val prev = currentState
        val next = when {
            !tunAlive -> prev.copy(
                phase = AdaptivePhase.OFF,
                reason = reason.adaptiveReason,
                held = false,
                trafficHeld = false,
                firstFailure = null,
                controlProbeRequestId = null,
                controlConfirmedFailure = false,
                inFlight = emptyMap(),
                pendingWinner = null,
                awaitingCleanupForAdmit = false,
                nextRetryAtElapsedMs = 0L,
                preSwitchLedger = null,
            )
            !cleanupConfirmed || reason == HeldReason.CLEANUP_UNCONFIRMED -> prev.copy(
                phase = AdaptivePhase.BLOCKED_LOCAL,
                reason = AdaptiveReason.CLEANUP,
                held = false,
                trafficHeld = false,
                firstFailure = null,
                controlProbeRequestId = null,
                controlConfirmedFailure = false,
                inFlight = emptyMap(),
                pendingWinner = null,
                awaitingCleanupForAdmit = false,
                nextRetryAtElapsedMs = 0L,
                preSwitchLedger = null,
            )
            !reason.allowsHeldSearch -> prev.copy(
                phase = AdaptivePhase.BLOCKED_LOCAL,
                reason = reason.adaptiveReason,
                held = true,
                trafficHeld = true,
                firstFailure = null,
                controlProbeRequestId = null,
                controlConfirmedFailure = false,
                inFlight = emptyMap(),
                pendingWinner = null,
                awaitingCleanupForAdmit = false,
                nextRetryAtElapsedMs = 0L,
                preSwitchLedger = null,
            )
            else -> {
                val searchAllowed = policySnapshot?.adaptiveRecovery == true && prev.phase != AdaptivePhase.OFF
                val nextPhase = when {
                    !searchAllowed -> AdaptivePhase.OFF
                    prev.linkUsable && !prev.dozing -> AdaptivePhase.HELD
                    else -> AdaptivePhase.WAIT_LINK
                }
                val nextReason = when {
                    !searchAllowed -> AdaptiveReason.POLICY_CHANGED
                    nextPhase == AdaptivePhase.HELD -> AdaptiveReason.LOCAL
                    else -> reason.adaptiveReason
                }
                prev.copy(
                    phase = nextPhase,
                    reason = nextReason,
                    held = true,
                    trafficHeld = true,
                    firstFailure = null,
                    controlProbeRequestId = null,
                    controlConfirmedFailure = false,
                    inFlight = emptyMap(),
                    pendingWinner = null,
                    awaitingCleanupForAdmit = false,
                    nextRetryAtElapsedMs = 0L,
                    preSwitchLedger = null,
                )
            }
        }
        currentState = next
        next
    }

    /**
     * Updates the expected disk selection and source fingerprint ONLY after a confirmed
     * own promotion (`AdaptiveProfilePromoter.promoteIfUnchanged` returned `true`),
     * so a subsequent permitted transition B -> C is not rejected as a user selection change.
     */
    fun recordOwnPromotion(
        expectedSessionEpoch: Long,
        expectedOwnerEpoch: Long,
        promotedProfileId: String,
        promotedFingerprint: String,
    ): Boolean = synchronized(lock) {
        if (currentSessionEpoch != expectedSessionEpoch || currentOwnerEpoch != expectedOwnerEpoch) {
            return false
        }
        val activePolicy = policySnapshot ?: return false
        if (!activePolicy.adaptiveRecovery || !activePolicy.autoFailoverEnabled) {
            return false
        }
        currentExpectedSelectedId = promotedProfileId
        currentExpectedSourceFp = promotedFingerprint
        true
    }

    fun terminate() = synchronized(lock) {
        currentSessionEpoch++
        currentOwnerEpoch++
        currentPolicyRevision++
        currentResetRevision = 0L
        startedAsAdaptive = false
        policySnapshot = null
        sessionCommittedLaunches.clear()
        currentExpectedSelectedId = null
        currentExpectedSourceFp = ""
        currentState = AdaptiveState()
    }
}
