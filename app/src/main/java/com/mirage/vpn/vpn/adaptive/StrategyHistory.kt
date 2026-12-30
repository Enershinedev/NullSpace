package com.mirage.vpn.vpn.adaptive

import android.content.Context
import android.util.AtomicFile
import com.mirage.vpn.data.AdaptiveHmac
import com.mirage.vpn.data.AdaptiveLibraryStamp
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.CandidateKey
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.NullSpaceStorage
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.VpnIpc
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.vpn.SelectionScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Tracks consecutive confirmed successes on the active main SOCKS path (spec 8.2, 9.1).
 *
 * Requires two successes with the same token (`sessionEpoch`, `opId`, `linkEpoch`, `candidateKey`)
 * separated by at least [MIN_CONFIRM_INTERVAL_MS] (10 s) with no intermediate failure.
 * Sandbox probe successes never feed this tracker.
 */
internal data class StablePathToken(
    val sessionEpoch: Long,
    val opId: Long,
    val linkEpoch: Long,
    val candidateKey: CandidateKey,
    val ownerEpoch: Long = 0L,
    val resetGeneration: Long = 0L,
    val policyDigest: String = "",
    val revision: Long = 0L,
    val bridgeGeneration: Long = 0L,
)

internal class StableConfirmationTracker {
    private var trackedToken: StablePathToken? = null
    private var firstSuccessElapsedMs: Long? = null
    private var promotedForOpId: Long? = null

    fun onSuccess(token: StablePathToken, nowElapsedMs: Long): Boolean {
        if (trackedToken != token || firstSuccessElapsedMs == null) {
            trackedToken = token
            firstSuccessElapsedMs = nowElapsedMs
            return false
        }
        val first = firstSuccessElapsedMs ?: return false
        return nowElapsedMs - first >= MIN_CONFIRM_INTERVAL_MS
    }

    fun onFailure() {
        firstSuccessElapsedMs = null
    }

    fun reset() {
        trackedToken = null
        firstSuccessElapsedMs = null
        promotedForOpId = null
    }

    fun isPromoted(opId: Long): Boolean = promotedForOpId == opId

    fun markPromoted(opId: Long): Boolean {
        if (promotedForOpId == opId) return false
        promotedForOpId = opId
        return true
    }

    companion object {
        const val MIN_CONFIRM_INTERVAL_MS = 10_000L
    }
}

/**
 * Safely persists the winning reserve profile id after two confirmed main-path successes
 * without overwriting a newer manual user selection (spec 8.2, card 09).
 */
internal object AdaptiveProfilePromoter {
    /**
     * Pure library-state promotion guard executed inside the library file lock.
     * Verifies authorization, current adaptive/failover policy, reset generation,
     * unchanged user selection, both source & active fingerprints, and group existence/expiry.
     */
    fun applyPromotionToLibrary(
        state: com.mirage.vpn.data.LibraryState,
        settings: AppSettings,
        expectedScope: SelectionScope = SelectionScope(),
        expectedSelectedProfileId: String?,
        expectedSourceFingerprint: String,
        activeProfileId: String,
        expectedActiveFingerprint: String,
        expectedResetGeneration: Long? = null,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L,
        isAuthorized: () -> Boolean = { true },
    ): com.mirage.vpn.data.LibraryState {
        if (expectedSelectedProfileId == null || expectedSelectedProfileId == activeProfileId) {
            return state
        }
        if (!isAuthorized()) {
            return state
        }
        if (!settings.adaptiveRecovery || !settings.autoFailoverEnabled) {
            return state
        }
        if (expectedResetGeneration != null && settings.adaptiveResetGeneration != expectedResetGeneration) {
            return state
        }
        if (state.selectedProfileId != expectedSelectedProfileId) {
            return state
        }
        val sourceProfile = state.profiles.firstOrNull { it.id == expectedSelectedProfileId }
            ?: return state
        if (AdaptiveHmac.profileFingerprint(sourceProfile) != expectedSourceFingerprint) {
            return state
        }
        val activeProfile = state.profiles.firstOrNull { it.id == activeProfileId }
            ?: return state
        if (!expectedScope.allowsPromotion(settings, activeProfile.subscriptionId)) return state
        if (AdaptiveHmac.profileFingerprint(activeProfile) != expectedActiveFingerprint) {
            return state
        }
        val isManualGroup = activeProfile.subscriptionId.isEmpty() ||
            activeProfile.subscriptionId == com.mirage.vpn.data.SubscriptionGroup.MANUAL_GROUP_ID
        val group = state.subscriptions.firstOrNull { it.id == activeProfile.subscriptionId }
        if (group == null && !isManualGroup) {
            return state
        }
        if (group != null && group.expireEpochSec > 0L && nowEpochSec >= group.expireEpochSec) {
            return state
        }
        return state.copy(selectedProfileId = activeProfileId)
    }

    fun promoteIfUnchangedInStore(
        store: com.mirage.vpn.data.LibraryFileStore,
        filesDir: File,
        noBackupDir: File?,
        expectedScope: SelectionScope = SelectionScope(),
        expectedSelectedProfileId: String?,
        expectedSourceFingerprint: String,
        activeProfileId: String,
        expectedActiveFingerprint: String,
        expectedResetGeneration: Long? = null,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L,
        isAuthorized: () -> Boolean = { true },
    ): Boolean {
        if (expectedSelectedProfileId == null || expectedSelectedProfileId == activeProfileId) {
            return false
        }
        if (!isAuthorized()) {
            return false
        }
        val edit = runCatching {
            store.editLibrary(
                filesDir = filesDir,
                noBackupDir = noBackupDir,
                canCommitBeforeMarker = isAuthorized,
                transformWithSettings = { state, settings ->
                    applyPromotionToLibrary(
                        state = state,
                        settings = settings,
                        expectedScope = expectedScope,
                        expectedSelectedProfileId = expectedSelectedProfileId,
                        expectedSourceFingerprint = expectedSourceFingerprint,
                        activeProfileId = activeProfileId,
                        expectedActiveFingerprint = expectedActiveFingerprint,
                        expectedResetGeneration = expectedResetGeneration,
                        nowEpochSec = nowEpochSec,
                        isAuthorized = isAuthorized,
                    )
                },
            )
        }.getOrNull() ?: return false
        return edit.changed
    }

    fun promoteIfUnchanged(
        context: Context,
        expectedScope: SelectionScope = SelectionScope(),
        expectedSelectedProfileId: String?,
        expectedSourceFingerprint: String,
        activeProfileId: String,
        expectedActiveFingerprint: String,
        expectedResetGeneration: Long? = null,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L,
        isAuthorized: () -> Boolean = { true },
    ): Boolean {
        if (expectedSelectedProfileId == null || expectedSelectedProfileId == activeProfileId) {
            return false
        }
        if (!isAuthorized()) {
            return false
        }
        val edit = runCatching {
            NullSpaceStorage.editLibrary(
                context = context,
                canCommitBeforeMarker = isAuthorized,
                transformWithSettings = { state, settings ->
                    applyPromotionToLibrary(
                        state = state,
                        settings = settings,
                        expectedScope = expectedScope,
                        expectedSelectedProfileId = expectedSelectedProfileId,
                        expectedSourceFingerprint = expectedSourceFingerprint,
                        activeProfileId = activeProfileId,
                        expectedActiveFingerprint = expectedActiveFingerprint,
                        expectedResetGeneration = expectedResetGeneration,
                        nowEpochSec = nowEpochSec,
                        isAuthorized = isAuthorized,
                    )
                },
            )
        }.getOrNull() ?: return false

        if (edit.changed) {
            VpnIpc.notifyLibraryUpdated(context)
            return true
        }
        return false
    }
}

internal data class StrategyHistoryEntry(
    val networkKey: String,
    val profileKey: String,
    val policyKey: String,
    val engine: EngineKind,
    val strategy: StrategyId,
    val lastOkMs: Long,
    val confirmations: Int,
    val recentFailures: Int,
    val latencyBucket: Int,
) {
    override fun toString(): String =
        "StrategyHistoryEntry(engine=$engine, strategy=$strategy, conf=$confirmations, " +
            "fail=$recentFailures, bucket=$latencyBucket)"
}

/**
 * Pure in-memory model of local strategy history (spec 9.1).
 *
 * - Max 128 entries, max 64 KiB serialized UTF-8.
 * - TTL 7 days; priority window 24 hours (6 hours for general network hint).
 * - Future entries (`lastOkMs > nowWallMs`) and malformed entries are discarded.
 * - 1 confirmed double failure clears priority (`recentFailures = 1`); 2 removes the entry.
 */
internal class StrategyHistory(
    initialResetGeneration: Long = 0L,
) {
    var resetGeneration: Long = initialResetGeneration.coerceAtLeast(0L)
        private set

    private val entries = mutableListOf<StrategyHistoryEntry>()

    fun snapshot(): List<StrategyHistoryEntry> = entries.toList()

    fun clear(newResetGeneration: Long) {
        entries.clear()
        resetGeneration = maxOf(resetGeneration, newResetGeneration.coerceAtLeast(0L))
    }

    fun prune(nowWallMs: Long) {
        entries.removeAll { !isValidTime(it.lastOkMs, nowWallMs) }
    }

    /**
     * Records a confirmed main-path success (2+ successes >= 10 s apart, no intermediate failure).
     */
    fun recordConfirmedSuccess(
        networkKey: String,
        profileKey: String,
        policyKey: String,
        engine: EngineKind,
        strategy: StrategyId,
        latencyMs: Long?,
        nowWallMs: Long,
        resetGen: Long,
    ): Boolean {
        if (resetGen < resetGeneration) return false
        if (!HEX_64.matches(networkKey) || !HEX_64.matches(profileKey) || !HEX_64.matches(policyKey)) {
            return false
        }
        if (nowWallMs <= 0L) return false
        if (resetGen > resetGeneration) {
            entries.clear()
            resetGeneration = resetGen
        }
        prune(nowWallMs)
        val bucket = latencyBucketFor(latencyMs)
        val existingIdx = entries.indexOfFirst {
            it.networkKey == networkKey &&
                it.profileKey == profileKey &&
                it.policyKey == policyKey &&
                it.engine == engine &&
                it.strategy == strategy
        }
        val updated = if (existingIdx >= 0) {
            val prev = entries.removeAt(existingIdx)
            prev.copy(
                lastOkMs = nowWallMs,
                confirmations = (prev.confirmations + 1).coerceAtLeast(2),
                recentFailures = 0,
                latencyBucket = bucket,
            )
        } else {
            StrategyHistoryEntry(
                networkKey = networkKey,
                profileKey = profileKey,
                policyKey = policyKey,
                engine = engine,
                strategy = strategy,
                lastOkMs = nowWallMs,
                confirmations = 2,
                recentFailures = 0,
                latencyBucket = bucket,
            )
        }
        entries.add(updated)
        trimToBounds(nowWallMs)
        return true
    }

    /**
     * Records a confirmed double transport failure on the active path.
     * 1st failure sets `recentFailures = 1` (removes priority); 2nd failure removes the entry.
     */
    fun recordConfirmedDoubleFailure(
        networkKey: String,
        profileKey: String,
        policyKey: String,
        engine: EngineKind,
        strategy: StrategyId,
        nowWallMs: Long,
    ): Boolean {
        prune(nowWallMs)
        val idx = entries.indexOfFirst {
            it.networkKey == networkKey &&
                it.profileKey == profileKey &&
                it.policyKey == policyKey &&
                it.engine == engine &&
                it.strategy == strategy
        }
        if (idx < 0) return false
        val prev = entries[idx]
        if (prev.recentFailures >= 1) {
            entries.removeAt(idx)
        } else {
            entries[idx] = prev.copy(recentFailures = 1)
        }
        return true
    }

    /**
     * Returns priority ranks (0 = highest priority) for eligible entries matching
     * `networkKey` and `policyKey` within the priority window (24h specific, 6h general).
     */
    fun priorityEntries(
        networkKey: String,
        policyKey: String,
        isGeneralNetworkHint: Boolean,
        nowWallMs: Long,
    ): List<StrategyHistoryEntry> {
        val windowMs = if (isGeneralNetworkHint) GENERAL_PRIORITY_WINDOW_MS else SPECIFIC_PRIORITY_WINDOW_MS
        return entries
            .asSequence()
            .filter { entry ->
                entry.networkKey == networkKey &&
                    entry.policyKey == policyKey &&
                    entry.confirmations >= 2 &&
                    entry.recentFailures == 0 &&
                    isValidTime(entry.lastOkMs, nowWallMs) &&
                    nowWallMs - entry.lastOkMs <= windowMs
            }
            .sortedWith(
                compareByDescending<StrategyHistoryEntry> { it.lastOkMs }
                    .thenBy { it.latencyBucket },
            )
            .toList()
    }

    fun encode(nowWallMs: Long): String {
        prune(nowWallMs)
        trimToBounds(nowWallMs)
        var encoded = buildJsonString()
        while (encoded.toByteArray(StandardCharsets.UTF_8).size > MAX_FILE_BYTES && entries.isNotEmpty()) {
            removeOldest()
            encoded = buildJsonString()
        }
        return encoded
    }

    private fun trimToBounds(nowWallMs: Long) {
        prune(nowWallMs)
        while (entries.size > MAX_ENTRIES) {
            removeOldest()
        }
    }

    private fun removeOldest() {
        val oldestIdx = entries.indices.minByOrNull { entries[it].lastOkMs } ?: return
        entries.removeAt(oldestIdx)
    }

    private fun buildJsonString(): String {
        val arr = JSONArray()
        for (e in entries) {
            arr.put(
                JSONObject()
                    .put("networkKey", e.networkKey)
                    .put("profileKey", e.profileKey)
                    .put("policyKey", e.policyKey)
                    .put("engine", e.engine.name)
                    .put("strategy", e.strategy.name)
                    .put("lastOkMs", e.lastOkMs)
                    .put("confirmations", e.confirmations)
                    .put("recentFailures", e.recentFailures)
                    .put("latencyBucket", e.latencyBucket),
            )
        }
        return JSONObject()
            .put("v", FORMAT_VERSION)
            .put("reset", resetGeneration)
            .put("entries", arr)
            .toString()
    }

    companion object {
        const val FORMAT_VERSION = 1
        const val MAX_ENTRIES = 128
        const val MAX_FILE_BYTES = 64 * 1024
        const val TTL_MS = 7L * 24 * 60 * 60 * 1000
        const val SPECIFIC_PRIORITY_WINDOW_MS = 24L * 60 * 60 * 1000
        const val GENERAL_PRIORITY_WINDOW_MS = 6L * 60 * 60 * 1000
        const val WRITE_THROTTLE_MS = 5L * 60 * 1000

        const val PURPOSE_NETWORK = "adaptive.history.network.v1"
        const val PURPOSE_PROFILE = "adaptive.history.profile.v1"
        const val PURPOSE_POLICY = "adaptive.history.policy.v1"
        const val STRATEGY_SCHEMA_VERSION = "v1"
        const val CORE_XRAY_VERSION = "26.11.9"
        const val CORE_HY2_VERSION = "2.14.1"

        private val HEX_64 = Regex("[0-9a-f]{64}")

        fun isValidTime(lastOkMs: Long, nowWallMs: Long): Boolean =
            lastOkMs > 0L && lastOkMs <= nowWallMs && (nowWallMs - lastOkMs) <= TTL_MS

        fun latencyBucketFor(latencyMs: Long?): Int = when {
            latencyMs == null || latencyMs < 0L -> 3
            latencyMs <= 250L -> 0
            latencyMs <= 750L -> 1
            latencyMs <= 1500L -> 2
            else -> 3
        }

        fun profileKey(keyProvider: HistoryKeyProvider, profile: VpnProfile, createIfMissing: Boolean): String? =
            keyProvider.macHex(
                purpose = PURPOSE_PROFILE,
                fields = listOf(
                    profile.id,
                    profile.subscriptionId,
                    profile.protocol.name,
                    profile.address,
                    profile.port.toString(),
                    profile.configJson,
                ),
                createIfMissing = createIfMissing,
            )

        fun policyKey(
            keyProvider: HistoryKeyProvider,
            settings: AppSettings,
            createIfMissing: Boolean,
            xrayVersion: String = CORE_XRAY_VERSION,
            hy2Version: String = CORE_HY2_VERSION,
        ): String? {
            val split = settings.effectiveSplitTunnelConfig()
            return keyProvider.macHex(
                purpose = PURPOSE_POLICY,
                fields = listOf(
                    STRATEGY_SCHEMA_VERSION,
                    xrayVersion,
                    hy2Version,
                    settings.hy2ViaXray.toString(),
                    settings.canonicalDnsList().joinToString(","),
                    settings.ipv6Enabled.toString(),
                    settings.effectiveMtu().toString(),
                    settings.bypassLan.toString(),
                    split.mode.name,
                    split.apps.joinToString(","),
                ),
                createIfMissing = createIfMissing,
            )
        }

        fun networkKey(keyProvider: HistoryKeyProvider, hint: NetworkHint, createIfMissing: Boolean): String? =
            keyProvider.macHex(
                purpose = PURPOSE_NETWORK,
                fields = hint.toKeyFields(),
                createIfMissing = createIfMissing,
            )

        fun decode(
            rawJson: String,
            nowWallMs: Long,
            minResetGeneration: Long = 0L,
        ): StrategyHistory {
            if (rawJson.toByteArray(StandardCharsets.UTF_8).size > MAX_FILE_BYTES) {
                return StrategyHistory(minResetGeneration)
            }
            val root = runCatching { JSONObject(rawJson) }.getOrNull()
                ?: return StrategyHistory(minResetGeneration)
            if (root.optInt("v", -1) != FORMAT_VERSION) {
                return StrategyHistory(minResetGeneration)
            }
            val resetRaw: Any? = root.opt("reset")
            val reset = when (resetRaw) {
                is Number -> resetRaw.toLong()
                else -> return StrategyHistory(minResetGeneration)
            }
            if (reset < 0L || reset < minResetGeneration) {
                return StrategyHistory(maxOf(minResetGeneration, 0L))
            }
            val arr = root.optJSONArray("entries") ?: return StrategyHistory(reset)
            val result = StrategyHistory(reset)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val networkKey = obj.optString("networkKey", "").takeIf(HEX_64::matches) ?: continue
                val profileKey = obj.optString("profileKey", "").takeIf(HEX_64::matches) ?: continue
                val policyKey = obj.optString("policyKey", "").takeIf(HEX_64::matches) ?: continue
                val engine = EngineKind.entries.firstOrNull { it.name == obj.optString("engine", "") } ?: continue
                val strategy = StrategyId.parseOrNull(obj.optString("strategy", "")) ?: continue
                val lastOkMs = obj.optLong("lastOkMs", -1L)
                if (!isValidTime(lastOkMs, nowWallMs)) continue
                val confirmations = obj.optInt("confirmations", 0)
                if (confirmations < 2) continue
                val recentFailures = obj.optInt("recentFailures", -1)
                if (recentFailures !in 0..1) continue
                val latencyBucket = obj.optInt("latencyBucket", -1)
                if (latencyBucket !in 0..3) continue
                result.entries.add(
                    StrategyHistoryEntry(
                        networkKey = networkKey,
                        profileKey = profileKey,
                        policyKey = policyKey,
                        engine = engine,
                        strategy = strategy,
                        lastOkMs = lastOkMs,
                        confirmations = confirmations,
                        recentFailures = recentFailures,
                        latencyBucket = latencyBucket,
                    ),
                )
            }
            result.trimToBounds(nowWallMs)
            return result
        }
    }
}

/**
 * Abstraction for atomic file read/write so Android uses [AtomicFile] and JVM tests can run without mocks.
 */
internal interface HistoryFileIO {
    fun readText(file: File): String?
    fun writeText(file: File, content: String)
    fun delete(file: File): Boolean
}

internal object AndroidHistoryFileIO : HistoryFileIO {
    override fun readText(file: File): String? {
        if (!file.exists()) return null
        val atomic = AtomicFile(file)
        return runCatching { atomic.readFully().toString(StandardCharsets.UTF_8) }.getOrNull()
    }

    override fun writeText(file: File, content: String) {
        file.parentFile?.mkdirs()
        val atomic = AtomicFile(file)
        val stream = atomic.startWrite()
        try {
            stream.write(content.toByteArray(StandardCharsets.UTF_8))
            atomic.finishWrite(stream)
        } catch (t: Throwable) {
            atomic.failWrite(stream)
            throw t
        }
    }

    override fun delete(file: File): Boolean {
        runCatching { AtomicFile(file).delete() }
        if (file.exists()) {
            runCatching { file.delete() }
        }
        return !file.exists()
    }
}

internal object JvmHistoryFileIO : HistoryFileIO {
    override fun readText(file: File): String? =
        if (!file.exists()) null else runCatching { file.readText(StandardCharsets.UTF_8) }.getOrNull()

    override fun writeText(file: File, content: String) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(content, StandardCharsets.UTF_8)
        Files.move(
            tmp.toPath(),
            file.toPath(),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING,
        )
    }

    override fun delete(file: File): Boolean {
        runCatching { File(file.parentFile, "${file.name}.bak").delete() }
        runCatching { File(file.parentFile, "${file.name}.tmp").delete() }
        if (file.exists()) {
            runCatching { file.delete() }
        }
        return !file.exists()
    }
}

/**
 * Cross-process locked persistent store for `noBackupFilesDir/adaptive-history-v1.json` (spec 9.1).
 *
 * Uses a dedicated file lock (`.adaptive-history.lock`) never nested with library locks.
 * Tracks `minResetGeneration` in a separate metadata file so a stale pending write cannot
 * resurrect cleared history after a reset from UI or backup restore.
 */
internal class StrategyHistoryStore(
    private val noBackupDir: File,
    private val keyProvider: HistoryKeyProvider = AndroidKeystoreHistoryKeyProvider(),
    private val fileIo: HistoryFileIO = AndroidHistoryFileIO,
    private val nowWallMs: () -> Long = System::currentTimeMillis,
    private val nowElapsedMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val historyFile = File(noBackupDir, AdaptiveLibraryStamp.HISTORY_FILE_NAME)
    private val minResetFile = File(noBackupDir, MIN_RESET_FILE_NAME)
    private val lockFile = File(noBackupDir, LOCK_FILE_NAME)

    private data class ThrottleKey(
        val networkKey: String,
        val profileKey: String,
        val policyKey: String,
        val engine: EngineKind,
        val strategy: StrategyId,
        val latencyBucket: Int,
    )

    private var lastWriteKey: ThrottleKey? = null
    private var lastWriteElapsedMs: Long = Long.MIN_VALUE

    private fun <T> withHistoryLock(block: () -> T): T {
        if (!noBackupDir.exists()) noBackupDir.mkdirs()
        val mutex = historyLockFor(lockFile)
        val reentrant = mutex.isHeldByCurrentThread
        mutex.lock()
        try {
            if (reentrant) return block()
            return RandomAccessFile(lockFile, "rw").use { raf ->
                raf.channel.lock().use {
                    block()
                }
            }
        } finally {
            mutex.unlock()
        }
    }

    private fun readMinResetStrictUnlocked(): Long? {
        if (!minResetFile.exists()) return 0L
        val raw = fileIo.readText(minResetFile)?.trim() ?: return null
        return raw.toLongOrNull()?.takeIf { it >= 0L }
    }

    private fun readHistoryFileGenerationUnlocked(): Long? {
        if (!historyFile.exists()) return null
        val raw = fileIo.readText(historyFile) ?: return null
        return runCatching {
            JSONObject(raw).optLong("reset", -1L).takeIf { it >= 0L }
        }.getOrNull()
    }

    /**
     * Читает доверенное минимальное поколение истории под собственной блокировкой истории
     * (вне блокировки библиотеки). Возвращает ошибку, если файлы истории существуют, но
     * недоступны для чтения или содержат некорректный формат `minResetFile` / `historyFile`.
     */
    fun readTrustedMinGeneration(): Result<Long> = runCatching {
        withHistoryLock {
            var floor = 0L
            if (minResetFile.exists()) {
                val raw = fileIo.readText(minResetFile)?.trim()
                    ?: throw java.io.IOException("Не удалось прочитать файл минимального поколения истории")
                val parsed = raw.toLongOrNull()?.takeIf { it >= 0L }
                    ?: throw java.io.IOException("Повреждён файл минимального поколения истории")
                floor = maxOf(floor, parsed)
            }
            if (historyFile.exists()) {
                val raw = fileIo.readText(historyFile)
                    ?: throw java.io.IOException("Не удалось прочитать файл истории стратегий")
                val gen = runCatching { JSONObject(raw).optLong("reset", -1L).takeIf { it >= 0L } }.getOrNull()
                    ?: throw java.io.IOException("Повреждён файл истории стратегий")
                floor = maxOf(floor, gen)
            }
            floor
        }
    }

    private fun writeMinResetUnlocked(gen: Long) {
        fileIo.writeText(minResetFile, gen.coerceAtLeast(0L).toString())
    }

    private fun loadUnlocked(nowMs: Long, minReset: Long): StrategyHistory {
        val raw = fileIo.readText(historyFile) ?: return StrategyHistory(minReset)
        return StrategyHistory.decode(raw, nowMs, minReset)
    }

    /**
     * Clears the history file and advances `minResetGeneration` under the history lock.
     * Safe to invoke from UI when `:vpn` is stopped or during backup restore.
     * Preserves confirmed history whose generation is already >= max(currentMin, requested).
     */
    fun clearAndAdvanceReset(newResetGeneration: Long): Boolean = runCatching {
        withHistoryLock {
            val requested = newResetGeneration.coerceAtLeast(0L)
            val currentMin = readMinResetStrictUnlocked()
            if (currentMin == null) {
                if (historyFile.exists()) {
                    fileIo.delete(historyFile)
                }
                lastWriteKey = null
                lastWriteElapsedMs = Long.MIN_VALUE
                return@withHistoryLock false
            }
            val targetMin = maxOf(currentMin, requested)
            writeMinResetUnlocked(targetMin)
            if (historyFile.exists()) {
                val existingGen = readHistoryFileGenerationUnlocked()
                val preserveNewerHistory = existingGen != null && existingGen >= targetMin
                if (!preserveNewerHistory) {
                    val deleted = fileIo.delete(historyFile)
                    if (!deleted || historyFile.exists()) {
                        return@withHistoryLock false
                    }
                }
            }
            lastWriteKey = null
            lastWriteElapsedMs = Long.MIN_VALUE
            true
        }
    }.getOrDefault(false)

    /**
     * Reads priority ranks for candidate planning.
     * Never creates a Keystore key when `settings.adaptiveRemember == false` or key is absent.
     */
    fun computeHistoryRanks(
        profiles: List<VpnProfile>,
        settings: AppSettings,
        hint: NetworkHint?,
        currentResetGeneration: Long,
    ): Map<CandidateKey, Int> {
        if (!settings.adaptiveRemember || hint == null) return emptyMap()
        val networkKey = StrategyHistory.networkKey(keyProvider, hint, createIfMissing = false) ?: return emptyMap()
        val policyKey = StrategyHistory.policyKey(keyProvider, settings, createIfMissing = false) ?: return emptyMap()
        val nowMs = nowWallMs()
        val priority = runCatching {
            withHistoryLock {
                val storedMin = readMinResetStrictUnlocked() ?: return@withHistoryLock emptyList()
                val minReset = maxOf(storedMin, currentResetGeneration.coerceAtLeast(0L))
                val history = loadUnlocked(nowMs, minReset)
                if (history.resetGeneration < minReset) {
                    emptyList()
                } else {
                    history.priorityEntries(
                        networkKey = networkKey,
                        policyKey = policyKey,
                        isGeneralNetworkHint = hint.isGeneralHint,
                        nowWallMs = nowMs,
                    )
                }
            }
        }.getOrDefault(emptyList())
        if (priority.isEmpty()) return emptyMap()

        val rankByKey = HashMap<Triple<String, StrategyId, EngineKind>, Int>(priority.size)
        priority.forEachIndexed { idx, entry ->
            rankByKey.putIfAbsent(Triple(entry.profileKey, entry.strategy, entry.engine), idx)
        }

        val result = HashMap<CandidateKey, Int>()
        for (profile in profiles) {
            val pKey = StrategyHistory.profileKey(keyProvider, profile, createIfMissing = false) ?: continue
            val fp = AdaptiveHmac.profileFingerprint(profile)
            for ((triple, rank) in rankByKey) {
                if (triple.first == pKey) {
                    result[CandidateKey(fp, triple.second, triple.third)] = rank
                }
            }
        }
        return result
    }

    /**
     * Records a confirmed main-path success. Re-checks `currentResetGeneration` and `minResetGeneration`
     * under the history lock so a pending write cannot resurrect data after a reset.
     */
    fun recordConfirmedSuccess(
        profile: VpnProfile,
        settings: AppSettings,
        hint: NetworkHint,
        engine: EngineKind,
        strategy: StrategyId,
        latencyMs: Long?,
        expectedResetGeneration: Long,
        readLatestResetGeneration: () -> Long?,
        readRememberEnabled: () -> Boolean,
        isAuthorized: () -> Boolean = { true },
    ): Boolean {
        if (!settings.adaptiveRemember || !readRememberEnabled() || !isAuthorized()) return false
        val latestGen = readLatestResetGeneration() ?: return false
        if (latestGen != expectedResetGeneration) return false

        val networkKey = StrategyHistory.networkKey(keyProvider, hint, createIfMissing = true) ?: return false
        val profileKey = StrategyHistory.profileKey(keyProvider, profile, createIfMissing = true) ?: return false
        val policyKey = StrategyHistory.policyKey(keyProvider, settings, createIfMissing = true) ?: return false
        val bucket = StrategyHistory.latencyBucketFor(latencyMs)
        val throttleKey = ThrottleKey(networkKey, profileKey, policyKey, engine, strategy, bucket)

        return runCatching {
            withHistoryLock {
                if (!isAuthorized()) return@withHistoryLock false
                val currentMin = readMinResetStrictUnlocked() ?: return@withHistoryLock false
                if (expectedResetGeneration < currentMin) return@withHistoryLock false
                val existingFileGen = readHistoryFileGenerationUnlocked()
                if (existingFileGen != null && existingFileGen > expectedResetGeneration) {
                    return@withHistoryLock false
                }
                val minReset = maxOf(currentMin, expectedResetGeneration.coerceAtLeast(0L))
                val nowMono = nowElapsedMs()
                if (lastWriteKey == throttleKey &&
                    lastWriteElapsedMs != Long.MIN_VALUE &&
                    nowMono - lastWriteElapsedMs < StrategyHistory.WRITE_THROTTLE_MS
                ) {
                    return@withHistoryLock false
                }
                val nowMs = nowWallMs()
                val history = loadUnlocked(nowMs, minReset)
                val changed = history.recordConfirmedSuccess(
                    networkKey = networkKey,
                    profileKey = profileKey,
                    policyKey = policyKey,
                    engine = engine,
                    strategy = strategy,
                    latencyMs = latencyMs,
                    nowWallMs = nowMs,
                    resetGen = expectedResetGeneration,
                )
                if (!changed) return@withHistoryLock false
                // Re-verify lock-free live authorization (including remember/recovery/owner/round)
                // after minReset/load and right before disk write without acquiring library lock.
                if (!isAuthorized()) return@withHistoryLock false
                fileIo.writeText(historyFile, history.encode(nowMs))
                if (expectedResetGeneration > currentMin) {
                    runCatching { writeMinResetUnlocked(expectedResetGeneration) }
                }
                lastWriteKey = throttleKey
                lastWriteElapsedMs = nowMono
                true
            }
        }.getOrDefault(false)
    }

    /**
     * Records a confirmed double failure. Not throttled (reset and removal have priority).
     * Re-checks remember flag, reset generation, and live session/owner authorization without
     * nesting library locks inside the history lock (K07).
     */
    fun recordConfirmedDoubleFailure(
        profile: VpnProfile,
        settings: AppSettings,
        hint: NetworkHint,
        engine: EngineKind,
        strategy: StrategyId,
        expectedResetGeneration: Long,
        readLatestResetGeneration: () -> Long?,
        readRememberEnabled: () -> Boolean = { true },
        isAuthorized: () -> Boolean = { true },
    ): Boolean {
        if (!settings.adaptiveRemember || !readRememberEnabled() || !isAuthorized()) return false
        val latestGen = readLatestResetGeneration() ?: return false
        if (latestGen != expectedResetGeneration) return false
        val networkKey = StrategyHistory.networkKey(keyProvider, hint, createIfMissing = false) ?: return false
        val profileKey = StrategyHistory.profileKey(keyProvider, profile, createIfMissing = false) ?: return false
        val policyKey = StrategyHistory.policyKey(keyProvider, settings, createIfMissing = false) ?: return false
        return runCatching {
            withHistoryLock {
                if (!isAuthorized()) return@withHistoryLock false
                val currentMin = readMinResetStrictUnlocked() ?: return@withHistoryLock false
                if (expectedResetGeneration < currentMin) return@withHistoryLock false
                val existingFileGen = readHistoryFileGenerationUnlocked()
                if (existingFileGen != null && existingFileGen > expectedResetGeneration) {
                    return@withHistoryLock false
                }
                val minReset = maxOf(currentMin, expectedResetGeneration.coerceAtLeast(0L))
                val nowMs = nowWallMs()
                val history = loadUnlocked(nowMs, minReset)
                val changed = history.recordConfirmedDoubleFailure(
                    networkKey = networkKey,
                    profileKey = profileKey,
                    policyKey = policyKey,
                    engine = engine,
                    strategy = strategy,
                    nowWallMs = nowMs,
                )
                if (!changed) return@withHistoryLock false
                // Re-verify lock-free live authorization after minReset/load and before disk write.
                if (!isAuthorized()) return@withHistoryLock false
                fileIo.writeText(historyFile, history.encode(nowMs))
                lastWriteKey = null
                lastWriteElapsedMs = Long.MIN_VALUE
                true
            }
        }.getOrDefault(false)
    }

    internal fun readRawEntriesForTest(): List<StrategyHistoryEntry> = runCatching {
        withHistoryLock {
            val minReset = readMinResetStrictUnlocked() ?: return@withHistoryLock emptyList()
            loadUnlocked(nowWallMs(), minReset).snapshot()
        }
    }.getOrDefault(emptyList())

    companion object {
        const val MIN_RESET_FILE_NAME = "adaptive-history-v1.minreset"
        const val LOCK_FILE_NAME = ".adaptive-history.lock"

        private val inProcessLocks = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.locks.ReentrantLock>()

        private fun historyLockFor(file: File): java.util.concurrent.locks.ReentrantLock =
            inProcessLocks.computeIfAbsent(file.canonicalPath) { java.util.concurrent.locks.ReentrantLock() }
    }
}

/**
 * Single sequential writer queue in `:vpn` so all history disk I/O runs off `stateMutex` and `networkLock` (spec 9.1).
 */
internal class StrategyHistoryWriter(
    private val store: StrategyHistoryStore,
    scope: CoroutineScope,
    private val readLatestResetGeneration: () -> Long?,
    private val readRememberEnabled: () -> Boolean,
) {
    private sealed class Op {
        data class Success(
            val profile: VpnProfile,
            val settings: AppSettings,
            val hint: NetworkHint,
            val engine: EngineKind,
            val strategy: StrategyId,
            val latencyMs: Long?,
            val expectedResetGeneration: Long,
            val isAuthorized: () -> Boolean = { true },
        ) : Op()

        data class DoubleFailure(
            val profile: VpnProfile,
            val settings: AppSettings,
            val hint: NetworkHint,
            val engine: EngineKind,
            val strategy: StrategyId,
            val expectedResetGeneration: Long,
            val isAuthorized: () -> Boolean = { true },
        ) : Op()

        data class Clear(val newResetGeneration: Long) : Op()
    }

    private val queue = Channel<Op>(capacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    init {
        scope.launch {
            for (op in queue) {
                when (op) {
                    is Op.Success -> store.recordConfirmedSuccess(
                        profile = op.profile,
                        settings = op.settings,
                        hint = op.hint,
                        engine = op.engine,
                        strategy = op.strategy,
                        latencyMs = op.latencyMs,
                        expectedResetGeneration = op.expectedResetGeneration,
                        readLatestResetGeneration = readLatestResetGeneration,
                        readRememberEnabled = readRememberEnabled,
                        isAuthorized = op.isAuthorized,
                    )
                    is Op.DoubleFailure -> store.recordConfirmedDoubleFailure(
                        profile = op.profile,
                        settings = op.settings,
                        hint = op.hint,
                        engine = op.engine,
                        strategy = op.strategy,
                        expectedResetGeneration = op.expectedResetGeneration,
                        readLatestResetGeneration = readLatestResetGeneration,
                        readRememberEnabled = readRememberEnabled,
                        isAuthorized = op.isAuthorized,
                    )
                    is Op.Clear -> store.clearAndAdvanceReset(op.newResetGeneration)
                }
            }
        }
    }

    fun recordConfirmedSuccess(
        profile: VpnProfile,
        settings: AppSettings,
        hint: NetworkHint,
        engine: EngineKind,
        strategy: StrategyId,
        latencyMs: Long?,
        expectedResetGeneration: Long,
        isAuthorized: () -> Boolean = { true },
    ) {
        queue.trySend(Op.Success(profile, settings, hint, engine, strategy, latencyMs, expectedResetGeneration, isAuthorized))
    }

    fun recordConfirmedDoubleFailure(
        profile: VpnProfile,
        settings: AppSettings,
        hint: NetworkHint,
        engine: EngineKind,
        strategy: StrategyId,
        expectedResetGeneration: Long,
        isAuthorized: () -> Boolean = { true },
    ) {
        queue.trySend(Op.DoubleFailure(profile, settings, hint, engine, strategy, expectedResetGeneration, isAuthorized))
    }

    fun clear(newResetGeneration: Long) {
        queue.trySend(Op.Clear(newResetGeneration))
    }
}

/**
 * Production guard for dispatching a confirmed double failure to [StrategyHistoryWriter] (K07).
 * Binds the failure strictly to the session policy's reset generation (never substituting a newer
 * settings generation) and enforces live authorization on both enqueue and final write.
 */
internal object AdaptiveHistoryDispatch {
    fun dispatchConfirmedSuccess(
        activeProfile: VpnProfile?,
        activeKey: CandidateKey?,
        liveSettings: AppSettings,
        linkSnapshot: AdaptiveLinkSnapshot,
        carrierSource: CarrierHintSource,
        latencyMs: Long?,
        expectedResetGeneration: Long,
        isAuthorized: () -> Boolean,
        writer: StrategyHistoryWriter,
    ): Boolean {
        if (activeProfile == null || activeKey == null) return false
        if (activeKey.fingerprint != AdaptiveHmac.profileFingerprint(activeProfile)) return false
        val hint = NetworkHint.fromLinkSnapshot(
            snapshot = linkSnapshot,
            allowCarrierHint = liveSettings.adaptiveCarrierHint,
            carrierSource = carrierSource,
        ) ?: return false
        writer.recordConfirmedSuccess(
            profile = activeProfile,
            settings = liveSettings,
            hint = hint,
            engine = activeKey.engineKind,
            strategy = activeKey.strategyId,
            latencyMs = latencyMs,
            expectedResetGeneration = expectedResetGeneration,
            isAuthorized = isAuthorized,
        )
        return true
    }

    fun dispatchConfirmedDoubleFailure(
        adaptiveSession: AdaptiveSession,
        sessionEpoch: Long,
        ownerEpoch: Long,
        activeProfile: VpnProfile?,
        activeKey: CandidateKey?,
        linkSnapshot: AdaptiveLinkSnapshot,
        carrierSource: CarrierHintSource,
        readLiveSettings: () -> AppSettings?,
        isCommandCurrent: () -> Boolean,
        writer: StrategyHistoryWriter,
    ): Boolean {
        if (activeProfile == null || activeKey == null) return false
        if (activeKey.fingerprint != AdaptiveHmac.profileFingerprint(activeProfile)) return false
        val currentPolicy = adaptiveSession.policy ?: return false
        if (!currentPolicy.adaptiveRecovery || !currentPolicy.adaptiveRemember) return false
        if (!adaptiveSession.isOwnerCurrent(sessionEpoch, ownerEpoch) || !isCommandCurrent()) return false
        val expectedGen = currentPolicy.resetGeneration
        val expectedDigest = currentPolicy.effectiveSettingsDigest
        val liveSettings = readLiveSettings() ?: return false
        if (!liveSettings.adaptiveRecovery ||
            !liveSettings.adaptiveRemember ||
            liveSettings.adaptiveResetGeneration != expectedGen
        ) {
            adaptiveSession.narrowPolicy(liveSettings)
            return false
        }
        val hint = NetworkHint.fromLinkSnapshot(
            snapshot = linkSnapshot,
            allowCarrierHint = liveSettings.adaptiveCarrierHint,
            carrierSource = carrierSource,
        ) ?: return false
        val authGate: () -> Boolean = {
            val p = adaptiveSession.policy
            p != null &&
                p.adaptiveRecovery &&
                p.adaptiveRemember &&
                p.resetGeneration == expectedGen &&
                p.effectiveSettingsDigest == expectedDigest &&
                adaptiveSession.isOwnerCurrent(sessionEpoch, ownerEpoch) &&
                isCommandCurrent()
        }
        if (!authGate()) return false
        writer.recordConfirmedDoubleFailure(
            profile = activeProfile,
            settings = liveSettings,
            hint = hint,
            engine = activeKey.engineKind,
            strategy = activeKey.strategyId,
            expectedResetGeneration = expectedGen,
            isAuthorized = authGate,
        )
        return true
    }
}
