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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

internal interface LibraryFileOps {
    fun readText(file: File): String = file.readText(Charsets.UTF_8)
    fun writeText(file: File, content: String)
    fun moveAtomic(from: File, to: File)
    fun delete(file: File): Boolean
}

internal object RealLibraryFileOps : LibraryFileOps {
    override fun readText(file: File): String = file.readText(Charsets.UTF_8)

    override fun writeText(file: File, content: String) {
        java.io.FileOutputStream(file).use { out ->
            out.write(content.toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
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

internal sealed class CommitMarkerState {
    object LegacyReady : CommitMarkerState()
    data class ValidV2(val operationId: String) : CommitMarkerState()
    data class Invalid(val reason: String, val cause: Throwable? = null) : CommitMarkerState()
}

internal enum class PendingEffectsErrorReason {
    IO_ERROR,
    INVALID_JSON,
    UNSUPPORTED_FORMAT,
    INVALID_ENTRY,
}

/**
 * Выбрасывается при ошибке чтения или разбора `.library.effects.json`, чтобы вызывающий
 * не затирал неразобранный журнал и не выполнял сомнительные действия по повреждённой записи.
 */
internal class PendingEffectsReadException(
    val reason: PendingEffectsErrorReason,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

internal enum class PendingEffectKind {
    BACKUP_RESTORE,
    DELETE_SESSION_STOP,
    HISTORY_RESET,
    LIBRARY_UPDATED,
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
        if (raw.isBlank()) {
            throw PendingEffectsReadException(
                PendingEffectsErrorReason.INVALID_JSON,
                "Журнал последствий пуст или повреждён",
            )
        }
        val root = try {
            JSONObject(raw)
        } catch (err: Exception) {
            throw PendingEffectsReadException(
                PendingEffectsErrorReason.INVALID_JSON,
                "Ошибка разбора JSON журнала последствий",
                err,
            )
        }
        val version = parseExactLong(root.opt("v"))
        if (version != FORMAT_VERSION.toLong()) {
            throw PendingEffectsReadException(
                PendingEffectsErrorReason.UNSUPPORTED_FORMAT,
                "Неподдерживаемая версия журнала последствий",
            )
        }
        val array = root.opt("effects") as? JSONArray
            ?: throw PendingEffectsReadException(
                PendingEffectsErrorReason.UNSUPPORTED_FORMAT,
                "В журнале последствий отсутствует массив effects",
            )

        val result = ArrayList<PendingLibraryEffect>(array.length())
        val seenOpIds = HashSet<String>(array.length())
        for (index in 0 until array.length()) {
            val obj = array.opt(index) as? JSONObject
                ?: throw PendingEffectsReadException(
                    PendingEffectsErrorReason.INVALID_ENTRY,
                    "Запись #$index журнала последствий не является JSON-объектом",
                )
            val opId = (obj.opt("opId") as? String)?.trim().orEmpty()
            if (opId.isEmpty() || !seenOpIds.add(opId)) {
                throw PendingEffectsReadException(
                    PendingEffectsErrorReason.INVALID_ENTRY,
                    "Некорректный или дублирующийся opId в записи #$index",
                )
            }
            val kindName = (obj.opt("kind") as? String)?.trim().orEmpty()
            val kind = runCatching { PendingEffectKind.valueOf(kindName) }.getOrNull()
                ?: throw PendingEffectsReadException(
                    PendingEffectsErrorReason.INVALID_ENTRY,
                    "Неизвестный тип операции в записи #$index",
                )

            val syncSchedule = parseOptionalBoolean(obj, "syncSchedule", index)
            val notifyLibraryUpdated = parseOptionalBoolean(obj, "notifyLibraryUpdated", index)
            val notifyMonitorChanged = parseOptionalBoolean(obj, "notifyMonitorChanged", index)

            val historyResetGen = if (obj.has("historyResetGeneration") && !obj.isNull("historyResetGeneration")) {
                parseExactLong(obj.opt("historyResetGeneration"))?.takeIf { it > 0L }
                    ?: throw PendingEffectsReadException(
                        PendingEffectsErrorReason.INVALID_ENTRY,
                        "Некорректное поле historyResetGeneration в записи #$index",
                    )
            } else {
                null
            }

            val scheduleFingerprint = if (obj.has("scheduleFingerprint") && !obj.isNull("scheduleFingerprint")) {
                (obj.opt("scheduleFingerprint") as? String)?.takeIf { it.isNotBlank() }
                    ?: throw PendingEffectsReadException(
                        PendingEffectsErrorReason.INVALID_ENTRY,
                        "Некорректное поле scheduleFingerprint в записи #$index",
                    )
            } else {
                null
            }

            val stopSession = if (obj.has("stopSession") && !obj.isNull("stopSession")) {
                val s = obj.opt("stopSession") as? JSONObject
                    ?: throw PendingEffectsReadException(
                        PendingEffectsErrorReason.INVALID_ENTRY,
                        "Некорректное поле stopSession в записи #$index",
                    )
                val profileId = (s.opt("profileId") as? String)?.trim().orEmpty()
                val servicePid = parseExactLong(s.opt("servicePid"))
                val operationId = parseExactLong(s.opt("operationId"))
                val commandId = parseExactLong(s.opt("commandId"))
                if (profileId.isEmpty() ||
                    servicePid == null || servicePid <= 0L || servicePid > Int.MAX_VALUE ||
                    operationId == null || operationId <= 0L ||
                    commandId == null || commandId < 0L
                ) {
                    throw PendingEffectsReadException(
                        PendingEffectsErrorReason.INVALID_ENTRY,
                        "Некорректные поля stopSession в записи #$index",
                    )
                }
                VpnSession(
                    profileId = profileId,
                    servicePid = servicePid.toInt(),
                    operationId = operationId,
                    commandId = commandId,
                )
            } else {
                null
            }

            val parsed = PendingLibraryEffect(
                operationId = opId,
                kind = kind,
                historyResetGeneration = historyResetGen,
                syncSchedule = syncSchedule,
                scheduleFingerprint = scheduleFingerprint,
                notifyLibraryUpdated = notifyLibraryUpdated,
                notifyMonitorChanged = notifyMonitorChanged,
                stopSession = stopSession,
            )
            if (!parsed.isComplete()) {
                result += parsed
            }
        }
        return result
    }

    private fun parseOptionalBoolean(obj: JSONObject, key: String, index: Int): Boolean {
        if (!obj.has(key) || obj.isNull(key)) return false
        return obj.opt(key) as? Boolean
            ?: throw PendingEffectsReadException(
                PendingEffectsErrorReason.INVALID_ENTRY,
                "Поле $key в записи #$index должно быть логическим",
            )
    }

    private fun parseExactLong(value: Any?): Long? = when (value) {
        is Int -> value.toLong()
        is Long -> value
        else -> null
    }
}

internal enum class DeleteStopDecision {
    STOP_SESSION,
    SKIP_PROFILE_PRESENT,
    SKIP_SESSION_MISMATCH,
    RETRY_READ_ERROR,
}

internal enum class StopSessionAck {
    ACCEPTED,
    SESSION_MISMATCH,
    NO_ACK,
}

internal object DeleteSessionStopPolicy {
    fun evaluate(
        targetSession: VpnSession,
        readActiveSession: () -> Result<VpnSession?>,
        readProfilesStrict: () -> Result<List<VpnProfile>>,
    ): DeleteStopDecision {
        val profilesResult = readProfilesStrict()
        if (profilesResult.isFailure) return DeleteStopDecision.RETRY_READ_ERROR
        if (profilesResult.getOrThrow().any { it.id == targetSession.profileId }) {
            return DeleteStopDecision.SKIP_PROFILE_PRESENT
        }
        val activeResult = readActiveSession()
        if (activeResult.isFailure) return DeleteStopDecision.RETRY_READ_ERROR
        val live = activeResult.getOrNull()
        return if (live != null && live == targetSession) {
            DeleteStopDecision.STOP_SESSION
        } else {
            DeleteStopDecision.SKIP_SESSION_MISMATCH
        }
    }

    suspend fun execute(
        targetSession: VpnSession,
        readActiveSessionStrict: () -> Result<VpnSession?>,
        readProfilesStrict: () -> Result<List<VpnProfile>>,
        sendStopWithAck: suspend (VpnSession) -> StopSessionAck,
    ): Boolean = when (evaluate(targetSession, readActiveSessionStrict, readProfilesStrict)) {
        DeleteStopDecision.STOP_SESSION -> {
            when (sendStopWithAck(targetSession)) {
                StopSessionAck.ACCEPTED,
                StopSessionAck.SESSION_MISMATCH,
                -> true
                StopSessionAck.NO_ACK -> {
                    val after = readActiveSessionStrict()
                    after.isSuccess && after.getOrNull() != targetSession
                }
            }
        }
        DeleteStopDecision.SKIP_PROFILE_PRESENT,
        DeleteStopDecision.SKIP_SESSION_MISMATCH,
        -> true
        DeleteStopDecision.RETRY_READ_ERROR -> false
    }
}

internal data class ReconcileReport(
    val processedOperations: Int = 0,
    val historyResetFailed: Boolean = false,
    val scheduleSyncFailed: Boolean = false,
    val notifyFailed: Boolean = false,
    val effectsReadFailed: Boolean = false,
    val effectsReadErrorReason: PendingEffectsErrorReason? = null,
    val remainingEffects: Int = 0,
) {
    val allSucceeded: Boolean
        get() = !historyResetFailed &&
            !scheduleSyncFailed &&
            !notifyFailed &&
            !effectsReadFailed &&
            remainingEffects == 0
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
                "${settings.autoUpdateDailyMinute}"

        internal fun scheduleFingerprintMatches(expectedFp: String?, currentSettings: AppSettings): Boolean {
            if (expectedFp == null) return true
            val currentFp = scheduleFingerprint(currentSettings)
            if (expectedFp == currentFp) return true
            // Совместимость с прежним 6-польным форматом (включавшим :adaptiveResetGeneration в конце).
            val parts = expectedFp.split(':')
            if (parts.size == 6) {
                return parts.take(5).joinToString(":") == currentFp
            }
            return false
        }

        internal fun formatCommitMarker(operationId: String): String =
            JSONObject()
                .put("v", 2)
                .put("status", "ready")
                .put("opId", operationId)
                .toString()

        internal fun parseCommitMarkerText(rawText: String): CommitMarkerState {
            val text = rawText.trim()
            if (text.isEmpty()) return CommitMarkerState.Invalid("empty")
            if (text == "ready") return CommitMarkerState.LegacyReady
            if (!text.startsWith('{') || !text.endsWith('}')) {
                return CommitMarkerState.Invalid("invalid_format")
            }
            return try {
                val json = JSONObject(text)
                val version = json.opt("v")
                if ((version !is Int && version !is Long) || (version as Number).toLong() != 2L) {
                    return CommitMarkerState.Invalid("unsupported_version")
                }
                val status = json.opt("status")
                if (status !is String || status != "ready") {
                    return CommitMarkerState.Invalid("invalid_status")
                }
                val opId = json.opt("opId")
                if (opId !is String || opId.isBlank()) {
                    return CommitMarkerState.Invalid("invalid_op_id")
                }
                CommitMarkerState.ValidV2(opId)
            } catch (error: Exception) {
                CommitMarkerState.Invalid("invalid_json", error)
            }
        }

        internal fun parseCommitMarker(
            marker: File,
            fileOps: LibraryFileOps = RealLibraryFileOps,
        ): CommitMarkerState {
            val rawText = try {
                fileOps.readText(marker)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                return CommitMarkerState.Invalid("unreadable", error)
            }
            return parseCommitMarkerText(rawText)
        }

        internal fun parseCommitMarkerOperationId(marker: File): String? =
            when (val state = parseCommitMarker(marker)) {
                is CommitMarkerState.ValidV2 -> state.operationId
                CommitMarkerState.LegacyReady,
                is CommitMarkerState.Invalid,
                -> null
            }

        private val inProcessLocks = ConcurrentHashMap<String, ReentrantLock>()

        private fun lockFor(file: File): ReentrantLock =
            inProcessLocks.computeIfAbsent(file.canonicalPath) { ReentrantLock() }
    }

    fun <T> withFileLock(
        filesDir: File,
        noBackupDir: File?,
        name: String,
        block: () -> T,
    ): T {
        val library = "$name.json" in LIBRARY_FILES || name == "library" || name == ".library.effects"
        val key = if (library) "library" else name
        val lockFile = File(filesDir, ".$key.lock")
        val mutex = lockFor(lockFile)
        val reentrant = mutex.isHeldByCurrentThread
        mutex.lock()
        try {
            if (reentrant) return block()
            return RandomAccessFile(lockFile, "rw").use { raf ->
                raf.channel.lock().use {
                    if (!library) return@use block()
                    completeCommit(filesDir, noBackupDir)
                    block()
                }
            }
        } finally {
            mutex.unlock()
        }
    }

    fun completeCommit(directory: File, stampDirectory: File? = null) {
        val marker = File(directory, COMMIT_MARKER_NAME)
        if (!marker.exists()) return
        val opId = when (val markerState = parseCommitMarker(marker, fileOps)) {
            CommitMarkerState.LegacyReady -> null
            is CommitMarkerState.ValidV2 -> markerState.operationId
            is CommitMarkerState.Invalid -> throw LibraryCommitPendingException(
                message = "Не удалось прочитать или распознать маркер сохранения библиотеки (${markerState.reason})",
                operationId = null,
                cause = markerState.cause,
            )
        }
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

    internal fun selectAutomaticProfile(
        filesDir: File,
        noBackupDir: File?,
        candidate: com.mirage.vpn.vpn.AutomaticCandidate,
        readCurrentBoundary: () -> com.mirage.vpn.vpn.NetworkMeasurementBoundary,
        canCommit: () -> Boolean,
        onCommittedOnDisk: (AppSettings) -> Unit = {},
        beforeReplaceHook: (() -> Unit)? = null,
        onWarning: (String, Throwable?) -> Unit = { _, _ -> },
        onDnsMigrated: (from: String, to: String) -> Unit = { _, _ -> },
    ): com.mirage.vpn.vpn.AutomaticSelectOutcome = withFileLock(filesDir, noBackupDir, "settings") {
        if (!canCommit()) return@withFileLock com.mirage.vpn.vpn.AutomaticSelectOutcome.Cancelled
        val currentSettings = readSettingsUnlocked(filesDir, noBackupDir, strict = true, onWarning = onWarning, onDnsMigrated = onDnsMigrated)
        val profiles = readProfilesUnlocked(filesDir, strict = true, onWarning = onWarning)
        val liveBoundary = readCurrentBoundary()
        val verified = com.mirage.vpn.vpn.AutomaticStartVerification.verifyForSelection(
            profiles = profiles,
            settings = currentSettings,
            candidate = candidate,
            currentBoundary = liveBoundary,
        )
        val valid = when (verified) {
            is com.mirage.vpn.vpn.CandidateVerificationResult.Valid -> verified
            is com.mirage.vpn.vpn.CandidateVerificationResult.Rejected ->
                return@withFileLock com.mirage.vpn.vpn.AutomaticSelectOutcome.Rejected(verified.reason)
        }
        if (!canCommit()) return@withFileLock com.mirage.vpn.vpn.AutomaticSelectOutcome.Cancelled
        val updated = currentSettings.copy(selectedProfileId = valid.profile.id)
        var rejectedByNetwork = false
        val committed = saveSettingsUnlocked(
            filesDir = filesDir,
            noBackupDir = noBackupDir,
            settings = updated,
            canCommitBeforeReplace = {
                beforeReplaceHook?.invoke()
                if (!canCommit()) {
                    false
                } else {
                    val preReplaceBoundary = readCurrentBoundary()
                    if (!preReplaceBoundary.isSameRouteAs(candidate.boundary) ||
                        preReplaceBoundary.pingContext.routeStability == com.mirage.vpn.core.PingRouteStability.ROUTE_CHANGED
                    ) {
                        rejectedByNetwork = true
                        false
                    } else {
                        true
                    }
                }
            },
        )
        if (!committed) {
            return@withFileLock if (rejectedByNetwork) {
                com.mirage.vpn.vpn.AutomaticSelectOutcome.Rejected(
                    com.mirage.vpn.vpn.CandidateRejectionReason.NETWORK_CHANGED,
                )
            } else {
                com.mirage.vpn.vpn.AutomaticSelectOutcome.Cancelled
            }
        }
        onCommittedOnDisk(updated)
        com.mirage.vpn.vpn.AutomaticSelectOutcome.Committed(updated, valid.profile, valid.configDigest)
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

    fun readProfilesStrict(
        filesDir: File,
        noBackupDir: File?,
        onWarning: (String, Throwable?) -> Unit = { _, _ -> },
    ): List<VpnProfile> = withFileLock(filesDir, noBackupDir, "library") {
        readProfilesUnlocked(filesDir, strict = true, onWarning = onWarning)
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

    internal data class HistoryResetCommit(
        val operationId: String,
        val settings: AppSettings,
    )

    internal fun commitAdaptiveHistoryReset(
        filesDir: File,
        noBackupDir: File?,
        readTrustedHistoryMinGeneration: (() -> Result<Long>)? = null,
        onWarning: (String, Throwable?) -> Unit = { _, _ -> },
        onDnsMigrated: (from: String, to: String) -> Unit = { _, _ -> },
    ): HistoryResetCommit {
        // Читаем доверенный минимум поколения истории строго ВНЕ файловой блокировки библиотеки
        // (spec 9.1: никогда не вкладывать замок истории и замок библиотеки друг в друга).
        val trustedHistoryFloorResult = readTrustedHistoryMinGeneration?.invoke()
            ?: noBackupDir?.let {
                com.mirage.vpn.vpn.adaptive.StrategyHistoryStore(
                    noBackupDir = it,
                    fileIo = com.mirage.vpn.vpn.adaptive.JvmHistoryFileIO,
                ).readTrustedMinGeneration()
            }
            ?: Result.success(0L)
        if (trustedHistoryFloorResult.isFailure) {
            throw IOException(
                "Не удалось определить безопасное поколение сброса истории",
                trustedHistoryFloorResult.exceptionOrNull(),
            )
        }
        val trustedHistoryFloor = trustedHistoryFloorResult.getOrThrow().coerceAtLeast(0L)
        val operationId = UUID.randomUUID().toString()
        return withFileLock(filesDir, noBackupDir, "library") {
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

            val current = readSettingsUnlocked(
                filesDir = filesDir,
                noBackupDir = noBackupDir,
                strict = true,
                onWarning = onWarning,
                onDnsMigrated = onDnsMigrated,
            )
            val floorGen = maxOf(current.adaptiveResetGeneration.coerceAtLeast(0L), trustedHistoryFloor)
            val next = current.copy(adaptiveResetGeneration = nextAdaptiveResetGeneration(floorGen))
            val newEffect = PendingLibraryEffect(
                operationId = operationId,
                kind = PendingEffectKind.HISTORY_RESET,
                historyResetGeneration = next.adaptiveResetGeneration,
            )
            val existingEffects = readPendingEffectsUnlocked(filesDir, onWarning)
            val mergedEffects = existingEffects + newEffect

            try {
                saveSettingsUnlocked(filesDir, noBackupDir, next, staged = true)
                writeAtomic(
                    File(filesDir, EFFECTS_FILE_NAME),
                    PendingLibraryEffectsCodec.serialize(mergedEffects),
                    staged = true,
                )
            } catch (err: Throwable) {
                for (name in COMMIT_FILES) {
                    val staged = File(filesDir, "$name.pending")
                    if (staged.exists()) {
                        runCatching { fileOps.delete(staged) }
                    }
                }
                throw err
            }

            // Точка невозврата: поколение сброса и обязательство HISTORY_RESET публикуются вместе.
            writeAtomic(
                target = File(filesDir, COMMIT_MARKER_NAME),
                content = formatCommitMarker(operationId),
            )
            completeCommit(filesDir, noBackupDir)
            HistoryResetCommit(operationId = operationId, settings = next)
        }
    }

    fun editLibrary(
        filesDir: File,
        noBackupDir: File?,
        replacementSettings: AppSettings? = null,
        pendingStopSession: VpnSession? = null,
        recordLibraryUpdatedEffect: Boolean = false,
        canCommitBeforeMarker: (() -> Boolean)? = null,
        readTrustedHistoryMinGeneration: (() -> Result<Long>)? = null,
        onWarning: (String, Throwable?) -> Unit = { _, _ -> },
        onDnsMigrated: (from: String, to: String) -> Unit = { _, _ -> },
        migrateLegacySubscriptions: (() -> List<SubscriptionGroup>)? = null,
        transformWithSettings: ((LibraryState, AppSettings) -> LibraryState)? = null,
        transform: (LibraryState) -> LibraryState = { it },
    ): LibraryEdit {
        // Читаем доверенный минимум поколения истории строго ВНЕ файловой блокировки библиотеки
        // (spec 9.1: никогда не вкладывать замок истории и замок библиотеки друг в друга).
        val trustedHistoryFloorResult: Result<Long>? = if (replacementSettings != null) {
            readTrustedHistoryMinGeneration?.invoke()
                ?: noBackupDir?.let {
                    com.mirage.vpn.vpn.adaptive.StrategyHistoryStore(
                        noBackupDir = it,
                        fileIo = com.mirage.vpn.vpn.adaptive.JvmHistoryFileIO,
                    ).readTrustedMinGeneration()
                }
        } else {
            null
        }
        return withFileLock(filesDir, noBackupDir, "library") {
            val settings = if (replacementSettings != null) {
                val settingsFile = File(filesDir, "settings.json")
                val settingsGenResult = if (!settingsFile.exists()) {
                    Result.success(0L)
                } else {
                    runCatching {
                        readSettingsUnlocked(filesDir, noBackupDir, strict = true, onWarning = onWarning, onDnsMigrated = onDnsMigrated)
                            .adaptiveResetGeneration
                    }
                }
                val floorGen = when {
                    trustedHistoryFloorResult != null && trustedHistoryFloorResult.isFailure -> {
                        throw IOException(
                            "Не удалось определить безопасное поколение сброса истории",
                            trustedHistoryFloorResult.exceptionOrNull(),
                        )
                    }

                    settingsGenResult.isSuccess -> {
                        val trustedHistoryGen = trustedHistoryFloorResult?.getOrNull()
                        maxOf(
                            settingsGenResult.getOrThrow().coerceAtLeast(0L),
                            trustedHistoryGen?.coerceAtLeast(0L) ?: 0L,
                        )
                    }

                    trustedHistoryFloorResult != null && trustedHistoryFloorResult.isSuccess -> {
                        trustedHistoryFloorResult.getOrThrow().coerceAtLeast(0L)
                    }

                    else -> {
                        throw IOException(
                            "Не удалось определить безопасное поколение сброса истории при повреждённых настройках",
                            trustedHistoryFloorResult?.exceptionOrNull() ?: settingsGenResult.exceptionOrNull(),
                        )
                    }
                }
                val nextGen = nextAdaptiveResetGeneration(floorGen)
                replacementSettings.copy(
                    adaptiveRecovery = false,
                    adaptiveOtherGroups = false,
                    adaptiveCarrierHint = false,
                    adaptiveExperiments = false,
                    adaptiveConsentVersion = 0,
                    adaptiveDualSlotConsent = false,
                    adaptiveAutoNativeHy2Consent = false,
                    adaptiveExperimentsConsent = false,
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
        if (canCommitBeforeMarker != null && !canCommitBeforeMarker()) {
            throw CancellationException("Транзакция библиотеки отменена до подготовки")
        }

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

            recordLibraryUpdatedEffect -> PendingLibraryEffect(
                operationId = operationId,
                kind = PendingEffectKind.LIBRARY_UPDATED,
                notifyLibraryUpdated = true,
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
        val markerPublished = writeAtomic(
            target = File(filesDir, COMMIT_MARKER_NAME),
            content = formatCommitMarker(operationId),
            canCommitBeforeReplace = canCommitBeforeMarker,
        )
        if (!markerPublished) {
            for (name in COMMIT_FILES) {
                val staged = File(filesDir, "$name.pending")
                if (staged.exists()) {
                    runCatching { fileOps.delete(staged) }
                }
            }
            throw CancellationException("Транзакция библиотеки отменена до публикации маркера")
        }
        completeCommit(filesDir, noBackupDir)
        edit
    }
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
            val (loaded, shouldMigrateDns) = LibraryJsonCodec.parseSettings(
                obj = json,
                migrateLegacyDefaultDns = true,
                includeRuntimeTimestamps = true,
                strictSplitTunnel = strict,
            )
            // A lenient UI read must never persist repaired/default rules over corrupt input.
            if (!strict && (shouldMigrateDns || json.has("bypassRu"))) {
                LibraryJsonCodec.validateSplitTunnel(json)
            }
            if (shouldMigrateDns) {
                saveSettingsUnlocked(filesDir, noBackupDir, loaded)
                onDnsMigrated("1.1.1.1", NetworkValidators.DEFAULT_DNS_STRING)
            } else if (json.has("bypassRu")) {
                json.remove("bypassRu")
                if (noBackupDir != null) AdaptiveLibraryStamp.rotate(noBackupDir)
                writeAtomic(file, json.toString())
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
        val raw = try {
            fileOps.readText(file)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Throwable) {
            val wrapped = PendingEffectsReadException(
                PendingEffectsErrorReason.IO_ERROR,
                "Ошибка чтения .library.effects.json",
                err,
            )
            onWarning("Ошибка чтения .library.effects.json", wrapped)
            throw wrapped
        }
        return try {
            PendingLibraryEffectsCodec.parse(raw)
        } catch (err: PendingEffectsReadException) {
            onWarning("Ошибка разбора .library.effects.json", err)
            throw err
        }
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
        val effects = try {
            store.readPendingEffects(filesDir, noBackupDir)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: PendingEffectsReadException) {
            return ReconcileReport(
                effectsReadFailed = true,
                effectsReadErrorReason = err.reason,
            )
        }
        if (effects.isEmpty()) return ReconcileReport()

        var historyFailed = false
        var scheduleFailed = false
        var notifyFailed = false
        var effectsReadFailed = false
        var effectsReadErrorReason: PendingEffectsErrorReason? = null
        var maxClearedHistoryGen = 0L
        var lastSyncedScheduleFp: String? = null

        for (effect in effects) {
            var remaining = effect

            val resetGen = remaining.historyResetGeneration
            if (resetGen != null && resetGen > maxClearedHistoryGen) {
                val ok = runNonCancelling { resetHistory(resetGen) }
                if (ok) {
                    maxClearedHistoryGen = maxOf(maxClearedHistoryGen, resetGen)
                    remaining = remaining.copy(historyResetGeneration = null)
                    try {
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
                    } catch (err: PendingEffectsReadException) {
                        effectsReadFailed = true
                        effectsReadErrorReason = err.reason
                        break
                    }
                } else {
                    historyFailed = true
                }
            }

            if (remaining.syncSchedule) {
                val currentSettings = store.readLibrary(filesDir, noBackupDir).third
                val currentFp = LibraryFileStore.scheduleFingerprint(currentSettings)
                val expectedFp = remaining.scheduleFingerprint
                val isStale = !LibraryFileStore.scheduleFingerprintMatches(expectedFp, currentSettings)
                if (isStale) {
                    remaining = remaining.copy(syncSchedule = false, scheduleFingerprint = null)
                    try {
                        persistUpdate(effect.operationId) {
                            it.copy(syncSchedule = false, scheduleFingerprint = null)
                        }
                    } catch (err: PendingEffectsReadException) {
                        effectsReadFailed = true
                        effectsReadErrorReason = err.reason
                        break
                    }
                } else if (lastSyncedScheduleFp == currentFp) {
                    remaining = remaining.copy(syncSchedule = false, scheduleFingerprint = null)
                } else {
                    val ok = runNonCancelling { syncSchedule(currentSettings) }
                    if (ok) {
                        lastSyncedScheduleFp = currentFp
                        remaining = remaining.copy(syncSchedule = false, scheduleFingerprint = null)
                        try {
                            store.updatePendingEffects(filesDir, noBackupDir) { list ->
                                list.map { item ->
                                    if (item.operationId == effect.operationId ||
                                        (item.syncSchedule &&
                                            LibraryFileStore.scheduleFingerprintMatches(item.scheduleFingerprint, currentSettings))
                                    ) {
                                        item.copy(syncSchedule = false, scheduleFingerprint = null)
                                    } else {
                                        item
                                    }
                                }
                            }
                        } catch (err: PendingEffectsReadException) {
                            effectsReadFailed = true
                            effectsReadErrorReason = err.reason
                            break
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
                        try {
                            persistUpdate(effect.operationId) { it.copy(stopSession = null) }
                        } catch (err: PendingEffectsReadException) {
                            effectsReadFailed = true
                            effectsReadErrorReason = err.reason
                            break
                        }
                    } else {
                        notifyFailed = true
                    }
                } else {
                    // Для восстановления или обычного импорта правило автостопа от удаления не применяется.
                    remaining = remaining.copy(stopSession = null)
                    try {
                        persistUpdate(effect.operationId) { it.copy(stopSession = null) }
                    } catch (err: PendingEffectsReadException) {
                        effectsReadFailed = true
                        effectsReadErrorReason = err.reason
                        break
                    }
                }
            }

            if (remaining.notifyLibraryUpdated) {
                val ok = runNonCancelling { notifyLibraryUpdated() }
                if (ok) {
                    remaining = remaining.copy(notifyLibraryUpdated = false)
                    try {
                        persistUpdate(effect.operationId) { it.copy(notifyLibraryUpdated = false) }
                    } catch (err: PendingEffectsReadException) {
                        effectsReadFailed = true
                        effectsReadErrorReason = err.reason
                        break
                    }
                } else {
                    notifyFailed = true
                }
            }

            if (remaining.notifyMonitorChanged) {
                val ok = runNonCancelling { notifyMonitorChanged() }
                if (ok) {
                    remaining = remaining.copy(notifyMonitorChanged = false)
                    try {
                        persistUpdate(effect.operationId) { it.copy(notifyMonitorChanged = false) }
                    } catch (err: PendingEffectsReadException) {
                        effectsReadFailed = true
                        effectsReadErrorReason = err.reason
                        break
                    }
                } else {
                    notifyFailed = true
                }
            }
        }

        val leftover = try {
            store.readPendingEffects(filesDir, noBackupDir).size
        } catch (err: PendingEffectsReadException) {
            effectsReadFailed = true
            effectsReadErrorReason = err.reason
            effects.size
        }
        return ReconcileReport(
            processedOperations = effects.size,
            historyResetFailed = historyFailed,
            scheduleSyncFailed = scheduleFailed,
            notifyFailed = notifyFailed,
            effectsReadFailed = effectsReadFailed,
            effectsReadErrorReason = effectsReadErrorReason,
            remainingEffects = leftover,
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
