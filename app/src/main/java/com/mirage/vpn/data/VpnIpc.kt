package com.mirage.vpn.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import com.mirage.vpn.vpn.CoreVpnService
import android.os.SystemClock
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CopyOnWriteArrayList

internal data class VpnCommandRecord(
    val isStop: Boolean,
    val id: Long,
    val bootCount: Int? = null,
    val elapsedNs: Long = id,
) {
    fun sameBoot(boot: Int?, nowNs: Long): Boolean =
        if (boot != null && boot >= 0 && bootCount != null && bootCount >= 0) boot == bootCount
        else elapsedNs <= nowNs + 1_000_000L // Legacy logical ticks may lead the clock slightly.

    fun pendingForSubscription(snapshot: VpnStatusSnapshot?, livePid: Int?, boot: Int, nowNs: Long): Boolean {
        if (isStop || id == snapshot?.commandId) return false
        if (livePid != null || snapshot?.let { it.state != VpnConnectionState.STOPPED || it.trafficHeld } == true) {
            return true
        }
        return sameBoot(boot, nowNs) && nowNs - elapsedNs < START_GRACE_NS
    }

    companion object {
        private const val START_GRACE_NS = 30_000_000_000L
    }
}

internal data class VpnStartStamp(
    val stopEpoch: Long,
    val stopCommandId: Long,
    val createdAtCommandId: Long,
)

internal sealed interface VpnStartDispatchResult {
    data class Dispatched(val commandId: Long) : VpnStartDispatchResult
    data object Superseded : VpnStartDispatchResult
    data class Failed(val error: Throwable) : VpnStartDispatchResult
}

internal class VpnCommandGate(
    private val clockNs: () -> Long,
) {
    // Fast in-memory lock: NEVER performs file I/O, OS file locks, or Binder IPC.
    private val stateLock = Any()
    // Process-local lock for vpn.command reads/writes: NEVER held across Binder IPC.
    private val commandFileLock = Any()

    private val stopRequestsFlow = MutableStateFlow(0L)
    val latestStopRequest: StateFlow<Long> = stopRequestsFlow.asStateFlow()

    @Volatile
    private var stopEpoch: Long = 0L

    @Volatile
    private var latestStopId: Long = 0L

    // Stamps and queued STOPs are ordered by elapsed time within this boot.
    // Committed IDs also advance past the disk record, even when uptime resets.
    private var lastGeneratedId: Long = 0L
    private var lastCommittedId: Long = 0L
    @Volatile
    private var latestCommittedStartStampAt: Long = 0L

    private fun allocateCommandId(previous: VpnCommandRecord?, elapsedNs: Long): Long {
        val floor = maxOf(previous?.id ?: 0L, lastCommittedId)
        return maxOf(elapsedNs, Math.incrementExact(floor)).also { lastCommittedId = it }
    }

    private fun encode(kind: String, id: Long, boot: Int?, elapsedNs: Long): String {
        val epoch = boot ?: -1
        return if (boot == null && id == elapsedNs) "$kind:$id" else "$kind:$id:$epoch:$elapsedNs"
    }

    private val stopListeners = CopyOnWriteArrayList<() -> Unit>()

    private fun nextIdLocked(): Long {
        val now = clockNs()
        val next = if (now > lastGeneratedId) now else lastGeneratedId + 1L
        lastGeneratedId = next
        return next
    }

    private fun notifyStopListeners() {
        for (listener in stopListeners) {
            runCatching { listener() }
        }
    }

    private inline fun <T> withStorageSection(
        noinline withStorageLock: ((() -> Unit) -> Unit)?,
        crossinline block: () -> T,
    ): T {
        synchronized(commandFileLock) {
            if (withStorageLock == null) {
                return block()
            }
            var result: T? = null
            var failure: Throwable? = null
            withStorageLock {
                try {
                    result = block()
                } catch (t: Throwable) {
                    failure = t
                }
            }
            failure?.let { throw it }
            @Suppress("UNCHECKED_CAST")
            return result as T
        }
    }

    fun addStopListener(listener: () -> Unit): () -> Unit {
        stopListeners.add(listener)
        return { stopListeners.remove(listener) }
    }

    fun captureStartStamp(): VpnStartStamp = synchronized(stateLock) {
        val createdAt = nextIdLocked()
        VpnStartStamp(
            stopEpoch = stopEpoch,
            stopCommandId = latestStopId,
            createdAtCommandId = createdAt,
        )
    }

    fun isStampCurrentInMemory(stamp: VpnStartStamp): Boolean =
        stamp.stopEpoch == stopEpoch &&
            stamp.stopCommandId == latestStopId &&
            stamp.createdAtCommandId >= latestCommittedStartStampAt

    fun recordStop(
        writeCommand: (String) -> Unit,
        dispatch: (Long) -> Unit,
        readCommand: () -> String? = { null },
        bootCount: Int? = null,
    ): Long {
        val tick = registerStopInMemory()
        var id = tick
        val outcome = persistStopIfLatest(tick, readCommand, writeCommand, bootCount = bootCount, onAllocated = { id = it })
        if (outcome != StopPersistOutcome.SUPERSEDED) dispatch(id)
        return id
    }

    /**
     * Немедленно регистрирует STOP в памяти (отзывая любой ожидающий START в этом процессе)
     * без дискового I/O и Binder на вызывающем потоке. Опциональный [enqueueInOrder]
     * вызывается под быстрым in-memory замком для строгого FIFO-порядка постановки в фоновую очередь.
     */
    fun registerStopInMemory(enqueueInOrder: ((Long) -> Unit)? = null): Long {
        val id: Long
        synchronized(stateLock) {
            id = nextIdLocked()
            stopEpoch++
            latestStopId = id
            stopRequestsFlow.value = id
            enqueueInOrder?.invoke(id)
        }
        notifyStopListeners()
        return id
    }

    internal enum class StopPersistOutcome {
        WRITTEN,
        SUPERSEDED,
        FAILED,
    }

    internal fun persistStopIfLatest(
        id: Long,
        readCommand: () -> String?,
        writeCommand: (String) -> Unit,
        withStorageLock: ((() -> Unit) -> Unit)? = null,
        bootCount: Int? = null,
        onAllocated: (Long) -> Unit = {},
    ): StopPersistOutcome = try {
        withStorageSection(withStorageLock) {
            val current = VpnIpc.parseCommandRecord(readCommand())
            if (current != null && current.sameBoot(bootCount, clockNs()) && current.elapsedNs >= id) {
                return@withStorageSection StopPersistOutcome.SUPERSEDED
            }
            val commandId = allocateCommandId(current, id)
            onAllocated(commandId)
            writeCommand(encode("stop", commandId, bootCount, id))
            StopPersistOutcome.WRITTEN
        }
    } catch (_: Throwable) {
        StopPersistOutcome.FAILED
    }

    private fun rollbackStartIfUnchanged(
        startId: Long,
        previous: String?,
        readCommand: () -> String?,
        writeCommand: (String) -> Unit,
        deleteCommand: () -> Unit,
        withStorageLock: ((() -> Unit) -> Unit)?,
    ) {
        runCatching {
            withStorageSection(withStorageLock) {
                val current = runCatching { readCommand() }.getOrNull()
                if (VpnIpc.startId(current) != startId) return@withStorageSection
                if (previous != null) writeCommand(previous) else deleteCommand()
            }
        }
    }

    fun dispatchStart(
        stamp: VpnStartStamp?,
        canCommit: () -> Boolean = { true },
        readCommand: () -> String?,
        writeCommand: (String) -> Unit,
        deleteCommand: () -> Unit,
        sendStart: (Long) -> Unit,
        withStorageLock: ((() -> Unit) -> Unit)? = null,
        bootCount: Int? = null,
    ): VpnStartDispatchResult {
        if (!canCommit()) return VpnStartDispatchResult.Superseded
        if (stamp != null && !isStampCurrentInMemory(stamp)) return VpnStartDispatchResult.Superseded

        var previous: String? = null
        var committedId: Long? = null
        var committedTick = 0L
        val writeFailure: Throwable? = try {
            val superseded = withStorageSection(withStorageLock) {
                if (!canCommit()) return@withStorageSection true
                if (stamp != null && !isStampCurrentInMemory(stamp)) return@withStorageSection true
                val prev = readCommand()
                previous = prev
                val current = VpnIpc.parseCommandRecord(prev)
                if (stamp != null && current?.isStop == true && current.sameBoot(bootCount, clockNs()) &&
                    current.elapsedNs > stamp.createdAtCommandId
                ) {
                    synchronized(stateLock) {
                        stopEpoch++
                        latestStopId = maxOf(latestStopId, current.elapsedNs)
                        lastGeneratedId = maxOf(lastGeneratedId, latestStopId)
                        stopRequestsFlow.value = latestStopId
                    }
                    return@withStorageSection true
                }
                // Automatic selection may query ConnectivityManager. Never block STOP on that Binder call.
                if (!canCommit()) return@withStorageSection true
                val tick = synchronized(stateLock) {
                    if (stamp != null && (
                        stamp.stopEpoch != stopEpoch ||
                            stamp.stopCommandId != latestStopId ||
                            stamp.createdAtCommandId < latestCommittedStartStampAt
                        )
                    ) {
                        return@synchronized null
                    }
                    nextIdLocked()
                } ?: return@withStorageSection true

                val allocatedId = allocateCommandId(current, tick)
                committedTick = tick
                writeCommand(encode("start", allocatedId, bootCount, tick))
                synchronized(stateLock) {
                    val committedStampAt = stamp?.createdAtCommandId ?: tick
                    if (committedStampAt > latestCommittedStartStampAt) {
                        latestCommittedStartStampAt = committedStampAt
                    }
                }
                committedId = allocatedId
                false
            }
            if (superseded) return VpnStartDispatchResult.Superseded
            null
        } catch (e: Throwable) {
            e
        }
        if (writeFailure != null) {
            return VpnStartDispatchResult.Failed(writeFailure)
        }
        val id = committedId ?: return VpnStartDispatchResult.Superseded

        // Re-check before Binder IPC (outside all locks) so a STOP registered while we waited
        // for the file lock immediately supersedes this START without calling sendStart.
        val supersededBeforeSend = !canCommit() ||
            (stamp != null && !isStampCurrentInMemory(stamp)) ||
            latestStopId > committedTick
        if (supersededBeforeSend) {
            rollbackStartIfUnchanged(id, previous, readCommand, writeCommand, deleteCommand, withStorageLock)
            return VpnStartDispatchResult.Superseded
        }

        return try {
            sendStart(id)
            VpnStartDispatchResult.Dispatched(id)
        } catch (e: Throwable) {
            rollbackStartIfUnchanged(id, previous, readCommand, writeCommand, deleteCommand, withStorageLock)
            VpnStartDispatchResult.Failed(e)
        }
    }

    fun <T> synchronizedCommand(block: () -> T): T = synchronized(commandFileLock) { block() }

    /**
     * Согласует файл vpn.command после отклонения START [rejectedCommandId]:
     * меняет запись ТОЛЬКО если файл всё ещё содержит ровно `start:<rejectedCommandId>`,
     * никогда не перезаписывая более новый STOP или START поверх.
     */
    fun reconcileRejectedStart(
        rejectedCommandId: Long,
        activeCommandId: Long?,
        readCommand: () -> String?,
        writeCommand: (String) -> Unit,
        deleteCommand: () -> Unit,
        withStorageLock: ((() -> Unit) -> Unit)? = null,
        bootCount: Int? = null,
    ): Boolean = withStorageSection(withStorageLock) {
        if (rejectedCommandId <= 0L) return@withStorageSection false
        val current = runCatching { readCommand() }.getOrNull() ?: return@withStorageSection false
        val parsed = VpnIpc.parseCommandRecord(current) ?: return@withStorageSection false
        if (parsed.isStop || parsed.id != rejectedCommandId) return@withStorageSection false
        if (activeCommandId != null && activeCommandId > 0L) {
            val effectiveBoot = bootCount ?: parsed.bootCount
            val effectiveElapsed = if (effectiveBoot != null) {
                minOf(parsed.elapsedNs, clockNs())
            } else {
                activeCommandId
            }
            writeCommand(encode("start", activeCommandId, effectiveBoot, effectiveElapsed))
        } else {
            deleteCommand()
        }
        true
    }
}

object VpnIpc {

    const val ACTION_MONITOR_CHANGED = "com.mirage.vpn.action.MONITOR_CHANGED"
    private const val EXTRA_DIAGNOSTIC_STATE = "extra_diagnostic_state"
    private const val EXTRA_HEALTH = "extra_health"
    const val ACTION_START = "com.mirage.vpn.action.START"
    const val ACTION_STOP = "com.mirage.vpn.action.STOP"
    const val ACTION_REQUEST_STATE = "com.mirage.vpn.action.REQUEST_STATE"
    const val ACTION_CMD_STOP = "com.mirage.vpn.action.CMD_STOP"
    internal const val ACTION_STOP_SESSION = "com.mirage.vpn.action.STOP_SESSION"
    internal const val ACTION_ISOLATED_OBSERVE_TUN = "com.mirage.vpn.action.ISOLATED_OBSERVE_TUN"
    const val ACTION_STATE_CHANGED = "com.mirage.vpn.action.STATE_CHANGED"
    const val ACTION_TRAFFIC_STATS = "com.mirage.vpn.action.TRAFFIC_STATS"
    const val ACTION_LOGS_UPDATED = "com.mirage.vpn.action.LOGS_UPDATED"
    const val ACTION_LIBRARY_UPDATED = "com.mirage.vpn.action.LIBRARY_UPDATED"
    const val EXTRA_PROFILE_ID = "extra_profile_id"
    const val EXTRA_TX_BYTES = "extra_tx_bytes"
    const val EXTRA_RX_BYTES = "extra_rx_bytes"
    const val EXTRA_TX_BPS = "extra_tx_bps"
    const val EXTRA_RX_BPS = "extra_rx_bps"

    const val EXTRA_STATE = "extra_state"
    const val EXTRA_PROFILE_NAME = "extra_profile_name"
    const val EXTRA_ENGINE_NAME = "extra_engine_name"
    const val EXTRA_MTU = "extra_mtu"
    const val EXTRA_SOCKS_PORT = "extra_socks_port"
    const val EXTRA_ERROR_MESSAGE = "extra_error_message"
    const val EXTRA_CONNECTED_SINCE_MS = "extra_connected_since_ms"
    const val EXTRA_SERVICE_PID = "extra_service_pid"
    const val EXTRA_UPDATED_AT_MS = "extra_updated_at_ms"
    const val EXTRA_OPERATION_ID = "extra_operation_id"

    const val EXTRA_COMMAND_ID = "extra_command_id"
    internal const val EXTRA_ALLOW_TUN_REPLACEMENT = "extra_allow_tun_replacement"
    internal const val EXTRA_EXPECTED_CONFIG_DIGEST = "extra_expected_config_digest"
    internal const val EXTRA_AUTO_START = "extra_auto_start"
    internal const val EXTRA_AUTO_HAS_NETWORK = "extra_auto_has_network"
    internal const val EXTRA_AUTO_NETWORK_TYPE = "extra_auto_network_type"
    internal const val EXTRA_AUTO_FROM_CURRENT_RUN = "extra_auto_from_current_run"
    internal const val EXTRA_AUTO_MEASURED_AT_MS = "extra_auto_measured_at_ms"
    internal const val EXTRA_AUTO_PING_METHOD = "extra_auto_ping_method"
    internal const val EXTRA_AUTO_SELECTION_GENERATION = "extra_auto_selection_generation"
    internal const val EXTRA_AUTO_NETWORK_REVISION = "extra_auto_network_revision"
    private const val EXTRA_AUTO_SUBSCRIPTION = "extra_auto_subscription"
    internal const val EXTRA_AUTO_NETWORK_HANDLE = "extra_auto_network_handle"
    private const val EXTRA_ALWAYS_ON = "extra_always_on"
    private const val EXTRA_LOCKDOWN = "extra_lockdown"
    private const val EXTRA_FAILOVER = "extra_failover"
    private const val EXTRA_ADAPTIVE_ACTIVE = "extra_adaptive_active"
    private const val EXTRA_ADAPTIVE_PHASE = "extra_adaptive_phase"
    private const val EXTRA_ADAPTIVE_REASON = "extra_adaptive_reason"
    private const val EXTRA_ADAPTIVE_STRATEGY = "extra_adaptive_strategy"
    private const val EXTRA_ADAPTIVE_ATTEMPTS = "extra_adaptive_attempts"
    private const val EXTRA_ADAPTIVE_NEXT_RETRY_ELAPSED_MS = "extra_adaptive_next_retry_elapsed_ms"
    private const val EXTRA_TRAFFIC_HELD = "extra_traffic_held"
    private const val EXTRA_APPLIED_CONFIG_DIGEST = "extra_applied_config_digest"
    private const val EXTRA_APPLIED_PROFILE_DIGEST = "extra_applied_profile_digest"
    private const val EXTRA_NOTICE = "extra_network_notice"
    internal const val EXTRA_TRAFFIC_OBSERVER = "extra_traffic_observer"
    internal const val EXTRA_LOGS_OBSERVER = "extra_logs_observer"
    internal const val EXTRA_OBSERVER_TIME_NS = "extra_observer_time_ns"

    internal const val EXTRA_OBS_SERVICE_PID = "obs_service_pid"
    internal const val EXTRA_OBS_OPERATION_ID = "obs_operation_id"
    internal const val EXTRA_OBS_STATE = "obs_state"
    internal const val EXTRA_OBS_ENGINE_NAME = "obs_engine_name"
    internal const val EXTRA_OBS_SOCKS_PORT = "obs_socks_port"
    internal const val EXTRA_OBS_TRAFFIC_HELD = "obs_traffic_held"
    internal const val EXTRA_OBS_HEALTH = "obs_health"
    internal const val EXTRA_OBS_ADAPTIVE_ACTIVE = "obs_adaptive_active"
    internal const val EXTRA_OBS_ADAPTIVE_PHASE = "obs_adaptive_phase"
    internal const val EXTRA_OBS_ADAPTIVE_TRIAL_STARTS = "obs_adaptive_trial_starts"
    internal const val EXTRA_OBS_TUN_FD = "obs_tun_fd"
    internal const val EXTRA_OBS_TUN_TARGET_PATH = "obs_tun_target_path"
    internal const val EXTRA_OBS_TUN_IS_CHAR_DEVICE = "obs_tun_is_char_device"
    internal const val EXTRA_OBS_TUN_IFACE_NAME = "obs_tun_iface_name"
    internal const val EXTRA_OBS_TUN_ESTABLISH_GEN = "obs_tun_establish_gen"
    internal const val EXTRA_OBS_BRIDGE_RUNNING = "obs_bridge_running"

    private val commandGate = VpnCommandGate(SystemClock::elapsedRealtimeNanos)
    internal val latestStopRequest = commandGate.latestStopRequest

    internal fun captureStartStamp(): VpnStartStamp = commandGate.captureStartStamp()

    internal fun isStartStampCurrent(stamp: VpnStartStamp): Boolean = commandGate.isStampCurrentInMemory(stamp)

    internal fun addStopListener(listener: () -> Unit): () -> Unit = commandGate.addStopListener(listener)

    // Activity, tile and boot receiver share the app process. Publish before
    // dispatch so even a STOP sent before :vpn exists supersedes a queued START.
    private fun commandFile(context: Context) = File(context.noBackupFilesDir, "vpn.command")

    private fun bootCount(context: Context): Int = runCatching {
        android.provider.Settings.Global.getInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, -1)
    }.getOrDefault(-1)

    internal fun stopId(command: String?): Long? = parseCommandRecord(command)?.takeIf { it.isStop }?.id

    internal fun startId(command: String?): Long? = parseCommandRecord(command)?.takeUnless { it.isStop }?.id

    internal fun parseCommandRecord(command: String?): VpnCommandRecord? {
        val parts = command?.trim()?.split(':') ?: return null
        val stop = when (parts[0]) {
            "start" -> false
            "stop" -> true
            else -> return null
        }
        val id = parts.getOrNull(1)?.trim()?.toLongOrNull() ?: return null
        return when (parts.size) {
            2 -> VpnCommandRecord(stop, id)
            4 -> VpnCommandRecord(stop, id, parts[2].toIntOrNull() ?: return null, parts[3].toLongOrNull() ?: return null)
            else -> null
        }
    }

    internal fun readLatestCommand(context: Context): VpnCommandRecord? {
        val file = commandFile(context)
        if (!file.exists()) return null
        return parseCommandRecord(file.readText())
    }

    internal fun pendingStop(context: Context): Long? = runCatching {
        stopId(commandFile(context).takeIf { it.exists() }?.readText())
    }.getOrNull()

    // The UI can request a refresh before the VPN process publishes STARTING.
    internal fun subscriptionStartPending(context: Context, snapshot: VpnStatusSnapshot?, livePid: Int?): Boolean {
        val boot = bootCount(context)
        return commandGate.synchronizedCommand {
            withCommandFileLock(context) {
                val file = commandFile(context)
                if (Files.notExists(file.toPath())) return@withCommandFileLock false
                val record = parseCommandRecord(file.readText())
                if (record == null) {
                    NullSpaceLogger.w(context, "IPC", "Повреждённый файл vpn.command при проверке подписки")
                    return@withCommandFileLock false
                }
                record.pendingForSubscription(snapshot, livePid, boot, SystemClock.elapsedRealtimeNanos())
            }
        }
    }

    private fun commandLockFile(context: Context) = File(context.noBackupFilesDir, "vpn.command.lock")

    private fun <T> withCommandFileLock(context: Context, block: () -> T): T {
        val lockFile = commandLockFile(context)
        lockFile.parentFile?.mkdirs()
        java.io.RandomAccessFile(lockFile, "rw").use { raf ->
            raf.channel.lock().use {
                return block()
            }
        }
    }

    private fun rememberUnlocked(context: Context, command: String) {
        val file = commandFile(context)
        val temp = File(file.parentFile, "vpn.command.tmp.${android.os.Process.myPid()}")
        java.io.FileOutputStream(temp).use { out ->
            out.write(command.toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    internal fun reconcileRejectedStart(
        context: Context,
        rejectedCommandId: Long,
        activeCommandId: Long?,
    ): Boolean = runCatching {
        commandGate.reconcileRejectedStart(
            rejectedCommandId = rejectedCommandId,
            activeCommandId = activeCommandId,
            readCommand = { commandFile(context).takeIf { it.exists() }?.readText() },
            writeCommand = { rememberUnlocked(context, it) },
            deleteCommand = { commandFile(context).delete() },
            withStorageLock = { block -> withCommandFileLock(context, block) },
            bootCount = bootCount(context),
        )
    }.getOrDefault(false)

    internal data class RawAutomaticStartFields(
        val isAutoStart: Boolean = false,
        val expectedConfigDigest: String? = null,
        val hasNetworkExpectation: Boolean = false,
        val expectedNetworkTypeName: String? = null,
        val fromCurrentRun: Boolean = false,
        val expectedMeasuredAtMs: Long? = null,
        val expectedMethodName: String? = null,
        val selectionGeneration: Long = 0L,
        val expectedNetworkRevision: Long? = null,
        val expectedNetworkHandle: Long? = null,
        val expectedSubscriptionId: String? = null,
    )

    internal fun toAutomaticStartFields(
        expectedConfigDigest: String? = null,
        automaticExpectation: com.mirage.vpn.vpn.AutomaticStartExpectation? = null,
        isAutomaticStart: Boolean = false,
    ): RawAutomaticStartFields? {
        val isAuto = isAutomaticStart || automaticExpectation != null || !expectedConfigDigest.isNullOrBlank()
        if (!isAuto) return null
        val digest = automaticExpectation?.expectedConfigDigest?.ifBlank { null }
            ?: expectedConfigDigest?.ifBlank { null }
        return RawAutomaticStartFields(
            isAutoStart = true,
            expectedConfigDigest = digest,
            hasNetworkExpectation = automaticExpectation?.hasNetworkExpectation ?: isAutomaticStart,
            expectedNetworkTypeName = automaticExpectation?.expectedNetworkType?.name,
            fromCurrentRun = automaticExpectation?.fromCurrentRun ?: false,
            expectedMeasuredAtMs = automaticExpectation?.expectedMeasuredAtMs,
            expectedMethodName = automaticExpectation?.expectedMethod?.name,
            selectionGeneration = automaticExpectation?.selectionGeneration ?: 0L,
            expectedNetworkRevision = automaticExpectation?.expectedNetworkRevision,
            expectedNetworkHandle = automaticExpectation?.expectedNetworkHandle,
            expectedSubscriptionId = automaticExpectation?.expectedSubscriptionId,
        )
    }

    internal fun parseAutomaticExpectationFields(
        fields: RawAutomaticStartFields,
    ): com.mirage.vpn.vpn.AutomaticStartExpectation? {
        val digest = fields.expectedConfigDigest?.ifBlank { null }
        val hasAnyAutoMarker = fields.isAutoStart ||
            digest != null ||
            fields.hasNetworkExpectation ||
            fields.selectionGeneration > 0L ||
            fields.expectedNetworkRevision != null ||
            fields.expectedSubscriptionId != null ||
            fields.expectedNetworkHandle != null
        if (!hasAnyAutoMarker) return null
        val networkType = fields.expectedNetworkTypeName?.let { raw ->
            runCatching { PingNetworkType.valueOf(raw) }.getOrNull()
        }
        val method = fields.expectedMethodName?.let { raw ->
            runCatching { PingMethod.valueOf(raw) }.getOrNull()
        }
        return com.mirage.vpn.vpn.AutomaticStartExpectation(
            expectedConfigDigest = digest.orEmpty(),
            expectedNetworkType = networkType,
            fromCurrentRun = fields.fromCurrentRun,
            expectedMeasuredAtMs = fields.expectedMeasuredAtMs?.takeIf { it > 0L },
            expectedMethod = method,
            hasNetworkExpectation = fields.hasNetworkExpectation || fields.isAutoStart,
            selectionGeneration = fields.selectionGeneration.coerceAtLeast(0L),
            expectedNetworkRevision = fields.expectedNetworkRevision,
            expectedNetworkHandle = fields.expectedNetworkHandle,
            expectedSubscriptionId = fields.expectedSubscriptionId,
        )
    }

    internal fun startVpnIfCurrent(
        context: Context,
        profileId: String,
        stamp: VpnStartStamp?,
        expectedConfigDigest: String? = null,
        automaticExpectation: com.mirage.vpn.vpn.AutomaticStartExpectation? = null,
        isAutomaticStart: Boolean = false,
        allowTunReplacement: Boolean = true,
        canCommit: () -> Boolean = { true },
    ): VpnStartDispatchResult = commandGate.dispatchStart(
        bootCount = bootCount(context),
        stamp = stamp,
        canCommit = canCommit,
        readCommand = { commandFile(context).takeIf { it.exists() }?.readText() },
        writeCommand = { rememberUnlocked(context, it) },
        deleteCommand = { commandFile(context).delete() },
        withStorageLock = { block -> withCommandFileLock(context, block) },
        sendStart = { id ->
            val autoFields = toAutomaticStartFields(
                expectedConfigDigest = expectedConfigDigest,
                automaticExpectation = automaticExpectation,
                isAutomaticStart = isAutomaticStart,
            )
            val intent = Intent(context, CoreVpnService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_PROFILE_ID, profileId)
                putExtra(EXTRA_COMMAND_ID, id)
                putExtra(EXTRA_ALLOW_TUN_REPLACEMENT, allowTunReplacement)
                if (autoFields != null) {
                    putExtra(EXTRA_AUTO_START, true)
                    autoFields.expectedConfigDigest?.let { putExtra(EXTRA_EXPECTED_CONFIG_DIGEST, it) }
                    putExtra(EXTRA_AUTO_HAS_NETWORK, autoFields.hasNetworkExpectation)
                    autoFields.expectedNetworkTypeName?.let { putExtra(EXTRA_AUTO_NETWORK_TYPE, it) }
                    putExtra(EXTRA_AUTO_FROM_CURRENT_RUN, autoFields.fromCurrentRun)
                    autoFields.expectedMeasuredAtMs?.let { putExtra(EXTRA_AUTO_MEASURED_AT_MS, it) }
                    autoFields.expectedMethodName?.let { putExtra(EXTRA_AUTO_PING_METHOD, it) }
                    if (autoFields.selectionGeneration > 0L) {
                        putExtra(EXTRA_AUTO_SELECTION_GENERATION, autoFields.selectionGeneration)
                    }
                    autoFields.expectedNetworkRevision?.let { putExtra(EXTRA_AUTO_NETWORK_REVISION, it) }
                    autoFields.expectedSubscriptionId?.let { putExtra(EXTRA_AUTO_SUBSCRIPTION, it) }
                    autoFields.expectedNetworkHandle?.let { putExtra(EXTRA_AUTO_NETWORK_HANDLE, it) }
                }
            }
            checkNotNull(ContextCompat.startForegroundService(context, intent))
        },
    )

    internal fun parseAutomaticExpectation(intent: Intent?): com.mirage.vpn.vpn.AutomaticStartExpectation? {
        if (intent == null) return null
        return parseAutomaticExpectationFields(
            RawAutomaticStartFields(
                isAutoStart = intent.getBooleanExtra(EXTRA_AUTO_START, false),
                expectedConfigDigest = intent.getStringExtra(EXTRA_EXPECTED_CONFIG_DIGEST),
                hasNetworkExpectation = intent.getBooleanExtra(EXTRA_AUTO_HAS_NETWORK, false),
                expectedNetworkTypeName = intent.getStringExtra(EXTRA_AUTO_NETWORK_TYPE),
                fromCurrentRun = intent.getBooleanExtra(EXTRA_AUTO_FROM_CURRENT_RUN, false),
                expectedMeasuredAtMs = intent.getLongExtra(EXTRA_AUTO_MEASURED_AT_MS, 0L).takeIf { it > 0L },
                expectedMethodName = intent.getStringExtra(EXTRA_AUTO_PING_METHOD),
                selectionGeneration = intent.getLongExtra(EXTRA_AUTO_SELECTION_GENERATION, 0L),
                expectedNetworkRevision = if (intent.hasExtra(EXTRA_AUTO_NETWORK_REVISION)) {
                    intent.getLongExtra(EXTRA_AUTO_NETWORK_REVISION, 0L)
                } else {
                    null
                },
                expectedSubscriptionId = intent.getStringExtra(EXTRA_AUTO_SUBSCRIPTION),
                expectedNetworkHandle = if (intent.hasExtra(EXTRA_AUTO_NETWORK_HANDLE)) {
                    intent.getLongExtra(EXTRA_AUTO_NETWORK_HANDLE, 0L)
                } else {
                    null
                },
            ),
        )
    }

    fun startVpn(context: Context, profileId: String): Result<Unit> =
        when (val result = startVpnIfCurrent(context, profileId, stamp = null)) {
            is VpnStartDispatchResult.Dispatched, VpnStartDispatchResult.Superseded -> Result.success(Unit)
            is VpnStartDispatchResult.Failed -> Result.failure(result.error)
        }

    private val stopDispatchExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ns-stop-dispatch").apply { isDaemon = true }
    }

    fun stopVpn(context: Context) {
        stopVpnAsync(context)
    }

    internal fun stopVpn(context: Context, onDispatched: (() -> Unit)?) {
        stopVpnAsync(context, onDispatched)
    }

    /**
     * Принимает STOP синхронно в памяти (немедленно отзывая ожидающий START в этом процессе
     * без дискового I/O и Binder на вызывающем потоке) и доставляет запись/команду в фоновом
     * FIFO-исполнителе процесса без привязки к жизненному циклу TileService/Activity.
     */
    fun stopVpnAsync(context: Context, onDispatched: (() -> Unit)? = null): Long {
        val appCtx = context.applicationContext
        return commandGate.registerStopInMemory { id ->
            stopDispatchExecutor.execute {
                try {
                    var commandId = id
                    val outcome = commandGate.persistStopIfLatest(
                        bootCount = bootCount(appCtx),
                        onAllocated = { commandId = it },
                        id = id,
                        readCommand = { commandFile(appCtx).takeIf { it.exists() }?.readText() },
                        writeCommand = { cmd -> rememberUnlocked(appCtx, cmd) },
                        withStorageLock = { block -> withCommandFileLock(appCtx, block) },
                    )
                    if (outcome == VpnCommandGate.StopPersistOutcome.FAILED) {
                        NullSpaceLogger.w(appCtx, "IPC", "Не удалось сохранить STOP", mapOf("code" to "IO_ERROR"))
                    }
                    // Binder IPC strictly outside both stateLock and commandFileLock/withCommandFileLock.
                    if (outcome != VpnCommandGate.StopPersistOutcome.SUPERSEDED) {
                        dispatchStopCommand(appCtx, commandId)
                    }
                } finally {
                    onDispatched?.invoke()
                }
            }
        }
    }

    private fun dispatchStopCommand(appCtx: Context, id: Long) {
        val intent = Intent(appCtx, CoreVpnService::class.java)
            .setAction(ACTION_STOP).putExtra(EXTRA_COMMAND_ID, id)
        runCatching { checkNotNull(appCtx.startService(intent)) }.onFailure {
            NullSpaceLogger.w(appCtx, "IPC", "Android отклонил startService(STOP)", mapOf("code" to LogSanitizer.classifyFailureCode(it)))
            appCtx.sendBroadcast(
                Intent(ACTION_CMD_STOP).setPackage(appCtx.packageName).putExtra(EXTRA_COMMAND_ID, id),
            )
        }
    }

    internal const val STOP_SESSION_ACK_NONE = 0
    internal const val STOP_SESSION_ACK_ACCEPTED = 1
    internal const val STOP_SESSION_ACK_MISMATCH = 2
    internal const val STOP_SESSION_ACK_RETRY = 3

    private val ackHandlerThread by lazy {
        android.os.HandlerThread("ns-ipc-ack").apply {
            isDaemon = true
            start()
        }
    }
    private val ackHandler by lazy { android.os.Handler(ackHandlerThread.looper) }

    internal fun encodeStopSessionAck(result: com.mirage.vpn.vpn.StopSessionResult): Int = when (result) {
        com.mirage.vpn.vpn.StopSessionResult.ACCEPTED -> STOP_SESSION_ACK_ACCEPTED
        com.mirage.vpn.vpn.StopSessionResult.SESSION_MISMATCH -> STOP_SESSION_ACK_MISMATCH
        com.mirage.vpn.vpn.StopSessionResult.RETRY_READ_ERROR,
        com.mirage.vpn.vpn.StopSessionResult.DEFERRED_PENDING_START,
        -> STOP_SESSION_ACK_RETRY
    }

    internal fun decodeStopSessionAck(resultCode: Int): StopSessionAck = when (resultCode) {
        STOP_SESSION_ACK_ACCEPTED -> StopSessionAck.ACCEPTED
        STOP_SESSION_ACK_MISMATCH -> StopSessionAck.SESSION_MISMATCH
        else -> StopSessionAck.NO_ACK
    }

    internal fun stopVpnSession(context: Context, session: VpnSession) {
        context.sendBroadcast(Intent(ACTION_STOP_SESSION).setPackage(context.packageName).apply {
            putExtra(EXTRA_PROFILE_ID, session.profileId)
            putExtra(EXTRA_SERVICE_PID, session.servicePid)
            putExtra(EXTRA_OPERATION_ID, session.operationId)
            putExtra(EXTRA_COMMAND_ID, session.commandId)
        })
    }

    internal suspend fun stopVpnSessionWithAck(
        context: Context,
        session: VpnSession,
        timeoutMs: Long = 2_000L,
    ): StopSessionAck {
        val deferred = kotlinx.coroutines.CompletableDeferred<StopSessionAck>()
        val intent = Intent(ACTION_STOP_SESSION).setPackage(context.packageName).apply {
            putExtra(EXTRA_PROFILE_ID, session.profileId)
            putExtra(EXTRA_SERVICE_PID, session.servicePid)
            putExtra(EXTRA_OPERATION_ID, session.operationId)
            putExtra(EXTRA_COMMAND_ID, session.commandId)
        }
        val resultReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, resIntent: Intent?) {
                deferred.complete(decodeStopSessionAck(resultCode))
            }
        }
        return try {
            context.sendOrderedBroadcast(
                intent,
                null,
                resultReceiver,
                ackHandler,
                STOP_SESSION_ACK_NONE,
                null,
                null,
            )
            kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { deferred.await() } ?: StopSessionAck.NO_ACK
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            StopSessionAck.NO_ACK
        }
    }

    internal data class IsolatedTunObservation(
        val servicePid: Int,
        val operationId: Long,
        val state: VpnConnectionState,
        val engineName: String,
        val socksPort: Int,
        val trafficHeld: Boolean,
        val health: ConnectionHealth,
        val adaptiveActive: Boolean,
        val adaptivePhase: AdaptivePhase,
        val adaptiveTrialStarts: Long,
        val tunFd: Int,
        val tunTargetPath: String,
        val tunIsCharDevice: Boolean,
        val tunInterfaceName: String,
        val tunEstablishGeneration: Long,
        val bridgeRunning: Boolean,
    )

    internal fun observeIsolatedTun(
        context: Context,
        timeoutMs: Long = 2_000L,
    ): IsolatedTunObservation? {
        if (!com.mirage.vpn.BuildConfig.DEBUG || context.packageName != TestIsolationGuard.ISOLATED_TEST_PACKAGE) {
            return null
        }
        val latch = java.util.concurrent.CountDownLatch(1)
        val resultRef = java.util.concurrent.atomic.AtomicReference<IsolatedTunObservation?>(null)
        val intent = Intent(ACTION_ISOLATED_OBSERVE_TUN).setPackage(context.packageName)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, resIntent: Intent?) {
                val extras = getResultExtras(false)
                if (resultCode == android.app.Activity.RESULT_OK && extras != null) {
                    val state = runCatching {
                        VpnConnectionState.valueOf(extras.getString(EXTRA_OBS_STATE).orEmpty())
                    }.getOrNull()
                    if (state != null) {
                        resultRef.set(
                            IsolatedTunObservation(
                                servicePid = extras.getInt(EXTRA_OBS_SERVICE_PID, 0),
                                operationId = extras.getLong(EXTRA_OBS_OPERATION_ID, 0L),
                                state = state,
                                engineName = extras.getString(EXTRA_OBS_ENGINE_NAME).orEmpty(),
                                socksPort = extras.getInt(EXTRA_OBS_SOCKS_PORT, 0),
                                trafficHeld = extras.getBoolean(EXTRA_OBS_TRAFFIC_HELD, false),
                                health = ConnectionHealth.parse(extras.getString(EXTRA_OBS_HEALTH)),
                                adaptiveActive = extras.getBoolean(EXTRA_OBS_ADAPTIVE_ACTIVE, false),
                                adaptivePhase = AdaptivePhase.parseOrNull(extras.getString(EXTRA_OBS_ADAPTIVE_PHASE))
                                    ?: AdaptivePhase.OFF,
                                adaptiveTrialStarts = extras.getLong(EXTRA_OBS_ADAPTIVE_TRIAL_STARTS, 0L),
                                tunFd = extras.getInt(EXTRA_OBS_TUN_FD, -1),
                                tunTargetPath = extras.getString(EXTRA_OBS_TUN_TARGET_PATH).orEmpty(),
                                tunIsCharDevice = extras.getBoolean(EXTRA_OBS_TUN_IS_CHAR_DEVICE, false),
                                tunInterfaceName = extras.getString(EXTRA_OBS_TUN_IFACE_NAME).orEmpty(),
                                tunEstablishGeneration = extras.getLong(EXTRA_OBS_TUN_ESTABLISH_GEN, 0L),
                                bridgeRunning = extras.getBoolean(EXTRA_OBS_BRIDGE_RUNNING, false),
                            ),
                        )
                    }
                }
                latch.countDown()
            }
        }
        return runCatching {
            context.sendOrderedBroadcast(
                intent,
                null,
                receiver,
                ackHandler,
                android.app.Activity.RESULT_CANCELED,
                null,
                null,
            )
            if (latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                resultRef.get()
            } else {
                null
            }
        }.getOrNull()
    }

    fun requestStateSync(
        context: Context,
        observeTraffic: Boolean? = null,
        observeLogs: Boolean? = null,
    ) {
        val intent = Intent(ACTION_REQUEST_STATE).setPackage(context.packageName).apply {
            if (observeTraffic != null) {
                putExtra(EXTRA_TRAFFIC_OBSERVER, observeTraffic)
                putExtra(EXTRA_OBSERVER_TIME_NS, SystemClock.elapsedRealtimeNanos())
            }
            if (observeLogs != null) {
                putExtra(EXTRA_LOGS_OBSERVER, observeLogs)
            }
        }
        context.sendBroadcast(intent)
    }

    internal data class ParsedVpnSnapshot(
        val snapshot: VpnStatusSnapshot,
        val requiresRefresh: Boolean,
    )

    internal data class RawVpnSnapshotFields(
        val stateName: String?,
        val profileId: String? = null,
        val profileName: String? = null,
        val engineName: String? = null,
        val mtu: Int = 1240,
        val socksPort: Int = 0,
        val errorMessage: String? = null,
        val connectedSinceMs: Long = 0L,
        val servicePid: Int = 0,
        val updatedAtMs: Long = 0L,
        val operationId: Long = 0L,
        val commandId: Long = 0L,
        val alwaysOn: Boolean = false,
        val lockdown: Boolean = false,
        val networkNotice: String? = null,
        val healthName: String? = null,
        val failoverActive: Boolean = false,
        val adaptiveActive: Boolean = false,
        val adaptivePhaseName: String? = null,
        val adaptiveReasonName: String? = null,
        val adaptiveStrategyName: String? = null,
        val attemptCount: Int = 0,
        val nextRetryAtElapsedMs: Long = 0L,
        val trafficHeld: Boolean = false,
        val appliedConfigDigest: String? = null,
        val appliedProfileDigest: String? = null,
        val diagnosticStateName: String? = null,
    )

    internal fun parseSnapshotFields(raw: RawVpnSnapshotFields): ParsedVpnSnapshot? {
        val stateName = raw.stateName ?: return null
        val state = runCatching { VpnConnectionState.valueOf(stateName) }.getOrNull() ?: return null

        val parsedPhase = if (raw.adaptivePhaseName != null) {
            AdaptivePhase.parseOrNull(raw.adaptivePhaseName)
        } else {
            AdaptivePhase.OFF
        }
        val parsedStrategy = if (raw.adaptiveStrategyName != null) {
            StrategyId.parseOrNull(raw.adaptiveStrategyName)
        } else {
            StrategyId.BASE
        }
        val parsedReason = if (raw.adaptiveReasonName != null) {
            AdaptiveReason.parseOrNull(raw.adaptiveReasonName)
        } else {
            AdaptiveReason.NONE
        }

        val parsedHealth = if (raw.healthName != null) {
            ConnectionHealth.parseOrNull(raw.healthName)
        } else {
            ConnectionHealth.CHECKING
        }

        val unknownCritical = parsedPhase == null || parsedStrategy == null || parsedHealth == null
        val requiresRefresh = unknownCritical || parsedReason == null
        val effectivePhase = if (unknownCritical) AdaptivePhase.OFF else parsedPhase
        val effectiveStrategy = if (unknownCritical) StrategyId.BASE else parsedStrategy
        val effectiveReason = parsedReason ?: AdaptiveReason.NONE
        val effectiveActive = if (unknownCritical) false else raw.adaptiveActive
        val effectiveAttempts = if (unknownCritical) 0 else raw.attemptCount.coerceAtLeast(0)
        val effectiveNextRetry = if (unknownCritical) 0L else raw.nextRetryAtElapsedMs.coerceAtLeast(0L)
        val effectiveTrafficHeld = raw.trafficHeld
        val effectiveHealth = if (parsedHealth == null ||
            (unknownCritical && (parsedHealth == ConnectionHealth.HEALTHY || parsedHealth == ConnectionHealth.RESTORED))
        ) {
            ConnectionHealth.CHECKING
        } else {
            parsedHealth
        }

        val snapshot = VpnStatusSnapshot(
            state = state,
            profileId = raw.profileId?.ifBlank { null },
            profileName = raw.profileName.orEmpty(),
            engineName = raw.engineName.orEmpty(),
            mtu = raw.mtu,
            socksPort = raw.socksPort,
            errorMessage = raw.errorMessage?.ifBlank { null },
            connectedSinceMs = raw.connectedSinceMs,
            servicePid = raw.servicePid,
            updatedAtMs = raw.updatedAtMs,
            operationId = raw.operationId,
            commandId = raw.commandId,
            alwaysOn = raw.alwaysOn,
            lockdown = raw.lockdown,
            networkNotice = raw.networkNotice.orEmpty(),
            health = effectiveHealth,
            diagnosticStateName = raw.diagnosticStateName,
            failoverActive = raw.failoverActive,
            adaptiveActive = effectiveActive,
            adaptivePhase = effectivePhase,
            adaptiveReason = effectiveReason,
            strategy = effectiveStrategy,
            attemptCount = effectiveAttempts,
            nextRetryAtElapsedMs = effectiveNextRetry,
            trafficHeld = effectiveTrafficHeld,
            appliedConfigDigest = raw.appliedConfigDigest?.trim()?.ifBlank { null },
            appliedProfileDigest = raw.appliedProfileDigest?.trim()?.ifBlank { null },
        )
        return ParsedVpnSnapshot(snapshot, requiresRefresh)
    }

    internal fun buildStateChangedIntent(packageName: String, snapshot: VpnStatusSnapshot): Intent =
        Intent(ACTION_STATE_CHANGED).setPackage(packageName).apply {
            putExtra(EXTRA_STATE, snapshot.state.name)
            putExtra(EXTRA_PROFILE_ID, snapshot.profileId)
            putExtra(EXTRA_PROFILE_NAME, snapshot.profileName)
            putExtra(EXTRA_ENGINE_NAME, snapshot.engineName)
            putExtra(EXTRA_MTU, snapshot.mtu)
            putExtra(EXTRA_SOCKS_PORT, snapshot.socksPort)
            putExtra(EXTRA_ERROR_MESSAGE, snapshot.errorMessage)
            putExtra(EXTRA_CONNECTED_SINCE_MS, snapshot.connectedSinceMs)
            putExtra(EXTRA_SERVICE_PID, snapshot.servicePid)
            putExtra(EXTRA_UPDATED_AT_MS, snapshot.updatedAtMs)
            putExtra(EXTRA_OPERATION_ID, snapshot.operationId)
            putExtra(EXTRA_COMMAND_ID, snapshot.commandId)
            putExtra(EXTRA_ALWAYS_ON, snapshot.alwaysOn)
            putExtra(EXTRA_LOCKDOWN, snapshot.lockdown)
            putExtra(EXTRA_NOTICE, snapshot.networkNotice)
            putExtra(EXTRA_HEALTH, snapshot.health.name)
            putExtra(EXTRA_DIAGNOSTIC_STATE, snapshot.diagnosticStateName)
            putExtra(EXTRA_FAILOVER, snapshot.failoverActive)
            putExtra(EXTRA_ADAPTIVE_ACTIVE, snapshot.adaptiveActive)
            putExtra(EXTRA_ADAPTIVE_PHASE, snapshot.adaptivePhase.name)
            putExtra(EXTRA_ADAPTIVE_REASON, snapshot.adaptiveReason.name)
            putExtra(EXTRA_ADAPTIVE_STRATEGY, snapshot.strategy.name)
            putExtra(EXTRA_ADAPTIVE_ATTEMPTS, snapshot.attemptCount.coerceAtLeast(0))
            putExtra(EXTRA_ADAPTIVE_NEXT_RETRY_ELAPSED_MS, snapshot.nextRetryAtElapsedMs.coerceAtLeast(0L))
            putExtra(EXTRA_TRAFFIC_HELD, snapshot.trafficHeld)
            putExtra(EXTRA_APPLIED_CONFIG_DIGEST, snapshot.appliedConfigDigest)
            putExtra(EXTRA_APPLIED_PROFILE_DIGEST, snapshot.appliedProfileDigest)
        }

    fun notifyStateChanged(context: Context, snapshot: VpnStatusSnapshot) {
        context.sendBroadcast(buildStateChangedIntent(context.packageName, snapshot))
    }

    internal fun parseSnapshotWithMeta(intent: Intent?): ParsedVpnSnapshot? {
        if (intent == null || !intent.hasExtra(EXTRA_STATE)) return null
        return parseSnapshotFields(
            RawVpnSnapshotFields(
                stateName = intent.getStringExtra(EXTRA_STATE),
                profileId = intent.getStringExtra(EXTRA_PROFILE_ID),
                profileName = intent.getStringExtra(EXTRA_PROFILE_NAME),
                engineName = intent.getStringExtra(EXTRA_ENGINE_NAME),
                mtu = intent.getIntExtra(EXTRA_MTU, 1240),
                socksPort = intent.getIntExtra(EXTRA_SOCKS_PORT, 0),
                errorMessage = intent.getStringExtra(EXTRA_ERROR_MESSAGE),
                connectedSinceMs = intent.getLongExtra(EXTRA_CONNECTED_SINCE_MS, 0L),
                servicePid = intent.getIntExtra(EXTRA_SERVICE_PID, 0),
                updatedAtMs = intent.getLongExtra(EXTRA_UPDATED_AT_MS, 0L),
                operationId = intent.getLongExtra(EXTRA_OPERATION_ID, 0L),
                commandId = intent.getLongExtra(EXTRA_COMMAND_ID, 0L),
                alwaysOn = intent.getBooleanExtra(EXTRA_ALWAYS_ON, false),
                lockdown = intent.getBooleanExtra(EXTRA_LOCKDOWN, false),
                networkNotice = intent.getStringExtra(EXTRA_NOTICE),
                healthName = intent.getStringExtra(EXTRA_HEALTH),
                diagnosticStateName = intent.getStringExtra(EXTRA_DIAGNOSTIC_STATE),
                failoverActive = intent.getBooleanExtra(EXTRA_FAILOVER, false),
                adaptiveActive = intent.getBooleanExtra(EXTRA_ADAPTIVE_ACTIVE, false),
                adaptivePhaseName = intent.getStringExtra(EXTRA_ADAPTIVE_PHASE),
                adaptiveReasonName = intent.getStringExtra(EXTRA_ADAPTIVE_REASON),
                adaptiveStrategyName = intent.getStringExtra(EXTRA_ADAPTIVE_STRATEGY),
                attemptCount = intent.getIntExtra(EXTRA_ADAPTIVE_ATTEMPTS, 0),
                nextRetryAtElapsedMs = intent.getLongExtra(EXTRA_ADAPTIVE_NEXT_RETRY_ELAPSED_MS, 0L),
                trafficHeld = intent.getBooleanExtra(EXTRA_TRAFFIC_HELD, false),
                appliedConfigDigest = intent.getStringExtra(EXTRA_APPLIED_CONFIG_DIGEST),
                appliedProfileDigest = intent.getStringExtra(EXTRA_APPLIED_PROFILE_DIGEST),
            ),
        )
    }

    fun parseSnapshotFromIntent(intent: Intent?): VpnStatusSnapshot? =
        parseSnapshotWithMeta(intent)?.snapshot

    fun notifyLogsUpdated(context: Context) {
        val intent = Intent(ACTION_LOGS_UPDATED).setPackage(context.packageName)
        context.sendBroadcast(intent)
    }

    fun notifyLibraryUpdated(context: Context) {
        val intent = Intent(ACTION_LIBRARY_UPDATED).setPackage(context.packageName)
        context.sendBroadcast(intent)
    }

    internal fun notifyTrafficStats(context: Context, stats: TrafficStatsSnapshot, operationId: Long) {
        val intent = Intent(ACTION_TRAFFIC_STATS).setPackage(context.packageName).apply {
            putExtra(EXTRA_SERVICE_PID, android.os.Process.myPid())
            putExtra(EXTRA_OPERATION_ID, operationId)
            putExtra(EXTRA_TX_BYTES, stats.txBytes)
            putExtra(EXTRA_RX_BYTES, stats.rxBytes)
            putExtra(EXTRA_TX_BPS, stats.txBytesPerSec)
            putExtra(EXTRA_RX_BPS, stats.rxBytesPerSec)
        }
        context.sendBroadcast(intent)
    }

    internal fun parseTrafficStatsFromIntent(intent: Intent?): TrafficStatsUpdate? {
        if (intent == null || !intent.hasExtra(EXTRA_TX_BYTES) ||
            !intent.hasExtra(EXTRA_SERVICE_PID) || !intent.hasExtra(EXTRA_OPERATION_ID)
        ) return null
        val stats = TrafficStatsSnapshot(
            txBytes = intent.getLongExtra(EXTRA_TX_BYTES, 0L).coerceAtLeast(0L),
            rxBytes = intent.getLongExtra(EXTRA_RX_BYTES, 0L).coerceAtLeast(0L),
            txBytesPerSec = intent.getLongExtra(EXTRA_TX_BPS, 0L).coerceAtLeast(0L),
            rxBytesPerSec = intent.getLongExtra(EXTRA_RX_BPS, 0L).coerceAtLeast(0L),
        )
        return TrafficStatsUpdate(stats, intent.getIntExtra(EXTRA_SERVICE_PID, 0), intent.getLongExtra(EXTRA_OPERATION_ID, 0L))
    }

    fun registerInternalReceiver(
        context: Context,
        receiver: BroadcastReceiver,
        vararg actions: String,
    ) {
        val filter = IntentFilter().apply {
            actions.forEach { addAction(it) }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }
}
