package com.mirage.vpn.data

import com.mirage.vpn.parser.NetworkValidators
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

internal interface LibraryFileOps {
    fun writeText(file: File, content: String)
    fun moveAtomic(from: File, to: File)
    fun delete(file: File): Boolean
}

internal object RealLibraryFileOps : LibraryFileOps {
    override fun writeText(file: File, content: String) {
        file.writeText(content, Charsets.UTF_8)
    }

    override fun moveAtomic(from: File, to: File) {
        Files.move(
            from.toPath(),
            to.toPath(),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING,
        )
    }

    override fun delete(file: File): Boolean = file.delete()
}

/**
 * Выбрасывается, когда маркер `.library.commit` уже записан на диск (точка невозврата пройдена),
 * но завершение переноса `.pending` или удаление маркера не удалось после ограниченных попыток.
 * Повторное чтение из любого владельца завершит применение.
 */
internal class LibraryCommitPendingException(
    message: String,
    val operationId: String? = null,
    cause: Throwable? = null,
) : IOException(message, cause)

internal enum class PendingEffectKind {
    BACKUP_RESTORE,
    DELETE_SESSION_STOP,
    HISTORY_RESET,
}

/**
 * Минимальные локальные служебные сведения о незавершённых последствиях подтверждённой
 * транзакции библиотеки. Не содержит профилей, URI, имён, ключей и секретов.
 */
internal data class PendingLibraryEffect(
    val operationId: String,
    val kind: PendingEffectKind,
    val historyResetGeneration: Long? = null,
    val syncSchedule: Boolean = false,
    val scheduleFingerprint: String? = null,
    val notifyLibraryUpdated: Boolean = false,
    val notifyMonitorChanged: Boolean = false,
    val stopSession: VpnSession? = null,
) {
    fun isComplete(): Boolean =
        historyResetGeneration == null &&
            !syncSchedule &&
            !notifyLibraryUpdated &&
            !notifyMonitorChanged &&
            stopSession == null
}

internal object PendingLibraryEffectsCodec {
    private const val FORMAT_VERSION = 1

    fun serialize(effects: List<PendingLibraryEffect>): String {
        val array = JSONArray()
        for (effect in effects) {
            if (effect.isComplete()) continue
            val obj = JSONObject()
                .put("opId", effect.operationId)
                .put("kind", effect.kind.name)
                .put("syncSchedule", effect.syncSchedule)
                .put("notifyLibraryUpdated", effect.notifyLibraryUpdated)
                .put("notifyMonitorChanged", effect.notifyMonitorChanged)
            effect.historyResetGeneration?.let { obj.put("historyResetGeneration", it) }
            effect.scheduleFingerprint?.let { obj.put("scheduleFingerprint", it) }
            effect.stopSession?.let { session ->
                obj.put(
                    "stopSession",
                    JSONObject()
                        .put("profileId", session.profileId)
                        .put("servicePid", session.servicePid)
                        .put("operationId", session.operationId)
                        .put("commandId", session.commandId),
                )
            }
            array.put(obj)
        }
        return JSONObject()
            .put("v", FORMAT_VERSION)
            .put("effects", array)
            .toString()
    }

    fun parse(raw: String): List<PendingLibraryEffect> {
        val root = JSONObject(raw)
        val array = root.optJSONArray("effects") ?: return emptyList()
        val result = ArrayList<PendingLibraryEffect>(array.length())
        for (index in 0 until array.length()) {
            val obj = array.optJSONObject(index) ?: continue
            val opId = obj.optString("opId", "").trim()
            val kind = runCatching { PendingEffectKind.valueOf(obj.optString("kind", "")) }.getOrNull()
            if (opId.isEmpty() || kind == null) continue
            val historyResetGen = if (obj.has("historyResetGeneration") && !obj.isNull("historyResetGeneration")) {
                obj.optLong("historyResetGeneration", -1L).takeIf { it > 0L }
            } else {
                null
            }
            val stopSession = obj.optJSONObject("stopSession")?.let { s ->
                val profileId = s.optString("profileId", "")
                if (profileId.isEmpty()) {
                    null
                } else {
                    VpnSession(
                        profileId = profileId,
                        servicePid = s.optInt("servicePid", 0),
                        operationId = s.optLong("operationId", 0L),
                        commandId = s.optLong("commandId", 0L),
                    )
                }
            }
            val scheduleFingerprint = if (obj.has("scheduleFingerprint") && !obj.isNull("scheduleFingerprint")) {
                obj.optString("scheduleFingerprint", "").takeIf { it.isNotBlank() }
            } else {
                null
            }
            val parsed = PendingLibraryEffect(
                operationId = opId,
                kind = kind,
                historyResetGeneration = historyResetGen,
                syncSchedule = obj.optBoolean("syncSchedule", false),
                scheduleFingerprint = scheduleFingerprint,
                notifyLibraryUpdated = obj.optBoolean("notifyLibraryUpdated", false),
                notifyMonitorChanged = obj.optBoolean("notifyMonitorChanged", false),
                stopSession = stopSession,
            )
            if (!parsed.isComplete()) {
                result += parsed
            }
        }
        return result
    }
}

internal data class ReconcileReport(
    val processedOperations: Int = 0,
    val historyResetFailed: Boolean = false,
    val scheduleSyncFailed: Boolean = false,
    val notifyFailed: Boolean = false,
    val remainingEffects: Int = 0,
) {
    val allSucceeded: Boolean
        get() = !historyResetFailed && !scheduleSyncFailed && !notifyFailed && remainingEffects == 0
}

/**
 * Транзакционное файловое хранилище библиотеки с межпроцессной блокировкой,
 * поддержкой инъекции ошибок и повторяемым журналом post-commit последствий.
 */
internal class LibraryFileStore(
    private val fileOps: LibraryFileOps = RealLibraryFileOps,
    private val completeCommitRetries: Int = 3,
) {
    companion object {
        val LIBRARY_FILES = listOf("subscriptions.json", "profiles.json", "settings.json")
        const val EFFECTS_FILE_NAME = ".library.effects.json"
        const val COMMIT_MARKER_NAME = ".library.commit"
        val COMMIT_FILES = LIBRARY_FILES + EFFECTS_FILE_NAME

        internal fun scheduleFingerprint(settings: AppSettings): String =
            "${settings.autoUpdateEnabled}:${settings.autoUpdateMode.name}:" +
                "${settings.autoUpdateIntervalMinutes}:${settings.autoUpdateDailyHour}:" +
                "${settings.autoUpdateDailyMinute}:${settings.adaptiveResetGeneration}"

        internal fun formatCommitMarker(operationId: String): String =
            JSONObject()
                .put("v", 2)
                .put("status", "ready")
                .put("opId", operationId)
                .toString()

        internal fun parseCommitMarkerOperationId(marker: File): String? {
            val text = runCatching { marker.readText(Charsets.UTF_8).trim() }.getOrNull().orEmpty()
            if (text.isEmpty() || text == "ready") return null
            return runCatching {
                JSONObject(text).optString("opId", "").takeIf { it.isNotBlank() }
            }.getOrNull()
        }
    }

    private val lock = Any()
    private var libraryLocked = false

    fun <T> withFileLock(
        filesDir: File,
        noBackupDir: File?,
        name: String,
        block: () -> T,
    ): T = synchronized(lock) {
        val library = "$name.json" in LIBRARY_FILES || name == "library" || name == ".library.effects"
        if (library && libraryLocked) return@synchronized block()
        val key = if (library) "library" else name
        RandomAccessFile(File(filesDir, ".$key.lock"), "rw").use { raf ->
            raf.channel.lock().use {
                if (!library) return@synchronized block()
                libraryLocked = true
                try {
                    completeCommit(filesDir, noBackupDir)
                    block()
                } finally {
                    libraryLocked = false
                }
            }
        }
    }

    fun completeCommit(directory: File, stampDirectory: File? = null) {
        val marker = File(directory, COMMIT_MARKER_NAME)
        if (!marker.exists()) return
        val opId = parseCommitMarkerOperationId(marker)
        val attempts = completeCommitRetries.coerceAtLeast(1)
        var lastError: Throwable? = null
        for (attempt in 1..attempts) {
            try {
                if (stampDirectory != null) {
                    AdaptiveLibraryStamp.rotate(stampDirectory)
                }
                for (name in COMMIT_FILES) {
                    val staged = File(directory, "$name.pending")
                    if (staged.exists()) {
                        fileOps.moveAtomic(staged, File(directory, name))
                    }
                }
                if (marker.exists() && !fileOps.delete(marker)) {
                    throw IOException("Не удалось завершить сохранение библиотеки")
                }
                return
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                lastError = error
            }
        }
        throw LibraryCommitPendingException(
            message = "Не удалось завершить применение изменений библиотеки",
            operationId = opId,
            cause = lastError,
        )
    }

    fun writeAtomic(
        target: File,
        content: String,
        staged: Boolean = false,
        canCommitBeforeReplace: (() -> Boolean)? = null,
    ): Boolean {
        val dest = if (staged) File(target.parentFile, target.name + ".pending") else target
        val tmp = File(target.parentFile, target.name + ".tmp")
        fileOps.writeText(tmp, content)
        if (canCommitBeforeReplace != null && !canCommitBeforeReplace()) {
            runCatching { tmp.delete() }
            return false
        }
        fileOps.moveAtomic(tmp, dest)
        return true
    }

    fun readLibrary(
        filesDir: File,
        noBackupDir: File?,
        onWarning: (String, Throwable?) -> Unit = { _, _ -> },
        onDnsMigrated: (from: String, to: String) -> Unit = { _, _ -> },
        migrateLegacySubscriptions: (() -> List<SubscriptionGroup>)? = null,
    ): Triple<List<SubscriptionGroup>, List<VpnProfile>, AppSettings> =
        withFileLock(filesDir, noBackupDir, "library") {
            Triple(
                readSubscriptionsUnlocked(filesDir, strict = true, onWarning = onWarning, migrateLegacy = migrateLegacySubscriptions),
                readProfilesUnlocked(filesDir, strict = true, onWarning = onWarning),
                readSettingsUnlocked(filesDir, noBackupDir, strict = true, onWarning = onWarning, onDnsMigrated = onDnsMigrated),
            )
        }

    fun readPendingEffects(
        filesDir: File,
        noBackupDir: File?,
        onWarning: (String, Throwable?) -> Unit = { _, _ -> },
    ): List<PendingLibraryEffect> = withFileLock(filesDir, noBackupDir, "library") {
        readPendingEffectsUnlocked(filesDir, onWarning)
    }

    fun updatePendingEffects(
        filesDir: File,
        noBackupDir: File?,
        onWarning: (String, Throwable?) -> Unit = { _, _ -> },
        transform: (List<PendingLibraryEffect>) -> List<PendingLibraryEffect>,
    ): List<PendingLibraryEffect> = withFileLock(filesDir, noBackupDir, "library") {
        val current = readPendingEffectsUnlocked(filesDir, onWarning)
        val updated = transform(current).filterNot { it.isComplete() }
        val file = File(filesDir, EFFECTS_FILE_NAME)
        if (updated.isEmpty()) {
            if (file.exists() && !fileOps.delete(file)) {
                writeAtomic(file, PendingLibraryEffectsCodec.serialize(emptyList()), staged = false)
            }
        } else {
            writeAtomic(file, PendingLibraryEffectsCodec.serialize(updated), staged = false)
        }
        updated
    }

    fun editLibrary(
        filesDir: File,
        noBackupDir: File?,
        replacementSettings: AppSettings? = null,
        pendingStopSession: VpnSession? = null,
        onWarning: (String, Throwable?) -> Unit = { _, _ -> },
        onDnsMigrated: (from: String, to: String) -> Unit = { _, _ -> },
        migrateLegacySubscriptions: (() -> List<SubscriptionGroup>)? = null,
        transformWithSettings: ((LibraryState, AppSettings) -> LibraryState)? = null,
        transform: (LibraryState) -> LibraryState = { it },
    ): LibraryEdit = withFileLock(filesDir, noBackupDir, "library") {
        val settings = if (replacementSettings != null) {
            val previousGen = runCatching {
                readSettingsUnlocked(filesDir, noBackupDir, strict = false, onWarning = onWarning, onDnsMigrated = onDnsMigrated)
                    .adaptiveResetGeneration
            }.getOrDefault(0L)
            val nextGen = nextAdaptiveResetGeneration(previousGen)
            replacementSettings.copy(
                adaptiveRecovery = false,
                adaptiveOtherGroups = false,
                adaptiveCarrierHint = false,
                adaptiveExperiments = false,
                adaptiveResetGeneration = nextGen,
            )
        } else {
            readSettingsUnlocked(filesDir, noBackupDir, strict = true, onWarning = onWarning, onDnsMigrated = onDnsMigrated)
        }

        val current = if (replacementSettings == null) {
            LibraryState(
                readSubscriptionsUnlocked(filesDir, strict = true, onWarning = onWarning, migrateLegacy = migrateLegacySubscriptions),
                readProfilesUnlocked(filesDir, strict = true, onWarning = onWarning),
                settings.selectedProfileId,
            )
        } else {
            LibraryState(emptyList(), emptyList(), null)
        }

        val next = transformWithSettings?.invoke(current, settings) ?: transform(current)
        val finalSettings = settings.copy(selectedProfileId = next.selectedProfileId)
        val baseEdit = LibraryEdit(current, next, committedSettings = finalSettings)
        if (replacementSettings == null && !baseEdit.changed) return@withFileLock baseEdit

        val operationId = UUID.randomUUID().toString()
        val edit = baseEdit.copy(operationId = operationId)

        // Маркера нет — очищаем следы прерванной подготовки предыдущей попытки.
        for (name in COMMIT_FILES) {
            val staged = File(filesDir, "$name.pending")
            if (staged.exists() && !fileOps.delete(staged)) {
                throw IOException("Не удалось очистить временный файл $name.pending")
            }
        }
        val markerTmp = File(filesDir, "$COMMIT_MARKER_NAME.tmp")
        if (markerTmp.exists()) {
            fileOps.delete(markerTmp)
        }

        val newEffect: PendingLibraryEffect? = when {
            replacementSettings != null -> PendingLibraryEffect(
                operationId = operationId,
                kind = PendingEffectKind.BACKUP_RESTORE,
                historyResetGeneration = finalSettings.adaptiveResetGeneration,
                syncSchedule = true,
                scheduleFingerprint = scheduleFingerprint(finalSettings),
                notifyLibraryUpdated = true,
                notifyMonitorChanged = true,
            )

            pendingStopSession != null &&
                current.profiles.any { it.id == pendingStopSession.profileId } &&
                next.profiles.none { it.id == pendingStopSession.profileId } -> PendingLibraryEffect(
                operationId = operationId,
                kind = PendingEffectKind.DELETE_SESSION_STOP,
                notifyLibraryUpdated = true,
                stopSession = pendingStopSession,
            )

            else -> null
        }

        if (replacementSettings != null || current.subscriptions != next.subscriptions) {
            saveSubscriptionsUnlocked(filesDir, noBackupDir, next.subscriptions, staged = true)
        }
        if (replacementSettings != null || current.profiles != next.profiles) {
            saveProfilesUnlocked(filesDir, noBackupDir, next.profiles, staged = true)
        }
        if (replacementSettings != null || current.selectedProfileId != next.selectedProfileId) {
            saveSettingsUnlocked(filesDir, noBackupDir, finalSettings, staged = true)
        }
        if (newEffect != null) {
            val existingEffects = readPendingEffectsUnlocked(filesDir, onWarning)
            val merged = existingEffects + newEffect
            writeAtomic(
                File(filesDir, EFFECTS_FILE_NAME),
                PendingLibraryEffectsCodec.serialize(merged),
                staged = true,
            )
        }

        // Точка невозврата: после появления маркера транзакция подлежит завершению.
        writeAtomic(File(filesDir, COMMIT_MARKER_NAME), formatCommitMarker(operationId))
        completeCommit(filesDir, noBackupDir)
        edit
    }

    fun readSettingsUnlocked(
        filesDir: File,
        noBackupDir: File?,
        strict: Boolean = false,
        onWarning: (String, Throwable?) -> Unit = { _, _ -> },
        onDnsMigrated: (from: String, to: String) -> Unit = { _, _ -> },
    ): AppSettings {
        val file = File(filesDir, "settings.json")
        if (!file.exists()) return AppSettings()
        return runCatching {
            val json = JSONObject(file.readText(Charsets.UTF_8))
            if (json.has("bypassRu")) {
                json.remove("bypassRu")
                if (noBackupDir != null) AdaptiveLibraryStamp.rotate(noBackupDir)
                writeAtomic(file, json.toString())
            }
            val (loaded, shouldMigrateDns) = LibraryJsonCodec.parseSettings(
                obj = json,
                migrateLegacyDefaultDns = true,
                includeRuntimeTimestamps = true,
            )
            if (shouldMigrateDns) {
                saveSettingsUnlocked(filesDir, noBackupDir, loaded)
                onDnsMigrated("1.1.1.1", NetworkValidators.DEFAULT_DNS_STRING)
            }
            loaded
        }.onFailure { err ->
            onWarning("Ошибка чтения settings.json", err)
        }.getOrElse { if (strict) throw it else AppSettings() }
    }

    fun saveSettingsUnlocked(
        filesDir: File,
        noBackupDir: File?,
        settings: AppSettings,
        staged: Boolean = false,
        canCommitBeforeReplace: (() -> Boolean)? = null,
    ): Boolean {
        val json = LibraryJsonCodec.serializeSettings(settings, includeRuntimeTimestamps = true)
        val committed = writeAtomic(
            target = File(filesDir, "settings.json"),
            content = json.toString(),
            staged = staged,
            canCommitBeforeReplace = canCommitBeforeReplace,
        )
        if (committed && !staged && noBackupDir != null) {
            AdaptiveLibraryStamp.rotate(noBackupDir)
        }
        return committed
    }

    fun readProfilesUnlocked(
        filesDir: File,
        strict: Boolean = false,
        onWarning: (String, Throwable?) -> Unit = { _, _ -> },
    ): List<VpnProfile> {
        val file = File(filesDir, "profiles.json")
        if (!file.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(file.readText(Charsets.UTF_8))
            LibraryJsonCodec.parseProfiles(arr)
        }.onFailure { err ->
            onWarning("Ошибка чтения profiles.json", err)
        }.getOrElse { if (strict) throw it else emptyList() }
    }

    fun saveProfilesUnlocked(filesDir: File, noBackupDir: File?, profiles: List<VpnProfile>, staged: Boolean = false) {
        if (!staged && noBackupDir != null) AdaptiveLibraryStamp.rotate(noBackupDir)
        val arr = LibraryJsonCodec.serializeProfiles(profiles)
        writeAtomic(File(filesDir, "profiles.json"), arr.toString(), staged)
    }

    fun readSubscriptionsUnlocked(
        filesDir: File,
        strict: Boolean = false,
        onWarning: (String, Throwable?) -> Unit = { _, _ -> },
        migrateLegacy: (() -> List<SubscriptionGroup>)? = null,
    ): List<SubscriptionGroup> {
        val file = File(filesDir, "subscriptions.json")
        if (!file.exists()) {
            return migrateLegacy?.invoke() ?: emptyList()
        }
        return runCatching {
            val arr = JSONArray(file.readText(Charsets.UTF_8))
            LibraryJsonCodec.parseSubscriptions(arr)
        }.onFailure { err ->
            onWarning("Ошибка чтения subscriptions.json", err)
        }.getOrElse { if (strict) throw it else emptyList() }
    }

    fun saveSubscriptionsUnlocked(
        filesDir: File,
        noBackupDir: File?,
        groups: List<SubscriptionGroup>,
        staged: Boolean = false,
    ) {
        if (!staged && noBackupDir != null) AdaptiveLibraryStamp.rotate(noBackupDir)
        val arr = LibraryJsonCodec.serializeSubscriptions(groups)
        writeAtomic(File(filesDir, "subscriptions.json"), arr.toString(), staged)
    }

    private fun readPendingEffectsUnlocked(
        filesDir: File,
        onWarning: (String, Throwable?) -> Unit = { _, _ -> },
    ): List<PendingLibraryEffect> {
        val file = File(filesDir, EFFECTS_FILE_NAME)
        if (!file.exists()) return emptyList()
        return runCatching {
            PendingLibraryEffectsCodec.parse(file.readText(Charsets.UTF_8))
        }.onFailure { err ->
            onWarning("Ошибка чтения .library.effects.json", err)
        }.getOrDefault(emptyList())
    }
}

/**
 * Повторяемый согласователь обязательных последствий подтверждённых транзакций библиотеки.
 * Все внешние действия (история, WorkManager, IPC, остановка сессии) выполняются строго
 * вне файловой блокировки библиотеки.
 */
internal class LibraryEffectsReconciler(
    private val store: LibraryFileStore,
    private val filesDir: File,
    private val noBackupDir: File?,
    private val resetHistory: suspend (Long) -> Boolean = { true },
    private val syncSchedule: suspend (AppSettings) -> Boolean = { true },
    private val notifyLibraryUpdated: suspend () -> Boolean = { true },
    private val notifyMonitorChanged: suspend () -> Boolean = { true },
    private val handleDeleteStop: suspend (VpnSession) -> Boolean = { true },
) {
    suspend fun reconcile(): ReconcileReport {
        val effects = store.readPendingEffects(filesDir, noBackupDir)
        if (effects.isEmpty()) return ReconcileReport()

        var historyFailed = false
        var scheduleFailed = false
        var notifyFailed = false

        for (effect in effects) {
            var remaining = effect

            val resetGen = remaining.historyResetGeneration
            if (resetGen != null) {
                val ok = runNonCancelling { resetHistory(resetGen) }
                if (ok) {
                    remaining = remaining.copy(historyResetGeneration = null)
                    store.updatePendingEffects(filesDir, noBackupDir) { list ->
                        list.map { item ->
                            if (item.operationId == effect.operationId ||
                                (item.historyResetGeneration != null && item.historyResetGeneration <= resetGen)
                            ) {
                                item.copy(historyResetGeneration = null)
                            } else {
                                item
                            }
                        }
                    }
                } else {
                    historyFailed = true
                }
            }

            if (remaining.syncSchedule) {
                val currentSettings = store.readLibrary(filesDir, noBackupDir).third
                val expectedFp = remaining.scheduleFingerprint
                val isStale = expectedFp != null &&
                    LibraryFileStore.scheduleFingerprint(currentSettings) != expectedFp
                if (isStale) {
                    remaining = remaining.copy(syncSchedule = false, scheduleFingerprint = null)
                    persistUpdate(effect.operationId) {
                        it.copy(syncSchedule = false, scheduleFingerprint = null)
                    }
                } else {
                    val ok = runNonCancelling { syncSchedule(currentSettings) }
                    if (ok) {
                        remaining = remaining.copy(syncSchedule = false, scheduleFingerprint = null)
                        persistUpdate(effect.operationId) {
                            it.copy(syncSchedule = false, scheduleFingerprint = null)
                        }
                    } else {
                        scheduleFailed = true
                    }
                }
            }

            val stopSession = remaining.stopSession
            if (stopSession != null) {
                if (effect.kind == PendingEffectKind.DELETE_SESSION_STOP) {
                    val ok = runNonCancelling { handleDeleteStop(stopSession) }
                    if (ok) {
                        remaining = remaining.copy(stopSession = null)
                        persistUpdate(effect.operationId) { it.copy(stopSession = null) }
                    } else {
                        notifyFailed = true
                    }
                } else {
                    // Для восстановления или обычного импорта правило автостопа от удаления не применяется.
                    remaining = remaining.copy(stopSession = null)
                    persistUpdate(effect.operationId) { it.copy(stopSession = null) }
                }
            }

            if (remaining.notifyLibraryUpdated) {
                val ok = runNonCancelling { notifyLibraryUpdated() }
                if (ok) {
                    remaining = remaining.copy(notifyLibraryUpdated = false)
                    persistUpdate(effect.operationId) { it.copy(notifyLibraryUpdated = false) }
                } else {
                    notifyFailed = true
                }
            }

            if (remaining.notifyMonitorChanged) {
                val ok = runNonCancelling { notifyMonitorChanged() }
                if (ok) {
                    remaining = remaining.copy(notifyMonitorChanged = false)
                    persistUpdate(effect.operationId) { it.copy(notifyMonitorChanged = false) }
                } else {
                    notifyFailed = true
                }
            }
        }

        val leftover = store.readPendingEffects(filesDir, noBackupDir)
        return ReconcileReport(
            processedOperations = effects.size,
            historyResetFailed = historyFailed,
            scheduleSyncFailed = scheduleFailed,
            notifyFailed = notifyFailed,
            remainingEffects = leftover.size,
        )
    }

    private fun persistUpdate(
        operationId: String,
        updater: (PendingLibraryEffect) -> PendingLibraryEffect,
    ) {
        store.updatePendingEffects(filesDir, noBackupDir) { list ->
            list.map { item -> if (item.operationId == operationId) updater(item) else item }
        }
    }

    private suspend fun runNonCancelling(block: suspend () -> Boolean): Boolean = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }
}
