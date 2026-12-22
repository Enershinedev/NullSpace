package com.mirage.vpn.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.LibraryCommitPendingException
import com.mirage.vpn.data.LibraryEdit
import com.mirage.vpn.data.LibraryState
import com.mirage.vpn.data.VpnSession
import com.mirage.vpn.vpn.AutomaticCandidate
import com.mirage.vpn.vpn.AutomaticSelectOutcome
import com.mirage.vpn.vpn.NetworkMeasurementBoundary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
            if (session != null && session == activeSession() &&
                saved.before.profiles.any { it.id == session.profileId } &&
                saved.after.profiles.none { it.id == session.profileId }
            ) {
                stopSession(session)
            }
            onDeleteEffectHandled(saved.operationId)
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
) {
    suspend fun commitAndPublish(
        generation: Long,
        candidate: AutomaticCandidate,
        readCurrentBoundary: (() -> NetworkMeasurementBoundary)? = null,
    ): AutomaticSelectOutcome {
        if (!isStillCurrentOnMain(generation)) return AutomaticSelectOutcome.Cancelled
        return writes.withLock {
            if (!isStillCurrentOnMain(generation)) return@withLock AutomaticSelectOutcome.Cancelled
            val currentBoundary = (readCurrentBoundary ?: readCurrentBoundaryOnMain)()
            val outcome = try {
                withContext(ioDispatcher) {
                    persistOnIo(candidate, currentBoundary) { isStillCurrentOnIo(generation) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AutomaticSelectOutcome.Failed(error)
            }
            when (outcome) {
                is AutomaticSelectOutcome.Committed -> {
                    // Never roll back over a newer manual selection staged while IO was in flight.
                    settingsEdits.confirm(outcome.settings)
                    if (!isStillCurrentOnMain(generation)) return@withLock outcome
                    val published = automaticConnection.publish(
                        id = generation,
                        profileId = outcome.profile.id,
                        expectedConfigDigest = outcome.configDigest,
                    )
                    if (published) {
                        onMessage("Выбран быстрейший: ${outcome.profile.name} (${candidate.profile.latencyMs} мс)")
                    }
                    outcome
                }

                is AutomaticSelectOutcome.Failed -> {
                    onFailure(outcome.error)
                    outcome
                }

                AutomaticSelectOutcome.Cancelled,
                is AutomaticSelectOutcome.Rejected,
                -> outcome
            }
        }
    }
}
