package com.mirage.vpn.vpn

import com.mirage.vpn.data.VpnCommandRecord
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnStatusSnapshot
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

internal data class ServiceStartRequest(
    val profileId: String?,
    val expectedConfigDigest: String?,
    val startId: Int,
    val acceptedCommandId: Long?,
    val receivedNs: Long,
    val dispatchedCommandId: Long,
    val automatic: Boolean,
)

internal sealed interface ServiceStartVerificationOutcome {
    data object Valid : ServiceStartVerificationOutcome
    data class RejectedAutomatic(val reason: CandidateRejectionReason) : ServiceStartVerificationOutcome
    data class MissingTarget(val message: String) : ServiceStartVerificationOutcome
    data class ReadFailure(val error: Throwable) : ServiceStartVerificationOutcome
}

/**
 * Единая точка синхронной регистрации, предварительной проверки и условного допуска
 * внешних VPN-команд (START / STOP / CMD_STOP / STOP_SESSION / Always-on) в `:vpn`.
 *
 * Инварианты порядка замков:
 * - I/O ([verifyTarget], [readLatestCommand]) никогда не вызываются под монитором [TunnelCommands],
 *   `networkLock` или `stateMutex`.
 * - Регистрация ожидающего START не отзывает работающий туннель A.
 * - STOP немедленно отзывает ожидающий START, не ожидая завершения I/O.
 */
internal class ServiceCommandAdmission(
    private val commands: TunnelCommands,
    private val ioDispatcher: CoroutineDispatcher,
    private val myPid: () -> Int,
    private val currentSnapshot: () -> VpnStatusSnapshot,
    private val hasActiveTunnel: () -> Boolean,
    private val readLatestCommand: () -> Result<VpnCommandRecord?>,
    private val verifyTarget: suspend (profileId: String?, expectedConfigDigest: String?) -> ServiceStartVerificationOutcome,
    private val promoteToForeground: (String) -> Unit,
    private val stopForegroundRemove: () -> Unit,
    private val stopSelfResult: (Int) -> Boolean,
    private val publishIdleError: (operationId: Long, errorMessage: String) -> Unit,
    private val onStartAccepted: (commandId: Long?, startId: Int) -> Unit,
    private val runStart: suspend (opId: Long, request: ServiceStartRequest) -> Unit,
    private val onStopAccepted: (commandId: Long?) -> Unit,
    private val runStop: suspend (opId: Long, initiator: String, errorMessage: String?) -> Unit,
    private val onVerificationRejected: (outcome: ServiceStartVerificationOutcome, hasActiveTunnel: Boolean) -> Unit = { _, _ -> },
    private val onStopSessionReadError: (Throwable) -> Unit = {},
) {

    fun onStartIntent(
        profileId: String?,
        expectedConfigDigest: String?,
        startId: Int,
        commandId: Long,
        receivedNs: Long,
    ) {
        val latestCmd = readLatestCommand().getOrNull()
        if (commandId != 0L) {
            if (commands.isStaleCommandId(commandId)) {
                commands.recordIgnoredStartId(startId) { latestStartId ->
                    if (currentSnapshot().state == VpnConnectionState.STOPPED && !hasActiveTunnel()) {
                        promoteToForeground("Подключение...")
                        stopForegroundRemove()
                        stopSelfResult(latestStartId)
                    }
                }
                return
            }
            if (latestCmd != null && latestCmd.isStop && latestCmd.id >= commandId) {
                if (currentSnapshot().state == VpnConnectionState.STOPPED) {
                    promoteToForeground("Отключение...")
                }
                submitStop("STOP_BEFORE_START", startId = startId, commandId = latestCmd.id)
                return
            }
            if (latestCmd != null && !latestCmd.isStop && latestCmd.id > commandId) {
                commands.recordIgnoredStartId(startId) { latestStartId ->
                    if (currentSnapshot().state == VpnConnectionState.STOPPED && !hasActiveTunnel()) {
                        promoteToForeground("Подключение...")
                        stopForegroundRemove()
                        stopSelfResult(latestStartId)
                    }
                }
                return
            }
        }

        val baselineStopId = if (latestCmd?.isStop == true) latestCmd.id else 0L
        val baselineStartId = if (latestCmd?.isStop == false) latestCmd.id else 0L
        // Always-on launches have no command ID. Carry the last UI start command forward
        // so it cannot be confused with a newly queued START.
        val acceptedCommandId = commandId.takeIf { it != 0L } ?: baselineStartId.takeIf { it != 0L }

        commands.registerPendingStart(
            startId = startId,
            dispatchedCommandId = commandId,
            onRegistered = {
                if (currentSnapshot().state == VpnConnectionState.STOPPED) {
                    promoteToForeground("Подключение...")
                }
            },
        ) { token ->
            val verification = withContext(ioDispatcher) {
                if (!commands.isPendingCurrent(token)) return@withContext null
                verifyTarget(profileId, expectedConfigDigest)
            } ?: return@registerPendingStart

            if (!commands.isPendingCurrent(token)) return@registerPendingStart

            val postCmd = withContext(ioDispatcher) {
                readLatestCommand().getOrNull()
            }
            if (!commands.isPendingCurrent(token)) return@registerPendingStart

            val newerStopId = when {
                postCmd == null || !postCmd.isStop -> null
                commandId != 0L -> postCmd.id.takeIf { it >= commandId }
                else -> postCmd.id.takeIf { it > baselineStopId }
            }
            if (newerStopId != null) {
                commands.promotePendingToStop(
                    token = token,
                    stopCommandId = newerStopId,
                    onAccepted = { onStopAccepted(newerStopId) },
                ) { opId ->
                    runStop(opId, "STOP_BEFORE_START", null)
                }
                return@registerPendingStart
            }

            val newerStartId = when {
                postCmd == null || postCmd.isStop -> null
                commandId != 0L -> postCmd.id.takeIf { it > commandId }
                else -> postCmd.id.takeIf { it > baselineStartId }
            }
            if (newerStartId != null) {
                commands.finishPending(token) { _, _ -> }
                return@registerPendingStart
            }

            when (verification) {
                is ServiceStartVerificationOutcome.Valid -> {
                    val request = ServiceStartRequest(
                        profileId = profileId,
                        expectedConfigDigest = expectedConfigDigest,
                        startId = startId,
                        acceptedCommandId = acceptedCommandId,
                        receivedNs = receivedNs,
                        dispatchedCommandId = commandId,
                        automatic = expectedConfigDigest != null,
                    )
                    commands.promotePending(
                        token = token,
                        commandId = acceptedCommandId,
                        onAccepted = { onStartAccepted(acceptedCommandId, startId) },
                    ) { opId ->
                        runStart(opId, request)
                    }
                }

                is ServiceStartVerificationOutcome.ReadFailure -> {
                    val active = hasActiveTunnel()
                    onVerificationRejected(verification, active)
                    commands.finishPending(token) { latestStartId, hasActiveOp ->
                        if (!hasActiveOp && !hasActiveTunnel()) {
                            publishIdleError(currentSnapshot().operationId, "Не удалось прочитать библиотеку серверов")
                            stopForegroundRemove()
                            stopSelfResult(latestStartId)
                        }
                    }
                }

                is ServiceStartVerificationOutcome.RejectedAutomatic -> {
                    val active = hasActiveTunnel()
                    onVerificationRejected(verification, active)
                    commands.finishPending(token) { latestStartId, hasActiveOp ->
                        if (!hasActiveOp && !hasActiveTunnel()) {
                            stopForegroundRemove()
                            stopSelfResult(latestStartId)
                        }
                    }
                }

                is ServiceStartVerificationOutcome.MissingTarget -> {
                    val active = hasActiveTunnel()
                    onVerificationRejected(verification, active)
                    commands.finishPending(token) { latestStartId, hasActiveOp ->
                        if (!hasActiveOp && !hasActiveTunnel()) {
                            publishIdleError(currentSnapshot().operationId, verification.message)
                            stopForegroundRemove()
                            stopSelfResult(latestStartId)
                        }
                    }
                }
            }
        }
    }

    fun onStopIntent(startId: Int, commandId: Long) {
        val cmdId = commandId.takeIf { it != 0L }
        if (cmdId != null) {
            if (commands.isStaleCommandId(cmdId)) {
                commands.recordIgnoredStartId(startId) { latestStartId ->
                    if (currentSnapshot().state == VpnConnectionState.STOPPED && !hasActiveTunnel()) {
                        stopSelfResult(latestStartId)
                    }
                }
                return
            }
            val diskCmd = readLatestCommand().getOrNull()
            if (diskCmd != null && !diskCmd.isStop && diskCmd.id > cmdId) {
                commands.recordIgnoredStartId(startId) { latestStartId ->
                    if (currentSnapshot().state == VpnConnectionState.STOPPED && !hasActiveTunnel()) {
                        stopSelfResult(latestStartId)
                    }
                }
                return
            }
            val effectiveStopId = if (diskCmd != null && diskCmd.isStop && diskCmd.id > cmdId) diskCmd.id else cmdId
            if (commands.isDuplicateStopCommandId(effectiveStopId)) {
                commands.recordIgnoredStartId(startId) { latestStartId ->
                    if (currentSnapshot().state == VpnConnectionState.STOPPED && !hasActiveTunnel()) {
                        stopSelfResult(latestStartId)
                    }
                }
                return
            }
            submitStop("ACTION_STOP", startId = startId, commandId = effectiveStopId)
        } else {
            submitStop("ACTION_STOP", startId = startId, commandId = null)
        }
    }

    fun onCmdStop(commandId: Long) {
        if (commandId <= 0L) return
        val diskCmd = readLatestCommand().getOrNull()
        if (diskCmd == null || !diskCmd.isStop || diskCmd.id != commandId) return
        if (commands.isStaleCommandId(commandId) || commands.isDuplicateStopCommandId(commandId)) return
        submitStop("IPC_CMD_STOP", commandId = commandId)
    }

    fun onStopSession(
        profileId: String?,
        servicePid: Int,
        operationId: Long,
        commandId: Long,
    ) {
        val session = currentSnapshot().activeSession() ?: return
        if (servicePid != myPid() ||
            session.profileId != profileId ||
            session.servicePid != servicePid ||
            session.operationId != operationId ||
            session.commandId != commandId
        ) {
            return
        }
        val diskResult = readLatestCommand()
        if (diskResult.isFailure) {
            onStopSessionReadError(diskResult.exceptionOrNull()!!)
            return
        }
        val lastStart = diskResult.getOrNull()?.takeIf { !it.isStop }?.id
        if (lastStart == null || lastStart <= session.commandId) {
            submitStop(
                initiator = "PROFILE_REMOVED",
                expected = session.operationId,
                cancelPendingStarts = false,
                rejectIfPendingStart = true,
            )
        }
    }

    fun onRevoke() {
        submitStop("ON_REVOKE")
    }

    private fun submitStop(
        initiator: String,
        errorMessage: String? = null,
        startId: Int? = null,
        expected: Long? = null,
        commandId: Long? = null,
        cancelPendingStarts: Boolean = (expected == null),
        rejectIfPendingStart: Boolean = false,
    ): Boolean = commands.submit(
        startId = startId,
        expected = expected,
        commandId = commandId,
        isStop = true,
        cancelPendingStarts = cancelPendingStarts,
        rejectIfPendingStart = rejectIfPendingStart,
        onAccepted = { onStopAccepted(commandId) },
    ) { opId ->
        runStop(opId, initiator, errorMessage)
    }
}
