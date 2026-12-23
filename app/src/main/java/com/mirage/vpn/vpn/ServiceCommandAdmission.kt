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
    val origin: StartOrigin,
    val verifiedTarget: VerifiedStartTarget? = null,
)

internal sealed interface ServiceStartVerificationOutcome {
    data class Valid(val target: VerifiedStartTarget? = null) : ServiceStartVerificationOutcome
    data class RejectedAutomatic(val reason: CandidateRejectionReason) : ServiceStartVerificationOutcome
    data class MissingTarget(val message: String) : ServiceStartVerificationOutcome
    data class InvalidConfig(val message: String, val error: Throwable) : ServiceStartVerificationOutcome
    data class InvalidTunPolicy(val message: String, val error: Throwable) : ServiceStartVerificationOutcome
    data class ReadFailure(val error: Throwable) : ServiceStartVerificationOutcome
}

/**
 * Единая точка синхронной регистрации, предварительной проверки и условного допуска
 * внешних VPN-команд (START / STOP / CMD_STOP / STOP_SESSION / Always-on) в `:vpn`.
 *
 * Инварианты порядка замков:
 * - I/O ([verifyTarget], [reverifyBeforePromote], [readLatestCommand], [reconcileRejectedStart])
 *   никогда не вызываются под монитором [TunnelCommands], `networkLock` или `stateMutex`.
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
    private val reverifyBeforePromote: (suspend (profileId: String?, expectedConfigDigest: String?, initial: VerifiedStartTarget?) -> ServiceStartVerificationOutcome)? = null,
    private val verifyTargetWithExpectation: (suspend (profileId: String?, expectedConfigDigest: String?, expectation: AutomaticStartExpectation?) -> ServiceStartVerificationOutcome)? = null,
    private val reverifyBeforePromoteWithExpectation: (suspend (profileId: String?, expectedConfigDigest: String?, expectation: AutomaticStartExpectation?, initial: VerifiedStartTarget?) -> ServiceStartVerificationOutcome)? = null,
    private val reconcileRejectedStart: (rejectedCommandId: Long, activeCommandId: Long?) -> Unit = { _, _ -> },
    private val onVerificationRejected: (outcome: ServiceStartVerificationOutcome, hasActiveTunnel: Boolean) -> Unit = { _, _ -> },
    private val onStopSessionReadError: (Throwable) -> Unit = {},
) {

    fun onStartIntent(
        profileId: String?,
        expectedConfigDigest: String?,
        startId: Int,
        commandId: Long,
        receivedNs: Long,
        automaticExpectation: AutomaticStartExpectation? = null,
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
            var verification = withContext(ioDispatcher) {
                if (!commands.isPendingCurrent(token)) return@withContext null
                verifyTargetWithExpectation?.invoke(profileId, expectedConfigDigest, automaticExpectation)
                    ?: verifyTarget(profileId, expectedConfigDigest)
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

            if (verification is ServiceStartVerificationOutcome.Valid &&
                (reverifyBeforePromoteWithExpectation != null || reverifyBeforePromote != null)
            ) {
                verification = withContext(ioDispatcher) {
                    if (!commands.isPendingCurrent(token)) return@withContext null
                    reverifyBeforePromoteWithExpectation?.invoke(
                        profileId,
                        expectedConfigDigest,
                        automaticExpectation,
                        verification.target,
                    ) ?: reverifyBeforePromote?.invoke(profileId, expectedConfigDigest, verification.target)
                } ?: return@registerPendingStart
                if (!commands.isPendingCurrent(token)) return@registerPendingStart
            }

            when (val finalOutcome = verification) {
                is ServiceStartVerificationOutcome.Valid -> {
                    val request = ServiceStartRequest(
                        profileId = profileId,
                        expectedConfigDigest = expectedConfigDigest,
                        startId = startId,
                        acceptedCommandId = acceptedCommandId,
                        receivedNs = receivedNs,
                        dispatchedCommandId = commandId,
                        origin = if (expectedConfigDigest != null) {
                            StartOrigin.USER_AUTO_SELECT
                        } else {
                            StartOrigin.USER_MANUAL
                        },
                        verifiedTarget = finalOutcome.target,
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
                    handleRejectedVerification(
                        token = token,
                        commandId = commandId,
                        outcome = finalOutcome,
                        idleErrorMessage = "Не удалось прочитать библиотеку серверов",
                    )
                }

                is ServiceStartVerificationOutcome.RejectedAutomatic -> {
                    handleRejectedVerification(
                        token = token,
                        commandId = commandId,
                        outcome = finalOutcome,
                        idleErrorMessage = "Выбранный сервер устарел или изменился",
                    )
                }

                is ServiceStartVerificationOutcome.MissingTarget -> {
                    handleRejectedVerification(
                        token = token,
                        commandId = commandId,
                        outcome = finalOutcome,
                        idleErrorMessage = finalOutcome.message,
                    )
                }

                is ServiceStartVerificationOutcome.InvalidConfig -> {
                    handleRejectedVerification(
                        token = token,
                        commandId = commandId,
                        outcome = finalOutcome,
                        idleErrorMessage = finalOutcome.message,
                    )
                }

                is ServiceStartVerificationOutcome.InvalidTunPolicy -> {
                    handleRejectedVerification(
                        token = token,
                        commandId = commandId,
                        outcome = finalOutcome,
                        idleErrorMessage = finalOutcome.message,
                    )
                }
            }
        }
    }

    private suspend fun handleRejectedVerification(
        token: PendingStartToken,
        commandId: Long,
        outcome: ServiceStartVerificationOutcome,
        idleErrorMessage: String,
    ) {
        val active = hasActiveTunnel()
        onVerificationRejected(outcome, active)
        if (commandId != 0L && commands.isPendingCurrent(token)) {
            val activeCmdId = if (active) currentSnapshot().commandId.takeIf { it > 0L } else null
            withContext(ioDispatcher) {
                reconcileRejectedStart(commandId, activeCmdId)
            }
        }
        commands.finishPending(token) { latestStartId, hasActiveOp ->
            if (!hasActiveOp && !hasActiveTunnel()) {
                publishIdleError(currentSnapshot().operationId, idleErrorMessage)
                stopForegroundRemove()
                stopSelfResult(latestStartId)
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
