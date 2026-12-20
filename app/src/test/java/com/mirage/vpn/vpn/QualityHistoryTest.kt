package com.mirage.vpn.vpn

import com.mirage.vpn.data.PingEngine
import com.mirage.vpn.data.PingNetworkType
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class QualityHistoryTest {
    private val now = QualityHistory.TTL_MS + 10_000

    private fun entry(
        atMs: Long = now,
        key: String = "a".repeat(64),
        network: PingNetworkType = PingNetworkType.WIFI,
        engine: PingEngine = PingEngine.XRAY,
    ) = QualityHistoryEntry(key, network, engine, QualityMilestone.VERIFIED, atMs, 60, 2_100)

    @Test fun historyLimitsEachProfileNetworkEngineCombinationAndGlobalRetention() {
        val history = QualityHistory()
        for (i in 0L..20) history.record(entry(now - 20 + i), now)
        history.record(entry(network = PingNetworkType.CELLULAR), now)
        history.record(entry(engine = PingEngine.NATIVE_HY2), now)
        val limited = history.snapshot()
        assertEquals(QualityHistory.MAX_PER_KEY + 2, limited.size)
        assertEquals(now - 7, limited.first().atMs)

        repeat(QualityHistory.MAX_RECORDS + 20) { i ->
            history.record(entry(key = i.toString(16).padStart(64, '0')), now)
        }
        assertEquals(QualityHistory.MAX_RECORDS, history.snapshot().size)
        assertEquals(20.toString(16).padStart(64, '0'), history.snapshot().first().profile)
    }

    @Test fun encodingRoundTripFiltersExpiredFutureAndInvalidRecords() {
        val history = QualityHistory()
        val kept = entry(now - 10)
        history.record(kept, now)
        history.record(entry(now - QualityHistory.TTL_MS), now)
        history.record(entry(now + 1), now)
        val encoded = JSONArray(history.encode()).put("invalid")
        val restored = QualityHistory.decode(encoded.toString(), now)
        assertEquals(listOf(kept), restored.snapshot())
        assertTrue(QualityHistory.decode(encoded.toString(), now + QualityHistory.TTL_MS).snapshot().isEmpty())
    }
}
