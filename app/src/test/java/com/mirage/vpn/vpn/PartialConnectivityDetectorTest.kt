package com.mirage.vpn.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PartialConnectivityDetectorTest {
    @Test fun onlyCompletedTunnelWindowsCountAndRxClearsBeforeNextWindow() {
        val detector = PartialConnectivityDetector()
        val window = StallTrafficWindow(15_000)
        fun sample(time: Long, tx: Long, rx: Long) {
            val item = HevTrafficSample(time, 1, 1, TrafficCounters(tx, rx))
            window.record(item) { TrafficCounters(time, 0) }
            detector.observeHev(item, window.completedTunDelta)
        }
        sample(0, 0, 0)
        sample(15_000, 0, 0)
        detector.observeSmallProbeSuccess(1, 15_001)
        assertFalse(detector.isPartial)
        sample(30_000, 8192, 0)
        detector.observeSmallProbeSuccess(1, 30_001)
        assertTrue(detector.isPartial)
        sample(31_000, 8192, 512)
        assertFalse(detector.isPartial)
    }

    @Test fun uidStallWithoutTunnelTxIsNotPartial() {
        val detector = PartialConnectivityDetector()
        detector.observeSmallProbeSuccess(1, 0)
        detector.observeTraffic(1, 1, 0, 0, true)
        assertFalse(detector.isPartial)
    }

    @Test fun staleStallExpiresAndReceiveOnlyTrafficClearsIt() {
        val detector = PartialConnectivityDetector()
        detector.observeSmallProbeSuccess(1, 0)
        detector.observeTraffic(1, 1, 8192, 0, true)
        assertTrue(detector.isPartial)
        detector.observeSmallProbeSuccess(1, 100_000)
        assertFalse(detector.isPartial)
        detector.observeTraffic(1, 100_001, 8192, 0, true)
        assertTrue(detector.isPartial)
        detector.observeTraffic(1, 100_002, 0, 512, false)
        assertFalse(detector.isPartial)
    }


    @Test
    fun idleTrafficNeverTriggersPartialOrActiveProbe() {
        val detector = PartialConnectivityDetector()
        detector.observeSmallProbeSuccess(revision = 1L, nowMs = 10_000L)
        detector.observeTraffic(revision = 1L, nowMs = 20_000L, txBytesDelta = 0L, rxBytesDelta = 0L, stallSignal = false)
        assertFalse(detector.isPartial)
        assertFalse(detector.shouldRunActivePayloadProbe(revision = 1L, nowMs = 20_000L))
    }

    @Test
    fun detectsPartialWhen204SucceedsDuringStallAndEnforcesActiveProbeBudget() {
        val detector = PartialConnectivityDetector(minActiveIntervalMs = 300_000L)
        detector.observeSmallProbeSuccess(revision = 1L, nowMs = 10_000L)
        detector.observeTraffic(revision = 1L, nowMs = 12_000L, txBytesDelta = 12_000L, rxBytesDelta = 0L, stallSignal = true)
        assertTrue(detector.isPartial)
        assertTrue(detector.shouldRunActivePayloadProbe(revision = 1L, nowMs = 12_500L))
        // Повторная активная проба раньше 5 минут запрещена.
        assertFalse(detector.shouldRunActivePayloadProbe(revision = 1L, nowMs = 60_000L))

        detector.recordActivePayloadOutcome(revision = 1L, nowMs = 13_000L, success = false)
        assertEquals(DiagnosticCheckStatus.FAILED, detector.payloadStatus)
        assertTrue(detector.isPartial)

        // Входящий трафик снимает состояние частичной работы.
        detector.observeTraffic(revision = 1L, nowMs = 15_000L, txBytesDelta = 100L, rxBytesDelta = 4096L, stallSignal = false)
        assertFalse(detector.isPartial)
        assertEquals(DiagnosticCheckStatus.OK, detector.payloadStatus)

        // Спустя бюджет активная проба снова доступна после нового stall.
        detector.observeSmallProbeSuccess(revision = 1L, nowMs = 320_000L)
        detector.observeTraffic(revision = 1L, nowMs = 321_000L, txBytesDelta = 8192L, rxBytesDelta = 0L, stallSignal = true)
        assertTrue(detector.shouldRunActivePayloadProbe(revision = 1L, nowMs = 322_000L))
    }

    @Test
    fun networkRevisionChangeClearsPreviousPartialState() {
        val detector = PartialConnectivityDetector()
        detector.observeSmallProbeSuccess(revision = 1L, nowMs = 10_000L)
        detector.observeTraffic(revision = 1L, nowMs = 11_000L, txBytesDelta = 8192L, rxBytesDelta = 0L, stallSignal = true)
        assertTrue(detector.isPartial)
        detector.observeSmallProbeSuccess(revision = 2L, nowMs = 12_000L)
        assertFalse(detector.isPartial)
        assertEquals(DiagnosticCheckStatus.UNKNOWN, detector.payloadStatus)
    }
}
