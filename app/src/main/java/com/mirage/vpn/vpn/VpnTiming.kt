package com.mirage.vpn.vpn

import android.os.SystemClock
import android.util.Log
import com.mirage.vpn.BuildConfig

internal enum class TimingStage {
    COMMAND_SENT, COMMAND_RECEIVED, START_QUEUED, TUNNEL_LOCKED, POLICY_READY,
    PREVIOUS_STOPPING, PREVIOUS_STOPPED, SOCKS_PORT_SELECTING, CONFIG_PREPARING, CONFIG_READY,
    XRAY_STARTING, HY2_STARTING, CORE_START_RETURNED, SOCKS_AUTHENTICATED, HY2_VIA_XRAY,
    TUN_ACQUIRING, TUN_ESTABLISHED, TUN_REUSED, HEV_STARTING, HEV_RUNNING, RUNNING_PUBLISHED,
    START_CANCELLED, START_FAILED,
    NETWORK_VALIDATED, NETWORK_UNVALIDATED, LOCAL_FAULT,
    PROBE_STARTED, SOCKS_RESPONSE, PROBE_LOCAL_ERROR, PROBE_TRANSPORT_ERROR, PROBE_TARGET_ERROR,
    PATH_FAILURE_CONFIRMED, BRIDGE_REPAIR, ENGINE_REPAIR, PROFILE_REPAIR, HOLD_TUN,
    REPAIR_SKIPPED, REPAIR_LOCAL_READY, REPAIR_FAILED,
}

/** Debug logcat only. Fields are limited to stages and numeric correlation data. */
internal object VpnTiming {
    fun now(): Long = if (BuildConfig.DEBUG) SystemClock.elapsedRealtimeNanos() else 0L

    fun mark(
        operationId: Long,
        stage: TimingStage,
        revision: Long = -1,
        atNs: Long = now(),
        previousOp: Long? = null,
    ) {
        if (!BuildConfig.DEBUG) return
        val parent = previousOp?.let { " previousOp=$it" }.orEmpty()
        Log.d("NullSpaceTiming", "stage=${stage.name} op=$operationId revision=$revision atNs=$atNs$parent")
    }
}
