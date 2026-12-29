package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.core.CoreValidationResult
import com.mirage.vpn.core.adaptive.AdaptivePlan
import com.mirage.vpn.core.adaptive.AdaptivePlanResult
import com.mirage.vpn.core.adaptive.ProfileCapabilities
import com.mirage.vpn.data.AdaptiveHmac
import com.mirage.vpn.data.AdaptiveLibrarySnapshot
import com.mirage.vpn.data.AdaptiveLibraryStamp
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AdaptiveReason
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.SocksCredentials
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.vpn.RecoveryCoordinator
import com.mirage.vpn.vpn.TunPolicy
import com.mirage.vpn.vpn.TunnelCommands
import kotlinx.coroutines.Job

internal enum class AdaptiveSwitchRejection(val reason: AdaptiveReason) {
    PROBE_SLOTS_UNCLEAN(AdaptiveReason.CLEANUP),
    MANUAL_COMMAND_PENDING(AdaptiveReason.NONE),
    LIBRARY_READ_FAILED(AdaptiveReason.CLEANUP),
    LIBRARY_STAMP_CHANGED(AdaptiveReason.POLICY_CHANGED),
    PROFILE_MISSING(AdaptiveReason.NO_CANDIDATES),
    FINGERPRINT_CHANGED(AdaptiveReason.NO_CANDIDATES),
    GROUP_MISSING_OR_EXPIRED(AdaptiveReason.NO_CANDIDATES),
    PROFILE_INELIGIBLE(AdaptiveReason.NO_CANDIDATES),
    STRATEGY_DISALLOWED(AdaptiveReason.POLICY_CHANGED),
    NATIVE_HY2_DISABLED(AdaptiveReason.POLICY_CHANGED),
    ENGINE_MISMATCH(AdaptiveReason.POLICY_CHANGED),
    KEY_MISMATCH(AdaptiveReason.POLICY_CHANGED),
    PROJECTION_MISMATCH(AdaptiveReason.POLICY_CHANGED),
    SCOPE_VIOLATION(AdaptiveReason.POLICY_CHANGED),
    USER_SELECTION_CHANGED(AdaptiveReason.POLICY_CHANGED),
    POLICY_CHANGED(AdaptiveReason.POLICY_CHANGED),
    TUN_POLICY_CHANGED(AdaptiveReason.POLICY_CHANGED),
    TUN_INVALID(AdaptiveReason.LOCAL),
    RUNTIME_STATE_CHANGED(AdaptiveReason.LOCAL),
    TRIAL_STALE(AdaptiveReason.PATH_FAILURE),
    LINK_INELIGIBLE(AdaptiveReason.NO_LINK),
    LINK_CHANGED(AdaptiveReason.ROUTE_UNKNOWN),
    COORDINATOR_CHANGED(AdaptiveReason.ROUTE_UNKNOWN),
    TICKET_INVALID(AdaptiveReason.ROUTE_UNKNOWN),
    BRIDGE_CHANGED(AdaptiveReason.LOCAL),
    OWNER_CHANGED(AdaptiveReason.NONE),
    COMMAND_SUPERSEDED(AdaptiveReason.NONE),
    BUDGET_EXHAUSTED(AdaptiveReason.BUDGET),
    ADOPT_FAILED(AdaptiveReason.NONE),
}

internal data class AdaptivePreAdoptInput(
    val allProbeSlotsClean: Boolean,
    val pendingStopId: Long?,
    val lastStartId: Long?,
    val library: AdaptiveLibrarySnapshot?,
    val recheckedLibraryStamp: String?,
    val resolvedTunPolicy: TunPolicy?,
    val tunMatchesCurrent: Boolean,
    val runtimeRunningWithSocks: Boolean,
    val runtimeHeldWithValidTun: Boolean = false,
    val liveLinkEligibility: AdaptiveLinkEligibility,
    val nowElapsedMs: Long,
    val nowEpochSec: Long,
    val nativeHy2Allowed: Boolean,
    val hasPendingStart: Boolean = false,
)

internal sealed class AdaptivePreAdoptResult {
    data class Valid(
        val targetProfile: VpnProfile,
        val effectiveSettings: AppSettings,
        val effectivePolicy: AdaptivePolicySnapshot,
        val resolvedTunPolicy: TunPolicy,
        val targetGroup: SubscriptionGroup? = null,
        val nowEpochSec: Long = 0L,
        val nativeHy2Allowed: Boolean = false,
    ) : AdaptivePreAdoptResult()

    data class Rejected(val rejection: AdaptiveSwitchRejection) : AdaptivePreAdoptResult()
}

internal sealed class AdaptivePreAdoptPlanResult {
    data class Ready(val plan: AdaptivePlanResult.Ready) : AdaptivePreAdoptPlanResult()

    data class Rejected(
        val rejection: AdaptiveSwitchRejection,
        val detail: String,
    ) : AdaptivePreAdoptPlanResult()
}

internal data class AdaptiveNetworkCheckInput(
    val trackerSnapshot: AdaptiveLinkSnapshot,
    val livePhysicalHandle: Long?,
    val recovery: RecoveryCoordinator,
    val bridgeGeneration: Long,
)

internal data class AdaptiveCommitCheckInput(
    val currentStateRunning: Boolean,
    val runningProfileId: String?,
    val session: AdaptiveSession,
    val nowElapsedMs: Long,
    val nativeHy2Allowed: Boolean = AdaptiveRuntimeFeatures.automaticNativeHy2Enabled,
)

internal sealed class AdaptiveAdoptResult {
    data class Adopted(
        val newOpId: Long,
        val adoptedOwnerEpoch: Long = 0L,
    ) : AdaptiveAdoptResult()

    data class Rejected(val rejection: AdaptiveSwitchRejection) : AdaptiveAdoptResult()
}

internal data class AdaptivePostAdoptInput(
    val hasPendingStart: Boolean,
    val pendingStopId: Long?,
    val lastStartId: Long?,
    val liveSettings: AppSettings?,
    val session: AdaptiveSession,
    val adoptedOwnerEpoch: Long,
    val tunMatchesCurrent: Boolean,
    val trackerSnapshot: AdaptiveLinkSnapshot,
    val physicalNetworkMatches: Boolean,
    val liveLinkEligibility: AdaptiveLinkEligibility,
    val nativeHy2Allowed: Boolean = AdaptiveRuntimeFeatures.automaticNativeHy2Enabled,
)

/**
 * Immutable decision to switch the active VPN session to a verified adaptive candidate (spec 8.2).
 *
 * Distinct from [com.mirage.vpn.vpn.FailoverDecision]. Re-validates all pre-conditions under
 * `stateMutex` (disk/policy/TUN/cleanliness outside `networkLock`), then atomically checks
 * network/coordinator/command ownership under `networkLock` -> `commands.commit` -> `commands.adopt`.
 */
internal data class AdaptiveDecision(
    val token: AttemptToken,
    val candidate: PlannedCandidate,
    val trialFinishedElapsedMs: Long,
    val rootProfileId: String,
    val rootGroupId: String,
    val activeProfileId: String,
    val expectedPolicy: AdaptivePolicySnapshot,
    val expectedNetworkHandle: Long,
    val coordinator: RecoveryCoordinator,
    val ticket: RecoveryCoordinator.Ticket,
    val acceptedCommandId: Long,
    val wasValidated: Boolean,
    val fromHeld: Boolean = false,
    val baselineStopId: Long = 0L,
) {
    private fun isPendingStopBlocking(pendingStopId: Long?): Boolean {
        if (pendingStopId == null) return false
        if (pendingStopId < 0L) return true
        return if (acceptedCommandId > 0L) {
            pendingStopId >= acceptedCommandId
        } else {
            pendingStopId > baselineStopId
        }
    }

    /**
     * Step 1 (under `stateMutex`, outside `networkLock` and `TunnelCommands`):
     * re-checks probe cleanliness, manual commands, strict library & stamp, profile fingerprint,
     * group validity, scope, user selection, narrowed policy, `TunPolicy` / live TUN, runtime state,
     * trial freshness, and live excluded-UID link eligibility.
     */
    fun validateBeforeNetworkLock(input: AdaptivePreAdoptInput): AdaptivePreAdoptResult {
        if (!input.allProbeSlotsClean) {
            return AdaptivePreAdoptResult.Rejected(AdaptiveSwitchRejection.PROBE_SLOTS_UNCLEAN)
        }
        if (input.hasPendingStart) {
            return AdaptivePreAdoptResult.Rejected(AdaptiveSwitchRejection.MANUAL_COMMAND_PENDING)
        }
        if (isPendingStopBlocking(input.pendingStopId)) {
            return AdaptivePreAdoptResult.Rejected(AdaptiveSwitchRejection.MANUAL_COMMAND_PENDING)
        }
        if (input.lastStartId != null && input.lastStartId > acceptedCommandId) {
            return AdaptivePreAdoptResult.Rejected(AdaptiveSwitchRejection.MANUAL_COMMAND_PENDING)
        }
        val library = input.library
            ?: return AdaptivePreAdoptResult.Rejected(AdaptiveSwitchRejection.LIBRARY_READ_FAILED)
        if (!AdaptiveLibraryStamp.matches(library.stamp, input.recheckedLibraryStamp)) {
            return AdaptivePreAdoptResult.Rejected(AdaptiveSwitchRejection.LIBRARY_STAMP_CHANGED)
        }
        val runtimeMatches = if (fromHeld) input.runtimeHeldWithValidTun else input.runtimeRunningWithSocks
        if (!runtimeMatches) {
            return AdaptivePreAdoptResult.Rejected(AdaptiveSwitchRejection.RUNTIME_STATE_CHANGED)
        }
        val ageMs = input.nowElapsedMs - trialFinishedElapsedMs
        if (ageMs < 0L || ageMs > AdaptiveController.WINNER_FRESHNESS_MS) {
            return AdaptivePreAdoptResult.Rejected(AdaptiveSwitchRejection.TRIAL_STALE)
        }
        val expiresAt = candidate.expiresElapsedMs
        if (expiresAt != null && input.nowElapsedMs >= expiresAt) {
            return AdaptivePreAdoptResult.Rejected(AdaptiveSwitchRejection.TRIAL_STALE)
        }
        if (candidate.key.engineKind == EngineKind.NATIVE_HY2 && !input.nativeHy2Allowed) {
            return AdaptivePreAdoptResult.Rejected(AdaptiveSwitchRejection.NATIVE_HY2_DISABLED)
        }
        if (token.candidateKey != candidate.key) {
            return AdaptivePreAdoptResult.Rejected(AdaptiveSwitchRejection.KEY_MISMATCH)
        }

        // User selection check.
        if (library.settings.selectedProfileId != token.selectedAtPlan) {
            return AdaptivePreAdoptResult.Rejected(AdaptiveSwitchRejection.USER_SELECTION_CHANGED)
        }

        // Policy narrowing & settings digest check (covers DNS, MTU, IPv6, bypassLan, split apps, hy2ViaXray, resetGen).
        val narrowed = expectedPolicy.narrowWith(library.settings)
        if (!narrowed.adaptiveRecovery || narrowed.resetGeneration != expectedPolicy.resetGeneration) {
            return AdaptivePreAdoptResult.Rejected(AdaptiveSwitchRejection.POLICY_CHANGED)
        }
        val effectiveSettings = narrowed.toEffectiveSettings(library.settings)
        if (narrowed.effectiveSettingsDigest != token.settingsDigest ||
            AttemptToken.settingsDigest(effectiveSettings) != token.settingsDigest
        ) {
            return AdaptivePreAdoptResult.Rejected(AdaptiveSwitchRejection.POLICY_CHANGED)
        }

        // TUN policy & live descriptor check (must reuse the exact same valid TUN without changing split rules).
        val resolvedTunPolicy = input.resolvedTunPolicy
            ?: return AdaptivePreAdoptResult.Rejected(AdaptiveSwitchRejection.TUN_POLICY_CHANGED)
        if (!input.tunMatchesCurrent) {
            return AdaptivePreAdoptResult.Rejected(AdaptiveSwitchRejection.TUN_POLICY_CHANGED)
        }

        // Live excluded-UID link check (unvalidated link allowed if eligible).
        val liveLink = input.liveLinkEligibility
        if (liveLink !is AdaptiveLinkEligibility.Eligible || liveLink.networkHandle != expectedNetworkHandle) {
            return AdaptivePreAdoptResult.Rejected(AdaptiveSwitchRejection.LINK_INELIGIBLE)
        }

        // Target profile, fingerprint, group, scope, and capability re-check.
        val targetProfile = library.profiles.firstOrNull { it.id == candidate.profileId }
            ?: return AdaptivePreAdoptResult.Rejected(AdaptiveSwitchRejection.PROFILE_MISSING)
        if (AdaptiveHmac.profileFingerprint(targetProfile) != candidate.key.fingerprint) {
            return AdaptivePreAdoptResult.Rejected(AdaptiveSwitchRejection.FINGERPRINT_CHANGED)
        }

        val group = if (targetProfile.subscriptionId.isNotEmpty()) {
            library.subscriptions.firstOrNull { it.id == targetProfile.subscriptionId }
                ?: return AdaptivePreAdoptResult.Rejected(AdaptiveSwitchRejection.GROUP_MISSING_OR_EXPIRED)
        } else {
            null
        }
        if (group != null && group.expireEpochSec > 0L && input.nowEpochSec >= group.expireEpochSec) {
            return AdaptivePreAdoptResult.Rejected(AdaptiveSwitchRejection.GROUP_MISSING_OR_EXPIRED)
        }

        // Scope check: switching to another profile requires autoFailoverEnabled; another group requires adaptiveOtherGroups.
        val effectivePolicy = narrowed.toEffectivePolicy(
            nativeHy2GateEnabled = input.nativeHy2Allowed,
        )
        if (!effectivePolicy.isEngineAllowedForStrategy(candidate.key.engineKind, candidate.key.strategyId)) {
            return AdaptivePreAdoptResult.Rejected(AdaptiveSwitchRejection.NATIVE_HY2_DISABLED)
        }
        val isDifferentProfile = targetProfile.id != activeProfileId
        if (isDifferentProfile) {
            if (!effectivePolicy.isProfileScopeAllowed(
                    targetProfileId = targetProfile.id,
                    targetGroupId = targetProfile.subscriptionId,
                    activeProfileId = activeProfileId,
                    rootGroupId = rootGroupId,
                )
            ) {
                return AdaptivePreAdoptResult.Rejected(AdaptiveSwitchRejection.SCOPE_VIOLATION)
            }
        } else {
            // Same profile is only a valid switch if its candidate key differs (different strategy/projection).
            val activeMatchesTargetKey = token.sourceFingerprint == candidate.key.fingerprint &&
                candidate.key == token.candidateKey
            if (!activeMatchesTargetKey) {
                // Verify target key actually differs from current active key is enforced below under session check.
            }
        }

        val inspection = ProfileCapabilities.inspect(targetProfile, effectiveSettings, group, input.nowEpochSec)
        if (!inspection.eligible) {
            return AdaptivePreAdoptResult.Rejected(AdaptiveSwitchRejection.PROFILE_INELIGIBLE)
        }
        if (!effectivePolicy.isStrategyAllowed(candidate.key.strategyId, requireAdaptiveRecovery = true) ||
            candidate.key.strategyId !in inspection.allowedStrategies
        ) {
            return AdaptivePreAdoptResult.Rejected(AdaptiveSwitchRejection.STRATEGY_DISALLOWED)
        }
        val projection = com.mirage.vpn.core.adaptive.StrategyProjector.project(
            profile = targetProfile,
            strategy = candidate.key.strategyId,
            settings = effectiveSettings,
            effectivePolicy = effectivePolicy,
            requireAdaptiveRecovery = true,
        )
        if (projection !is com.mirage.vpn.core.adaptive.ProjectionResult.Accepted) {
            return AdaptivePreAdoptResult.Rejected(AdaptiveSwitchRejection.STRATEGY_DISALLOWED)
        }

        return AdaptivePreAdoptResult.Valid(
            targetProfile = targetProfile,
            effectiveSettings = effectiveSettings,
            effectivePolicy = narrowed,
            resolvedTunPolicy = resolvedTunPolicy,
            targetGroup = group,
            nowEpochSec = input.nowEpochSec,
            nativeHy2Allowed = input.nativeHy2Allowed,
        )
    }

    /**
     * Step 1b (under `stateMutex`, BEFORE `commitIfCurrentLocked` and BEFORE stopping core A):
     * runs the exact same [AdaptivePlan.build] builder used by probes and verifies that the
     * projected config, `actualEngine`, and `CandidateKey` match [candidate.key] and [token.candidateKey].
     */
    suspend fun verifyPlanBeforeAdopt(
        valid: AdaptivePreAdoptResult.Valid,
        auth: SocksCredentials? = PRECHECK_SOCKS_CREDENTIALS,
        ephemeralAddress: String? = null,
        validate: suspend (String) -> CoreValidationResult,
    ): AdaptivePreAdoptPlanResult {
        if (token.candidateKey != candidate.key) {
            return AdaptivePreAdoptPlanResult.Rejected(
                AdaptiveSwitchRejection.KEY_MISMATCH,
                "token_candidate_key_mismatch",
            )
        }
        val effectivePolicy = valid.effectivePolicy.toEffectivePolicy(
            nativeHy2GateEnabled = valid.nativeHy2Allowed,
        )
        val built = AdaptivePlan.build(
            profile = valid.targetProfile,
            settings = valid.effectiveSettings,
            auth = auth,
            strategy = candidate.key.strategyId,
            group = valid.targetGroup,
            nowEpochSec = valid.nowEpochSec,
            isolateControlTargets = true,
            ephemeralAddress = ephemeralAddress,
            effectivePolicy = effectivePolicy,
            requireAdaptiveRecovery = true,
            expectedKey = candidate.key,
            validate = validate,
        )
        return when (built) {
            is AdaptivePlanResult.Rejected -> {
                val rejection = when {
                    built.reason.startsWith("engine_mismatch:") ||
                        built.reason == "gecko_xray_fallback_rejected" ||
                        built.reason == "hy2_no_parrot_xh_fallback_rejected" -> AdaptiveSwitchRejection.ENGINE_MISMATCH
                    built.reason == "candidate_key_mismatch" -> AdaptiveSwitchRejection.KEY_MISMATCH
                    built.reason == "native_hy2_disabled" ||
                        built.reason == "native_non_base_disabled" -> AdaptiveSwitchRejection.NATIVE_HY2_DISABLED
                    else -> AdaptiveSwitchRejection.PROJECTION_MISMATCH
                }
                AdaptivePreAdoptPlanResult.Rejected(rejection, built.reason)
            }
            is AdaptivePlanResult.Ready -> {
                when {
                    built.engineKind != candidate.key.engineKind -> AdaptivePreAdoptPlanResult.Rejected(
                        AdaptiveSwitchRejection.ENGINE_MISMATCH,
                        "engine_mismatch:${built.engineKind.name}!=${candidate.key.engineKind.name}",
                    )
                    built.candidateKey != candidate.key || built.candidateKey != token.candidateKey -> AdaptivePreAdoptPlanResult.Rejected(
                        AdaptiveSwitchRejection.KEY_MISMATCH,
                        "candidate_key_mismatch",
                    )
                    else -> AdaptivePreAdoptPlanResult.Ready(built)
                }
            }
        }
    }

    // Plan validation may suspend in JNI. A command, consent or library change during
    // that window must veto adoption while the old tunnel is still intact.
    fun recheckAfterPlan(initial: AdaptivePreAdoptInput, live: AdaptivePreAdoptInput): AdaptivePreAdoptResult {
        if (!AdaptiveLibraryStamp.matches(initial.library?.stamp, live.library?.stamp)) {
            return AdaptivePreAdoptResult.Rejected(AdaptiveSwitchRejection.LIBRARY_STAMP_CHANGED)
        }
        if (initial.resolvedTunPolicy != live.resolvedTunPolicy) {
            return AdaptivePreAdoptResult.Rejected(AdaptiveSwitchRejection.TUN_POLICY_CHANGED)
        }
        return validateBeforeNetworkLock(live)
    }

    /**
     * Step 2 (must be invoked while holding `networkLock`, never doing disk/network/IPC I/O):
     * verifies tracker epochs, coordinator identity, ticket, physical link, bridge generation,
     * then enters short `commands.commit(expected)` -> `commands.adopt(expected, operation, onAccepted)`.
     */
    fun commitIfCurrentLocked(
        commands: TunnelCommands,
        expected: Long,
        operation: Job,
        onAccepted: () -> Unit,
        networkInput: AdaptiveNetworkCheckInput,
        commitInput: AdaptiveCommitCheckInput,
    ): AdaptiveAdoptResult {
        if (expected != token.opId) {
            return AdaptiveAdoptResult.Rejected(AdaptiveSwitchRejection.COMMAND_SUPERSEDED)
        }
        if (!token.coordinatorIdentity.matches(networkInput.recovery) || coordinator !== networkInput.recovery) {
            return AdaptiveAdoptResult.Rejected(AdaptiveSwitchRejection.COORDINATOR_CHANGED)
        }
        if (!networkInput.recovery.valid(ticket) || networkInput.recovery.revision != token.ticketRevision) {
            return AdaptiveAdoptResult.Rejected(AdaptiveSwitchRejection.TICKET_INVALID)
        }
        val snap = networkInput.trackerSnapshot
        if (snap.registrationEpoch != token.registrationEpoch ||
            snap.linkEpoch != token.linkEpoch ||
            snap.networkHandle != expectedNetworkHandle ||
            snap.uidBlocked
        ) {
            return AdaptiveAdoptResult.Rejected(AdaptiveSwitchRejection.LINK_CHANGED)
        }
        if (networkInput.livePhysicalHandle == null || networkInput.livePhysicalHandle != expectedNetworkHandle) {
            return AdaptiveAdoptResult.Rejected(AdaptiveSwitchRejection.LINK_CHANGED)
        }
        if (networkInput.bridgeGeneration != token.bridgeGeneration) {
            return AdaptiveAdoptResult.Rejected(AdaptiveSwitchRejection.BRIDGE_CHANGED)
        }

        var result: AdaptiveAdoptResult = AdaptiveAdoptResult.Rejected(AdaptiveSwitchRejection.COMMAND_SUPERSEDED)
        val committed = commands.commit(expected) {
            if (commands.hasPendingStart()) {
                result = AdaptiveAdoptResult.Rejected(AdaptiveSwitchRejection.MANUAL_COMMAND_PENDING)
                return@commit
            }
            val ageMs = commitInput.nowElapsedMs - trialFinishedElapsedMs
            if (ageMs < 0L || ageMs > AdaptiveController.WINNER_FRESHNESS_MS) {
                result = AdaptiveAdoptResult.Rejected(AdaptiveSwitchRejection.TRIAL_STALE)
                return@commit
            }
            val expiresAt = candidate.expiresElapsedMs
            if (expiresAt != null && commitInput.nowElapsedMs >= expiresAt) {
                result = AdaptiveAdoptResult.Rejected(AdaptiveSwitchRejection.TRIAL_STALE)
                return@commit
            }
            if (!commitInput.currentStateRunning || (!fromHeld && commitInput.runningProfileId != activeProfileId)) {
                result = AdaptiveAdoptResult.Rejected(AdaptiveSwitchRejection.RUNTIME_STATE_CHANGED)
                return@commit
            }
            val session = commitInput.session
            if (!session.isOwnerCurrent(token.sessionEpoch, token.ownerEpoch)) {
                result = AdaptiveAdoptResult.Rejected(AdaptiveSwitchRejection.OWNER_CHANGED)
                return@commit
            }
            val livePolicy = session.policy
            if (livePolicy == null ||
                !livePolicy.adaptiveRecovery ||
                livePolicy.resetGeneration != expectedPolicy.resetGeneration ||
                livePolicy.effectiveSettingsDigest != token.settingsDigest
            ) {
                result = AdaptiveAdoptResult.Rejected(AdaptiveSwitchRejection.POLICY_CHANGED)
                return@commit
            }
            val liveEffective = livePolicy.toEffectivePolicy(
                nativeHy2GateEnabled = commitInput.nativeHy2Allowed,
            )
            if (!liveEffective.isEngineAllowedForStrategy(candidate.key.engineKind, candidate.key.strategyId)) {
                result = AdaptiveAdoptResult.Rejected(AdaptiveSwitchRejection.NATIVE_HY2_DISABLED)
                return@commit
            }
            if (!liveEffective.isStrategyAllowed(candidate.key.strategyId, requireAdaptiveRecovery = true)) {
                result = AdaptiveAdoptResult.Rejected(AdaptiveSwitchRejection.STRATEGY_DISALLOWED)
                return@commit
            }
            if (!liveEffective.isProfileScopeAllowed(
                    targetProfileId = candidate.profileId,
                    targetGroupId = candidate.groupId,
                    activeProfileId = activeProfileId,
                    rootGroupId = rootGroupId,
                )
            ) {
                result = AdaptiveAdoptResult.Rejected(AdaptiveSwitchRejection.SCOPE_VIOLATION)
                return@commit
            }
            val state = session.state
            if (state.phase != AdaptivePhase.SWITCH) {
                // Active path recovered, local alarm fired, or policy narrowed before adopt.
                result = AdaptiveAdoptResult.Rejected(AdaptiveSwitchRejection.OWNER_CHANGED)
                return@commit
            }
            if (fromHeld && (!state.held || !state.trafficHeld)) {
                result = AdaptiveAdoptResult.Rejected(AdaptiveSwitchRejection.RUNTIME_STATE_CHANGED)
                return@commit
            }
            // On a live path, switching to the exact same profile & CandidateKey is a no-op.
            // From HELD (`socksPort == 0`), restarting the original BASE key is valid and preferred first (spec 7.2, 7.3).
            if (!fromHeld && candidate.profileId == activeProfileId && state.activeKey == candidate.key) {
                result = AdaptiveAdoptResult.Rejected(AdaptiveSwitchRejection.SCOPE_VIOLATION)
                return@commit
            }
            val budgetLedger = state.preSwitchLedger ?: state.ledger
            if (!budgetLedger.canSwitch(commitInput.nowElapsedMs)) {
                result = AdaptiveAdoptResult.Rejected(AdaptiveSwitchRejection.BUDGET_EXHAUSTED)
                return@commit
            }
            val newOpId = commands.adopt(
                expected = expected,
                operation = operation,
                rejectIfPendingStart = true,
                onAccepted = onAccepted,
            )
            if (newOpId == null) {
                result = AdaptiveAdoptResult.Rejected(
                    if (commands.hasPendingStart()) AdaptiveSwitchRejection.MANUAL_COMMAND_PENDING
                    else AdaptiveSwitchRejection.ADOPT_FAILED,
                )
                return@commit
            }
            // Debit budget (already reflected in SWITCH state) and transfer ownership so late callbacks are dropped.
            val adoptedOwnerEpoch = session.markSwitchAdopted(
                token.sessionEpoch,
                token.ownerEpoch,
                commitInput.nowElapsedMs,
            ) ?: token.ownerEpoch
            result = AdaptiveAdoptResult.Adopted(newOpId, adoptedOwnerEpoch)
        }
        if (!committed) {
            return AdaptiveAdoptResult.Rejected(AdaptiveSwitchRejection.COMMAND_SUPERSEDED)
        }
        return result
    }

    /**
     * Step 3 (post-adopt readiness guard during `connectLocked`, invoked outside `networkLock`):
     * re-checks pending START/STOP, live disk settings & policy narrowing, owner/session/phase,
     * live TUN match, excluded-UID tracker snapshot, physical network + coordinator/ticket (LOCAL),
     * and live link eligibility. Returns `null` when valid, or the rejection reason otherwise.
     */
    fun validatePostAdopt(input: AdaptivePostAdoptInput): AdaptiveSwitchRejection? {
        if (input.hasPendingStart ||
            isPendingStopBlocking(input.pendingStopId) ||
            (input.lastStartId != null && input.lastStartId > acceptedCommandId)
        ) {
            return AdaptiveSwitchRejection.MANUAL_COMMAND_PENDING
        }
        val session = input.session
        if (!session.isSessionAdaptive || !session.isOwnerCurrent(token.sessionEpoch, input.adoptedOwnerEpoch)) {
            return AdaptiveSwitchRejection.OWNER_CHANGED
        }
        if (session.state.phase != AdaptivePhase.SWITCH) {
            return AdaptiveSwitchRejection.OWNER_CHANGED
        }
        val memPolicy = session.policy
        if (memPolicy == null ||
            !memPolicy.adaptiveRecovery ||
            memPolicy.resetGeneration != expectedPolicy.resetGeneration ||
            memPolicy.effectiveSettingsDigest != token.settingsDigest
        ) {
            return AdaptiveSwitchRejection.POLICY_CHANGED
        }
        val liveSettings = input.liveSettings ?: return AdaptiveSwitchRejection.LIBRARY_READ_FAILED
        if (liveSettings.selectedProfileId != token.selectedAtPlan) {
            return AdaptiveSwitchRejection.USER_SELECTION_CHANGED
        }
        val narrowed = expectedPolicy.narrowWith(liveSettings)
        if (!narrowed.adaptiveRecovery || narrowed.resetGeneration != expectedPolicy.resetGeneration) {
            return AdaptiveSwitchRejection.POLICY_CHANGED
        }
        val effectiveSettings = narrowed.toEffectiveSettings(liveSettings)
        if (narrowed.effectiveSettingsDigest != token.settingsDigest ||
            AttemptToken.settingsDigest(effectiveSettings) != token.settingsDigest
        ) {
            return AdaptiveSwitchRejection.POLICY_CHANGED
        }
        val effectivePolicy = narrowed.toEffectivePolicy(
            nativeHy2GateEnabled = input.nativeHy2Allowed,
        )
        if (!effectivePolicy.isEngineAllowedForStrategy(candidate.key.engineKind, candidate.key.strategyId)) {
            return AdaptiveSwitchRejection.NATIVE_HY2_DISABLED
        }
        if (!effectivePolicy.isStrategyAllowed(candidate.key.strategyId, requireAdaptiveRecovery = true)) {
            return AdaptiveSwitchRejection.STRATEGY_DISALLOWED
        }
        if (!effectivePolicy.isProfileScopeAllowed(
                targetProfileId = candidate.profileId,
                targetGroupId = candidate.groupId,
                activeProfileId = activeProfileId,
                rootGroupId = rootGroupId,
            )
        ) {
            return AdaptiveSwitchRejection.SCOPE_VIOLATION
        }
        if (!input.tunMatchesCurrent) {
            return AdaptiveSwitchRejection.TUN_POLICY_CHANGED
        }
        val snap = input.trackerSnapshot
        if (snap.registrationEpoch != token.registrationEpoch ||
            snap.linkEpoch != token.linkEpoch ||
            snap.networkHandle != expectedNetworkHandle ||
            snap.uidBlocked
        ) {
            return AdaptiveSwitchRejection.LINK_CHANGED
        }
        if (!input.physicalNetworkMatches) {
            return AdaptiveSwitchRejection.TICKET_INVALID
        }
        val liveLink = input.liveLinkEligibility
        if (liveLink !is AdaptiveLinkEligibility.Eligible || liveLink.networkHandle != expectedNetworkHandle) {
            return AdaptiveSwitchRejection.LINK_INELIGIBLE
        }
        return null
    }

    override fun toString(): String =
        "AdaptiveDecision(token=$token, candidate=$candidate, validated=$wasValidated)"

    companion object {
        internal val PRECHECK_SOCKS_CREDENTIALS = SocksCredentials(
            port = 10808,
            username = "ns-precheck",
            password = "ns-precheck",
        )

        /**
         * Builds an [AdaptiveDecision] from a verified trial ONLY when the original launch context
         * captured before running the trial still matches the live coordinator, ticket, link, bridge,
         * policy, selection, and owner (K04). Never re-issues a fresh token for a stale trial.
         */
        fun fromVerifiedTrial(
            launchContext: TrialLaunchContext?,
            candidate: PlannedCandidate,
            requestId: Long,
            trialFinishedElapsedMs: Long,
            rootProfileId: String,
            rootGroupId: String,
            activeProfileId: String,
            acceptedCommandId: Long,
            fromHeld: Boolean,
            baselineStopId: Long = 0L,
            currentSessionEpoch: Long,
            currentOwnerEpoch: Long,
            currentOpId: Long,
            currentCoordinator: RecoveryCoordinator,
            currentTicket: RecoveryCoordinator.Ticket?,
            currentLinkSnapshot: AdaptiveLinkSnapshot,
            currentLinkEligibility: AdaptiveLinkEligibility,
            currentBridgeGeneration: Long,
            currentPolicy: AdaptivePolicySnapshot?,
            currentSelectedAtPlan: String?,
            currentSourceFingerprint: String,
        ): AdaptiveDecision? {
            if (launchContext == null) return null
            if (launchContext.requestId != requestId ||
                launchContext.profileId != candidate.profileId ||
                launchContext.candidateKey != candidate.key
            ) {
                return null
            }
            if (launchContext.sessionEpoch != currentSessionEpoch ||
                launchContext.ownerEpoch != currentOwnerEpoch ||
                launchContext.opId != currentOpId
            ) {
                return null
            }
            if (!launchContext.coordinatorIdentity.matches(currentCoordinator) ||
                launchContext.coordinator !== currentCoordinator
            ) {
                return null
            }
            if (currentTicket == null ||
                currentTicket.revision != launchContext.ticket.revision ||
                !currentCoordinator.valid(launchContext.ticket)
            ) {
                return null
            }
            if (currentBridgeGeneration != launchContext.bridgeGeneration) {
                return null
            }
            if (currentLinkSnapshot.registrationEpoch != launchContext.registrationEpoch ||
                currentLinkSnapshot.linkEpoch != launchContext.linkEpoch
            ) {
                return null
            }
            if (currentLinkEligibility !is AdaptiveLinkEligibility.Eligible ||
                currentLinkEligibility.networkHandle != launchContext.networkHandle
            ) {
                return null
            }
            if (currentPolicy == null ||
                !currentPolicy.adaptiveRecovery ||
                currentPolicy.resetGeneration != launchContext.policySnapshot.resetGeneration ||
                currentPolicy.effectiveSettingsDigest != launchContext.policySnapshot.effectiveSettingsDigest
            ) {
                return null
            }
            if (currentSelectedAtPlan != launchContext.selectedAtPlan ||
                currentSourceFingerprint != launchContext.sourceFingerprint
            ) {
                return null
            }

            val token = AttemptToken(
                sessionEpoch = launchContext.sessionEpoch,
                ownerEpoch = launchContext.ownerEpoch,
                opId = launchContext.opId,
                registrationEpoch = launchContext.registrationEpoch,
                linkEpoch = launchContext.linkEpoch,
                coordinatorIdentity = launchContext.coordinatorIdentity,
                ticketRevision = launchContext.ticket.revision,
                bridgeGeneration = launchContext.bridgeGeneration,
                settingsDigest = launchContext.policySnapshot.effectiveSettingsDigest,
                sourceFingerprint = launchContext.sourceFingerprint,
                selectedAtPlan = launchContext.selectedAtPlan,
                candidateKey = launchContext.candidateKey,
                requestId = launchContext.requestId,
            )
            return AdaptiveDecision(
                token = token,
                candidate = candidate,
                trialFinishedElapsedMs = trialFinishedElapsedMs,
                rootProfileId = rootProfileId,
                rootGroupId = rootGroupId,
                activeProfileId = activeProfileId,
                expectedPolicy = launchContext.policySnapshot,
                expectedNetworkHandle = launchContext.networkHandle,
                coordinator = launchContext.coordinator,
                ticket = launchContext.ticket,
                acceptedCommandId = acceptedCommandId,
                wasValidated = launchContext.wasValidated,
                fromHeld = fromHeld,
                baselineStopId = baselineStopId,
            )
        }
    }
}

/**
 * Immutable launch context captured BEFORE a candidate trial starts executing (K04).
 * Bound to a specific `requestId`, `profileId`, and `candidateKey`, and compared against
 * live state at admission without ever re-signing an old result under a newer context.
 */
internal data class TrialLaunchContext(
    val requestId: Long,
    val sessionEpoch: Long,
    val ownerEpoch: Long,
    val opId: Long,
    val coordinator: RecoveryCoordinator,
    val coordinatorIdentity: CoordinatorIdentity,
    val ticket: RecoveryCoordinator.Ticket,
    val registrationEpoch: Long,
    val linkEpoch: Long,
    val networkHandle: Long,
    val wasValidated: Boolean,
    val bridgeGeneration: Long,
    val policySnapshot: AdaptivePolicySnapshot,
    val sourceFingerprint: String,
    val selectedAtPlan: String?,
    val candidateKey: com.mirage.vpn.data.CandidateKey,
    val profileId: String,
)

/**
 * Context carried into `connectLocked` after [AdaptiveDecision.commitIfCurrentLocked] succeeds.
 * Used by `ensureAdaptiveReady` to verify that the command, excluded-UID link, same valid TUN,
 * and adaptive policy remain intact throughout engine start and HEV bridge startup.
 */
internal data class AdaptiveAdmission<T>(
    val decision: AdaptiveDecision,
    val opId: Long,
    val expectedTun: T,
    val expectedTunPolicy: TunPolicy,
    val effectivePolicy: AdaptivePolicySnapshot,
    val effectiveSettings: AppSettings,
    val adoptedOwnerEpoch: Long = decision.token.ownerEpoch,
    val targetGroup: SubscriptionGroup? = null,
    val planNowEpochSec: Long = 0L,
    val nativeHy2Allowed: Boolean = false,
)
