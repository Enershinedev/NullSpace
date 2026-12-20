package com.mirage.vpn.vpn

import android.util.AtomicFile
import com.mirage.vpn.data.PingEngine
import com.mirage.vpn.data.PingNetworkType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

internal data class QualityHistoryEntry(
    val profile: String,
    val network: PingNetworkType,
    val engine: PingEngine,
    val milestone: QualityMilestone,
    val atMs: Long,
    val responseMs: Long?,
    val durationMs: Long?,
)

internal class QualityHistory {
    private val entries = mutableListOf<QualityHistoryEntry>()

    fun record(entry: QualityHistoryEntry, nowMs: Long) {
        entries.removeAll { !isRecent(it.atMs, nowMs) }
        if (!isRecent(entry.atMs, nowMs)) return
        val sameKey = entries.filter {
            it.profile == entry.profile && it.network == entry.network && it.engine == entry.engine
        }
        if (sameKey.size >= MAX_PER_KEY) entries.remove(sameKey.first())
        entries.add(entry)
        if (entries.size > MAX_RECORDS) entries.removeAt(0)
    }

    fun snapshot(): List<QualityHistoryEntry> = entries.toList()

    fun encode(): String = JSONArray().apply {
        entries.forEach { entry ->
            put(JSONObject()
                .put("profile", entry.profile)
                .put("network", entry.network.name)
                .put("engine", entry.engine.name)
                .put("event", entry.milestone.name)
                .put("atMs", entry.atMs)
                .put("responseMs", entry.responseMs)
                .put("durationMs", entry.durationMs))
        }
    }.toString()

    companion object {
        const val MAX_RECORDS = 256
        const val MAX_PER_KEY = 8
        const val TTL_MS = 14L * 24 * 60 * 60 * 1000
        private val profileKey = Regex("[0-9a-f]{64}")

        private fun isRecent(atMs: Long, nowMs: Long): Boolean =
            atMs in 1..nowMs && nowMs - atMs < TTL_MS

        fun decode(json: String, nowMs: Long): QualityHistory {
            val entries = JSONArray(json)
            return QualityHistory().apply {
                for (i in maxOf(0, entries.length() - MAX_RECORDS) until entries.length()) {
                    val obj = entries.optJSONObject(i) ?: continue
                    val profile = obj.optString("profile").takeIf(profileKey::matches) ?: continue
                    val network = PingNetworkType.entries.firstOrNull { it.name == obj.optString("network") } ?: continue
                    val engine = PingEngine.entries.firstOrNull { it.name == obj.optString("engine") } ?: continue
                    val milestone = QualityMilestone.entries.firstOrNull { it.name == obj.optString("event") } ?: continue
                    record(QualityHistoryEntry(
                        profile, network, engine, milestone, obj.optLong("atMs", 0),
                        obj.optLong("responseMs", -1).takeIf { it >= 0 },
                        obj.optLong("durationMs", -1).takeIf { it >= 0 },
                    ), nowMs)
                }
            }
        }
    }
}

/** Best-effort observation outside the service's command and network locks. */
internal class QualityHistoryWriter(directory: File, scope: CoroutineScope) {
    private val file = AtomicFile(File(directory, "vpn_quality.json"))
    private val pending = Channel<QualityHistoryEntry>(capacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    init {
        scope.launch {
            val history = runCatching {
                if (file.baseFile.length() > 128 * 1024) QualityHistory()
                else QualityHistory.decode(file.readFully().toString(Charsets.UTF_8), System.currentTimeMillis())
            }.getOrElse { QualityHistory() }
            val digest = MessageDigest.getInstance("SHA-256")
            for (first in pending) {
                fun append(entry: QualityHistoryEntry) {
                    val key = digest.digest(entry.profile.toByteArray()).joinToString("") { "%02x".format(it) }
                    history.record(entry.copy(profile = key), System.currentTimeMillis())
                }
                append(first)
                for (i in 1 until 64) {
                    val next = pending.tryReceive().getOrNull() ?: break
                    append(next)
                }
                runCatching {
                    val stream = file.startWrite()
                    try {
                        stream.write(history.encode().toByteArray(Charsets.UTF_8))
                        file.finishWrite(stream)
                    } catch (e: Exception) {
                        file.failWrite(stream)
                        throw e
                    }
                }
                delay(5_000L)
            }
        }
    }

    fun record(entry: QualityHistoryEntry) {
        pending.trySend(entry)
    }
}
