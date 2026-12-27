package com.mirage.vpn.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveMtuPolicyTest {

    @Test
    fun adaptiveMtuIsAlwaysDisabledByDefaultAndForbiddenInRelease() {
        assertFalse(AdaptiveMtuPolicy.adaptiveMtuExperimentalEnabled)
        assertFalse(
            AdaptiveMtuPolicy.isAutoMtuAllowed(
                isDebugBuild = false,
                experimentalFlag = true,
                userManualMtuSet = false,
                userConsentGranted = true,
                activeTunRunning = false,
            ),
        )
        assertFalse(
            AdaptiveMtuPolicy.isAutoMtuAllowed(
                isDebugBuild = true,
                experimentalFlag = true,
                userManualMtuSet = true,
                userConsentGranted = true,
                activeTunRunning = false,
            ),
        )
        assertFalse(
            AdaptiveMtuPolicy.isAutoMtuAllowed(
                isDebugBuild = true,
                experimentalFlag = true,
                userManualMtuSet = false,
                userConsentGranted = true,
                activeTunRunning = true,
            ),
        )
        assertTrue(
            AdaptiveMtuPolicy.isAutoMtuAllowed(
                isDebugBuild = true,
                experimentalFlag = true,
                userManualMtuSet = false,
                userConsentGranted = true,
                activeTunRunning = false,
            ),
        )
    }

    @Test
    fun enforcesIpv6FloorOf1280AndSafeStepDown() {
        assertEquals(1280, AdaptiveMtuPolicy.safeClamp(1200, ipv6Enabled = true))
        assertEquals(1200, AdaptiveMtuPolicy.safeClamp(1100, ipv6Enabled = false))
        assertEquals(1500, AdaptiveMtuPolicy.safeClamp(1600, ipv6Enabled = true))

        assertEquals(1280, AdaptiveMtuPolicy.recommendedNextLowerMtu(1340, ipv6Enabled = true))
        assertNull(AdaptiveMtuPolicy.recommendedNextLowerMtu(1280, ipv6Enabled = true))
        assertEquals(1240, AdaptiveMtuPolicy.recommendedNextLowerMtu(1280, ipv6Enabled = false))
        assertEquals(1200, AdaptiveMtuPolicy.recommendedNextLowerMtu(1240, ipv6Enabled = false))
        assertNull(AdaptiveMtuPolicy.recommendedNextLowerMtu(1200, ipv6Enabled = false))
    }

    @Test
    fun slowDownloadNeverTriggersMtuBlackholeAndRequiresRepeatedConfirmedStalls() {
        val slowOnly = MtuDiagnosticEvaluator.evaluate(
            MtuDiagnosticEvidence(
                coreHealthy = true, dnsOk = true, tlsOk = true,
                smallProbesSucceeded = 4, largePayloadStalls = 3,
                activeTxObserved = true, slowDownloadOnly = true,
            ),
        )
        assertEquals(MtuDiagnosticVerdict.NO_ISSUE, slowOnly)

        val brokenDns = MtuDiagnosticEvaluator.evaluate(
            MtuDiagnosticEvidence(
                coreHealthy = true, dnsOk = false, tlsOk = true,
                smallProbesSucceeded = 2, largePayloadStalls = 2,
                activeTxObserved = true,
            ),
        )
        assertEquals(MtuDiagnosticVerdict.INSUFFICIENT_EVIDENCE, brokenDns)

        val singleStall = MtuDiagnosticEvaluator.evaluate(
            MtuDiagnosticEvidence(
                coreHealthy = true, dnsOk = true, tlsOk = true,
                smallProbesSucceeded = 2, largePayloadStalls = 1,
                activeTxObserved = true,
            ),
        )
        assertEquals(MtuDiagnosticVerdict.NO_ISSUE, singleStall)

        val confirmed = MtuDiagnosticEvaluator.evaluate(
            MtuDiagnosticEvidence(
                coreHealthy = true, dnsOk = true, tlsOk = true,
                smallProbesSucceeded = 3, largePayloadStalls = 2,
                activeTxObserved = true,
            ),
        )
        assertEquals(MtuDiagnosticVerdict.SUSPECTED_BLACKHOLE, confirmed)
    }
}
