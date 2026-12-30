package com.mirage.vpn.vpn

import com.mirage.vpn.core.PingOutcomeKind
import com.mirage.vpn.core.PingProbeResult
import com.mirage.vpn.core.resolvedOutcomeKind
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.PingEngine
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.VpnProfile
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.pow
import org.json.JSONArray
import org.json.JSONObject

/**
 * Агрегированная история качества профиля для конкретного типа сети и VPN-ядра.
 * Не хранит SSID/BSSID/IMSI, адреса серверов или чувствительные данные.
 * Доля успешных проверок [successCount]/[failureCount] НЕ является измерением потери пакетов.
 */
internal data class ServerQualityRecord(
    val profileKeyHash: String,
    val configDigest: String,
    val networkType: PingNetworkType,
    val engine: PingEngine,
    val emaLatencyMs: Double? = null,
    val latencyJitterMs: Double = 0.0,
    val successCount: Int = 0,
    val failureCount: Int = 0,
    val successWeight: Double = successCount.toDouble(),
    val failureWeight: Double = failureCount.toDouble(),
    val recentConnectMs: Double? = null,
    val recentDrops: Int = 0,
    // Sum of individually decayed drops, evaluated at updatedAtMs.
    val dropWeight: Double = 0.0,
    val recoverySuccesses: Int = 0,
    val recoveryAttempts: Int = 0,
    val lastSuccessAtMs: Long = 0L,
    val lastFailureAtMs: Long = 0L,
    val cooldownUntilMs: Long = 0L,
    val updatedAtMs: Long = 0L,
) {
    val totalChecks: Int get() = successCount + failureCount
}

/**
 * Система ранжирования серверов по шкале [0.0..100.0] (выше = лучше).
 * Поддерживает:
 *  - экспоненциальное затухание старых ошибок/замеров (half-life 24 ч);
 *  - временный штраф (cooldown) после недавнего обрыва;
 *  - инвалидацию при изменении критических параметров профиля (`configDigest`);
 *  - защиту от переключения между близкими кандидатами (гистерезис);
 *  - корректную работу при пустой истории (возвращает `null`).
 */
internal class ServerQualityScorer(
    private val maxRecords: Int = MAX_RECORDS,
    private val ttlMs: Long = TTL_MS,
    private val halfLifeMs: Long = HALF_LIFE_MS,
    private val cooldownDurationMs: Long = COOLDOWN_DURATION_MS,
) {
    private val records = LinkedHashMap<String, ServerQualityRecord>()

    private fun decaySince(atMs: Long, nowMs: Long): Double =
        0.5.pow((nowMs - atMs).coerceAtLeast(0L).toDouble() / halfLifeMs)

    private fun ServerQualityRecord?.successesAt(nowMs: Long): Double =
        if (this == null) 0.0 else successWeight * decaySince(updatedAtMs, nowMs)

    private fun ServerQualityRecord?.failuresAt(nowMs: Long): Double =
        if (this == null) 0.0 else failureWeight * decaySince(updatedAtMs, nowMs)

    private fun ServerQualityRecord?.dropsAt(nowMs: Long): Double =
        if (this == null || dropWeight == 0.0) 0.0
        else dropWeight * decaySince(updatedAtMs, nowMs)

    private fun measuredLatency(profile: VpnProfile, context: FailoverPingContext, engine: PingEngine): Long? =
        profile.latencyMs?.takeIf {
            FailoverSelector.isFreshOnRoute(profile, context) &&
                (profile.pingMeasurement?.engine ?: engine) == engine
        }

    private fun keyOf(profileKeyHash: String, network: PingNetworkType, engine: PingEngine): String =
        "$profileKeyHash|${network.name}|${engine.name}"

    @Synchronized
    fun size(): Int = records.size

    @Synchronized
    fun snapshot(): List<ServerQualityRecord> = records.values.toList()

    @Synchronized
    fun recordProbe(
        profile: VpnProfile,
        hy2ViaXray: Boolean,
        network: PingNetworkType,
        engine: PingEngine,
        latencyMs: Long?,
        nowMs: Long,
        connectDurationMs: Long? = null,
    ) {
        val digest = profile.connectionConfigDigest(hy2ViaXray)
        val profileHash = hashKey(profile.id, digest)
        val mapKey = keyOf(profileHash, network, engine)
        if ((records[mapKey]?.updatedAtMs ?: 0L) > nowMs) return
        val prev = records[mapKey]?.takeIf {
            it.configDigest == digest && isRecent(it.updatedAtMs, nowMs)
        }
        val next = if (latencyMs != null && latencyMs >= 0L) {
            val prevEma = prev?.emaLatencyMs
            val ema = prevEma?.let { it * 0.65 + latencyMs * 0.35 } ?: latencyMs.toDouble()
            val sampleJitter = prevEma?.let { abs(latencyMs - it) } ?: 0.0
            val jitter = prev?.let { it.latencyJitterMs * 0.7 + sampleJitter * 0.3 } ?: 0.0
            val connectEma = if (connectDurationMs != null && connectDurationMs >= 0L) {
                prev?.recentConnectMs?.let { it * 0.6 + connectDurationMs * 0.4 } ?: connectDurationMs.toDouble()
            } else {
                prev?.recentConnectMs
            }
            ServerQualityRecord(
                profileKeyHash = profileHash,
                configDigest = digest,
                networkType = network,
                engine = engine,
                emaLatencyMs = ema,
                latencyJitterMs = jitter,
                successCount = (prev?.successCount ?: 0) + 1,
                failureCount = prev?.failureCount ?: 0,
                recentConnectMs = connectEma,
                recentDrops = prev?.recentDrops ?: 0,
                successWeight = prev.successesAt(nowMs) + 1.0,
                failureWeight = prev.failuresAt(nowMs),
                dropWeight = prev.dropsAt(nowMs),
                recoverySuccesses = prev?.recoverySuccesses ?: 0,
                recoveryAttempts = prev?.recoveryAttempts ?: 0,
                lastSuccessAtMs = nowMs,
                lastFailureAtMs = prev?.lastFailureAtMs ?: 0L,
                cooldownUntilMs = if (nowMs >= (prev?.cooldownUntilMs ?: 0L)) 0L else prev!!.cooldownUntilMs,
                updatedAtMs = nowMs,
            )
        } else {
            ServerQualityRecord(
                profileKeyHash = profileHash,
                configDigest = digest,
                networkType = network,
                engine = engine,
                emaLatencyMs = prev?.emaLatencyMs,
                latencyJitterMs = prev?.latencyJitterMs ?: 0.0,
                successCount = prev?.successCount ?: 0,
                failureCount = (prev?.failureCount ?: 0) + 1,
                recentConnectMs = prev?.recentConnectMs,
                recentDrops = prev?.recentDrops ?: 0,
                successWeight = prev.successesAt(nowMs),
                failureWeight = prev.failuresAt(nowMs) + 1.0,
                dropWeight = prev.dropsAt(nowMs),
                recoverySuccesses = prev?.recoverySuccesses ?: 0,
                recoveryAttempts = prev?.recoveryAttempts ?: 0,
                lastSuccessAtMs = prev?.lastSuccessAtMs ?: 0L,
                lastFailureAtMs = nowMs,
                cooldownUntilMs = maxOf(prev?.cooldownUntilMs ?: 0L, nowMs + cooldownDurationMs / 2),
                updatedAtMs = nowMs,
            )
        }
        putAndPruneLocked(mapKey, next, nowMs)
    }

    @Synchronized
    internal fun recordProbeIfNew(
        profile: VpnProfile,
        hy2ViaXray: Boolean,
        network: PingNetworkType,
        engine: PingEngine,
        latencyMs: Long?,
        measuredAtMs: Long,
        connectDurationMs: Long? = null,
    ): Boolean {
        val digest = profile.connectionConfigDigest(hy2ViaXray)
        val mapKey = keyOf(hashKey(profile.id, digest), network, engine)
        val existing = records[mapKey]
        if ((existing?.updatedAtMs ?: 0L) > measuredAtMs) return false
        val prev = existing?.takeIf { it.configDigest == digest && isRecent(it.updatedAtMs, measuredAtMs) }
        val isSuccess = latencyMs != null && latencyMs >= 0L
        if (prev != null && (if (isSuccess) prev.lastSuccessAtMs else prev.lastFailureAtMs) == measuredAtMs) {
            return false
        }
        recordProbe(profile, hy2ViaXray, network, engine, latencyMs, measuredAtMs, connectDurationMs)
        return true
    }

    @Synchronized
    fun recordDrop(
        profile: VpnProfile,
        hy2ViaXray: Boolean,
        network: PingNetworkType,
        engine: PingEngine,
        nowMs: Long,
    ) {
        val digest = profile.connectionConfigDigest(hy2ViaXray)
        val profileHash = hashKey(profile.id, digest)
        val mapKey = keyOf(profileHash, network, engine)
        if ((records[mapKey]?.updatedAtMs ?: 0L) > nowMs) return
        val prev = records[mapKey]?.takeIf { it.configDigest == digest && isRecent(it.updatedAtMs, nowMs) }
        val next = (prev ?: ServerQualityRecord(profileHash, digest, network, engine)).copy(
            recentDrops = (prev?.recentDrops ?: 0) + 1,
            successWeight = prev.successesAt(nowMs),
            failureWeight = prev.failuresAt(nowMs),
            dropWeight = prev.dropsAt(nowMs) + 1.0,
            lastFailureAtMs = nowMs,
            cooldownUntilMs = nowMs + cooldownDurationMs,
            updatedAtMs = nowMs,
        )
        putAndPruneLocked(mapKey, next, nowMs)
    }

    @Synchronized
    fun recordRecovery(
        profile: VpnProfile,
        hy2ViaXray: Boolean,
        network: PingNetworkType,
        engine: PingEngine,
        succeeded: Boolean,
        nowMs: Long,
    ) {
        val digest = profile.connectionConfigDigest(hy2ViaXray)
        val profileHash = hashKey(profile.id, digest)
        val mapKey = keyOf(profileHash, network, engine)
        if ((records[mapKey]?.updatedAtMs ?: 0L) > nowMs) return
        val prev = records[mapKey]?.takeIf { it.configDigest == digest && isRecent(it.updatedAtMs, nowMs) }
        val next = (prev ?: ServerQualityRecord(profileHash, digest, network, engine)).copy(
            successWeight = prev.successesAt(nowMs),
            failureWeight = prev.failuresAt(nowMs),
            dropWeight = prev.dropsAt(nowMs),
            recoveryAttempts = (prev?.recoveryAttempts ?: 0) + 1,
            recoverySuccesses = (prev?.recoverySuccesses ?: 0) + if (succeeded) 1 else 0,
            lastFailureAtMs = if (succeeded) prev?.lastFailureAtMs ?: 0L else nowMs,
            lastSuccessAtMs = if (succeeded) nowMs else (prev?.lastSuccessAtMs ?: 0L),
            cooldownUntilMs = if (succeeded) 0L else maxOf(prev?.cooldownUntilMs ?: 0L, nowMs + cooldownDurationMs),
            updatedAtMs = nowMs,
        )
        putAndPruneLocked(mapKey, next, nowMs)
    }

    /**
     * Вычисляет оценку качества [0.0..100.0] для профиля в указанных сетевых условиях.
     * Возвращает `null`, если подходящей свежей истории нет.
     */
    @Synchronized
    fun scoreFor(
        profile: VpnProfile,
        hy2ViaXray: Boolean,
        network: PingNetworkType?,
        engine: PingEngine = defaultEngineFor(profile, hy2ViaXray),
        nowMs: Long = System.currentTimeMillis(),
    ): Double? {
        if (network == null || records.isEmpty()) return null
        val digest = profile.connectionConfigDigest(hy2ViaXray)
        val profileHash = hashKey(profile.id, digest)
        val record = records[keyOf(profileHash, network, engine)] ?: return null
        if (record.configDigest != digest || !isRecent(record.updatedAtMs, nowMs)) return null

        val ageMs = (nowMs - record.updatedAtMs).coerceAtLeast(0L)
        val decay = 0.5.pow(ageMs.toDouble() / halfLifeMs.toDouble())

        // 1. Базовая оценка задержки (до 45 баллов).
        val effectiveLatency = record.emaLatencyMs
            ?: measuredLatency(profile, FailoverPingContext(network, hy2ViaXray, nowMs), engine)?.toDouble()
        val latencyScore = if (effectiveLatency != null) {
            (45.0 * (1.0 - (effectiveLatency / 2_000.0).coerceIn(0.0, 1.0)))
        } else {
            20.0
        }

        // 2. Стабильность (малый джиттер, до 15 баллов).
        val jitterPenalty = (record.latencyJitterMs / 400.0).coerceIn(0.0, 1.0) * 15.0
        val jitterScore = 15.0 - jitterPenalty

        // 3. Доля успешных проверок (до 25 баллов; НЕ packet loss!).
        val successes = record.successesAt(nowMs)
        val failures = record.failuresAt(nowMs)
        val checkReliability = 25.0 * (successes + 1.0) / (successes + failures + 2.0)

        // 4. Успешность восстановлений (до 10 баллов) и скорость подключения (до 5 баллов).
        val recoveryScore = if (record.recoveryAttempts > 0) {
            10.0 * (record.recoverySuccesses.toDouble() / record.recoveryAttempts.toDouble())
        } else {
            6.0
        }
        val connectScore = record.recentConnectMs?.let {
            5.0 * (1.0 - (it / 5_000.0).coerceIn(0.0, 1.0))
        } ?: 2.5

        // 5. Затухающие штрафы за недавние обрывы и cooldown.
        val dropPenalty = (record.dropsAt(nowMs) * 8.0).coerceAtMost(30.0)
        val cooldownPenalty = if (record.cooldownUntilMs > nowMs) {
            val remainingRatio = ((record.cooldownUntilMs - nowMs).toDouble() / cooldownDurationMs.toDouble()).coerceIn(0.0, 1.0)
            20.0 * remainingRatio
        } else {
            0.0
        }

        // 6. Небольшой приоритет избранного (+5 баллов).
        val favoriteBonus = if (profile.isFavorite) 5.0 else 0.0

        val raw = (latencyScore + jitterScore + checkReliability + recoveryScore + connectScore) * (0.8 + 0.2 * decay)
        return (raw + favoriteBonus - dropPenalty - cooldownPenalty).coerceIn(0.0, 100.0)
    }

    @Synchronized
    fun hasSufficientHistory(profile: VpnProfile, context: FailoverPingContext): Boolean {
        val network = context.networkType ?: return false
        if (records.isEmpty()) return false
        val hy2 = context.hy2ViaXray ?: true
        val engine = defaultEngineFor(profile, hy2)
        val digest = profile.connectionConfigDigest(hy2)
        val profileHash = hashKey(profile.id, digest)
        val record = records[keyOf(profileHash, network, engine)] ?: return false
        if (record.configDigest != digest || !isRecent(record.updatedAtMs, context.nowMs)) return false
        val effectiveEvidence = record.successesAt(context.nowMs) +
            record.failuresAt(context.nowMs) +
            record.dropsAt(context.nowMs)
        return effectiveEvidence >= SUFFICIENT_HISTORY_EVIDENCE
    }

    // An unobserved candidate starts with neutral reliability, not a penalty
    // larger than every possible cooldown. Only use latency on the same link.
    fun selectionScore(profile: VpnProfile, context: FailoverPingContext): Double {
        val hy2 = context.hy2ViaXray ?: true
        val engine = defaultEngineFor(profile, hy2)
        scoreFor(profile, hy2, context.networkType, engine, context.nowMs)?.let { return it }
        val latency = measuredLatency(profile, context, engine)
        return 36.0 + (latency?.let { 45.0 * (1 - (it / 2000.0).coerceIn(0.0, 1.0)) } ?: 20.0)
    }

    // Keep the lower measured latency unless reliability has a clear advantage.
    fun shouldSwitchCandidate(
        currentScore: Double?,
        candidateScore: Double?,
        minAdvantage: Double = DEFAULT_SWITCH_HYSTERESIS,
    ): Boolean {
        if (candidateScore == null) return false
        if (currentScore == null) return true
        return candidateScore - currentScore >= minAdvantage
    }

    @Synchronized
    fun encode(): String = JSONArray().apply {
        records.values.forEach { r ->
            put(
                JSONObject()
                    .put("k", r.profileKeyHash)
                    .put("d", r.configDigest)
                    .put("n", r.networkType.name)
                    .put("e", r.engine.name)
                    .put("ema", r.emaLatencyMs ?: JSONObject.NULL)
                    .put("jit", r.latencyJitterMs)
                    .put("ok", r.successCount)
                    .put("fail", r.failureCount)
                    .put("okWeight", r.successWeight)
                    .put("failWeight", r.failureWeight)
                    .put("conn", r.recentConnectMs ?: JSONObject.NULL)
                    .put("drops", r.recentDrops)
                    .put("dropWeight", r.dropWeight)
                    .put("rOk", r.recoverySuccesses)
                    .put("rAll", r.recoveryAttempts)
                    .put("lastOk", r.lastSuccessAtMs)
                    .put("lastFail", r.lastFailureAtMs)
                    .put("cool", r.cooldownUntilMs)
                    .put("upd", r.updatedAtMs),
            )
        }
    }.toString()

    @Synchronized
    fun loadFromJson(raw: String, nowMs: Long = System.currentTimeMillis()) {
        val arr = JSONArray(raw)
        records.clear()
        val start = maxOf(0, arr.length() - maxRecords)
        for (i in start until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val k = obj.optString("k").takeIf(HEX64::matches) ?: continue
            val d = obj.optString("d").takeIf(HEX64::matches) ?: continue
            val n = PingNetworkType.entries.firstOrNull { it.name == obj.optString("n") } ?: continue
            val e = PingEngine.entries.firstOrNull { it.name == obj.optString("e") } ?: continue
            val upd = obj.optLong("upd", 0L)
            if (!isRecent(upd, nowMs)) continue
            val ema = if (obj.isNull("ema")) null else obj.optDouble("ema").takeIf { it >= 0.0 && it.isFinite() }
            val conn = if (obj.isNull("conn")) null else obj.optDouble("conn").takeIf { it >= 0.0 && it.isFinite() }
            val drops = obj.optInt("drops", 0).coerceIn(0, MAX_COUNTER)
            val lastFailure = obj.optLong("lastFail", 0L).coerceIn(0L, upd)
            // Older caches only know the last failure. Preserve their decayed penalty once.
            val weight = obj.optDouble("dropWeight").takeIf { it.isFinite() && it in 0.0..drops.toDouble() }
                ?: if (lastFailure > 0) drops * 0.5.pow((upd - lastFailure).toDouble() / halfLifeMs) else 0.0
            val lastSuccess = obj.optLong("lastOk", 0L).coerceIn(0L, upd)
            val successes = obj.optInt("ok", 0).coerceIn(0, MAX_COUNTER)
            val failures = obj.optInt("fail", 0).coerceIn(0, MAX_COUNTER)
            fun probeWeight(field: String, count: Int, last: Long): Double =
                obj.optDouble(field).takeIf { it.isFinite() && it in 0.0..count.toDouble() }
                    ?: count * decaySince(last, upd)
            val attempts = obj.optInt("rAll", 0).coerceIn(0, MAX_COUNTER)
            val rec = ServerQualityRecord(
                profileKeyHash = k,
                configDigest = d,
                networkType = n,
                engine = e,
                emaLatencyMs = ema,
                latencyJitterMs = obj.optDouble("jit", 0.0).takeIf { it.isFinite() && it >= 0.0 } ?: 0.0,
                successCount = successes,
                failureCount = failures,
                successWeight = probeWeight("okWeight", successes, lastSuccess),
                failureWeight = probeWeight("failWeight", failures, lastFailure),
                recentConnectMs = conn,
                recentDrops = drops,
                dropWeight = weight,
                recoverySuccesses = obj.optInt("rOk", 0).coerceIn(0, attempts),
                recoveryAttempts = attempts,
                lastSuccessAtMs = lastSuccess,
                lastFailureAtMs = lastFailure,
                cooldownUntilMs = obj.optLong("cool", 0L).coerceIn(
                    0L,
                    if (upd > Long.MAX_VALUE - cooldownDurationMs) Long.MAX_VALUE else upd + cooldownDurationMs,
                ),
                updatedAtMs = upd,
            )
            records[keyOf(k, n, e)] = rec
        }
    }

    private fun putAndPruneLocked(mapKey: String, record: ServerQualityRecord, nowMs: Long) {
        records.entries.removeAll { it.value.updatedAtMs <= 0L || (nowMs > it.value.updatedAtMs && nowMs - it.value.updatedAtMs >= ttlMs) }
        records.remove(mapKey)
        records[mapKey] = record
        while (records.size > maxRecords) {
            val eldest = records.entries.iterator().next().key
            records.remove(eldest)
        }
    }

    private fun isRecent(atMs: Long, nowMs: Long): Boolean =
        atMs in 1..nowMs && nowMs - atMs < ttlMs

    companion object {
        private const val MAX_COUNTER = Int.MAX_VALUE / 4
        internal const val MAX_RECORDS = 256
        internal const val TTL_MS = 14L * 24L * 60L * 60L * 1_000L
        internal const val HALF_LIFE_MS = 24L * 60L * 60L * 1_000L
        internal const val COOLDOWN_DURATION_MS = 10L * 60L * 1_000L
        internal const val DEFAULT_SWITCH_HYSTERESIS = 15.0
        internal const val SUFFICIENT_HISTORY_EVIDENCE = 3.0
        private val HEX64 = Regex("[0-9a-f]{64}")

        fun defaultEngineFor(profile: VpnProfile, hy2ViaXray: Boolean): PingEngine =
            if (profile.protocol == ProfileProtocol.HYSTERIA2 && !hy2ViaXray) PingEngine.NATIVE_HY2 else PingEngine.XRAY

        internal fun hashKey(profileId: String, configDigest: String): String {
            val bytes = "$profileId:$configDigest".toByteArray(StandardCharsets.UTF_8)
            return MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
        }
    }
}

/**
 * Атомарное файловое хранилище агрегированных метрик качества в `noBackupFilesDir`.
 */
internal class ServerQualityStore(private val directory: File) {
    private val file = File(directory, FILE_NAME)

    fun load(nowMs: Long = System.currentTimeMillis()): ServerQualityScorer {
        val scorer = ServerQualityScorer()
        runCatching {
            if (file.length() in 1..MAX_FILE_BYTES) scorer.loadFromJson(file.readText(), nowMs)
        }
        return scorer
    }

    fun recordScan(
        results: Map<String, PingProbeResult>,
        tested: Map<String, VpnProfile>,
        saved: List<VpnProfile>,
        scanSettings: AppSettings,
        currentSettings: AppSettings,
        nowMs: Long = System.currentTimeMillis(),
        isDiagnosticsEnabled: () -> Boolean = { currentSettings.qualityDiagnosticsEnabled },
    ) {
        if (!scanSettings.qualityDiagnosticsEnabled || !currentSettings.qualityDiagnosticsEnabled || !isDiagnosticsEnabled()) return
        val current = saved.associateBy { it.id }
        val accepted = results.filter { (id, result) ->
            val sample = result.measurement
            val profile = current[id]
            sample?.networkType != null && sample.engine != null && profile != null &&
                sample.measuredAtMs in 1..nowMs && nowMs - sample.measuredAtMs < ServerQualityScorer.TTL_MS &&
                profile.pingMeasurement == sample && profile.latencyMs == result.delayMs &&
                tested[id]?.hasSameConnectionConfig(profile) == true &&
                when (result.resolvedOutcomeKind()) {
                    PingOutcomeKind.REACHABLE -> result.delayMs != null && result.delayMs >= 0L
                    PingOutcomeKind.TIMEOUT, PingOutcomeKind.UNREACHABLE -> result.delayMs == null || result.delayMs < 0L
                    else -> false
                }
        }
        if (accepted.isNotEmpty()) updateIf(nowMs) { scorer ->
            if (!isDiagnosticsEnabled()) return@updateIf false
            var changed = false
            accepted.forEach { (id, result) ->
                val sample = checkNotNull(result.measurement)
                if (scorer.recordProbeIfNew(
                        current.getValue(id),
                        scanSettings.hy2ViaXray,
                        checkNotNull(sample.networkType),
                        checkNotNull(sample.engine),
                        result.delayMs,
                        sample.measuredAtMs,
                    )
                ) {
                    changed = true
                }
            }
            changed
        }
    }

    // UI and :vpn can both write. Re-read under the cross-process lock, then
    // atomically replace the complete snapshot so readers never need to wait.
    fun update(change: (ServerQualityScorer) -> Unit): Boolean =
        updateIf(System.currentTimeMillis()) { scorer ->
            change(scorer)
            true
        }

    private fun updateIf(nowMs: Long, change: (ServerQualityScorer) -> Boolean): Boolean = synchronized(processLock) {
        runCatching {
            RandomAccessFile(File(directory, "$FILE_NAME.lock"), "rw").use { lock ->
                lock.channel.lock().use {
                    val scorer = load(nowMs)
                    if (!change(scorer)) return@use true
                    val temp = File(directory, "$FILE_NAME.tmp")
                    try {
                        temp.writeText(scorer.encode())
                        Files.move(temp.toPath(), file.toPath(),
                            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    } finally {
                        temp.delete()
                    }
                    true
                }
            }
        }.getOrDefault(false)
    }

    companion object {
        private val processLock = Any()
        internal const val FILE_NAME = "vpn_quality_metrics.json"
        private const val MAX_FILE_BYTES = 256L * 1024L
    }
}
