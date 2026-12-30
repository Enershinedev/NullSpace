package com.mirage.vpn.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.LibraryCommitPendingException
import com.mirage.vpn.data.LibraryEdit
import com.mirage.vpn.data.LibraryState
import com.mirage.vpn.data.StopSessionAck
import com.mirage.vpn.data.VpnSession
import com.mirage.vpn.vpn.AutomaticCandidate
import com.mirage.vpn.vpn.AutomaticSelectOutcome
import com.mirage.vpn.vpn.NetworkMeasurementBoundary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal suspend fun <T> operationResult(action: suspend () -> T): Result<T> = try {
    currentCoroutineContext().ensureActive()
    val result = action()
    currentCoroutineContext().ensureActive()
    Result.success(result)
} catch (error: CancellationException) {
    throw error
} catch (error: Exception) {
    Result.failure(error)
}

internal class LibraryEdits(
    private val write: suspend ((LibraryState) -> LibraryState) -> LibraryEdit,
    private val activeSession: () -> VpnSession?,
    private val stopSession: (VpnSession) -> Unit,
    private val onFailure: (Throwable) -> Unit,
    private val onCommitPending: (LibraryCommitPendingException) -> Unit = onFailure,
    private val writeForDelete: (suspend (VpnSession?, (LibraryState) -> LibraryState) -> LibraryEdit)? = null,
    private val onDeleteEffectHandled: suspend (String?) -> Unit = {},
    private val stopSessionWithAck: (suspend (VpnSession) -> StopSessionAck)? = null,
    private val onDeleteEffectResult: (suspend (String?, Boolean) -> Unit)? = null,
) {
    suspend fun commit(transform: (LibraryState) -> LibraryState): Result<LibraryEdit> =
        operationResult { write(transform) }.onFailure(::reportFailure)

    suspend fun delete(transform: (LibraryState) -> LibraryState, onDeleted: () -> Unit) {
        val session = activeSession()
        val result = operationResult {
            val deleter = writeForDelete
            if (deleter != null) deleter(session, transform) else write(transform)
        }.onFailure(::reportFailure)
        result.onSuccess { saved ->
            if (!saved.changed) return@onSuccess
            val deletedActiveProfile = session != null &&
                saved.before.profiles.any { it.id == session.profileId } &&
                saved.after.profiles.none { it.id == session.profileId }
            val clearStopSession = if (deletedActiveProfile && session == activeSession()) {
                val ackSender = stopSessionWithAck
                if (ackSender != null) {
                    val ack = ackSender(session)
                    ack == StopSessionAck.ACCEPTED ||
                        ack == StopSessionAck.SESSION_MISMATCH ||
                        activeSession() != session
                } else {
                    stopSession(session)
                    true
                }
            } else {
                true
            }
            val resultHandler = onDeleteEffectResult
            if (resultHandler != null) {
                resultHandler(saved.operationId, clearStopSession)
            } else if (clearStopSession) {
                onDeleteEffectHandled(saved.operationId)
            }
            onDeleted()
        }
    }

    private fun reportFailure(error: Throwable) {
        if (error is LibraryCommitPendingException) {
            onCommitPending(error)
        } else {
            onFailure(error)
        }
    }
}

// Confined to the main thread. The caller serializes writes and confirmations.
internal class SettingsEdits {
    var value by mutableStateOf(AppSettings())
        private set
    var confirmed by mutableStateOf(AppSettings())
        private set
    @Volatile
    var confirmedResetGeneration: Long = 0L
        private set
    var saveFailed by mutableStateOf(false)
        private set

    private var requested = 0L
    private var completed = 0L

    fun stage(updated: AppSettings): Long {
        value = updated
        return ++requested
    }

    fun confirm(saved: AppSettings) {
        confirmed = saved
        confirmedResetGeneration = saved.adaptiveResetGeneration
        // A library edit can finish while a newer selection is queued for storage.
        if (completed == requested) value = saved
    }

    suspend fun save(revision: Long, write: suspend () -> AppSettings): Result<AppSettings> {
        val result = try {
            operationResult(write)
        } catch (cancelled: CancellationException) {
            if (revision > completed) completed = revision
            if (completed == requested) value = confirmed
            throw cancelled
        }
        if (revision > completed) completed = revision
        if (result.isSuccess) {
            confirm(result.getOrThrow())
        } else {
            saveFailed = true
            if (completed == requested) value = confirmed
        }
        return result
    }

    fun acknowledgeFailure() {
        saveFailed = false
    }
}

internal sealed interface ManualSelectOutcome {
    data class Committed(val settings: AppSettings) : ManualSelectOutcome
    data object Cancelled : ManualSelectOutcome
    data object ProfileMissing : ManualSelectOutcome
    data class Failed(val error: Throwable) : ManualSelectOutcome
}

/**
 * Привязывает сохранение ручного выбора профиля (при переключении A → B на активном VPN)
 * к намерению запуска, очереди [writes] и точке необратимой фиксации на диске.
 */
internal class ManualSelectionPersister(
    private val writes: Mutex,
    private val settingsEdits: SettingsEdits,
    private val ioDispatcher: CoroutineDispatcher,
    private val persistOnIo: suspend (
        profileId: String,
        canCommit: () -> Boolean,
        onCommittedOnDisk: (AppSettings) -> Unit,
    ) -> ManualSelectOutcome,
    private val onMessage: (String) -> Unit = {},
    private val onFailure: (Throwable) -> Unit = {},
) {
    suspend fun commitForStart(
        profileId: String,
        canCommit: () -> Boolean,
    ): ManualSelectOutcome {
        if (!canCommit() || settingsEdits.saveFailed) return ManualSelectOutcome.Cancelled
        return writes.withLock {
            if (!canCommit() || settingsEdits.saveFailed) return@withLock ManualSelectOutcome.Cancelled
            val committedOnDisk = java.util.concurrent.atomic.AtomicReference<AppSettings?>(null)
            val outcome = try {
                withContext(ioDispatcher) {
                    persistOnIo(profileId, canCommit) { saved ->
                        committedOnDisk.set(saved)
                    }
                }
            } catch (cancelled: CancellationException) {
                committedOnDisk.get()?.let { settingsEdits.confirm(it) }
                throw cancelled
            } catch (error: Exception) {
                ManualSelectOutcome.Failed(error)
            }
            when (outcome) {
                is ManualSelectOutcome.Committed -> {
                    settingsEdits.confirm(outcome.settings)
                    outcome
                }

                ManualSelectOutcome.ProfileMissing -> {
                    if (canCommit()) onMessage("Сервер уже удалён")
                    outcome
                }

                is ManualSelectOutcome.Failed -> {
                    if (canCommit()) onFailure(outcome.error)
                    outcome
                }

                ManualSelectOutcome.Cancelled -> outcome
            }
        }
    }
}

/**
 * Привязывает сохранение автоматического выбора к поколению операции, очереди [writes]
 * и проверке актуальности кандидата до точки фиксации на диске.
 */
internal class AutomaticSelectionPersister(
    private val writes: Mutex,
    private val settingsEdits: SettingsEdits,
    private val automaticConnection: AutomaticConnection,
    private val ioDispatcher: CoroutineDispatcher,
    private val isStillCurrentOnMain: (Long) -> Boolean,
    private val isStillCurrentOnIo: (Long) -> Boolean,
    private val readCurrentBoundaryOnMain: () -> NetworkMeasurementBoundary,
    private val persistOnIo: suspend (
        candidate: AutomaticCandidate,
        currentBoundary: NetworkMeasurementBoundary,
        canCommit: () -> Boolean,
    ) -> AutomaticSelectOutcome,
    private val onMessage: (String) -> Unit,
    private val onFailure: (Throwable) -> Unit,
    private val persistOnIoWithCommitHook: (suspend (
        candidate: AutomaticCandidate,
        currentBoundary: NetworkMeasurementBoundary,
        canCommit: () -> Boolean,
        onCommittedOnDisk: (AppSettings) -> Unit,
    ) -> AutomaticSelectOutcome)? = null,
    private val persistOnIoWithLiveBoundary: (suspend (
        candidate: AutomaticCandidate,
        readCurrentBoundary: () -> NetworkMeasurementBoundary,
        canCommit: () -> Boolean,
        onCommittedOnDisk: (AppSettings) -> Unit,
    ) -> AutomaticSelectOutcome)? = null,
) {
    suspend fun commitAndPublish(
        generation: Long,
        candidate: AutomaticCandidate,
        partialCoverage: Pair<Int, Int>? = null,
        readCurrentBoundary: (() -> NetworkMeasurementBoundary)? = null,
    ): AutomaticSelectOutcome {
        if (!isStillCurrentOnMain(generation)) return AutomaticSelectOutcome.Cancelled
        return writes.withLock {
            if (!isStillCurrentOnMain(generation)) return@withLock AutomaticSelectOutcome.Cancelled
            val boundaryReader = readCurrentBoundary ?: readCurrentBoundaryOnMain
            val currentBoundary = boundaryReader()
            if (!currentBoundary.isSameRouteAs(candidate.boundary) ||
                currentBoundary.pingContext.routeStability == com.mirage.vpn.core.PingRouteStability.ROUTE_CHANGED
            ) {
                return@withLock AutomaticSelectOutcome.Rejected(
                    com.mirage.vpn.vpn.CandidateRejectionReason.NETWORK_CHANGED,
                )
            }
            val committedOnDisk = java.util.concurrent.atomic.AtomicReference<AppSettings?>(null)
            val outcome = try {
                withContext(ioDispatcher) {
                    val ioContext = coroutineContext
                    val canCommitOnIo = { ioContext.isActive && isStillCurrentOnIo(generation) }
                    val livePersister = persistOnIoWithLiveBoundary
                    val hookPersister = persistOnIoWithCommitHook
                    when {
                        livePersister != null -> {
                            livePersister(candidate, boundaryReader, canCommitOnIo) { saved ->
                                committedOnDisk.set(saved)
                            }
                        }

                        hookPersister != null -> {
                            hookPersister(candidate, currentBoundary, canCommitOnIo) { saved ->
                                committedOnDisk.set(saved)
                            }
                        }

                        else -> {
                            persistOnIo(candidate, currentBoundary, canCommitOnIo).also { res ->
                                if (res is AutomaticSelectOutcome.Committed) committedOnDisk.set(res.settings)
                            }
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                committedOnDisk.get()?.let { settingsEdits.confirm(it) }
                throw cancelled
            } catch (error: Exception) {
                AutomaticSelectOutcome.Failed(error)
            }
            when (outcome) {
                is AutomaticSelectOutcome.Committed -> {
                    // Never roll back over a newer manual selection staged while IO was in flight.
                    settingsEdits.confirm(outcome.settings)
                    if (!isStillCurrentOnMain(generation)) return@withLock outcome
                    val postBoundary = boundaryReader()
                    val committedCandidate = candidate.copy(profile = outcome.profile)
                    val postCheck = com.mirage.vpn.vpn.AutomaticStartVerification.verifyForSelection(
                        profiles = listOf(outcome.profile),
                        settings = outcome.settings,
                        candidate = committedCandidate,
                        currentBoundary = postBoundary,
                    )
                    if (postCheck is com.mirage.vpn.vpn.CandidateVerificationResult.Rejected) {
                        return@withLock AutomaticSelectOutcome.Rejected(postCheck.reason)
                    }
                    val expectation = com.mirage.vpn.vpn.AutomaticStartExpectation.fromCandidate(
                        candidate = committedCandidate,
                        configDigest = outcome.configDigest,
                        selectionGeneration = generation,
                    )
                    val published = automaticConnection.publish(
                        id = generation,
                        profileId = outcome.profile.id,
                        expectedConfigDigest = outcome.configDigest,
                        candidate = committedCandidate,
                        expectation = expectation,
                    )
                    if (published) {
                        val coverage = partialCoverage?.let { (checked, total) ->
                            " · проверено $checked из $total"
                        }.orEmpty()
                        onMessage("Выбран сервер ${outcome.profile.name} (${candidate.profile.latencyMs} мс)$coverage")
                    }
                    outcome
                }

                is AutomaticSelectOutcome.Failed -> {
                    if (isStillCurrentOnMain(generation)) {
                        onFailure(outcome.error)
                    }
                    outcome
                }

                AutomaticSelectOutcome.Cancelled,
                is AutomaticSelectOutcome.Rejected,
                -> outcome
            }
        }
    }
}

/**
 * Применяет к авторитетному состоянию [latest] только осознанно изменённые пользователем поля
 * (разница между [updated] и исходным снимком экрана [base]). Если за время ожидания
 * изменилось поколение сброса ([AppSettings.adaptiveResetGeneration], например после restore),
 * устаревшее намерение целиком отбрасывается.
 */
internal object SettingsMergePolicy {
    fun applyIntent(base: AppSettings, updated: AppSettings, latest: AppSettings): AppSettings {
        if (latest.adaptiveResetGeneration != base.adaptiveResetGeneration) {
            return latest
        }
        return latest.copy(
            mtu = if (updated.mtu != base.mtu) updated.mtu else latest.mtu,
            dnsServer = if (updated.dnsServer != base.dnsServer) updated.dnsServer else latest.dnsServer,
            dnsCustomSet = if (updated.dnsCustomSet != base.dnsCustomSet) updated.dnsCustomSet else latest.dnsCustomSet,
            ipv6Enabled = if (updated.ipv6Enabled != base.ipv6Enabled) updated.ipv6Enabled else latest.ipv6Enabled,
            bypassLan = if (updated.bypassLan != base.bypassLan) updated.bypassLan else latest.bypassLan,
            hy2ViaXray = if (updated.hy2ViaXray != base.hy2ViaXray) updated.hy2ViaXray else latest.hy2ViaXray,
            splitTunnelEnabled = if (updated.splitTunnelEnabled != base.splitTunnelEnabled) updated.splitTunnelEnabled else latest.splitTunnelEnabled,
            excludedApps = if (updated.excludedApps != base.excludedApps) updated.excludedApps else latest.excludedApps,
            splitTunnelMode = if (updated.splitTunnelMode != base.splitTunnelMode) updated.splitTunnelMode else latest.splitTunnelMode,
            allowedApps = if (updated.allowedApps != base.allowedApps) updated.allowedApps else latest.allowedApps,
            autoConnectOnBoot = if (updated.autoConnectOnBoot != base.autoConnectOnBoot) updated.autoConnectOnBoot else latest.autoConnectOnBoot,
            monitorEnabled = if (updated.monitorEnabled != base.monitorEnabled) updated.monitorEnabled else latest.monitorEnabled,
            notifyLoss = if (updated.notifyLoss != base.notifyLoss) updated.notifyLoss else latest.notifyLoss,
            notifyRecovery = if (updated.notifyRecovery != base.notifyRecovery) updated.notifyRecovery else latest.notifyRecovery,
            checkIntervalSec = if (updated.checkIntervalSec != base.checkIntervalSec) updated.checkIntervalSec else latest.checkIntervalSec,
            adaptiveMonitoring = if (updated.adaptiveMonitoring != base.adaptiveMonitoring) updated.adaptiveMonitoring else latest.adaptiveMonitoring,
            qualityDiagnosticsEnabled = if (updated.qualityDiagnosticsEnabled != base.qualityDiagnosticsEnabled) updated.qualityDiagnosticsEnabled else latest.qualityDiagnosticsEnabled,
            autoFailoverEnabled = if (updated.autoFailoverEnabled != base.autoFailoverEnabled) updated.autoFailoverEnabled else latest.autoFailoverEnabled,
            adaptiveRecovery = if (updated.adaptiveRecovery != base.adaptiveRecovery) updated.adaptiveRecovery else latest.adaptiveRecovery,
            adaptiveRemember = if (updated.adaptiveRemember != base.adaptiveRemember) updated.adaptiveRemember else latest.adaptiveRemember,
            adaptiveOtherGroups = if (updated.adaptiveOtherGroups != base.adaptiveOtherGroups) updated.adaptiveOtherGroups else latest.adaptiveOtherGroups,
            adaptiveCarrierHint = if (updated.adaptiveCarrierHint != base.adaptiveCarrierHint) updated.adaptiveCarrierHint else latest.adaptiveCarrierHint,
            adaptiveExperiments = if (updated.adaptiveExperiments != base.adaptiveExperiments) updated.adaptiveExperiments else latest.adaptiveExperiments,
            adaptiveConsentVersion = if (updated.adaptiveConsentVersion != base.adaptiveConsentVersion) updated.adaptiveConsentVersion else latest.adaptiveConsentVersion,
            adaptiveDualSlotConsent = if (updated.adaptiveDualSlotConsent != base.adaptiveDualSlotConsent) updated.adaptiveDualSlotConsent else latest.adaptiveDualSlotConsent,
            adaptiveAutoNativeHy2Consent = if (updated.adaptiveAutoNativeHy2Consent != base.adaptiveAutoNativeHy2Consent) updated.adaptiveAutoNativeHy2Consent else latest.adaptiveAutoNativeHy2Consent,
            adaptiveExperimentsConsent = if (updated.adaptiveExperimentsConsent != base.adaptiveExperimentsConsent) updated.adaptiveExperimentsConsent else latest.adaptiveExperimentsConsent,
            autoUpdateEnabled = if (updated.autoUpdateEnabled != base.autoUpdateEnabled) updated.autoUpdateEnabled else latest.autoUpdateEnabled,
            autoUpdateMode = if (updated.autoUpdateMode != base.autoUpdateMode) updated.autoUpdateMode else latest.autoUpdateMode,
            autoUpdateIntervalMinutes = if (updated.autoUpdateIntervalMinutes != base.autoUpdateIntervalMinutes) updated.autoUpdateIntervalMinutes else latest.autoUpdateIntervalMinutes,
            autoUpdateDailyHour = if (updated.autoUpdateDailyHour != base.autoUpdateDailyHour) updated.autoUpdateDailyHour else latest.autoUpdateDailyHour,
            autoUpdateDailyMinute = if (updated.autoUpdateDailyMinute != base.autoUpdateDailyMinute) updated.autoUpdateDailyMinute else latest.autoUpdateDailyMinute,
            accent = if (updated.accent != base.accent) updated.accent else latest.accent,
            reduceMotion = if (updated.reduceMotion != base.reduceMotion) updated.reduceMotion else latest.reduceMotion,
            amoled = if (updated.amoled != base.amoled) updated.amoled else latest.amoled,
            selectionMode = if (updated.selectionMode != base.selectionMode) updated.selectionMode else latest.selectionMode,
            autoSelectGroupId = if (updated.autoSelectGroupId != base.autoSelectGroupId) updated.autoSelectGroupId else latest.autoSelectGroupId,
        )
    }
}
