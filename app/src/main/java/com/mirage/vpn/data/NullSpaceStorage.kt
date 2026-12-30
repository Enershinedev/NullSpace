package com.mirage.vpn.data

import android.content.Context
import com.mirage.vpn.parser.NetworkValidators
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

object NullSpaceStorage {

    private const val TAG = "Storage"
    internal val libraryStore = LibraryFileStore()

    private fun settingsFile(context: Context) = File(context.filesDir, "settings.json")
    private fun profilesFile(context: Context) = File(context.filesDir, "profiles.json")
    private fun subscriptionFile(context: Context) = File(context.filesDir, "subscription.json")
    private fun subscriptionsFile(context: Context) = File(context.filesDir, "subscriptions.json")
    private fun vpnStateFile(context: Context) = File(context.filesDir, "vpn_state.json")
    private fun socksAuthFile(context: Context) = File(context.filesDir, "active_socks_auth.json")

    private fun <T> withFileLock(context: Context, name: String, block: () -> T): T =
        libraryStore.withFileLock(context.filesDir, context.noBackupFilesDir, name, block)

    internal fun completeCommit(directory: File, stampDirectory: File? = null) {
        libraryStore.completeCommit(directory, stampDirectory)
    }

    internal fun readPendingEffects(context: Context): List<PendingLibraryEffect> =
        libraryStore.readPendingEffects(context.filesDir, context.noBackupFilesDir) { msg, err ->
            NullSpaceLogger.w(context, TAG, msg, mapOf("code" to LogSanitizer.classifyFailureCode(err)))
        }

    internal fun updatePendingEffects(
        context: Context,
        transform: (List<PendingLibraryEffect>) -> List<PendingLibraryEffect>,
    ): List<PendingLibraryEffect> =
        libraryStore.updatePendingEffects(
            context.filesDir,
            context.noBackupFilesDir,
            onWarning = { msg, err -> NullSpaceLogger.w(context, TAG, msg, mapOf("code" to LogSanitizer.classifyFailureCode(err))) },
            transform = transform,
        )

    fun readLibrary(context: Context) = withFileLock(context, "library") {
        Triple(readSubscriptions(context, strict = true), readProfilesUnlocked(context, strict = true),
            readSettingsUnlocked(context, strict = true))
    }

    internal fun readStartProfileId(context: Context): String? = withFileLock(context, "library") {
        val subs = readSubscriptions(context, strict = true)
        val settings = readSettingsUnlocked(context, strict = true)
        val profiles = readProfilesUnlocked(context, strict = true)
        val qualityScorer = if (settings.selectionMode == ServerSelectionMode.AUTO && settings.qualityDiagnosticsEnabled) {
            runCatching { com.mirage.vpn.vpn.ServerQualityStore(context.noBackupFilesDir).load() }.getOrNull()
        } else {
            null
        }
        val pingContext = if (settings.selectionMode == ServerSelectionMode.AUTO) {
            com.mirage.vpn.vpn.FailoverPingContext(
                networkType = com.mirage.vpn.core.currentPingNetworkType(context),
                hy2ViaXray = settings.hy2ViaXray,
            )
        } else {
            com.mirage.vpn.vpn.FailoverPingContext()
        }
        com.mirage.vpn.vpn.ServerSelectionPolicy.resolveTileStartProfileId(
            profiles = profiles,
            subscriptions = subs,
            settings = settings,
            pingContext = pingContext,
            qualityScorer = qualityScorer,
        )
    }

    internal fun readLibraryWithStamp(context: Context): AdaptiveLibrarySnapshot = withFileLock(context, "library") {
        val subs = readSubscriptions(context, strict = true)
        val profiles = readProfilesUnlocked(context, strict = true)
        val settings = readSettingsUnlocked(context, strict = true)
        val stamp = AdaptiveLibraryStamp.readOrInit(context.noBackupFilesDir)
        AdaptiveLibrarySnapshot(subs, profiles, settings, stamp)
    }

    internal fun readLibraryStamp(context: Context): String? = withFileLock(context, "library") {
        AdaptiveLibraryStamp.readOrInit(context.noBackupFilesDir)
    }

    internal fun editLibrary(
        context: Context,
        replacementSettings: AppSettings? = null,
        pendingStopSession: VpnSession? = null,
        recordLibraryUpdatedEffect: Boolean = false,
        canCommitBeforeMarker: (() -> Boolean)? = null,
        transformWithSettings: ((LibraryState, AppSettings) -> LibraryState)? = null,
        transform: (LibraryState) -> LibraryState = { it },
    ): LibraryEdit {
        val result = libraryStore.editLibrary(
            filesDir = context.filesDir,
            noBackupDir = context.noBackupFilesDir,
            replacementSettings = replacementSettings,
            pendingStopSession = pendingStopSession,
            recordLibraryUpdatedEffect = recordLibraryUpdatedEffect,
            canCommitBeforeMarker = canCommitBeforeMarker,
            readTrustedHistoryMinGeneration = if (replacementSettings != null) {
                { com.mirage.vpn.vpn.adaptive.StrategyHistoryStore(context.noBackupFilesDir).readTrustedMinGeneration() }
            } else {
                null
            },
            onWarning = { msg, err -> NullSpaceLogger.w(context, TAG, msg, mapOf("code" to LogSanitizer.classifyFailureCode(err))) },
            onDnsMigrated = { from, to ->
                NullSpaceLogger.i(
                    context,
                    TAG,
                    "Мягкая миграция DNS по умолчанию",
                    mapOf("from" to from, "to" to to),
                )
            },
            migrateLegacySubscriptions = { migrateLegacyStorageUnlocked(context) },
            transformWithSettings = transformWithSettings,
            transform = transform,
        )
        // Clear persistent strategy history outside the library lock (spec 9.1).
        var historyCleared = true
        if (replacementSettings != null) {
            val resetGen = result.committedSettings?.adaptiveResetGeneration
            if (resetGen != null) {
                historyCleared = com.mirage.vpn.vpn.adaptive.StrategyHistoryStore(context.noBackupFilesDir)
                    .clearAndAdvanceReset(resetGen)
                if (historyCleared) {
                    val opId = result.operationId
                    if (opId != null) {
                        runCatching {
                            updatePendingEffects(context) { list ->
                                list.map { effect ->
                                    if (effect.operationId == opId ||
                                        (effect.historyResetGeneration != null && effect.historyResetGeneration <= resetGen)
                                    ) {
                                        effect.copy(historyResetGeneration = null)
                                    } else {
                                        effect
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        return result.copy(historyCleared = historyCleared)
    }

    internal data class HistoryResetOutcome(
        val settings: AppSettings,
        val historyCleared: Boolean,
    )

    /**
     * Atomically commits incremented `adaptiveResetGeneration` together with the
     * `HISTORY_RESET` pending effect under the library lock, then clears the
     * persistent strategy history under its own separate cross-process lock (spec 9.1).
     * Never nests library and history locks.
     */
    internal fun resetAdaptiveHistoryChecked(context: Context): HistoryResetOutcome {
        val committed = libraryStore.commitAdaptiveHistoryReset(
            filesDir = context.filesDir,
            noBackupDir = context.noBackupFilesDir,
            readTrustedHistoryMinGeneration = {
                com.mirage.vpn.vpn.adaptive.StrategyHistoryStore(context.noBackupFilesDir)
                    .readTrustedMinGeneration()
            },
            onWarning = { msg, err ->
                NullSpaceLogger.w(context, TAG, msg, mapOf("code" to LogSanitizer.classifyFailureCode(err)))
            },
            onDnsMigrated = { from, to ->
                NullSpaceLogger.i(
                    context,
                    TAG,
                    "Мягкая миграция DNS по умолчанию",
                    mapOf("from" to from, "to" to to),
                )
            },
        )
        val updated = committed.settings
        val opId = committed.operationId
        val cleared = com.mirage.vpn.vpn.adaptive.StrategyHistoryStore(context.noBackupFilesDir)
            .clearAndAdvanceReset(updated.adaptiveResetGeneration)
        if (cleared) {
            runCatching {
                updatePendingEffects(context) { list ->
                    list.map { effect ->
                        if (effect.operationId == opId ||
                            (effect.historyResetGeneration != null &&
                                effect.historyResetGeneration <= updated.adaptiveResetGeneration)
                        ) {
                            effect.copy(historyResetGeneration = null)
                        } else {
                            effect
                        }
                    }
                }
            }
        }
        return HistoryResetOutcome(updated, cleared)
    }

    internal fun resetAdaptiveHistory(context: Context): AppSettings =
        resetAdaptiveHistoryChecked(context).settings

    private fun writeAtomic(target: File, content: String, staged: Boolean = false) {
        val dest = if (staged) File(target.parentFile, target.name + ".pending") else target
        val tmp = File(target.parentFile, target.name + ".tmp")
        java.io.FileOutputStream(tmp).use { out ->
            out.write(content.toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        replaceFile(tmp, dest)
    }

    private fun replaceFile(from: File, to: File) {
        Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    fun readSettings(context: Context): AppSettings = withFileLock(context, "settings") {
        readSettingsUnlocked(context)
    }

    private fun readSettingsUnlocked(context: Context, strict: Boolean = false): AppSettings =
        libraryStore.readSettingsUnlocked(
            filesDir = context.filesDir,
            noBackupDir = context.noBackupFilesDir,
            strict = strict,
            onWarning = { msg, err ->
                NullSpaceLogger.w(context, TAG, msg, mapOf("code" to LogSanitizer.classifyFailureCode(err)))
            },
            onDnsMigrated = { from, to ->
                NullSpaceLogger.i(
                    context,
                    TAG,
                    "Мягкая миграция DNS по умолчанию",
                    mapOf("from" to from, "to" to to),
                )
            },
        )

    fun saveSettings(context: Context, settings: AppSettings) = withFileLock(context, "settings") {
        saveSettingsUnlocked(context, settings)
    }

    fun updateSettings(context: Context, transform: (AppSettings) -> AppSettings): AppSettings =
        withFileLock(context, "settings") {
            val current = readSettingsUnlocked(context, strict = true)
            val updated = transform(current)
            if (updated != current) {
                saveSettingsUnlocked(context, updated)
            }
            updated
        }

    internal fun selectProfile(context: Context, profileId: String): AppSettings =
        updateSettings(context) { current ->
            check(readProfilesUnlocked(context, strict = true).any { it.id == profileId }) {
                "Сервер уже удалён"
            }
            current.copy(
                selectedProfileId = profileId,
                selectionMode = ServerSelectionMode.MANUAL,
                autoSelectGroupId = null,
            )
        }

    internal fun selectAutoMode(context: Context, groupId: String? = null): AppSettings =
        updateSettings(context) { current ->
            val cleanGroupId = groupId?.trim()?.ifBlank { null }
            if (cleanGroupId != null) {
                val subs = readSubscriptions(context, strict = true)
                check(subs.any { it.id == cleanGroupId }) { "Выбранная группа недоступна" }
            }
            current.copy(
                selectionMode = ServerSelectionMode.AUTO,
                autoSelectGroupId = cleanGroupId,
            )
        }

    internal fun selectManualProfileForStart(
        context: Context,
        profileId: String,
        canCommit: () -> Boolean,
        onCommittedOnDisk: (AppSettings) -> Unit = {},
    ): com.mirage.vpn.ui.ManualSelectOutcome = withFileLock(context, "settings") {
        if (!canCommit()) return@withFileLock com.mirage.vpn.ui.ManualSelectOutcome.Cancelled
        val currentSettings = readSettingsUnlocked(context, strict = true)
        val profiles = readProfilesUnlocked(context, strict = true)
        if (profiles.none { it.id == profileId }) {
            return@withFileLock com.mirage.vpn.ui.ManualSelectOutcome.ProfileMissing
        }
        if (!canCommit()) return@withFileLock com.mirage.vpn.ui.ManualSelectOutcome.Cancelled
        val updated = currentSettings.copy(
            selectedProfileId = profileId,
            selectionMode = ServerSelectionMode.MANUAL,
            autoSelectGroupId = null,
        )
        val committed = saveSettingsUnlocked(context, updated, canCommitBeforeReplace = canCommit)
        if (!committed) return@withFileLock com.mirage.vpn.ui.ManualSelectOutcome.Cancelled
        onCommittedOnDisk(updated)
        com.mirage.vpn.ui.ManualSelectOutcome.Committed(updated)
    }

    internal fun selectAutomaticProfile(
        context: Context,
        candidate: com.mirage.vpn.vpn.AutomaticCandidate,
        currentBoundary: com.mirage.vpn.vpn.NetworkMeasurementBoundary,
        canCommit: () -> Boolean,
        onCommittedOnDisk: (AppSettings) -> Unit = {},
    ): com.mirage.vpn.vpn.AutomaticSelectOutcome = selectAutomaticProfile(
        context = context,
        candidate = candidate,
        readCurrentBoundary = { currentBoundary },
        canCommit = canCommit,
        onCommittedOnDisk = onCommittedOnDisk,
    )

    internal fun selectAutomaticProfile(
        context: Context,
        candidate: com.mirage.vpn.vpn.AutomaticCandidate,
        readCurrentBoundary: () -> com.mirage.vpn.vpn.NetworkMeasurementBoundary,
        canCommit: () -> Boolean,
        onCommittedOnDisk: (AppSettings) -> Unit = {},
    ): com.mirage.vpn.vpn.AutomaticSelectOutcome = libraryStore.selectAutomaticProfile(
        filesDir = context.filesDir,
        noBackupDir = context.noBackupFilesDir,
        candidate = candidate,
        readCurrentBoundary = readCurrentBoundary,
        canCommit = canCommit,
        onCommittedOnDisk = onCommittedOnDisk,
        onWarning = { msg, err ->
            NullSpaceLogger.w(context, TAG, msg, mapOf("code" to LogSanitizer.classifyFailureCode(err)))
        },
        onDnsMigrated = { from, to ->
            NullSpaceLogger.i(
                context,
                TAG,
                "Мягкая миграция DNS по умолчанию",
                mapOf("from" to from, "to" to to),
            )
        },
    )

    private fun saveSettingsUnlocked(
        context: Context,
        settings: AppSettings,
        staged: Boolean = false,
        canCommitBeforeReplace: (() -> Boolean)? = null,
    ): Boolean {
        val json = LibraryJsonCodec.serializeSettings(settings, includeRuntimeTimestamps = true)
        val committed = libraryStore.writeAtomic(
            target = settingsFile(context),
            content = json.toString(),
            staged = staged,
            canCommitBeforeReplace = canCommitBeforeReplace,
        )
        if (committed && !staged) AdaptiveLibraryStamp.rotate(context.noBackupFilesDir)
        return committed
    }

    fun readProfiles(context: Context): List<VpnProfile> = withFileLock(context, "profiles") {
        readProfilesUnlocked(context)
    }

    internal fun readProfilesStrict(context: Context): List<VpnProfile> = withFileLock(context, "profiles") {
        readProfilesUnlocked(context, strict = true)
    }

    private fun readProfilesUnlocked(context: Context, strict: Boolean = false): List<VpnProfile> {
        val file = profilesFile(context)
        if (!file.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(file.readText(Charsets.UTF_8))
            LibraryJsonCodec.parseProfiles(arr)
        }.onFailure { err ->
            NullSpaceLogger.w(context, TAG, "Ошибка чтения profiles.json", mapOf("code" to LogSanitizer.classifyFailureCode(err)))
        }.getOrElse { if (strict) throw it else emptyList() }
    }

    fun saveProfiles(context: Context, profiles: List<VpnProfile>) = withFileLock(context, "profiles") {
        saveProfilesUnlocked(context, profiles)
    }

    private fun saveProfilesUnlocked(context: Context, profiles: List<VpnProfile>, staged: Boolean = false) {
        if (!staged) AdaptiveLibraryStamp.rotate(context.noBackupFilesDir)
        val arr = LibraryJsonCodec.serializeProfiles(profiles)
        writeAtomic(profilesFile(context), arr.toString(), staged)
    }

    fun readSubscriptions(context: Context, strict: Boolean = false): List<SubscriptionGroup> = withFileLock(context, "subscriptions") {
        val file = subscriptionsFile(context)
        if (!file.exists()) {
            return@withFileLock migrateLegacyStorageUnlocked(context)
        }
        runCatching {
            val arr = JSONArray(file.readText(Charsets.UTF_8))
            LibraryJsonCodec.parseSubscriptions(arr)
        }.onFailure { err ->
            NullSpaceLogger.w(context, TAG, "Ошибка чтения subscriptions.json", mapOf("code" to LogSanitizer.classifyFailureCode(err)))
        }.getOrElse { if (strict) throw it else emptyList() }
    }

    fun saveSubscriptions(context: Context, groups: List<SubscriptionGroup>) = withFileLock(context, "subscriptions") {
        saveSubscriptionsUnlocked(context, groups)
    }

    private fun saveSubscriptionsUnlocked(context: Context, groups: List<SubscriptionGroup>, staged: Boolean = false) {
        if (!staged) AdaptiveLibraryStamp.rotate(context.noBackupFilesDir)
        val arr = LibraryJsonCodec.serializeSubscriptions(groups)
        writeAtomic(subscriptionsFile(context), arr.toString(), staged)
    }

    private fun migrateLegacyStorageUnlocked(context: Context): List<SubscriptionGroup> {
        val legacy = readLegacySubscription(context)
        val existingProfiles = withFileLock(context, "profiles") { readProfilesUnlocked(context, strict = true) }

        val migratedGroups = if (legacy.url.isNotBlank() || legacy.title.isNotBlank()) {
            val subId = if (legacy.url.isNotBlank()) SubscriptionGroup.idForUrl(legacy.url) else "sub_legacy"
            val group = SubscriptionGroup(
                id = subId,
                name = legacy.title.ifBlank { SubscriptionGroup.deriveNameFromUrl(legacy.url) },
                url = SubscriptionGroup.normalizeUrl(legacy.url),
                isManual = false,
                uploadBytes = legacy.uploadBytes,
                downloadBytes = legacy.downloadBytes,
                totalBytes = legacy.totalBytes,
                expireEpochSec = legacy.expireEpochSec,
                updateIntervalHours = legacy.updateIntervalHours,
                lastUpdatedMs = legacy.lastUpdatedMs,
            )
            if (existingProfiles.isNotEmpty()) {
                val updatedProfiles = existingProfiles.mapIndexed { idx, p ->
                    p.copy(subscriptionId = subId, originalOrder = idx)
                }
                withFileLock(context, "profiles") { saveProfilesUnlocked(context, updatedProfiles) }
            }
            NullSpaceLogger.i(
                context,
                TAG,
                "Миграция подписки в новый формат",
                mapOf("subId" to subId, "profiles" to existingProfiles.size),
            )
            listOf(group)
        } else if (existingProfiles.isNotEmpty()) {
            val manual = SubscriptionGroup.manualGroup()
            val updatedProfiles = existingProfiles.mapIndexed { idx, p ->
                p.copy(subscriptionId = SubscriptionGroup.MANUAL_GROUP_ID, originalOrder = idx)
            }
            withFileLock(context, "profiles") { saveProfilesUnlocked(context, updatedProfiles) }
            NullSpaceLogger.i(
                context,
                TAG,
                "Миграция локальных профилей в группу отдельных ключей",
                mapOf("profiles" to existingProfiles.size),
            )
            listOf(manual)
        } else {
            emptyList()
        }

        saveSubscriptionsUnlocked(context, migratedGroups)
        return migratedGroups
    }

    private fun readLegacySubscription(context: Context): SubscriptionInfo = withFileLock(context, "subscription") {
        val file = subscriptionFile(context)
        if (!file.exists()) return@withFileLock SubscriptionInfo()
        runCatching {
            val json = JSONObject(file.readText(Charsets.UTF_8))
            SubscriptionInfo(
                url = json.optString("url", ""),
                title = json.optString("title", ""),
                uploadBytes = LibraryJsonCodec.readCounter(json, "uploadBytes"),
                downloadBytes = LibraryJsonCodec.readCounter(json, "downloadBytes"),
                totalBytes = json.optLong("totalBytes", 0L),
                expireEpochSec = json.optLong("expireEpochSec", 0L),
                updateIntervalHours = json.optInt("updateIntervalHours", 0),
                lastUpdatedMs = json.optLong("lastUpdatedMs", 0L),
            )
        }.onFailure { err ->
            NullSpaceLogger.w(context, TAG, "Ошибка чтения subscription.json", mapOf("code" to LogSanitizer.classifyFailureCode(err)))
        }.getOrDefault(SubscriptionInfo())
    }

    internal fun readVpnStateFile(file: File, strict: Boolean = false): VpnStatusSnapshot {
        if (!strict && !file.exists()) return VpnStatusSnapshot()
        val json = JSONObject(file.readText(Charsets.UTF_8))
        return LibraryJsonCodec.parseVpnState(json, strict = strict)
    }

    // Before the first VPN start there is no snapshot. Existing files must still pass strict validation.
    internal fun readSubscriptionVpnStateFile(file: File): VpnStatusSnapshot? =
        if (Files.notExists(file.toPath())) null else readVpnStateFile(file, strict = true)

    internal fun readSubscriptionVpnState(context: Context): VpnStatusSnapshot? =
        withFileLock(context, "vpn_state") { readSubscriptionVpnStateFile(vpnStateFile(context)) }

    fun readVpnState(context: Context, strict: Boolean = false): VpnStatusSnapshot = withFileLock(context, "vpn_state") {
        val file = vpnStateFile(context)
        runCatching {
            readVpnStateFile(file, strict = strict)
        }.onFailure { err ->
            NullSpaceLogger.w(context, TAG, "Ошибка чтения vpn_state.json", mapOf("code" to LogSanitizer.classifyFailureCode(err)))
        }.getOrElse { if (strict) throw it else VpnStatusSnapshot() }
    }

    fun saveVpnState(context: Context, snapshot: VpnStatusSnapshot) {
        saveVpnState(context, snapshot) { true }
    }

    internal fun saveVpnState(
        context: Context,
        snapshot: VpnStatusSnapshot,
        canWrite: () -> Boolean,
    ): Boolean = withFileLock(context, "vpn_state") {
        if (!canWrite()) return@withFileLock false
        val json = LibraryJsonCodec.serializeVpnState(snapshot)
        writeAtomic(vpnStateFile(context), json.toString())
        true
    }

    fun saveActiveSocksAuth(context: Context, creds: SocksCredentials?) = withFileLock(context, "socks_auth") {
        val file = socksAuthFile(context)
        if (creds == null) {
            if (file.exists()) file.delete()
            return@withFileLock
        }
        val json = JSONObject()
            .put("port", creds.port)
            .put("username", creds.username)
            .put("password", creds.password)
        writeAtomic(file, json.toString())
    }

    fun readActiveSocksAuth(context: Context): SocksCredentials? = withFileLock(context, "socks_auth") {
        val file = socksAuthFile(context)
        if (!file.exists()) return@withFileLock null
        runCatching {
            val json = JSONObject(file.readText(Charsets.UTF_8))
            val port = json.optInt("port", 0)
            val user = json.optString("username", "")
            val pass = json.optString("password", "")
            if (port <= 0) null else SocksCredentials(port, user, pass)
        }.onFailure { err ->
            NullSpaceLogger.w(context, TAG, "Ошибка чтения active_socks_auth.json", mapOf("code" to LogSanitizer.classifyFailureCode(err)))
        }.getOrNull()
    }
}
