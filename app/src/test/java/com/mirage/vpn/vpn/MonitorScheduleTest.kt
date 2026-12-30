package com.mirage.vpn.vpn

import com.mirage.vpn.vpn.MonitorPowerState.*
import org.junit.Assert.*
import org.junit.Test

class MonitorScheduleTest {
    private val base = 15_000L

    @Test fun stableTrafficDefersToSixtySecondsAndIsReassessedAtBaseInterval() {
        assertEquals(base, adaptiveProbeDelayMs(base, 15_000L, false, INTERACTIVE, true))
        assertEquals(5_000L, adaptiveProbeDelayMs(base, 55_000L, false, INTERACTIVE, true))
        assertEquals(0L, adaptiveProbeDelayMs(base, 60_000L, false, INTERACTIVE, true))
        assertEquals(0L, adaptiveProbeDelayMs(base, 30_000L, false, INTERACTIVE, false))
    }

    @Test fun screenOffAndDozeDeferralsAreBounded() {
        assertEquals(45_000L, adaptiveProbeDelayMs(base, base, false, SCREEN_OFF, false))
        assertEquals(0L, adaptiveProbeDelayMs(base, 60_000L, false, SCREEN_OFF, false))
        assertEquals(67_000L, adaptiveProbeDelayMs(base, 113_000L, false, DOZE, false))
        assertEquals(0L, adaptiveProbeDelayMs(60_000L, 180_000L, false, DOZE, true))
    }

    @Test fun longIdleRespectsBaseRechecksAndExitIsUrgent() {
        for (elapsed in 15_000L..105_000L step 15_000L) {
            assertEquals(180_000L - elapsed, adaptiveProbeDelayMs(base, elapsed, false, DOZE, true))
        }
        assertEquals(1L, adaptiveProbeDelayMs(base, 179_999L, false, DOZE, false))
        assertEquals(0L, adaptiveProbeDelayMs(base, 180_000L, false, DOZE, false))
        assertEquals(0L, adaptiveProbeDelayMs(base, 10L, true, SCREEN_OFF, true))
        assertEquals(0L, adaptiveProbeDelayMs(base, null, false, DOZE, true))
    }

    @Test fun urgentEventsAndUnverifiedConnectionsAreNeverPostponed() {
        for (power in MonitorPowerState.entries) {
            assertEquals(0L, adaptiveProbeDelayMs(base, null, false, power, true))
            assertEquals(0L, adaptiveProbeDelayMs(base, 100L, true, power, true))
        }
    }

    @Test fun trafficEvidenceRequiresRecentProgressInBothDirections() {
        val activity = HevTrafficActivity()
        var evidence: HevActivityEvidence? = null
        for (i in 0L..10L) {
            evidence = activity.record(sample(i, tx = 200L * i, rx = 100L * i))
        }
        assertTrue(checkNotNull(evidence).isBidirectional(10_000L, 1, 1))
        assertFalse(evidence.isBidirectional(10_000L, 2, 1))
        assertFalse(evidence.isBidirectional(10_000L, 1, 2))
        assertFalse(evidence.isBidirectional(14_000L, 1, 1))
        for (i in 11L..16L) {
            evidence = activity.record(sample(i, tx = 200L * i, rx = 1_000L))
        }
        assertFalse(checkNotNull(evidence).isBidirectional(16_000L, 1, 1))
    }

    @Test fun resetsMissingCountersAndSamplingGapsStartFreshEvidence() {
        val replacements = listOf(
            sample(11, 0, 0),
            sample(11, 5_000, 5_000, revision = 2),
            sample(11, 5_000, 5_000, bridge = 2),
            sample(14, 5_000, 5_000),
        )
        for (replacement in replacements) {
            val activity = HevTrafficActivity()
            for (i in 0L..10L) activity.record(sample(i, 100L * i, 100L * i))
            val reset = checkNotNull(activity.record(replacement))
            assertFalse(reset.isBidirectional(replacement.atMs, checkNotNull(replacement.networkRevision), replacement.bridgeGeneration))
            assertNull(activity.record(replacement.copy(counters = null)))
        }
    }

    private fun sample(
        sec: Long,
        tx: Long,
        rx: Long,
        revision: Long = 1,
        bridge: Long = 1,
    ) = HevTrafficSample(sec * 1_000L, bridge, revision, TrafficCounters(tx, rx))
}
