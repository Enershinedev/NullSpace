package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.core.adaptive.ProfileCapabilities
import com.mirage.vpn.data.AdaptiveHmac
import com.mirage.vpn.data.AdaptiveLibrarySnapshot
import com.mirage.vpn.data.AdaptiveOutcome
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AdaptiveReason
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.CandidateKey
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.vpn.FailoverPingContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal enum class MemoryPressure {
    NORMAL,
    CONSTRAINED,
    CRITICAL,
}

internal data class AdaptiveEnvironmentSnapshot(
    val settings: AppSettings,
    val linkEligibility: AdaptiveLinkEligibility,
    val linkSnapshot: AdaptiveLinkSnapshot,
    val dozing: Boolean,
    val screenOffOrPowerSave: Boolean,
    val libraryStamp: String?,
)

internal data class TrialExecutionResult(
    val outcome: AdaptiveOutcome,
    val finishedElapsedMs: Long,
    val slotAcquired: Boolean = (outcome != AdaptiveOutcome.BUSY &&
        outcome != AdaptiveOutcome.STALE &&
        outcome != AdaptiveOutcome.CANCELLED),
    val startedElapsedMs: Long? = null,
    val launchContext: TrialLaunchContext? = null,
    val actualEngine: EngineKind? = null,
)

/**
 * Effect executor and serialized event consumer for [AdaptiveController] inside `:vpn` (spec 5.1).
 *
 * - Owns a fixed-capacity (8) completion queue separated from conflated `monitorWake`.
 * - Enforces single-slot execution (08a), memory pressure gating, `ownerEpoch` isolation,
 *   and dry-run `WouldSwitch` reporting without touching TUN, HEV, or the active core.
 */
internal class AdaptiveRuntime(
    private val session: AdaptiveSession,
    private val sessionEpoch: Long,
    private val ownerEpoch: Long,
    private val scope: CoroutineScope,
    private val onWake: () -> Unit,
    private val readLibrary: () -> AdaptiveLibrarySnapshot,
    private val runControlProbe: suspend (requestId: Long) -> RoundEvidence,
    private val runTrial: suspend (candidate: PlannedCandidate, profile: VpnProfile, settings: AppSettings, requestId: Long) -> TrialExecutionResult,
    private val onPublish: (AdaptivePublishedStatus) -> Unit,
    private val onWouldSwitch: (WouldSwitchRecord) -> Unit = {},
    private val onAdmitSwitch: (candidate: PlannedCandidate, requestId: Long, trialFinishedElapsedMs: Long) -> Unit = { _, _, _ -> },
    private val onAdmitSwitchWithContext: ((candidate: PlannedCandidate, requestId: Long, trialFinishedElapsedMs: Long, launchContext: TrialLaunchContext?) -> Unit)? = null,
    private val onTimingEvent: (event: String, requestId: Long) -> Unit = { _, _ -> },
    private val computeHistoryRanks: (profiles: List<VpnProfile>, settings: AppSettings) -> Map<CandidateKey, Int> = { _, _ -> emptyMap() },
    private val onConfirmedDoubleFailure: () -> Unit = {},
    private val memoryPressure: () -> MemoryPressure = { MemoryPressure.NORMAL },
    private val isScreenOffOrPowerSave: (() -> Boolean)? = null,
    private val nativeHy2Allowed: () -> Boolean = { AdaptiveRuntimeFeatures.automaticNativeHy2Enabled },
    private val maxProbeSlots: () -> Int = { AdaptiveRuntimeFeatures.maxProbeSlots },
    private val probeCleanupState: () -> ProbeCleanupState = { ProbeCleanupState.CLEAN },
    private val nowElapsedMs: () -> Long,
    private val nowEpochSec: () -> Long = { System.currentTimeMillis() / 1000L },
    private val jitter: () -> Double = { java.util.concurrent.ThreadLocalRandom.current().nextDouble() },
    private val dryRunSwitch: Boolean = true,
) {
    private data class QueuedAdaptiveEvent(
        val ownerEpoch: Long,
        val event: AdaptiveEvent,
    )

    private val eventQueue = Channel<QueuedAdaptiveEvent>(capacity = EVENT_QUEUE_CAPACITY)
    private val ownerJob = SupervisorJob(scope.coroutineContext[Job])
    private val ownerScope = CoroutineScope(scope.coroutineContext + ownerJob)
    private val jobLock = Any()
    private val trialJobs = ConcurrentHashMap<Long, Job>()
    private val pendingTerminalRequests = HashSet<Long>()
    private val ownedRequestIds = ConcurrentHashMap.newKeySet<Long>()
    private val activeRequestKeys = ConcurrentHashMap<Long, CandidateKey>()
    private val acquiredSlotStarts = ConcurrentHashMap<Long, Long>()
    private val closed = AtomicBoolean(false)
    private val lastCleanupSignalledWave = AtomicInteger(-1)

    private var invalidationEpoch: Long = 0L
    private var pendingInvalidation: Boolean = false
    private var pendingDozeInvalidation: Boolean = false
    private var waveStaggerWaveIndex: Int = -1
    private var observedPolicyRevision: Long = session.policyRevision
    private var observedResetRevision: Long = session.resetRevision

    @Volatile
    private var pendingLocalRepair: Boolean = false

    @Volatile
    private var waveStaggerWake: CompletableDeferred<Unit>? = null

    @Volatile
    private var controlProbeJob: Job? = null

    @Volatile
    private var nextWakeAtElapsedMs: Long = Long.MAX_VALUE

    @Volatile
    private var lastPingNetworkType: PingNetworkType? = null

    @Volatile
    private var lastLibraryStamp: String? = null

    private val initialEnvState = session.state.takeIf { it.phase != AdaptivePhase.OFF }

    @Volatile
    private var lastEnvLinkUsable: Boolean? = initialEnvState?.linkUsable

    @Volatile
    private var lastEnvLinkValidated: Boolean? = initialEnvState?.linkValidated

    @Volatile
    private var lastEnvLinkReason: AdaptiveReason? = initialEnvState?.let {
        when {
            !it.linkUsable -> it.reason
            it.linkValidated -> AdaptiveReason.NONE
            else -> AdaptiveReason.UNVALIDATED
        }
    }

    @Volatile
    private var lastEnvLinkEpoch: Long? = initialEnvState?.linkEpoch

    @Volatile
    private var lastEnvDozing: Boolean? = initialEnvState?.dozing

    @Volatile
    private var lastEnvPowerSave: Boolean? = initialEnvState?.screenOffOrPowerSave

    private val controller = AdaptiveController(
        planWave = ::planNextWave,
        jitter = jitter,
        dryRunSwitch = dryRunSwitch,
    )

    val currentState: AdaptiveState
        get() = session.state

    fun isSearchInFlight(): Boolean {
        val st = session.state
        return st.phase == AdaptivePhase.SEARCH &&
            (st.inFlight.isNotEmpty() || st.controlProbeRequestId != null)
    }

    /**
     * Called from network / Doze / local-fault callbacks (spec 5.1).
     * Never mutates controller state in the callback; cancels active probe I/O,
     * preserves the invalidation flag until the next [syncEnvironment] pass, and wakes the consumer.
     */
    fun invalidateAndWake(doze: Boolean = false) {
        val toCancel = synchronized(jobLock) {
            invalidationEpoch++
            pendingInvalidation = true
            if (doze) {
                pendingDozeInvalidation = true
            }
            collectAndClearActiveJobsLocked()
        }
        for (job in toCancel) {
            job.cancel()
        }
        onWake()
    }

    /**
     * Synchronizes environment changes (policy narrowing, Doze, power state, excluded-UID link,
     * library stamp) inside the single monitor consumer loop.
     */
    fun syncEnvironment(env: AdaptiveEnvironmentSnapshot, nowMs: Long = nowElapsedMs()) {
        if (!isOwnerActive()) return

        val (hadInvalidation, hadDozeInvalidation) = synchronized(jobLock) {
            val inv = pendingInvalidation
            val dozeInv = pendingDozeInvalidation
            pendingInvalidation = false
            pendingDozeInvalidation = false
            inv to dozeInv
        }

        // 1. Policy narrowing (spec 5.2): revoke authority synchronously through a single state event,
        // then cancel stale control/trial tasks and wake the monitor.
        // Also observe any asynchronous narrowing already applied to session by another thread.
        val narrowed = session.narrowPolicy(env.settings)
        val livePolicyRev = session.policyRevision
        val liveResetRev = session.resetRevision
        val asyncNarrowed = livePolicyRev != observedPolicyRevision
        val asyncResetChanged = liveResetRev != observedResetRevision
        observedPolicyRevision = livePolicyRev
        observedResetRevision = liveResetRev
        if (narrowed != null &&
            (narrowed.narrowed || asyncNarrowed || (!narrowed.policy.adaptiveRecovery && session.state.phase != AdaptivePhase.OFF))
        ) {
            if (narrowed.disabledNow || !narrowed.policy.adaptiveRecovery) {
                dispatch(AdaptiveEvent.PolicyNarrowed(adaptiveAllowed = false), nowMs)
                onWake()
                return
            }
            dispatch(
                AdaptiveEvent.PolicyNarrowed(
                    adaptiveAllowed = true,
                    resetHistory = narrowed.resetChanged || asyncResetChanged,
                ),
                nowMs,
            )
            onWake()
        }

        // 2. Power save / screen off.
        if (lastEnvPowerSave != env.screenOffOrPowerSave) {
            lastEnvPowerSave = env.screenOffOrPowerSave
            dispatch(AdaptiveEvent.PowerStateChanged(env.screenOffOrPowerSave), nowMs)
        }

        // 3. Doze transition (preserve Doze entry -> exit that happened between sync passes).
        if (hadDozeInvalidation && !env.dozing && lastEnvDozing != true) {
            lastEnvDozing = true
            dispatch(AdaptiveEvent.DozeChanged(true), nowMs)
            if (!isOwnerActive()) return
        }
        if (lastEnvDozing != env.dozing) {
            lastEnvDozing = env.dozing
            dispatch(AdaptiveEvent.DozeChanged(env.dozing), nowMs)
        }

        // 4. Link eligibility and epoch.
        val usable = env.linkEligibility is AdaptiveLinkEligibility.Eligible
        val validated = (env.linkEligibility as? AdaptiveLinkEligibility.Eligible)?.validated ?: false
        val reason = when (val e = env.linkEligibility) {
            is AdaptiveLinkEligibility.Eligible -> e.reason
            is AdaptiveLinkEligibility.Ineligible -> e.reason
        }
        lastPingNetworkType = (env.linkEligibility as? AdaptiveLinkEligibility.Eligible)?.pingNetworkType
        val linkEpoch = env.linkSnapshot.linkEpoch

        // Doze overwrites the visible reason with IDLE. An unchanged, still
        // ineligible route must publish its actual reason again on resume.
        val restoreReason = !env.dozing && !usable && session.state.phase == AdaptivePhase.WAIT_LINK &&
            session.state.reason == AdaptiveReason.IDLE
        val linkChanged = restoreReason || lastEnvLinkUsable != usable ||
            lastEnvLinkValidated != validated ||
            lastEnvLinkReason != reason ||
            lastEnvLinkEpoch != linkEpoch

        if (linkChanged) {
            lastEnvLinkUsable = usable
            lastEnvLinkValidated = validated
            lastEnvLinkReason = reason
            lastEnvLinkEpoch = linkEpoch
            dispatch(
                AdaptiveEvent.LinkChanged(
                    usable = usable,
                    validated = validated,
                    reason = reason,
                    linkEpoch = linkEpoch,
                    stableAtElapsedMs = env.linkSnapshot.stableAtElapsedMs,
                ),
                nowMs,
            )
        }

        // 5. Library mutation stamp.
        val prevStamp = lastLibraryStamp
        if (env.libraryStamp != prevStamp) {
            lastLibraryStamp = env.libraryStamp
            if (prevStamp != null) {
                dispatch(AdaptiveEvent.LibraryChanged(emptySet()), nowMs)
            }
        }

        // 6. If an invalidation cancelled active jobs while environment remained unchanged,
        // exit orphaned SEARCH state so the consumer does not stall forever.
        if (hadInvalidation && isOwnerActive()) {
            val st = session.state
            val hasActiveJob = synchronized(jobLock) {
                controlProbeJob != null || trialJobs.isNotEmpty()
            }
            if (!hasActiveJob &&
                (st.phase == AdaptivePhase.SEARCH || st.inFlight.isNotEmpty() || st.controlProbeRequestId != null)
            ) {
                dispatch(AdaptiveEvent.SearchInvalidated, nowMs)
            }
        }
    }

    /**
     * Synchronously narrows session policy against fresh settings read from disk (outside `networkLock`)
     * before applying monitor round effects. Ensures an OFF or scope narrowing observed during a round
     * is persisted into [AdaptiveSession] immediately so a subsequent OFF->ON toggle cannot resurrect it.
     */
    fun applyLivePolicyNarrowing(liveSettings: AppSettings, nowMs: Long = nowElapsedMs()): Boolean {
        if (!isOwnerActive()) return true
        val narrowed = session.narrowPolicy(liveSettings) ?: return true
        if (narrowed.narrowed || (!narrowed.policy.adaptiveRecovery && session.state.phase != AdaptivePhase.OFF)) {
            if (narrowed.disabledNow || !narrowed.policy.adaptiveRecovery) {
                dispatch(AdaptiveEvent.PolicyNarrowed(adaptiveAllowed = false), nowMs)
                onWake()
                return true
            }
            dispatch(
                AdaptiveEvent.PolicyNarrowed(
                    adaptiveAllowed = true,
                    resetHistory = narrowed.resetChanged,
                ),
                nowMs,
            )
            onWake()
            return true
        }
        return !narrowed.policy.adaptiveRecovery
    }

    /**
     * Drains all queued completion events from the fixed-capacity channel before computing wait time,
     * discarding any stale `ownerEpoch` items (spec 5.1).
     */
    fun drainEvents(nowMs: Long = nowElapsedMs()) {
        if (!isOwnerActive()) return
        maybeNotifyCleanupForAdmit(ownerEpoch)
        while (true) {
            val item = eventQueue.tryReceive().getOrNull() ?: break
            if (item.ownerEpoch != ownerEpoch) continue
            dispatch(item.event, nowMs)
        }
        maybeNotifyCleanupForAdmit(ownerEpoch)
        val wakeAt = nextWakeAtElapsedMs
        if (wakeAt != Long.MAX_VALUE && nowMs >= wakeAt) {
            nextWakeAtElapsedMs = Long.MAX_VALUE
            dispatch(AdaptiveEvent.TimerWake, nowMs)
        }
    }

    /**
     * Called when a physical slot in [CandidateProbePool] finishes releasing.
     * Re-evaluates pending cleanup completion without taking controller locks.
     */
    fun onProbePoolStateChanged() {
        maybeNotifyCleanupForAdmit(ownerEpoch)
    }

    /**
     * Called immediately when [CandidateProbePool] acquires a physical slot for [requestId]
     * and hands execution to the backend (outside `poolLock`).
     * Bound to this runtime's [ownerEpoch] and launched [requestId] so foreign/stale callbacks
     * are rejected and duplicates never double-debit.
     */
    fun onTrialSlotAcquired(
        requestId: Long,
        startedElapsedMs: Long,
        expectedOwnerEpoch: Long = ownerEpoch,
    ): Boolean {
        if (expectedOwnerEpoch != ownerEpoch) return false
        if (requestId !in ownedRequestIds) return false
        val firstSeen = acquiredSlotStarts.putIfAbsent(requestId, startedElapsedMs) == null
        val key = activeRequestKeys[requestId]
        val recorded = session.recordSlotAcquired(
            expectedSessionEpoch = sessionEpoch,
            requestId = requestId,
            candidateKey = key,
            startedElapsedMs = startedElapsedMs,
        )
        return firstSeen && recorded
    }

    fun onMainRoundCompleted(
        evidence: RoundEvidence,
        activeKey: CandidateKey,
        nowMs: Long = nowElapsedMs(),
    ) {
        if (!isOwnerActive()) return
        dispatch(AdaptiveEvent.MainRoundCompleted(evidence, activeKey), nowMs)
    }

    fun triggerTimerWake(nowMs: Long = nowElapsedMs()) {
        if (!isOwnerActive()) return
        nextWakeAtElapsedMs = Long.MAX_VALUE
        dispatch(AdaptiveEvent.TimerWake, nowMs)
    }

    fun onLocalFault(cleanupConfirmed: Boolean = true, nowMs: Long = nowElapsedMs()) {
        if (!isOwnerActive()) return
        pendingLocalRepair = false
        dispatch(AdaptiveEvent.LocalFault(cleanupConfirmed), nowMs)
    }

    /**
     * Consumes a pending local repair request raised by an adaptive control probe (`ProbeVerdict.LOCAL`).
     * Returns true at most once while this owner is active and the controller is in [AdaptivePhase.REPAIR].
     */
    fun consumePendingLocalRepair(): Boolean {
        if (!pendingLocalRepair) return false
        pendingLocalRepair = false
        return isOwnerActive() && session.state.phase == AdaptivePhase.REPAIR
    }

    fun onRepairFinished(
        repaired: Boolean,
        heldWithCleanStop: Boolean = false,
        blockedLocal: Boolean = false,
        nowMs: Long = nowElapsedMs(),
    ) {
        if (!isOwnerActive()) return
        pendingLocalRepair = false
        dispatch(
            AdaptiveEvent.RepairFinished(
                repaired = repaired,
                heldWithCleanStop = heldWithCleanStop,
                blockedLocal = blockedLocal,
            ),
            nowMs,
        )
    }

    /**
     * Enqueues a pre-adopt rejection back into the single serialized consumer loop (spec 5.1, 8.2).
     * Never mutates controller state from outside the consumer.
     */
    fun notifyAdmitRejected(reason: AdaptiveReason = AdaptiveReason.NONE) {
        if (!isOwnerActive()) return
        val capturedOwner = ownerEpoch
        ownerScope.launch {
            enqueueTerminal(capturedOwner, AdaptiveEvent.AdmitRejected(reason))
        }
    }

    /**
     * Computes the next consumer wait deadline as the minimum of regular monitor wait
     * and pending adaptive wake deadline. Repeated wakes never reset `nextWakeAtElapsedMs` (spec 5.1).
     */
    fun nextWaitMs(nowMs: Long, regularWaitMs: Long): Long {
        if (!isOwnerActive() || session.state.phase == AdaptivePhase.OFF) {
            return regularWaitMs
        }
        if (pendingLocalRepair && session.state.phase == AdaptivePhase.REPAIR) {
            return 0L
        }
        // A live route may become readable without another default-network callback when ROUTE_UNKNOWN.
        // When NO_LINK (airplane mode / disconnected), rely on ConnectivityManager callbacks instead of polling.
        val state = session.state
        var result = if (regularWaitMs == Long.MAX_VALUE &&
            state.phase == AdaptivePhase.WAIT_LINK &&
            !state.dozing &&
            state.reason != AdaptiveReason.NO_LINK
        ) 30_000L else regularWaitMs
        val wakeAt = nextWakeAtElapsedMs
        if (wakeAt != Long.MAX_VALUE) {
            val delta = (wakeAt - nowMs).coerceAtLeast(0L)
            result = minOf(result, delta)
        }
        if (isSearchInFlight()) {
            // While a wave is running, wait for events in eventQueue/monitorWake with bounded fallback.
            result = minOf(result, ProbeProtocol.TOTAL_PROBE_TIMEOUT_MS + ProbeProtocol.CLEANUP_TIMEOUT_MS)
        }
        return result
    }

    fun stopSession(nowMs: Long = nowElapsedMs()) {
        if (closed.compareAndSet(false, true)) {
            pendingLocalRepair = false
            cancelAllActiveJobs()
            ownerJob.cancel()
            val prev = session.state
            if (prev.phase != AdaptivePhase.OFF || prev.held || prev.trafficHeld) {
                val transition = controller.reduce(prev, AdaptiveEvent.StopOrManualStart, nowMs)
                session.updateState(sessionEpoch, ownerEpoch, transition.state)
            }
            nextWakeAtElapsedMs = Long.MAX_VALUE
            eventQueue.close()
        }
    }

    fun closeOwner() {
        if (closed.compareAndSet(false, true)) {
            pendingLocalRepair = false
            cancelAllActiveJobs()
            ownerJob.cancel()
            nextWakeAtElapsedMs = Long.MAX_VALUE
            eventQueue.close()
        }
    }

    private fun isOwnerActive(): Boolean =
        !closed.get() && session.isOwnerCurrent(sessionEpoch, ownerEpoch)

    private fun dispatch(event: AdaptiveEvent, nowMs: Long) {
        if (!isOwnerActive()) return
        val prev = session.state
        val transition = controller.reduce(prev, event, nowMs)
        val committedState = session.commitState(sessionEpoch, ownerEpoch, transition.state) ?: return

        // If planNextWave detected live adaptiveRecovery=false on disk and narrowed session policy,
        // immediately transition the state machine to OFF and suppress stale effects.
        if (event !is AdaptiveEvent.PolicyNarrowed &&
            session.policy?.adaptiveRecovery == false &&
            committedState.phase != AdaptivePhase.OFF
        ) {
            dispatch(AdaptiveEvent.PolicyNarrowed(adaptiveAllowed = false), nowMs)
            onWake()
            return
        }

        // Revoke any superseded control probe job after state authority has been updated
        // and before executing new effects.
        if (prev.controlProbeRequestId != null &&
            prev.controlProbeRequestId != committedState.controlProbeRequestId
        ) {
            cancelControlProbeJob()
        }

        if (committedState.phase != AdaptivePhase.REPAIR) {
            pendingLocalRepair = false
        }
        if (committedState.phase == AdaptivePhase.OFF ||
            committedState.phase == AdaptivePhase.WAIT_LINK ||
            committedState.phase == AdaptivePhase.BLOCKED_LOCAL ||
            (committedState.phase == AdaptivePhase.WATCH && committedState.nextRetryAtElapsedMs == 0L)
        ) {
            nextWakeAtElapsedMs = Long.MAX_VALUE
        } else if (event is AdaptiveEvent.PowerStateChanged &&
            committedState.phase == AdaptivePhase.BACKOFF &&
            committedState.nextRetryAtElapsedMs != prev.nextRetryAtElapsedMs
        ) {
            nextWakeAtElapsedMs = Long.MAX_VALUE
        }
        if (prev.phase != AdaptivePhase.SEARCH && committedState.phase == AdaptivePhase.SEARCH) {
            onTimingEvent("SEARCH_STARTED", committedState.waveIndex.toLong())
            if (event is AdaptiveEvent.MainRoundCompleted && prev.phase == AdaptivePhase.CONFIRM) {
                onConfirmedDoubleFailure()
            }
        }
        if (transition.activeVerified) {
            onTimingEvent("ACTIVE_VERIFIED", committedState.attemptCount.toLong())
        }

        executeEffects(transition.effects, committedState, nowMs)
    }

    private fun executeEffects(
        effects: List<AdaptiveEffect>,
        state: AdaptiveState,
        nowMs: Long,
    ) {
        for (effect in effects) {
            if (!isOwnerActive()) return
            when (effect) {
                is AdaptiveEffect.ProbeCurrent -> launchControlProbe(effect.requestId)
                is AdaptiveEffect.LaunchTrial -> launchCandidateTrial(effect.candidate, effect.requestId, effect.delayMs, state.waveIndex)
                is AdaptiveEffect.CancelTrial -> cancelTrialJob(effect.requestId)
                is AdaptiveEffect.WouldSwitch -> {
                    if (session.policy?.adaptiveRecovery != true) return
                    val cleanup = probeCleanupState()
                    if (cleanup == ProbeCleanupState.UNCONFIRMED_CLEANUP) {
                        val capturedOwner = ownerEpoch
                        ownerScope.launch {
                            enqueueTerminal(capturedOwner, AdaptiveEvent.CleanupFailed(state.waveIndex))
                        }
                        return
                    }
                    if (trialJobs.isNotEmpty() || cleanup != ProbeCleanupState.CLEAN) {
                        return
                    }
                    val record = WouldSwitchRecord(
                        sessionEpoch = sessionEpoch,
                        ownerEpoch = ownerEpoch,
                        activeProfileId = state.activeProfileId,
                        candidate = effect.candidate,
                        requestId = effect.requestId,
                        decidedAtElapsedMs = nowMs,
                    )
                    if (session.recordWouldSwitch(record)) {
                        onTimingEvent("WOULD_SWITCH", effect.requestId)
                        onWouldSwitch(record)
                    }
                }
                is AdaptiveEffect.Admit -> {
                    val livePolicy = session.policy
                    val policyRevoked = livePolicy == null ||
                        !livePolicy.adaptiveRecovery ||
                        (effect.launchContext != null &&
                            livePolicy.effectiveSettingsDigest != effect.launchContext.policySnapshot.effectiveSettingsDigest)
                    if (policyRevoked) {
                        if (!dryRunSwitch) {
                            notifyAdmitRejected(AdaptiveReason.POLICY_CHANGED)
                        }
                        return
                    }
                    val cleanup = probeCleanupState()
                    if (cleanup == ProbeCleanupState.UNCONFIRMED_CLEANUP) {
                        val capturedOwner = ownerEpoch
                        ownerScope.launch {
                            enqueueTerminal(capturedOwner, AdaptiveEvent.CleanupFailed(state.waveIndex))
                        }
                        return
                    }
                    if (trialJobs.isNotEmpty() || cleanup != ProbeCleanupState.CLEAN) {
                        if (!dryRunSwitch) {
                            notifyAdmitRejected(AdaptiveReason.CLEANUP)
                        }
                        return
                    }
                    if (dryRunSwitch) {
                        val record = WouldSwitchRecord(
                            sessionEpoch = sessionEpoch,
                            ownerEpoch = ownerEpoch,
                            activeProfileId = state.activeProfileId,
                            candidate = effect.candidate,
                            requestId = effect.requestId,
                            decidedAtElapsedMs = nowMs,
                        )
                        if (session.recordWouldSwitch(record)) {
                            onTimingEvent("WOULD_SWITCH", effect.requestId)
                            onWouldSwitch(record)
                        }
                    } else {
                        val withContext = onAdmitSwitchWithContext
                        if (withContext != null) {
                            withContext(effect.candidate, effect.requestId, effect.trialFinishedElapsedMs, effect.launchContext)
                        } else {
                            onAdmitSwitch(effect.candidate, effect.requestId, effect.trialFinishedElapsedMs)
                        }
                    }
                }
                is AdaptiveEffect.Hold -> Unit
                AdaptiveEffect.RequestLocalRepair -> {
                    if (isOwnerActive() && state.phase == AdaptivePhase.REPAIR) {
                        pendingLocalRepair = true
                        onWake()
                    }
                }
                is AdaptiveEffect.WakeAt -> {
                    val current = nextWakeAtElapsedMs
                    nextWakeAtElapsedMs = if (current == Long.MAX_VALUE) {
                        effect.atElapsedMs
                    } else {
                        minOf(current, effect.atElapsedMs)
                    }
                }
                is AdaptiveEffect.Publish -> {
                    if (isOwnerActive()) {
                        onPublish(
                            AdaptivePublishedStatus(
                                active = session.isSessionAdaptive && effect.phase != AdaptivePhase.OFF,
                                phase = effect.phase,
                                reason = effect.reason,
                                strategy = effect.strategy,
                                attemptCount = effect.attemptCount,
                                nextRetryAtElapsedMs = effect.nextRetryAtElapsedMs,
                                trafficHeld = effect.trafficHeld,
                            ),
                        )
                    }
                }
            }
        }
    }

    private fun launchControlProbe(requestId: Long) {
        val (previous, launchEpoch) = synchronized(jobLock) {
            if (closed.get() || !isOwnerActive()) return
            val prev = controlProbeJob
            controlProbeJob = null
            prev to invalidationEpoch
        }
        previous?.cancel()
        val capturedOwner = ownerEpoch
        val job = ownerScope.launch {
            val currentJob = coroutineContext[Job]
            val evidence = try {
                runControlProbe(requestId)
            } catch (e: CancellationException) {
                val reportInternalCancel = synchronized(jobLock) {
                    val stillCurrent = !closed.get() &&
                        isOwnerActive() &&
                        invalidationEpoch == launchEpoch &&
                        (controlProbeJob === currentJob || controlProbeJob == null) &&
                        session.state.controlProbeRequestId == requestId
                    if (controlProbeJob === currentJob) {
                        controlProbeJob = null
                    }
                    stillCurrent
                }
                if (reportInternalCancel) {
                    val now = nowElapsedMs()
                    val cancelledEvidence = RoundEvidence(
                        roundId = requestId,
                        operationId = sessionEpoch,
                        revision = 0L,
                        primary = null,
                        secondary = null,
                        startedElapsedMs = now,
                        finishedElapsedMs = now,
                        probe = null,
                        cancelled = true,
                    )
                    withContext(NonCancellable) {
                        enqueueTerminal(capturedOwner, AdaptiveEvent.ControlProbeCompleted(requestId, cancelledEvidence))
                    }
                }
                throw e
            } catch (_: Throwable) {
                val now = nowElapsedMs()
                RoundEvidence(
                    roundId = requestId,
                    operationId = sessionEpoch,
                    revision = 0L,
                    primary = null,
                    secondary = null,
                    startedElapsedMs = now,
                    finishedElapsedMs = now,
                    probe = null,
                    cancelled = true,
                )
            }
            enqueueTerminal(capturedOwner, AdaptiveEvent.ControlProbeCompleted(requestId, evidence))
        }
        val cancelImmediately = synchronized(jobLock) {
            if (closed.get() || !isOwnerActive() || invalidationEpoch != launchEpoch) {
                true
            } else {
                if (!job.isCompleted) {
                    controlProbeJob = job
                }
                false
            }
        }
        if (cancelImmediately) {
            job.cancel()
            return
        }
        job.invokeOnCompletion {
            synchronized(jobLock) {
                if (controlProbeJob === job) {
                    controlProbeJob = null
                }
            }
        }
    }

    private fun launchCandidateTrial(
        candidate: PlannedCandidate,
        requestId: Long,
        delayMs: Long,
        waveIndex: Int,
    ) {
        val (launchEpoch, staggerWake) = synchronized(jobLock) {
            if (closed.get() || !isOwnerActive()) return
            val wake = if (delayMs == 0L || waveStaggerWaveIndex != waveIndex || waveStaggerWake == null) {
                waveStaggerWaveIndex = waveIndex
                CompletableDeferred<Unit>().also { waveStaggerWake = it }
            } else {
                waveStaggerWake
            }
            invalidationEpoch to wake
        }
        val capturedOwner = ownerEpoch
        val terminalEnqueued = AtomicBoolean(false)
        val job = ownerScope.launch {
            val currentJob = coroutineContext[Job]
            try {
                if (delayMs > 0L) {
                    if (staggerWake != null) {
                        withTimeoutOrNull(delayMs) { staggerWake.await() }
                    } else {
                        withTimeoutOrNull(delayMs) { CompletableDeferred<Unit>().await() }
                    }
                }
                onTimingEvent("TRIAL_STARTED", requestId)
                val lib = try {
                    readLibrary()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
                val result = if (lib == null) {
                    TrialExecutionResult(AdaptiveOutcome.LOCAL, nowElapsedMs(), slotAcquired = false, startedElapsedMs = null)
                } else {
                    val policy = session.policy
                    val narrowed = policy?.narrowWith(lib.settings)
                    val effectiveSettings = narrowed?.toEffectiveSettings(lib.settings) ?: lib.settings
                    val profile = lib.profiles.firstOrNull { it.id == candidate.profileId }
                    if (policy == null ||
                        narrowed == null ||
                        !narrowed.adaptiveRecovery ||
                        narrowed.resetGeneration != policy.resetGeneration ||
                        narrowed.effectiveSettingsDigest != policy.effectiveSettingsDigest
                    ) {
                        session.narrowPolicy(lib.settings)
                        onWake()
                        TrialExecutionResult(AdaptiveOutcome.STALE, nowElapsedMs(), slotAcquired = false, startedElapsedMs = null)
                    } else if (profile == null) {
                        TrialExecutionResult(AdaptiveOutcome.STALE, nowElapsedMs(), slotAcquired = false, startedElapsedMs = null)
                    } else if (AdaptiveHmac.profileFingerprint(profile) != candidate.key.fingerprint) {
                        TrialExecutionResult(AdaptiveOutcome.STALE, nowElapsedMs(), slotAcquired = false, startedElapsedMs = null)
                    } else {
                        val liveState = session.state
                        val configuredLimit = maxProbeSlots().coerceIn(0, 2)
                        val effectivePolicy = narrowed.toEffectivePolicy(
                            configuredMaxSlots = configuredLimit,
                            nativeHy2GateEnabled = nativeHy2Allowed(),
                        )
                        if (!effectivePolicy.isEngineAllowedForStrategy(candidate.key.engineKind, candidate.key.strategyId)) {
                            TrialExecutionResult(AdaptiveOutcome.REJECTED, nowElapsedMs(), slotAcquired = false, startedElapsedMs = null)
                        } else if (!effectivePolicy.isStrategyAllowed(candidate.key.strategyId, requireAdaptiveRecovery = true) ||
                            !effectivePolicy.isProfileScopeAllowed(
                                targetProfileId = candidate.profileId,
                                targetGroupId = candidate.groupId,
                                activeProfileId = liveState.activeProfileId,
                                rootGroupId = liveState.rootGroupId,
                            )
                        ) {
                            TrialExecutionResult(AdaptiveOutcome.STALE, nowElapsedMs(), slotAcquired = false, startedElapsedMs = null)
                        } else {
                            val nowBeforeLaunch = nowElapsedMs()
                            val trialInState = liveState.inFlight[requestId]
                            val liveScreenOff = (isScreenOffOrPowerSave?.invoke() == true) || liveState.screenOffOrPowerSave
                            val livePressure = memoryPressure()
                            val effectiveLimit = when {
                                configuredLimit <= 0 || livePressure == MemoryPressure.CRITICAL || liveState.dozing -> 0
                                livePressure == MemoryPressure.CONSTRAINED || liveScreenOff -> minOf(1, configuredLimit, effectivePolicy.maxProbeSlots)
                                else -> minOf(configuredLimit, effectivePolicy.maxProbeSlots).coerceIn(1, 2)
                            }
                            val otherTrialActive = synchronized(jobLock) { trialJobs.size > 1 }
                            val blockedByPowerOrBudget = effectiveLimit <= 0 ||
                                (effectiveLimit < 2 && delayMs > 0L && otherTrialActive) ||
                                liveState.ledger.nextProbeAllowedAt(nowBeforeLaunch, liveScreenOff) > nowBeforeLaunch
                            if (!isOwnerActive()) {
                                TrialExecutionResult(AdaptiveOutcome.STALE, nowBeforeLaunch, slotAcquired = false, startedElapsedMs = null)
                            } else if (probeCleanupState() == ProbeCleanupState.UNCONFIRMED_CLEANUP) {
                                TrialExecutionResult(AdaptiveOutcome.CLEANUP_FAILED, nowBeforeLaunch, slotAcquired = false, startedElapsedMs = null)
                            } else if (liveState.phase != AdaptivePhase.SEARCH ||
                                trialInState == null ||
                                trialInState.cancelling ||
                                liveState.pendingWinner != null
                            ) {
                                TrialExecutionResult(AdaptiveOutcome.CANCELLED, nowBeforeLaunch, slotAcquired = false, startedElapsedMs = null)
                            } else if (blockedByPowerOrBudget) {
                                TrialExecutionResult(AdaptiveOutcome.BUSY, nowBeforeLaunch, slotAcquired = false, startedElapsedMs = null)
                            } else {
                                ownedRequestIds.add(requestId)
                                activeRequestKeys[requestId] = candidate.key
                                val trialDispatchMs = nowElapsedMs()
                                try {
                                    val raw = runTrial(candidate, profile, effectiveSettings, requestId)
                                    val normalized = when {
                                        raw.outcome == AdaptiveOutcome.CLEANUP_FAILED ||
                                            probeCleanupState() == ProbeCleanupState.UNCONFIRMED_CLEANUP ->
                                            raw.copy(outcome = AdaptiveOutcome.CLEANUP_FAILED)
                                        raw.outcome == AdaptiveOutcome.NEEDS_NATIVE &&
                                            (!effectivePolicy.autoNativeHy2Allowed ||
                                                candidate.key.strategyId != com.mirage.vpn.data.StrategyId.BASE ||
                                                candidate.key.engineKind != EngineKind.XRAY_HY2 ||
                                                profile.protocol != com.mirage.vpn.data.ProfileProtocol.HYSTERIA2) ->
                                            raw.copy(outcome = AdaptiveOutcome.REJECTED)
                                        raw.outcome == AdaptiveOutcome.VERIFIED &&
                                            raw.actualEngine != null &&
                                            raw.actualEngine != candidate.key.engineKind ->
                                            raw.copy(outcome = AdaptiveOutcome.REJECTED)
                                        else -> raw
                                    }
                                    val observedStart = acquiredSlotStarts[requestId]
                                    if (observedStart != null) {
                                        normalized.copy(slotAcquired = true, startedElapsedMs = observedStart)
                                    } else if (normalized.slotAcquired && normalized.startedElapsedMs == null) {
                                        normalized.copy(startedElapsedMs = trialDispatchMs)
                                    } else {
                                        normalized
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Throwable) {
                                    val observedStart = acquiredSlotStarts[requestId]
                                    TrialExecutionResult(
                                        outcome = AdaptiveOutcome.LOCAL,
                                        finishedElapsedMs = nowElapsedMs(),
                                        slotAcquired = observedStart != null,
                                        startedElapsedMs = observedStart,
                                    )
                                } finally {
                                    activeRequestKeys.remove(requestId)
                                }
                            }
                        }
                    }
                }
                acquiredSlotStarts.remove(requestId)
                // Spec 7.3(4): on fast failure of slot 0, wake staggered slot 1 immediately.
                if (candidate.ordinal == 0 &&
                    result.outcome != AdaptiveOutcome.VERIFIED &&
                    result.outcome != AdaptiveOutcome.CANCELLED &&
                    result.outcome != AdaptiveOutcome.CLEANUP_FAILED
                ) {
                    staggerWake?.complete(Unit)
                }
                onTimingEvent("TRIAL_FINISHED", requestId)
                val shouldEnqueue = synchronized(jobLock) {
                    if (currentJob != null) {
                        trialJobs.remove(requestId, currentJob)
                    }
                    val active = !closed.get() && isOwnerActive() && invalidationEpoch == launchEpoch
                    if (active && terminalEnqueued.compareAndSet(false, true)) {
                        pendingTerminalRequests.add(requestId)
                        true
                    } else {
                        false
                    }
                }
                if (shouldEnqueue) {
                    try {
                        enqueueTerminal(
                            capturedOwner,
                            AdaptiveEvent.TrialCompleted(
                                requestId = requestId,
                                outcome = result.outcome,
                                finishedElapsedMs = result.finishedElapsedMs,
                                slotAcquired = result.slotAcquired,
                                startedElapsedMs = result.startedElapsedMs,
                                launchContext = result.launchContext,
                            ),
                        )
                    } finally {
                        synchronized(jobLock) {
                            pendingTerminalRequests.remove(requestId)
                        }
                        maybeNotifyCleanupForAdmit(capturedOwner)
                    }
                }
            } catch (e: CancellationException) {
                activeRequestKeys.remove(requestId)
                val observedStart = acquiredSlotStarts.remove(requestId)
                val shouldReportCancel = synchronized(jobLock) {
                    if (currentJob != null) {
                        trialJobs.remove(requestId, currentJob)
                    }
                    val active = !closed.get() && isOwnerActive() && invalidationEpoch == launchEpoch
                    if (active && terminalEnqueued.compareAndSet(false, true)) {
                        pendingTerminalRequests.add(requestId)
                        true
                    } else {
                        false
                    }
                }
                if (shouldReportCancel) {
                    val cancelOutcome = if (probeCleanupState() == ProbeCleanupState.UNCONFIRMED_CLEANUP) {
                        AdaptiveOutcome.CLEANUP_FAILED
                    } else {
                        AdaptiveOutcome.CANCELLED
                    }
                    withContext(NonCancellable) {
                        try {
                            enqueueTerminal(
                                capturedOwner,
                                AdaptiveEvent.TrialCompleted(
                                    requestId = requestId,
                                    outcome = cancelOutcome,
                                    finishedElapsedMs = nowElapsedMs(),
                                    slotAcquired = observedStart != null,
                                    startedElapsedMs = observedStart,
                                ),
                            )
                        } finally {
                            synchronized(jobLock) {
                                pendingTerminalRequests.remove(requestId)
                            }
                            maybeNotifyCleanupForAdmit(capturedOwner)
                        }
                    }
                }
                throw e
            }
        }
        val cancelImmediately = synchronized(jobLock) {
            if (closed.get() || !isOwnerActive() || invalidationEpoch != launchEpoch) {
                true
            } else {
                if (!job.isCompleted) {
                    trialJobs[requestId] = job
                }
                false
            }
        }
        if (cancelImmediately) {
            job.cancel()
            return
        }
        job.invokeOnCompletion {
            val reportUnstartedCancel = synchronized(jobLock) {
                trialJobs.remove(requestId, job)
                val active = !closed.get() && isOwnerActive() && invalidationEpoch == launchEpoch
                if (active && terminalEnqueued.compareAndSet(false, true)) {
                    pendingTerminalRequests.add(requestId)
                    true
                } else {
                    false
                }
            }
            if (reportUnstartedCancel) {
                activeRequestKeys.remove(requestId)
                val observedStart = acquiredSlotStarts.remove(requestId)
                val cancelOutcome = if (probeCleanupState() == ProbeCleanupState.UNCONFIRMED_CLEANUP) {
                    AdaptiveOutcome.CLEANUP_FAILED
                } else {
                    AdaptiveOutcome.CANCELLED
                }
                val launched = runCatching {
                    ownerScope.launch {
                        try {
                            enqueueTerminal(
                                capturedOwner,
                                AdaptiveEvent.TrialCompleted(
                                    requestId = requestId,
                                    outcome = cancelOutcome,
                                    finishedElapsedMs = nowElapsedMs(),
                                    slotAcquired = observedStart != null,
                                    startedElapsedMs = observedStart,
                                ),
                            )
                        } finally {
                            synchronized(jobLock) {
                                pendingTerminalRequests.remove(requestId)
                            }
                            maybeNotifyCleanupForAdmit(capturedOwner)
                        }
                    }
                }.isSuccess
                if (!launched) {
                    synchronized(jobLock) {
                        pendingTerminalRequests.remove(requestId)
                    }
                    maybeNotifyCleanupForAdmit(capturedOwner)
                }
            } else {
                maybeNotifyCleanupForAdmit(capturedOwner)
            }
        }
    }

    private fun cancelTrialJob(requestId: Long) {
        val job = synchronized(jobLock) {
            trialJobs[requestId]
        }
        if (job != null) {
            onTimingEvent("CANCELLED", requestId)
            job.cancel()
        } else {
            maybeNotifyCleanupForAdmit(ownerEpoch)
        }
    }

    private fun maybeNotifyCleanupForAdmit(capturedOwner: Long) {
        if (!isOwnerActive() || capturedOwner != ownerEpoch) return
        val state = session.state
        if (state.phase != AdaptivePhase.SEARCH) return
        val hasActiveOrPendingTrials = synchronized(jobLock) {
            trialJobs.isNotEmpty() || pendingTerminalRequests.isNotEmpty()
        }
        if (hasActiveOrPendingTrials) return
        val wave = state.waveIndex
        when (probeCleanupState()) {
            ProbeCleanupState.BUSY -> return
            ProbeCleanupState.UNCONFIRMED_CLEANUP -> {
                if (markCleanupWaveSignalled(wave)) {
                    ownerScope.launch {
                        enqueueTerminal(capturedOwner, AdaptiveEvent.CleanupFailed(wave))
                    }
                }
            }
            ProbeCleanupState.CLEAN -> {
                if (!state.awaitingCleanupForAdmit) return
                if (markCleanupWaveSignalled(wave)) {
                    ownerScope.launch {
                        enqueueTerminal(capturedOwner, AdaptiveEvent.AllTrialsCleaned(wave))
                    }
                }
            }
        }
    }

    private fun markCleanupWaveSignalled(wave: Int): Boolean {
        while (true) {
            val prev = lastCleanupSignalledWave.get()
            if (prev == wave) return false
            if (lastCleanupSignalledWave.compareAndSet(prev, wave)) return true
        }
    }

    private fun cancelControlProbeJob() {
        val job = synchronized(jobLock) {
            val prev = controlProbeJob
            controlProbeJob = null
            prev
        }
        job?.cancel()
    }

    private fun collectAndClearActiveJobsLocked(): List<Job> {
        val result = ArrayList<Job>(trialJobs.size + 1)
        controlProbeJob?.let {
            result.add(it)
            controlProbeJob = null
        }
        val keys = trialJobs.keys.toList()
        for (reqId in keys) {
            trialJobs.remove(reqId)?.let { result.add(it) }
        }
        return result
    }

    private fun cancelAllActiveJobs() {
        val toCancel = synchronized(jobLock) {
            collectAndClearActiveJobsLocked()
        }
        for (job in toCancel) {
            job.cancel()
        }
    }

    private suspend fun enqueueTerminal(capturedOwner: Long, event: AdaptiveEvent) {
        if (closed.get() || !session.isOwnerCurrent(sessionEpoch, capturedOwner)) return
        try {
            eventQueue.send(QueuedAdaptiveEvent(capturedOwner, event))
            onWake()
        } catch (_: Exception) {
            // Queue closed during stop/owner change.
        }
    }

    private fun planNextWave(state: AdaptiveState, nowMs: Long): PlannedWave {
        if (probeCleanupState() == ProbeCleanupState.UNCONFIRMED_CLEANUP) {
            return PlannedWave(
                candidates = emptyList(),
                nextGroupIndex = state.ledger.nextGroupIndex,
                passExhausted = false,
                earliestUnblockAtMs = null,
                anyEligibleInScope = false,
                failureReason = AdaptiveReason.CLEANUP,
            )
        }
        val pressure = memoryPressure()
        if (pressure == MemoryPressure.CRITICAL) {
            return PlannedWave(
                candidates = emptyList(),
                nextGroupIndex = state.ledger.nextGroupIndex,
                passExhausted = false,
                earliestUnblockAtMs = nowMs + CRITICAL_MEMORY_RETRY_MS,
                anyEligibleInScope = true,
            )
        }
        val lib = try {
            readLibrary()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            return PlannedWave(
                candidates = emptyList(),
                nextGroupIndex = state.ledger.nextGroupIndex,
                passExhausted = false,
                earliestUnblockAtMs = nowMs + LIBRARY_READ_ERROR_RETRY_MS,
                anyEligibleInScope = true,
                failureReason = AdaptiveReason.LOCAL,
            )
        }
        lastLibraryStamp = lib.stamp
        val policy = session.policy
        if (policy == null || !policy.adaptiveRecovery) {
            return PlannedWave(
                candidates = emptyList(),
                nextGroupIndex = state.ledger.nextGroupIndex,
                passExhausted = false,
                earliestUnblockAtMs = null,
                anyEligibleInScope = false,
                failureReason = AdaptiveReason.POLICY_CHANGED,
            )
        }
        val narrowed = policy.narrowWith(lib.settings)
        if (!narrowed.adaptiveRecovery ||
            narrowed.resetGeneration != policy.resetGeneration ||
            narrowed.effectiveSettingsDigest != policy.effectiveSettingsDigest
        ) {
            session.narrowPolicy(lib.settings)
            onWake()
            return PlannedWave(
                candidates = emptyList(),
                nextGroupIndex = state.ledger.nextGroupIndex,
                passExhausted = false,
                earliestUnblockAtMs = null,
                anyEligibleInScope = false,
                failureReason = AdaptiveReason.POLICY_CHANGED,
            )
        }
        val effectiveSettings = narrowed.toEffectiveSettings(lib.settings)
        val liveScreenOff = (isScreenOffOrPowerSave?.invoke() == true) || state.screenOffOrPowerSave
        val configuredLimit = maxProbeSlots().coerceIn(0, 2)
        if (state.dozing || configuredLimit <= 0) {
            return PlannedWave(
                candidates = emptyList(),
                nextGroupIndex = state.ledger.nextGroupIndex,
                passExhausted = false,
                earliestUnblockAtMs = nowMs + CRITICAL_MEMORY_RETRY_MS,
                anyEligibleInScope = true,
            )
        }
        val rawMaxSlots = when {
            pressure == MemoryPressure.CONSTRAINED || liveScreenOff -> minOf(1, configuredLimit)
            else -> configuredLimit
        }
        val effectivePolicy = narrowed.toEffectivePolicy(
            configuredMaxSlots = rawMaxSlots,
            nativeHy2GateEnabled = nativeHy2Allowed(),
        )
        val remainingBudget = state.ledger.remainingProbeBudget(nowMs, liveScreenOff)
        val effectiveWaveSize = minOf(effectivePolicy.maxProbeSlots, rawMaxSlots, remainingBudget).coerceIn(0, 2)
        if (effectiveWaveSize <= 0) {
            return PlannedWave(
                candidates = emptyList(),
                nextGroupIndex = state.ledger.nextGroupIndex,
                passExhausted = false,
                earliestUnblockAtMs = maxOf(
                    state.ledger.nextProbeAllowedAt(nowMs, liveScreenOff),
                    state.ledger.nextSwitchAllowedAt(nowMs),
                ),
                anyEligibleInScope = true,
                failureReason = AdaptiveReason.BUDGET,
            )
        }
        val allowNative = effectivePolicy.autoNativeHy2Allowed
        val historyRanks = if (effectiveSettings.adaptiveRemember) {
            val scopedProfiles = if (effectivePolicy.adaptiveOtherGroups) {
                lib.profiles
            } else {
                lib.profiles.filter {
                    it.subscriptionId == state.rootGroupId ||
                        it.id == state.activeProfileId ||
                        it.id == state.rootProfileId
                }
            }
            runCatching { computeHistoryRanks(scopedProfiles, effectiveSettings) }.getOrDefault(emptyMap())
        } else {
            emptyMap()
        }
        return CandidatePlanner.nextWave(
            input = PlannerInput(
                profiles = lib.profiles,
                groups = lib.subscriptions,
                settings = effectiveSettings,
                rootProfileId = state.rootProfileId,
                rootGroupId = state.rootGroupId,
                activeProfileId = state.activeProfileId,
                pingContext = FailoverPingContext(lastPingNetworkType, effectiveSettings.hy2ViaXray),
                nowEpochSec = nowEpochSec(),
                nowElapsedMs = nowMs,
                maxWaveSize = effectiveWaveSize,
                isHeld = state.held,
                waveIndex = state.waveIndex,
                inFlight = state.inFlight.values.map { it.candidate },
                historyRanks = historyRanks,
                allowCandidate = { profile, strategyId ->
                    if (!allowNative && CandidateProbePool.shouldRouteDirectlyToNativeHy2(profile, effectiveSettings, strategyId)) {
                        false
                    } else {
                        true
                    }
                },
                effectivePolicy = effectivePolicy,
                activeKey = state.activeKey,
            ),
            ledger = state.ledger,
        )
    }

    companion object {
        const val EVENT_QUEUE_CAPACITY = 8
        const val CRITICAL_MEMORY_RETRY_MS = 60_000L
        const val LIBRARY_READ_ERROR_RETRY_MS = 5_000L

        fun buildActiveCandidateKey(
            profile: VpnProfile,
            settings: AppSettings,
            actualEngine: EngineKind? = null,
            strategyId: com.mirage.vpn.data.StrategyId = com.mirage.vpn.data.StrategyId.BASE,
            ephemeralAddressKey: String? = null,
        ): CandidateKey {
            val engine = actualEngine ?: run {
                val inspection = ProfileCapabilities.inspect(profile, settings, group = null, nowEpochSec = 0L)
                inspection.preferredEngine ?: if (CandidateProbePool.shouldRouteDirectlyToNativeHy2(profile, settings)) {
                    EngineKind.NATIVE_HY2
                } else {
                    EngineKind.XRAY
                }
            }
            return CandidateKey(
                fingerprint = AdaptiveHmac.profileFingerprint(profile),
                strategyId = strategyId,
                engineKind = engine,
                ephemeralAddressKey = ephemeralAddressKey,
            )
        }
    }
}
