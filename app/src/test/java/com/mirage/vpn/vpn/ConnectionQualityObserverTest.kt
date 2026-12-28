package com.mirage.vpn.vpn

import com.mirage.vpn.core.ProbeDestination.PRIMARY
import com.mirage.vpn.core.ProbeDestination.SECONDARY
import com.mirage.vpn.core.ProbeVerdict
import org.junit.Assert.*
import org.junit.Test

class ConnectionQualityObserverTest {
    @Test fun onlyConfirmedRepairOutcomeCountsOnceEvenWhenMilestoneAlreadyReported() {
        val observer = ConnectionQualityObserver()
        fun sample(verdict: ProbeVerdict, confirmed: Boolean = false) =
            observer.observeRound(1, 1000, verdict, confirmed, false, PRIMARY, null).recoverySucceeded
        assertNull(sample(ProbeVerdict.TRANSPORT, true))
        observer.verifyRepair(1)
        assertNull(sample(ProbeVerdict.TARGET))
        assertNull(sample(ProbeVerdict.TRANSPORT))
        assertEquals(false, sample(ProbeVerdict.TRANSPORT, true))
        assertNull(sample(ProbeVerdict.TRANSPORT, true))
        assertNull(sample(ProbeVerdict.SUCCESS))
        observer.verifyRepair(1)
        assertEquals(true, sample(ProbeVerdict.SUCCESS))
        assertNull(sample(ProbeVerdict.SUCCESS))
    }

    @Test fun cancelledReplacedOrRoamingAttemptCannotBeChargedToAnotherLink() {
        val observer = ConnectionQualityObserver()
        fun failure(o: ConnectionQualityObserver, rev: Long, roaming: Boolean = false) =
            o.observeRound(rev, 1000, ProbeVerdict.TRANSPORT, true, roaming, PRIMARY, null).recoverySucceeded
        observer.verifyRepair(1)
        assertNull(failure(observer, 2))
        observer.verifyRepair(2)
        assertNull(failure(observer, 2, roaming = true))
        assertNull(failure(observer, 2))
        observer.verifyRepair(2)
        assertNull(failure(ConnectionQualityObserver(), 2))
    }

    @Test fun historyKeepsOneConfirmationFailureAndRecoveryPerIncident() {
        val observer = ConnectionQualityObserver(connectStartedMs = 100)
        fun round(at: Long, verdict: ProbeVerdict, confirmed: Boolean = false) =
            observer.observeRound(1, at, verdict, confirmed, false, PRIMARY, 50)

        assertEquals(QualityObservation(QualityMilestone.VERIFIED, 900), round(1_000, ProbeVerdict.SUCCESS))
        assertEquals(QualityObservation(), round(2_000, ProbeVerdict.SUCCESS))
        assertEquals(QualityObservation(), round(3_000, ProbeVerdict.TARGET))
        assertEquals(QualityObservation(), round(4_000, ProbeVerdict.LOCAL))
        assertEquals(QualityObservation(warning = QualityWarning.TRANSPORT_MISS), round(5_000, ProbeVerdict.TRANSPORT))
        assertEquals(QualityObservation(QualityMilestone.PATH_UNAVAILABLE, 7_000), round(8_000, ProbeVerdict.TRANSPORT, true))
        assertEquals(QualityObservation(), round(9_000, ProbeVerdict.TRANSPORT, true))
        assertEquals(QualityObservation(QualityMilestone.RECOVERED, 2_000), round(10_000, ProbeVerdict.SUCCESS))
        assertEquals(QualityObservation(), round(11_000, ProbeVerdict.SUCCESS))
    }

    @Test fun rttWarningNeedsTwoSlowRoundsOnTheSameDestinationAndIsRateLimited() {
        val observer = ConnectionQualityObserver()
        fun success(at: Long, rtt: Long, secondary: Boolean = false) =
            observer.observeRound(1, at, ProbeVerdict.SUCCESS, false, false, if (secondary) SECONDARY else PRIMARY, rtt)

        repeat(3) { success(1_000L * it, 60) }
        assertNull(success(4_000, 300).warning)
        assertNull(success(5_000, 350, secondary = true).warning)
        assertNull(success(6_000, 300).warning)
        assertEquals(QualityWarning.RTT_RISE, success(7_000, 300).warning)
        assertNull(success(8_000, 400).warning)
        assertNull(success(9_000, 60).warning)
        assertNull(success(69_000, 300).warning)
        assertEquals(QualityWarning.RTT_RISE, success(70_000, 300).warning)
    }

    @Test fun networkChangesClearPreviousEvidenceAndStallWarningsAreOnlyObservational() {
        val observer = ConnectionQualityObserver(connectStartedMs = 0)
        assertNull(observer.observeStall(1, 200))
        observer.observeRound(1, 1_000, ProbeVerdict.SUCCESS, false, false, PRIMARY, 50)
        assertEquals(QualityWarning.TRAFFIC_STALL, observer.observeStall(1, 2_000))
        assertNull(observer.observeStall(1, 2_100))
        observer.observeRound(1, 4_000, ProbeVerdict.TRANSPORT, true, false, PRIMARY, null)
        assertNull(observer.observeStall(2, 4_100))
        assertEquals(
            QualityObservation(QualityMilestone.VERIFIED),
            observer.observeRound(2, 5_000, ProbeVerdict.SUCCESS, false, true, PRIMARY, 300),
        )
        assertNull(observer.observeRound(3, 6_000, ProbeVerdict.TRANSPORT, false, true, PRIMARY, null).warning)
    }

    @Test fun longSamplingGapDiscardsLatencyBaseline() {
        val observer = ConnectionQualityObserver()
        fun success(at: Long, rtt: Long) =
            observer.observeRound(1, at, ProbeVerdict.SUCCESS, false, false, PRIMARY, rtt)
        repeat(3) { success(1_000L * it, 60) }
        success(4_000, 300)
        assertNull(success(305_000, 300).warning)
        assertNull(success(306_000, 300).warning)
    }
}
