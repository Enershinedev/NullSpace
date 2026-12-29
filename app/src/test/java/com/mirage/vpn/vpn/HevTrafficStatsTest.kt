package com.mirage.vpn.vpn

import org.junit.Assert.*
import org.junit.Test

class HevTrafficStatsTest {
    private fun sample(
        atMs: Long,
        tx: Long = 0,
        rx: Long = 0,
        revision: Long? = 1,
        bridge: Long = 1,
    ) = HevTrafficSample(atMs, bridge, revision, TrafficCounters(tx, rx))

    @Test fun oneWayTrafficNeedsAFullWindowAndPreservesBothThresholds() {
        fun suspected(tun: TrafficCounters, uid: TrafficCounters): Boolean {
            val window = StallTrafficWindow(15_000)
            assertFalse(window.record(sample(0)) { TrafficCounters(0, 0) })
            assertFalse(window.record(sample(14_999, tun.tx, tun.rx)) { error("UID read before deadline") })
            return window.record(sample(15_000, tun.tx, tun.rx)) { uid }
        }
        assertTrue(suspected(TrafficCounters(5_000, 0), TrafficCounters(0, 0)))
        assertTrue(suspected(TrafficCounters(0, 128), TrafficCounters(9_000, 0)))
        assertFalse(suspected(TrafficCounters(12_000, 256), TrafficCounters(12_000, 256)))
        assertFalse(suspected(TrafficCounters(4_096, 0), TrafficCounters(8_192, 0)))
        assertFalse(suspected(TrafficCounters(0, 0), TrafficCounters(0, 0)))
    }

    @Test fun roamingAndLossOfValidationStartASeparateWindow() {
        val window = StallTrafficWindow(15_000)
        assertFalse(window.record(sample(0)) { TrafficCounters(0, 0) })
        assertFalse(window.record(sample(15_000, 8_000, revision = null)) { error("UID read offline") })
        assertFalse(window.record(sample(16_000, 10_000, revision = 2)) { TrafficCounters(15_000, 0) })
        assertFalse(window.record(sample(31_000, 20_000, revision = 3)) { TrafficCounters(30_000, 0) })
        assertTrue(window.record(sample(46_000, 25_000, revision = 3)) { null })
    }

    @Test fun counterResetInsideWindowAndBridgeRestartInvalidateStallEvidence() {
        val window = StallTrafficWindow(15_000)
        assertFalse(window.record(sample(0, 1_000)) { TrafficCounters(0, 0) })
        assertFalse(window.record(sample(2_000, 20_000)) { error("UID read before deadline") })
        assertFalse(window.record(sample(3_000, 20)) { TrafficCounters(1_000, 0) })
        assertFalse(window.record(sample(15_000, 15_000)) { error("UID read before new deadline") })
        assertFalse(window.record(sample(18_000, 20_000, bridge = 2)) { TrafficCounters(50_000, 0) })
        assertTrue(window.record(sample(33_000, 26_000, bridge = 2)) { null })
    }

    @Test fun missingHevCanUseUidAndUidResetIsInconclusive() {
        val window = StallTrafficWindow(15_000)
        fun missing(atMs: Long) = sample(atMs).copy(counters = null)
        assertFalse(window.record(missing(0)) { TrafficCounters(500, 300) })
        assertFalse(window.record(missing(15_000)) { TrafficCounters(10_000, 0) })
        assertTrue(window.record(missing(30_000)) { TrafficCounters(20_000, 0) })
        assertFalse(window.record(missing(45_000)) { null })
    }

    @Test fun telemetryPreservesTotalsThroughRoamingAndBridgeRestart() {
        val telemetry = TrafficTelemetry()
        val first = checkNotNull(telemetry.record(sample(0, 100, 200)))
        assertEquals(100L, first.txBytes)
        assertEquals(0L, first.txBytesPerSec)
        val roaming = checkNotNull(telemetry.record(sample(1_000, 600, 800, revision = 2)))
        assertEquals(500L, roaming.txBytesPerSec)
        assertEquals(600L, roaming.rxBytesPerSec)
        val restarted = checkNotNull(telemetry.record(sample(2_000, 700, 10, revision = 2, bridge = 2)))
        assertEquals(1_300L, restarted.txBytes)
        assertEquals(810L, restarted.rxBytes)
        assertEquals(0L, restarted.txBytesPerSec)
    }

    @Test fun telemetryHandlesIndividualResetAndMissingNativeCounters() {
        val telemetry = TrafficTelemetry()
        telemetry.record(sample(0, 500, 1_000))
        assertNull(telemetry.record(sample(1_000).copy(counters = TrafficCounters.fromHev(longArrayOf(1, 2)))))
        val reset = checkNotNull(telemetry.record(sample(2_000, 10, 1_200)))
        assertEquals(510L, reset.txBytes)
        assertEquals(1_200L, reset.rxBytes)
        assertEquals(0L, reset.txBytesPerSec)
        assertEquals(0L, reset.rxBytesPerSec)
        assertNull(TrafficCounters.fromHev(longArrayOf(0, 1, 0, -1)))
        assertEquals(TrafficCounters(10, 20), TrafficCounters.fromHev(longArrayOf(1, 10, 2, 20)))
    }

    @Test fun repeatedIdleSamplesReuseSnapshotAndKeepFreshRateBaseline() {
        val telemetry = TrafficTelemetry()
        val first = telemetry.record(sample(0, 20, 10))
        for (i in 1L..60L) assertSame(first, telemetry.record(sample(i * 1_000, 20, 10)))
        val active = telemetry.record(sample(61_000, 120, 10))!!
        assertEquals(100L, active.txBytesPerSec)
        assertEquals(120L, active.txBytes)
        assertEquals(0L, telemetry.record(sample(62_000, 120, 10))!!.txBytesPerSec)
    }
}
