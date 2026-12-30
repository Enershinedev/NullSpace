package com.mirage.vpn.vpn

import android.os.SystemClock
import android.util.Log
import com.mirage.vpn.BuildConfig
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.core.ProbeAttemptEvent
import com.mirage.vpn.core.ProbeDestination

internal enum class TimingStage {
    COMMAND_SENT, COMMAND_RECEIVED, START_QUEUED, TUNNEL_LOCKED, POLICY_READY,
    PREVIOUS_STOPPING, PREVIOUS_STOPPED, SOCKS_PORT_SELECTING, CONFIG_PREPARING, CONFIG_READY,
    XRAY_STARTING, HY2_STARTING, CORE_START_RETURNED, SOCKS_AUTHENTICATED, HY2_VIA_XRAY,
    TUN_ACQUIRING, TUN_ESTABLISHED, TUN_REUSED, HEV_STARTING, HEV_RUNNING, RUNNING_PUBLISHED,
    START_CANCELLED, START_FAILED,
    NETWORK_VALIDATED, NETWORK_UNVALIDATED, LOCAL_FAULT,
    PROBE_STARTED, SOCKS_RESPONSE, PROBE_LOCAL_ERROR, PROBE_TRANSPORT_ERROR, PROBE_TARGET_ERROR,
    PROBE_PRIMARY_STARTED, PROBE_PRIMARY_SUCCESS, PROBE_PRIMARY_TIMEOUT,
    PROBE_PRIMARY_LOCAL, PROBE_PRIMARY_TRANSPORT, PROBE_PRIMARY_TARGET, PROBE_PRIMARY_CANCELLED,
    PROBE_SECONDARY_STARTED, PROBE_SECONDARY_SUCCESS, PROBE_SECONDARY_TIMEOUT,
    PROBE_SECONDARY_LOCAL, PROBE_SECONDARY_TRANSPORT, PROBE_SECONDARY_TARGET, PROBE_SECONDARY_CANCELLED,
    PROBE_RESULT_PRIMARY, PROBE_RESULT_SECONDARY, PROBE_RESULT_LOCAL, PROBE_ROUND_CANCELLED,
    PATH_FAILURE_CONFIRMED, BRIDGE_REPAIR, ENGINE_REPAIR, PROFILE_REPAIR, HOLD_TUN,
    REPAIR_SKIPPED, REPAIR_LOCAL_READY, REPAIR_FAILED,
    ADAPTIVE_SEARCH_STARTED, ADAPTIVE_TRIAL_STARTED, ADAPTIVE_TRIAL_FINISHED,
    ADAPTIVE_WOULD_SWITCH, ADAPTIVE_ADOPT, ADAPTIVE_HELD, ADAPTIVE_ACTIVE_VERIFIED,
    ADAPTIVE_CANCELLED,
}

/** Debug logcat only. Fields are limited to stages and numeric correlation data. */
internal object VpnTiming {
    fun now(): Long = if (BuildConfig.DEBUG) SystemClock.elapsedRealtimeNanos() else 0L

    private val monitorEvents = java.util.concurrent.atomic.AtomicInteger()
    private val originMs by lazy { SystemClock.elapsedRealtime() }

    /** Bounded, typed debug telemetry. Never serialize a snapshot or any network identifiers. */
    fun monitor(
        snapshot: VpnStatusSnapshot,
        mode: MonitorRoundMode? = null,
        rejection: MonitorRoundRejection? = null,
        received: Boolean = false,
        refresh: Boolean = false,
    ) {
        if (!BuildConfig.DEBUG || monitorEvents.getAndIncrement() >= 160) return
        val event = when {
            received -> if (refresh) "IPC_REFRESH" else "IPC"
            rejection != null -> "REJECT"
            mode != null -> "PLAN"
            else -> "PUBLISH"
        }
        val start = originMs
        val age = (System.currentTimeMillis() - snapshot.updatedAtMs).coerceIn(0L, 60_000L)
        Log.d("NullSpaceMonitor", "t=${SystemClock.elapsedRealtime() - start} event=$event " +
            "phase=${snapshot.adaptivePhase} reason=${snapshot.adaptiveReason} mode=$mode " +
            "reject=$rejection health=${snapshot.health} ageMs=$age")
    }

    fun mark(
        operationId: Long,
        stage: TimingStage,
        revision: Long = -1,
        atNs: Long = now(),
        previousOp: Long? = null,
        roundId: Long? = null,
    ) {
        val sink = VpnObservability.activeOrNull()
        if (sink != null) {
            val kind = when (stage) {
                TimingStage.BRIDGE_REPAIR,
                TimingStage.ENGINE_REPAIR,
                TimingStage.PROFILE_REPAIR,
                TimingStage.HOLD_TUN,
                -> VpnEventKind.REPAIR_STARTED
                TimingStage.REPAIR_LOCAL_READY,
                TimingStage.REPAIR_FAILED,
                TimingStage.REPAIR_SKIPPED,
                -> VpnEventKind.REPAIR_RESULT
                TimingStage.ADAPTIVE_ADOPT -> VpnEventKind.PROFILE_SWITCH
                TimingStage.ADAPTIVE_ACTIVE_VERIFIED -> VpnEventKind.MAIN_PATH_VERIFIED
                TimingStage.PATH_FAILURE_CONFIRMED -> VpnEventKind.FAILURE_CONFIRMED
                else -> null
            }
            if (kind != null) {
                val roundTag = roundId ?: "na"
                sink.recordEvent(
                    VpnObservabilityEvent(
                        kind = kind,
                        reason = stage.name,
                        operationId = operationId,
                        revision = revision,
                        roundId = roundId,
                        dedupKey = "timing:${stage.name}:$operationId:$revision:$roundTag",
                        atElapsedMs = atNs / 1_000_000L,
                    ),
                )
            }
        }
        if (!BuildConfig.DEBUG) return
        val parent = previousOp?.let { " previousOp=$it" }.orEmpty()
        val round = roundId?.let { " roundId=$it" }.orEmpty()
        Log.d("NullSpaceTiming", "stage=${stage.name} op=$operationId revision=$revision atNs=$atNs$parent$round")
    }

    fun markProbeAttempt(
        operationId: Long,
        revision: Long,
        roundId: Long,
        destination: ProbeDestination,
        event: ProbeAttemptEvent,
    ) {
        val primary = destination == ProbeDestination.PRIMARY
        val stage = when (event) {
            ProbeAttemptEvent.STARTED -> if (primary) TimingStage.PROBE_PRIMARY_STARTED else TimingStage.PROBE_SECONDARY_STARTED
            ProbeAttemptEvent.SUCCESS -> if (primary) TimingStage.PROBE_PRIMARY_SUCCESS else TimingStage.PROBE_SECONDARY_SUCCESS
            ProbeAttemptEvent.TIMEOUT -> if (primary) TimingStage.PROBE_PRIMARY_TIMEOUT else TimingStage.PROBE_SECONDARY_TIMEOUT
            ProbeAttemptEvent.LOCAL -> if (primary) TimingStage.PROBE_PRIMARY_LOCAL else TimingStage.PROBE_SECONDARY_LOCAL
            ProbeAttemptEvent.TRANSPORT -> if (primary) TimingStage.PROBE_PRIMARY_TRANSPORT else TimingStage.PROBE_SECONDARY_TRANSPORT
            ProbeAttemptEvent.TARGET -> if (primary) TimingStage.PROBE_PRIMARY_TARGET else TimingStage.PROBE_SECONDARY_TARGET
            ProbeAttemptEvent.CANCELLED -> if (primary) TimingStage.PROBE_PRIMARY_CANCELLED else TimingStage.PROBE_SECONDARY_CANCELLED
        }
        mark(operationId, stage, revision, roundId = roundId)
    }
}
