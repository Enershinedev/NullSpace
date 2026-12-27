package com.mirage.vpn.vpn

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.mirage.vpn.data.AdaptiveFeatures
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AdaptiveReason
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.hasExperimentsConsent
import com.mirage.vpn.data.NullSpaceLogger
import com.mirage.vpn.data.NullSpaceStorage
import com.mirage.vpn.data.SplitTunnelMode
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.TunnelConfigDigest
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnIpc
import com.mirage.vpn.data.VpnStatusSnapshot

internal enum class TunnelConfigReconnectStatus {
    UP_TO_DATE,
    CHECKING,
    RECONNECT_REQUIRED,
    INVALID_INCLUDE,
}

data class ReconcileResult(
    val snapshot: VpnStatusSnapshot,
    val corrected: Boolean,
    val reason: String? = null,
)

internal data class VpnStateConsumeOutcome(
    val snapshot: VpnStatusSnapshot,
    val changed: Boolean,
    val shouldRequestSync: Boolean,
)

internal class VpnStateConsumer(
    initial: VpnStatusSnapshot = VpnStatusSnapshot(),
) {
    private data class UnknownEnumRefreshKey(
        val servicePid: Int,
        val operationId: Long,
    )

    private data class OptimisticStopGuard(
        val servicePid: Int,
        val operationId: Long,
        val stoppedAtMs: Long,
    )

    var snapshot: VpnStatusSnapshot = initial
        private set
    var revision: Long = 0L
        private set
    var hasAuthoritativeState: Boolean = false
        private set

    private var lastUnknownEnumRefreshKey: UnknownEnumRefreshKey? = null
    private var nullPayloadRefreshPending: Boolean = false
    private var optimisticStopGuard: OptimisticStopGuard? = null

    private fun isBlockedByOptimisticStop(incoming: VpnStatusSnapshot): Boolean {
        val guard = optimisticStopGuard ?: return false
        if (incoming.state != VpnConnectionState.RUNNING && incoming.state != VpnConnectionState.STARTING) {
            return false
        }
        if (guard.servicePid != 0 && incoming.servicePid == guard.servicePid && incoming.operationId <= guard.operationId) {
            return true
        }
        if (guard.servicePid == 0 && incoming.servicePid == 0 &&
            incoming.operationId <= guard.operationId && incoming.updatedAtMs <= guard.stoppedAtMs
        ) {
            return true
        }
        return false
    }

    fun onBroadcast(parsed: VpnIpc.ParsedVpnSnapshot?): VpnStateConsumeOutcome {
        if (parsed == null) {
            val shouldRequest = !nullPayloadRefreshPending
            nullPayloadRefreshPending = true
            return VpnStateConsumeOutcome(snapshot, changed = false, shouldRequestSync = shouldRequest)
        }
        nullPayloadRefreshPending = false
        val incoming = parsed.snapshot
        if (isBlockedByOptimisticStop(incoming)) {
            return VpnStateConsumeOutcome(snapshot, changed = false, shouldRequestSync = false)
        }
        if (hasAuthoritativeState && !VpnStateSync.accepts(snapshot, incoming)) {
            return VpnStateConsumeOutcome(snapshot, changed = false, shouldRequestSync = false)
        }
        optimisticStopGuard = null
        snapshot = incoming
        revision++
        hasAuthoritativeState = true
        val shouldRequest = if (parsed.requiresRefresh) {
            val key = UnknownEnumRefreshKey(incoming.servicePid, incoming.operationId)
            if (lastUnknownEnumRefreshKey == key) {
                false
            } else {
                lastUnknownEnumRefreshKey = key
                true
            }
        } else {
            lastUnknownEnumRefreshKey = null
            false
        }
        return VpnStateConsumeOutcome(snapshot, changed = true, shouldRequestSync = shouldRequest)
    }

    fun onReconcileResult(startedRevision: Long, reconciled: VpnStatusSnapshot): VpnStateConsumeOutcome {
        if (startedRevision != revision) {
            return VpnStateConsumeOutcome(snapshot, changed = false, shouldRequestSync = false)
        }
        if (isBlockedByOptimisticStop(reconciled)) {
            return VpnStateConsumeOutcome(snapshot, changed = false, shouldRequestSync = false)
        }
        if (hasAuthoritativeState && !VpnStateSync.accepts(snapshot, reconciled)) {
            return VpnStateConsumeOutcome(snapshot, changed = false, shouldRequestSync = false)
        }
        optimisticStopGuard = null
        snapshot = reconciled
        revision++
        hasAuthoritativeState = true
        return VpnStateConsumeOutcome(snapshot, changed = true, shouldRequestSync = false)
    }

    fun applyOptimisticStop(current: VpnStatusSnapshot): VpnStatusSnapshot {
        optimisticStopGuard = OptimisticStopGuard(
            servicePid = current.servicePid,
            operationId = current.operationId,
            stoppedAtMs = current.updatedAtMs,
        )
        snapshot = VpnStatusSnapshot(
            state = VpnConnectionState.STOPPING,
            profileId = current.profileId,
            profileName = current.profileName,
            servicePid = current.servicePid,
            operationId = current.operationId,
            updatedAtMs = current.updatedAtMs,
        )
        revision++
        hasAuthoritativeState = true
        return snapshot
    }

    fun applyOptimisticState(state: VpnConnectionState): VpnStatusSnapshot {
        optimisticStopGuard = null
        snapshot = VpnStatusSnapshot(
            state = state,
            servicePid = snapshot.servicePid,
            operationId = snapshot.operationId,
            updatedAtMs = snapshot.updatedAtMs,
        )
        revision++
        hasAuthoritativeState = true
        return snapshot
    }
}

object VpnStateSync {

    const val STARTING_STALE_MS = 18_000L
    const val STOPPING_STALE_MS = 10_000L
    private val reconcileLock = Any()

    fun findVpnProcessPid(context: Context): Int? {
        val am = context.getSystemService(ActivityManager::class.java) ?: return null
        val targetProcess = "${context.packageName}:vpn"
        return runCatching {
            am.runningAppProcesses
                ?.firstOrNull { it.processName == targetProcess }
                ?.pid
        }.getOrNull()
    }

    @Suppress("DEPRECATION")
    fun isSystemVpnActive(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        return runCatching {
            val active = cm.activeNetwork
            if (active != null &&
                cm.getNetworkCapabilities(active)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            ) {
                return@runCatching true
            }
            cm.allNetworks.any { net ->
                cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
        }.getOrDefault(false)
    }

    internal fun needsFailoverReconnect(snapshot: VpnStatusSnapshot, enabled: Boolean) =
        snapshot.state == VpnConnectionState.RUNNING && snapshot.failoverActive != enabled

    internal fun evaluateTunnelConfigReconnect(
        snapshot: VpnStatusSnapshot,
        confirmedSettings: AppSettings,
        tunPolicyResolution: TunPolicyResolution? = null,
        refreshInFlight: Boolean = false,
        fallbackConfigChanged: Boolean = false,
    ): TunnelConfigReconnectStatus {
        if (snapshot.state != VpnConnectionState.RUNNING) {
            return TunnelConfigReconnectStatus.UP_TO_DATE
        }

        val effectiveResolution = TunPolicy.resolveImmediateOrNull(confirmedSettings)
            ?: tunPolicyResolution
            ?: TunPolicyResolution.Pending

        if (effectiveResolution is TunPolicyResolution.InvalidInclude) {
            return TunnelConfigReconnectStatus.INVALID_INCLUDE
        }

        val applied = snapshot.appliedConfigDigest?.trim()?.ifBlank { null }
        if (applied != null) {
            return when {
                applied.startsWith(TunnelConfigDigest.PREFIX_TC2) -> when (effectiveResolution) {
                    is TunPolicyResolution.Resolved -> {
                        val currentDigest = effectiveResolution.policy.appliedTunnelConfigDigest(
                            confirmedSettings.hy2ViaXray,
                        )
                        when {
                            applied != currentDigest -> TunnelConfigReconnectStatus.RECONNECT_REQUIRED
                            refreshInFlight -> TunnelConfigReconnectStatus.CHECKING
                            else -> TunnelConfigReconnectStatus.UP_TO_DATE
                        }
                    }

                    is TunPolicyResolution.InvalidInclude -> TunnelConfigReconnectStatus.INVALID_INCLUDE
                    TunPolicyResolution.Pending -> TunnelConfigReconnectStatus.CHECKING
                    TunPolicyResolution.Failed -> TunnelConfigReconnectStatus.RECONNECT_REQUIRED
                }

                applied.startsWith(TunnelConfigDigest.PREFIX_TC1) -> {
                    val pausedWithNonEmptyOrInclude = !confirmedSettings.splitTunnelEnabled && (
                        confirmedSettings.splitTunnelMode != SplitTunnelMode.EXCLUDE ||
                            confirmedSettings.excludedApps.any { it.trim().isNotEmpty() }
                        )
                    when {
                        // tc1 records package names only. Even identical names can now have new UIDs.
                        confirmedSettings.effectiveSplitTunnelConfig().apps.isNotEmpty() ||
                            pausedWithNonEmptyOrInclude -> TunnelConfigReconnectStatus.RECONNECT_REQUIRED
                        applied != confirmedSettings.legacyTc1TunnelConfigDigest() ->
                            TunnelConfigReconnectStatus.RECONNECT_REQUIRED
                        effectiveResolution is TunPolicyResolution.Pending || refreshInFlight ->
                            TunnelConfigReconnectStatus.CHECKING
                        effectiveResolution is TunPolicyResolution.Failed ->
                            TunnelConfigReconnectStatus.RECONNECT_REQUIRED
                        else -> TunnelConfigReconnectStatus.UP_TO_DATE
                    }
                }

                else -> TunnelConfigReconnectStatus.RECONNECT_REQUIRED
            }
        }

        if (fallbackConfigChanged || snapshot.mtu != confirmedSettings.effectiveMtu()) {
            return TunnelConfigReconnectStatus.RECONNECT_REQUIRED
        }
        return when {
            effectiveResolution is TunPolicyResolution.Pending || refreshInFlight ->
                TunnelConfigReconnectStatus.CHECKING
            effectiveResolution is TunPolicyResolution.Failed ->
                TunnelConfigReconnectStatus.RECONNECT_REQUIRED
            else -> TunnelConfigReconnectStatus.UP_TO_DATE
        }
    }

    internal fun needsTunnelConfigReconnect(
        snapshot: VpnStatusSnapshot,
        confirmedSettings: AppSettings,
        fallbackConfigChanged: Boolean = false,
        tunPolicyResolution: TunPolicyResolution? = null,
        refreshInFlight: Boolean = false,
    ): Boolean = evaluateTunnelConfigReconnect(
        snapshot = snapshot,
        confirmedSettings = confirmedSettings,
        tunPolicyResolution = tunPolicyResolution,
        refreshInFlight = refreshInFlight,
        fallbackConfigChanged = fallbackConfigChanged,
    ) == TunnelConfigReconnectStatus.RECONNECT_REQUIRED

    internal fun needsProfileConfigReconnect(
        snapshot: VpnStatusSnapshot,
        confirmedSettings: AppSettings,
        profiles: List<com.mirage.vpn.data.VpnProfile>,
        fallbackProfileChanged: Boolean = false,
    ): Boolean {
        if (snapshot.state != VpnConnectionState.RUNNING) return false
        val appliedProfile = snapshot.appliedProfileDigest
        if (appliedProfile.isNullOrBlank()) return fallbackProfileChanged
        val activeId = snapshot.profileId
        if (activeId.isNullOrBlank()) return false
        val current = profiles.firstOrNull { it.id == activeId } ?: return true
        return current.connectionConfigDigest(confirmedSettings.hy2ViaXray) != appliedProfile
    }

    internal fun needsVpnReconnect(
        snapshot: VpnStatusSnapshot,
        confirmedSettings: AppSettings,
        fallbackConfigChanged: Boolean = false,
        featureEnabled: Boolean = AdaptiveFeatures.enabled,
        profiles: List<com.mirage.vpn.data.VpnProfile>? = null,
        tunPolicyResolution: TunPolicyResolution? = null,
        refreshInFlight: Boolean = false,
        fallbackProfileChanged: Boolean = false,
    ): Boolean {
        if (snapshot.state != VpnConnectionState.RUNNING) return false
        val tunnelStatus = evaluateTunnelConfigReconnect(
            snapshot = snapshot,
            confirmedSettings = confirmedSettings,
            tunPolicyResolution = tunPolicyResolution,
            refreshInFlight = refreshInFlight,
            fallbackConfigChanged = fallbackConfigChanged,
        )
        if (tunnelStatus == TunnelConfigReconnectStatus.INVALID_INCLUDE) return false
        return tunnelStatus == TunnelConfigReconnectStatus.RECONNECT_REQUIRED ||
            (profiles != null && needsProfileConfigReconnect(snapshot, confirmedSettings, profiles, fallbackProfileChanged)) ||
            needsFailoverReconnect(snapshot, confirmedSettings.autoFailoverEnabled) ||
            needsAdaptiveReconnect(snapshot, confirmedSettings, featureEnabled)
    }

    /**
     * Separate reconnect check for adaptive recovery policy changes (spec 5.2, 9.2).
     * Enabling adaptive mode or returning to BASE after an applied strategy takes effect
     * on the next reconnect without dropping the live tunnel automatically.
     */
    internal fun needsAdaptiveReconnect(
        snapshot: VpnStatusSnapshot,
        settings: AppSettings,
        featureEnabled: Boolean = AdaptiveFeatures.enabled,
    ): Boolean {
        if (!featureEnabled || snapshot.state != VpnConnectionState.RUNNING) return false
        if (settings.adaptiveRecovery != snapshot.adaptiveActive) return true
        if (!settings.adaptiveRecovery && snapshot.strategy != StrategyId.BASE) return true
        return false
    }

    internal fun needsBaseReturnAction(
        snapshot: VpnStatusSnapshot,
        settings: AppSettings,
    ): Boolean = snapshot.state == VpnConnectionState.RUNNING &&
        snapshot.strategy != StrategyId.BASE &&
        (!settings.adaptiveRecovery || !settings.hasExperimentsConsent())

    internal fun accepts(current: VpnStatusSnapshot, incoming: VpnStatusSnapshot): Boolean {
        if (incoming.updatedAtMs != current.updatedAtMs) return incoming.updatedAtMs > current.updatedAtMs
        return incoming.servicePid != current.servicePid || incoming.operationId >= current.operationId
    }

    private fun hasStaleAdaptiveFields(snapshot: VpnStatusSnapshot): Boolean =
        snapshot.adaptiveActive ||
            snapshot.adaptivePhase != AdaptivePhase.OFF ||
            snapshot.adaptiveReason != AdaptiveReason.NONE ||
            snapshot.strategy != StrategyId.BASE ||
            snapshot.attemptCount != 0 ||
            snapshot.nextRetryAtElapsedMs != 0L ||
            snapshot.trafficHeld

    fun reconcileSnapshot(
        saved: VpnStatusSnapshot,
        liveVpnPid: Int?,
        systemVpnActive: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): ReconcileResult {
        if (liveVpnPid == null) {
            if (saved.state != VpnConnectionState.STOPPED || hasStaleAdaptiveFields(saved)) {
                return ReconcileResult(
                    snapshot = VpnStatusSnapshot(
                        state = VpnConnectionState.STOPPED,
                        profileId = saved.profileId,
                        profileName = saved.profileName,
                        errorMessage = saved.errorMessage,
                        updatedAtMs = nowMs,
                    ),
                    corrected = true,
                    reason = "vpn_process_dead",
                )
            }
            return ReconcileResult(snapshot = saved, corrected = false)
        }

        if (saved.servicePid != 0 && saved.servicePid != liveVpnPid &&
            (saved.state != VpnConnectionState.STOPPED || hasStaleAdaptiveFields(saved))
        ) {
            return ReconcileResult(
                snapshot = VpnStatusSnapshot(
                    state = VpnConnectionState.STOPPED,
                    profileId = saved.profileId,
                    profileName = saved.profileName,
                    servicePid = liveVpnPid,
                    updatedAtMs = nowMs,
                ),
                corrected = true,
                reason = "stale_pid",
            )
        }

        if (saved.state == VpnConnectionState.STARTING &&
            saved.updatedAtMs > 0L &&
            nowMs - saved.updatedAtMs > STARTING_STALE_MS
        ) {
            return ReconcileResult(
                snapshot = VpnStatusSnapshot(
                    state = VpnConnectionState.STOPPED,
                    profileId = saved.profileId,
                    profileName = saved.profileName,
                    errorMessage = "Превышено время подключения",
                    servicePid = liveVpnPid,
                    updatedAtMs = nowMs,
                ),
                corrected = true,
                reason = "starting_timeout",
            )
        }

        if (saved.state == VpnConnectionState.STOPPING &&
            saved.updatedAtMs > 0L &&
            nowMs - saved.updatedAtMs > STOPPING_STALE_MS
        ) {
            return ReconcileResult(
                snapshot = VpnStatusSnapshot(
                    state = VpnConnectionState.STOPPED,
                    profileId = saved.profileId,
                    profileName = saved.profileName,
                    servicePid = liveVpnPid,
                    updatedAtMs = nowMs,
                ),
                corrected = true,
                reason = "stopping_timeout",
            )
        }

        if (saved.state == VpnConnectionState.RUNNING && !systemVpnActive) {
            return ReconcileResult(
                snapshot = saved,
                corrected = false,
                reason = "no_system_vpn",
            )
        }

        return ReconcileResult(snapshot = saved, corrected = false)
    }

    fun reconcile(context: Context): ReconcileResult = synchronized(reconcileLock) {
        val saved = NullSpaceStorage.readVpnState(context)
        val livePid = findVpnProcessPid(context)
        val systemVpnActive = isSystemVpnActive(context)
        val nowMs = System.currentTimeMillis()
        val result = reconcileSnapshot(
            saved = saved,
            liveVpnPid = livePid,
            systemVpnActive = systemVpnActive,
            nowMs = nowMs,
        )
        if (result.corrected || result.reason != null) {
            val ageMs = if (saved.updatedAtMs > 0L) nowMs - saved.updatedAtMs else -1L
            NullSpaceLogger.w(
                context,
                "StateSync",
                "Обнаружен рассинхрон состояния VPN",
                mapOf(
                    "reason" to result.reason,
                    "corrected" to result.corrected,
                    "savedState" to saved.state.name,
                    "savedPid" to saved.servicePid,
                    "livePid" to livePid,
                    "systemVpnActive" to systemVpnActive,
                    "ageMs" to ageMs,
                ),
            )
        }
        // A reconciliation is only an observation. Never overwrite a newer service event.
        result
    }
}
