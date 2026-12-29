package com.mirage.vpn.vpn

import com.mirage.vpn.data.VpnCommandRecord
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnStatusSnapshot
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

internal enum class StopSessionResult {
    ACCEPTED,
    SESSION_MISMATCH,
    RETRY_READ_ERROR,
    DEFERRED_PENDING_START,
}

internal data class ServiceStartRequest(
    val profileId: String?,
    val expectedConfigDigest: String?,
    val startId: Int,
    val acceptedCommandId: Long?,
    val receivedNs: Long,
    val dispatchedCommandId: Long,
    val origin: StartOrigin,
    val dispatchedElapsedNs: Long = 0L,
    val verifiedTarget: VerifiedStartTarget? = null,
    val automaticExpectation: AutomaticStartExpectation? = null,
    val allowTunReplacement: Boolean = true,
    val baselineStopId: Long = 0L,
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
 *   никогда не вызываются под монитором [TunnelCommands] или `networkLock`.
 * - Первичная проверка [verifyTarget] выполняется вне `stateMutex`; финальный допуск
 *   после ожидания `stateMutex` сверяет токен, команду на диске, stamp и цель (ручную/автоматическую)
 *   до отзыва и остановки работающего туннеля A.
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
    private val verifyTargetWithOptions: (suspend (profileId: String?, expectedConfigDigest: String?, expectation: AutomaticStartExpectation?, allowTunReplacement: Boolean) -> ServiceStartVerificationOutcome)? = null,
    private val reverifyBeforePromoteWithOptions: (suspend (profileId: String?, expectedConfigDigest: String?, expectation: AutomaticStartExpectation?, allowTunReplacement: Boolean, initial: VerifiedStartTarget?) -> ServiceStartVerificationOutcome)? = null,
    private val reconcileRejectedStart: (rejectedCommandId: Long, activeCommandId: Long?) -> Unit = { _, _ -> },
    private val onVerificationRejected: (outcome: ServiceStartVerificationOutcome, hasActiveTunnel: Boolean) -> Unit = { _, _ -> },
    private val onStopSessionReadError: (Throwable) -> Unit = {},
    private val isForeground: (() -> Boolean)? = null,
    private val withTunnelLock: (suspend (block: suspend () -> Unit) -> Unit)? = null,
) {

    private fun needsForegroundPromotion(): Boolean =
        isForeground?.let { !it() } ?: (currentSnapshot().state == VpnConnectionState.STOPPED)

    private sealed interface DiskCommandGate {
        data object Current : DiskCommandGate
        data class SupersededByStop(val stopCommandId: Long) : DiskCommandGate
        data class SupersededByStart(val startCommandId: Long) : DiskCommandGate
        data class ReadError(val error: Throwable) : DiskCommandGate
    }

    fun onStartIntent(
        profileId: String?,
        expectedConfigDigest: String?,
        startId: Int,
        commandId: Long,
        receivedNs: Long,
        automaticExpectation: AutomaticStartExpectation? = null,
        allowTunReplacement: Boolean = true,
    ) {
        val latestCmd = readLatestCommand().getOrNull()
        if (commandId != 0L) {
            if (commands.isStaleCommandId(commandId)) {
                val promotedNow = if (needsForegroundPromotion()) {
                    promoteToForeground("Подключение...")
                    true
                } else {
                    false
                }
                commands.recordIgnoredStartId(startId) { latestStartId ->
                    if (currentSnapshot().state == VpnConnectionState.STOPPED && !hasActiveTunnel()) {
                        stopForegroundRemove()
                        stopSelfResult(latestStartId)
                    } else if (promotedNow && !hasActiveTunnel() && currentSnapshot().state == VpnConnectionState.STOPPED) {
                        stopForegroundRemove()
                    }
                }
                return
            }
            if (latestCmd != null && latestCmd.isStop && latestCmd.id >= commandId) {
                if (needsForegroundPromotion()) {
                    promoteToForeground("Отключение...")
                }
                submitStop("STOP_BEFORE_START", startId = startId, commandId = latestCmd.id)
                return
            }
            if (latestCmd != null && !latestCmd.isStop && latestCmd.id > commandId) {
                if (needsForegroundPromotion()) {
                    promoteToForeground("Подключение...")
                }
                commands.recordIgnoredStartId(startId) { latestStartId ->
                    if (currentSnapshot().state == VpnConnectionState.STOPPED && !hasActiveTunnel()) {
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
                if (needsForegroundPromotion()) {
                    promoteToForeground("Подключение...")
                }
            },
        ) { token ->
            val verification = withContext(ioDispatcher) {
                if (!commands.isPendingCurrent(token)) return@withContext null
                verifyTargetWithOptions?.invoke(profileId, expectedConfigDigest, automaticExpectation, allowTunReplacement)
                    ?: verifyTargetWithExpectation?.invoke(profileId, expectedConfigDigest, automaticExpectation)
                    ?: verifyTarget(profileId, expectedConfigDigest)
            } ?: return@registerPendingStart

            if (!commands.isPendingCurrent(token)) return@registerPendingStart

            val preLockGate = checkDiskCommand(token, commandId, baselineStopId, baselineStartId)
            if (!handleDiskCommandGate(token, commandId, preLockGate)) return@registerPendingStart

            if (verification !is ServiceStartVerificationOutcome.Valid) {
                handleNonValidVerification(token, commandId, verification)
                return@registerPendingStart
            }

            val runLocked: suspend (suspend () -> Unit) -> Unit = withTunnelLock ?: { block -> block() }
            runLocked {
                if (!commands.isPendingCurrent(token)) return@runLocked

                if (withTunnelLock != null) {
                    val postWaitGate = checkDiskCommand(token, commandId, baselineStopId, baselineStartId)
                    if (!handleDiskCommandGate(token, commandId, postWaitGate)) return@runLocked
                }

                var finalVerification: ServiceStartVerificationOutcome = verification
                val hasReverify = reverifyBeforePromoteWithOptions != null ||
                    reverifyBeforePromoteWithExpectation != null ||
                    reverifyBeforePromote != null
                if (hasReverify) {
                    finalVerification = withContext(ioDispatcher) {
                        if (!commands.isPendingCurrent(token)) return@withContext null
                        reverifyBeforePromoteWithOptions?.invoke(
                            profileId,
                            expectedConfigDigest,
                            automaticExpectation,
                            allowTunReplacement,
                            verification.target,
                        ) ?: reverifyBeforePromoteWithExpectation?.invoke(
                            profileId,
                            expectedConfigDigest,
                            automaticExpectation,
                            verification.target,
                        ) ?: reverifyBeforePromote?.invoke(profileId, expectedConfigDigest, verification.target)
                    } ?: return@runLocked
                    if (!commands.isPendingCurrent(token)) return@runLocked

                    val finalGate = checkDiskCommand(token, commandId, baselineStopId, baselineStartId)
                    if (!handleDiskCommandGate(token, commandId, finalGate)) return@runLocked
                }

                if (finalVerification !is ServiceStartVerificationOutcome.Valid) {
                    handleNonValidVerification(token, commandId, finalVerification)
                    return@runLocked
                }

                val request = ServiceStartRequest(
                    profileId = profileId,
                    expectedConfigDigest = expectedConfigDigest,
                    startId = startId,
                    acceptedCommandId = acceptedCommandId,
                    receivedNs = receivedNs,
                    dispatchedCommandId = commandId,
                    dispatchedElapsedNs = latestCmd?.takeIf { it.id == commandId }?.elapsedNs ?: 0L,
                    origin = if (expectedConfigDigest != null || automaticExpectation != null) {
                        StartOrigin.USER_AUTO_SELECT
                    } else {
                        StartOrigin.USER_MANUAL
                    },
                    verifiedTarget = finalVerification.target,
                    automaticExpectation = automaticExpectation,
                    allowTunReplacement = allowTunReplacement,
                    baselineStopId = baselineStopId,
                )
                val currentJob = checkNotNull(coroutineContext[Job])
                val opId = commands.adoptPending(
                    token = token,
                    operation = currentJob,
                    commandId = acceptedCommandId,
                    onAccepted = { onStartAccepted(acceptedCommandId, startId) },
                ) ?: return@runLocked
                runStart(opId, request)
            }
        }
    }

    private suspend fun checkDiskCommand(
        token: PendingStartToken,
        commandId: Long,
        baselineStopId: Long,
        baselineStartId: Long,
    ): DiskCommandGate? {
        val postCmdResult = withContext(ioDispatcher) {
            if (!commands.isPendingCurrent(token)) return@withContext null
            readLatestCommand()
        } ?: return null
        if (!commands.isPendingCurrent(token)) return null
        if (postCmdResult.isFailure) {
            return DiskCommandGate.ReadError(postCmdResult.exceptionOrNull() ?: Exception("Command read failure"))
        }
        val postCmd = postCmdResult.getOrNull()
        val newerStopId = when {
            postCmd == null || !postCmd.isStop -> null
            commandId != 0L -> postCmd.id.takeIf { it >= commandId }
            else -> postCmd.id.takeIf { it > baselineStopId }
        }
        if (newerStopId != null) {
            return DiskCommandGate.SupersededByStop(newerStopId)
        }
        val newerStartId = when {
            postCmd == null || postCmd.isStop -> null
            commandId != 0L -> postCmd.id.takeIf { it > commandId }
            else -> postCmd.id.takeIf { it > baselineStartId }
        }
        if (newerStartId != null) {
            return DiskCommandGate.SupersededByStart(newerStartId)
        }
        return DiskCommandGate.Current
    }

    private suspend fun handleDiskCommandGate(
        token: PendingStartToken,
        commandId: Long,
        gate: DiskCommandGate?,
    ): Boolean = when (gate) {
        null -> false
        DiskCommandGate.Current -> true
        is DiskCommandGate.SupersededByStop -> {
            commands.promotePendingToStop(
                token = token,
                stopCommandId = gate.stopCommandId,
                onAccepted = { onStopAccepted(gate.stopCommandId) },
            ) { opId ->
                runStop(opId, "STOP_BEFORE_START", null)
            }
            false
        }

        is DiskCommandGate.SupersededByStart -> {
            commands.finishPending(token) { _, _ -> }
            false
        }

        is DiskCommandGate.ReadError -> {
            handleRejectedVerification(
                token = token,
                commandId = commandId,
                outcome = ServiceStartVerificationOutcome.ReadFailure(gate.error),
                idleErrorMessage = "Не удалось прочитать библиотеку серверов",
            )
            false
        }
    }

    private suspend fun handleNonValidVerification(
        token: PendingStartToken,
        commandId: Long,
        outcome: ServiceStartVerificationOutcome,
    ) {
        when (outcome) {
            is ServiceStartVerificationOutcome.Valid -> Unit

            is ServiceStartVerificationOutcome.ReadFailure -> {
                handleRejectedVerification(
                    token = token,
                    commandId = commandId,
                    outcome = outcome,
                    idleErrorMessage = "Не удалось прочитать библиотеку серверов",
                )
            }

            is ServiceStartVerificationOutcome.RejectedAutomatic -> {
                handleRejectedVerification(
                    token = token,
                    commandId = commandId,
                    outcome = outcome,
                    idleErrorMessage = "Выбранный сервер устарел или изменился",
                )
            }

            is ServiceStartVerificationOutcome.MissingTarget -> {
                handleRejectedVerification(
                    token = token,
                    commandId = commandId,
                    outcome = outcome,
                    idleErrorMessage = outcome.message,
                )
            }

            is ServiceStartVerificationOutcome.InvalidConfig -> {
                handleRejectedVerification(
                    token = token,
                    commandId = commandId,
                    outcome = outcome,
                    idleErrorMessage = outcome.message,
                )
            }

            is ServiceStartVerificationOutcome.InvalidTunPolicy -> {
                handleRejectedVerification(
                    token = token,
                    commandId = commandId,
                    outcome = outcome,
                    idleErrorMessage = outcome.message,
                )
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
    ): StopSessionResult {
        val session = currentSnapshot().activeSession() ?: return StopSessionResult.SESSION_MISMATCH
        if (servicePid != myPid() ||
            session.profileId != profileId ||
            session.servicePid != servicePid ||
            session.operationId != operationId ||
            session.commandId != commandId
        ) {
            return StopSessionResult.SESSION_MISMATCH
        }
        val diskResult = readLatestCommand()
        if (diskResult.isFailure) {
            onStopSessionReadError(diskResult.exceptionOrNull()!!)
            return StopSessionResult.RETRY_READ_ERROR
        }
        val lastStart = diskResult.getOrNull()?.takeIf { !it.isStop }?.id
        if (lastStart != null && lastStart > session.commandId) {
            return StopSessionResult.DEFERRED_PENDING_START
        }
        val accepted = submitStop(
            initiator = "PROFILE_REMOVED",
            expected = session.operationId,
            cancelPendingStarts = false,
            rejectIfPendingStart = true,
        )
        if (accepted) return StopSessionResult.ACCEPTED
        return if (commands.hasPendingStart()) {
            StopSessionResult.DEFERRED_PENDING_START
        } else {
            StopSessionResult.SESSION_MISMATCH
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
