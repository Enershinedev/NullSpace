package com.mirage.vpn.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.LibraryEdit
import com.mirage.vpn.data.LibraryState
import com.mirage.vpn.data.VpnSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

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
) {
    suspend fun commit(transform: (LibraryState) -> LibraryState): Result<LibraryEdit> =
        operationResult { write(transform) }.onFailure(onFailure)

    suspend fun delete(transform: (LibraryState) -> LibraryState, onDeleted: () -> Unit) {
        val session = activeSession()
        commit(transform).onSuccess { saved ->
            if (!saved.changed) return@onSuccess
            if (session != null && session == activeSession() &&
                saved.before.profiles.any { it.id == session.profileId } &&
                saved.after.profiles.none { it.id == session.profileId }
            ) {
                stopSession(session)
            }
            onDeleted()
        }
    }
}

// Confined to the main thread. The caller serializes writes and confirmations.
internal class SettingsEdits {
    var value by mutableStateOf(AppSettings())
        private set
    var confirmed = value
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
        val result = operationResult(write)
        completed = revision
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
