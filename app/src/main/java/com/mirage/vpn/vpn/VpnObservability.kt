package com.mirage.vpn.vpn

import java.security.MessageDigest
import java.util.EnumMap

internal enum class VpnEventKind {
    OBSERVATION,
    FAILURE_CONFIRMED,
    REPAIR_STARTED,
    REPAIR_RESULT,
    PROFILE_SWITCH,
    MAIN_PATH_VERIFIED,
}

internal enum class VpnMetricCounter {
    HTTPS_PROBES,
    HEV_POLLS,
    IPC_DISPATCHES,
    NOTIFICATION_PUBLISHES,
    DISK_WRITES,
    RESERVE_PROBES,
}

internal data class VpnObservabilityEvent(
    val kind: VpnEventKind,
    val reason: String,
    val operationId: Long,
    val revision: Long,
    val roundId: Long? = null,
    val durationMs: Long? = null,
    val dedupKey: String,
    val atElapsedMs: Long = 0L,
)

internal interface VpnObservabilitySink {
    fun recordEvent(event: VpnObservabilityEvent): Boolean
    fun recordCounter(counter: VpnMetricCounter, delta: Long = 1L, dedupKey: String? = null): Boolean
}

internal object NoOpVpnObservabilitySink : VpnObservabilitySink {
    override fun recordEvent(event: VpnObservabilityEvent): Boolean = false
    override fun recordCounter(counter: VpnMetricCounter, delta: Long, dedupKey: String?): Boolean = false
}

internal data class VpnObservabilitySnapshot(
    val events: List<VpnObservabilityEvent>,
    val eventsByKind: Map<VpnEventKind, Long>,
    val counters: Map<VpnMetricCounter, Long>,
)

internal object VpnObservability {
    private const val MAX_REASON_LENGTH = 96
    private const val MAX_DEDUP_KEY_LENGTH = 128
    private const val MIN_HEX_TOKEN_LENGTH = 16
    private const val UNKNOWN_REASON = "UNKNOWN"
    private const val REDACTED_REASON = "REDACTED"

    private val UPPER_ENUM_SEGMENT = Regex("^[A-Z][A-Z0-9_]{0,47}$")
    private val LOWER_TOKEN_SEGMENT = Regex("^[a-z][a-z0-9_-]{0,23}$")
    private val SIGNED_NUMBER_SEGMENT = Regex("^-?\\d{1,20}$")
    private val HEX_ONLY_SEGMENT = Regex("^[0-9a-fA-F]+$")
    private val IPV6_GROUP_SEGMENT = Regex("^[0-9a-fA-F]{1,4}$")

    @Volatile
    private var sink: VpnObservabilitySink = NoOpVpnObservabilitySink

    fun active(): VpnObservabilitySink = sink

    fun activeOrNull(): VpnObservabilitySink? = sink.takeUnless { it === NoOpVpnObservabilitySink }

    fun installForTest(testSink: VpnObservabilitySink) {
        sink = testSink
    }

    fun reset() {
        sink = NoOpVpnObservabilitySink
    }

    fun sanitizeReason(value: String): String {
        if (value.isBlank()) return UNKNOWN_REASON
        if (value.length > MAX_REASON_LENGTH || hasForbiddenPattern(value)) return REDACTED_REASON
        val parts = value.split(':')
        if (parts.any { !isValidUpperEnumSegment(it) }) return REDACTED_REASON
        return value
    }

    fun sanitizeDedupKey(value: String): String {
        if (value.isBlank()) return redactedKey(value)
        if (value.length > MAX_DEDUP_KEY_LENGTH || hasForbiddenPattern(value)) return redactedKey(value)
        val parts = value.split(':')
        if (looksLikeIpv6(parts)) return redactedKey(value)
        if (parts.any { !isValidDedupSegment(it) }) return redactedKey(value)
        return value
    }

    fun sanitizeEvent(event: VpnObservabilityEvent): VpnObservabilityEvent {
        val safeReason = sanitizeReason(event.reason)
        val safeDedupKey = sanitizeDedupKey(event.dedupKey)
        return if (safeReason === event.reason && safeDedupKey === event.dedupKey) {
            event
        } else {
            event.copy(reason = safeReason, dedupKey = safeDedupKey)
        }
    }

    private fun hasForbiddenPattern(value: String): Boolean {
        if (value.contains("://") || value.contains("::")) return true
        return value.any { it.isWhitespace() }
    }

    private fun isValidUpperEnumSegment(segment: String): Boolean {
        if (!UPPER_ENUM_SEGMENT.matches(segment)) return false
        return !(segment.length >= MIN_HEX_TOKEN_LENGTH && HEX_ONLY_SEGMENT.matches(segment))
    }

    private fun isValidDedupSegment(segment: String): Boolean {
        if (segment.isEmpty()) return false
        if (SIGNED_NUMBER_SEGMENT.matches(segment)) return true
        if (isValidUpperEnumSegment(segment)) return true
        if (LOWER_TOKEN_SEGMENT.matches(segment)) {
            return !(segment.length >= MIN_HEX_TOKEN_LENGTH && HEX_ONLY_SEGMENT.matches(segment))
        }
        return false
    }

    private fun looksLikeIpv6(parts: List<String>): Boolean {
        if (parts.size !in 4..8) return false
        if (parts.any { !IPV6_GROUP_SEGMENT.matches(it) }) return false
        return parts.size == 8 || parts.any { segment ->
            segment.any { it in 'a'..'f' || it in 'A'..'F' }
        }
    }

    private fun redactedKey(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
        val hex = StringBuilder(8)
        for (i in 0 until 4) {
            val b = digest[i].toInt() and 0xff
            hex.append(HEX_CHARS[b ushr 4])
            hex.append(HEX_CHARS[b and 0x0f])
        }
        return "redacted:$hex"
    }

    private val HEX_CHARS = "0123456789abcdef".toCharArray()
}

internal class VpnObservabilityCollector(
    private val maxDedupEntries: Int = 2048,
) : VpnObservabilitySink {
    private val eventsList = ArrayList<VpnObservabilityEvent>()
    private val eventsByKindMap = EnumMap<VpnEventKind, Long>(VpnEventKind::class.java)
    private val countersMap = EnumMap<VpnMetricCounter, Long>(VpnMetricCounter::class.java)
    private val seenEventKeys = LinkedHashSet<String>()
    private val seenCounterKeys = LinkedHashSet<String>()

    init {
        require(maxDedupEntries > 0) { "maxDedupEntries must be positive" }
    }

    @Synchronized
    override fun recordEvent(event: VpnObservabilityEvent): Boolean {
        val sanitized = VpnObservability.sanitizeEvent(event)
        if (!rememberDedupKey(seenEventKeys, sanitized.dedupKey)) return false
        eventsList.add(sanitized)
        eventsByKindMap[sanitized.kind] = (eventsByKindMap[sanitized.kind] ?: 0L) + 1L
        return true
    }

    @Synchronized
    override fun recordCounter(
        counter: VpnMetricCounter,
        delta: Long,
        dedupKey: String?,
    ): Boolean {
        if (delta <= 0L) return false
        if (dedupKey != null) {
            val safeKey = VpnObservability.sanitizeDedupKey(dedupKey)
            if (!rememberDedupKey(seenCounterKeys, safeKey)) return false
        }
        countersMap[counter] = (countersMap[counter] ?: 0L) + delta
        return true
    }

    @Synchronized
    fun events(): List<VpnObservabilityEvent> = eventsList.toList()

    @Synchronized
    fun count(kind: VpnEventKind): Long = eventsByKindMap[kind] ?: 0L

    @Synchronized
    fun counter(metric: VpnMetricCounter): Long = countersMap[metric] ?: 0L

    @Synchronized
    fun snapshot(): VpnObservabilitySnapshot = VpnObservabilitySnapshot(
        events = eventsList.toList(),
        eventsByKind = eventsByKindMap.toMap(),
        counters = countersMap.toMap(),
    )

    @Synchronized
    fun clear() {
        eventsList.clear()
        eventsByKindMap.clear()
        countersMap.clear()
        seenEventKeys.clear()
        seenCounterKeys.clear()
    }

    private fun rememberDedupKey(seen: LinkedHashSet<String>, key: String): Boolean {
        if (seen.contains(key)) return false
        if (seen.size >= maxDedupEntries) {
            val iterator = seen.iterator()
            if (iterator.hasNext()) {
                iterator.next()
                iterator.remove()
            }
        }
        seen.add(key)
        return true
    }
}
