package com.mirage.vpn.vpn

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.mirage.vpn.data.AdaptiveFeatures
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AdaptiveReason
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.NullSpaceLogger
import com.mirage.vpn.data.NullSpaceStorage
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnStatusSnapshot

data class ReconcileResult(
    val snapshot: VpnStatusSnapshot,
    val corrected: Boolean,
    val reason: String? = null,
)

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
        (!settings.adaptiveRecovery || !settings.adaptiveExperiments)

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
