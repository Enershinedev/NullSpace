package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.BuildConfig
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.withAutoNativeHy2Consent
import com.mirage.vpn.data.withDualSlotConsent
import com.mirage.vpn.data.withExperimentsConsent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleasePolicyTest {
    @Test
    fun realReleaseIgnoresAllDebugOverridesAndPersistedConsents() {
        assertFalse(BuildConfig.DEBUG)
        val settings = AppSettings(adaptiveRecovery = true)
            .withDualSlotConsent(true).withAutoNativeHy2Consent(true).withExperimentsConsent(true)
        with(AdaptiveRuntimeFeatures) {
            setDryRunSearchForTest(true)
            setTestSwitchForTest(true)
            setMaxProbeSlotsForTest(2)
            setAutomaticNativeHy2ForTest(true)
            setAutomaticNativeNonBaseForTest(true)
            setTlsRecordForTest(true)
            setTcpWriteForTest(true)
            setTlsFpFirefoxForTest(true)
            setGeckoXrayForTest(true)
            setHy2NoParrotForTest(true)
            setAllowEndpointDnsForTest(true)
            setHappyEyeballsLabForTest(true)
            setPayloadProbeLabForTest(true)
            setChainLabForTest(true)
            assertFalse(allowEndpointDns)
            assertFalse(isHappyEyeballsLabEnabled)
            assertFalse(isPayloadProbeLabEnabled)
            assertFalse(isChainLabEnabled)
            assertFalse(isAdaptiveRuntimeEnabled)
            assertFalse(automaticNativeHy2Enabled)
            assertFalse(automaticNativeNonBaseEnabled)
            assertTrue(activeExperimentalStrategies.isEmpty())
            assertEquals(1, maxProbeSlots)
            assertEquals(listOf(StrategyId.BASE), StrategyId.entries.filter { isStrategyEnabled(it, settings) })
        }
        val policy = AdaptiveEffectivePolicy.resolve(settings)
        assertFalse(policy.adaptiveRecovery)
        assertFalse(policy.experimentsAllowed)
        assertFalse(policy.dualSlotAllowed)
        assertFalse(policy.autoNativeHy2Allowed)
    }
}
