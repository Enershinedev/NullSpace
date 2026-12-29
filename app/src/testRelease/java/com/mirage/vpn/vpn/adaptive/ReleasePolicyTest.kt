package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.BuildConfig
import com.mirage.vpn.data.AdaptiveFeatures
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.withAutoNativeHy2Consent
import com.mirage.vpn.data.withDualSlotConsent
import com.mirage.vpn.data.withExperimentsConsent
import com.mirage.vpn.ui.ConnectionSettingsLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleasePolicyTest {
    @Test
    fun realReleaseEnablesOptInBaseOnlyAndIgnoresAllDebugOverridesAndConsents() {
        assertFalse(BuildConfig.DEBUG)
        assertTrue(AdaptiveFeatures.enabled)
        assertFalse(AppSettings().adaptiveRecovery)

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
            assertFalse(isDryRunSearchEnabled)
            assertFalse(isTestSwitchEnabled)
            assertFalse(isDryRunSwitch)
            assertTrue(isAdaptiveRuntimeEnabled)
            assertFalse(automaticNativeHy2Enabled)
            assertFalse(automaticNativeNonBaseEnabled)
            assertTrue(activeExperimentalStrategies.isEmpty())
            assertEquals(1, maxProbeSlots)
            assertEquals(listOf(StrategyId.BASE), StrategyId.entries.filter { isStrategyEnabled(it, settings) })
        }

        // Default settings remain opt-in OFF in Release.
        val defaultPolicy = AdaptiveEffectivePolicy.resolve(AppSettings())
        assertFalse(defaultPolicy.adaptiveRecovery)
        assertFalse(defaultPolicy.experimentsAllowed)
        assertFalse(defaultPolicy.dualSlotAllowed)
        assertFalse(defaultPolicy.autoNativeHy2Allowed)
        assertEquals(1, defaultPolicy.maxProbeSlots)

        // Opt-in adaptiveRecovery enables BASE (1 slot), while persisted Debug consents stay hard-blocked.
        val policy = AdaptiveEffectivePolicy.resolve(settings)
        assertTrue(policy.adaptiveRecovery)
        assertFalse(policy.experimentsAllowed)
        assertFalse(policy.dualSlotAllowed)
        assertFalse(policy.autoNativeHy2Allowed)
        assertFalse(policy.autoNativeNonBaseAllowed)
        assertEquals(1, policy.maxProbeSlots)
        assertEquals(listOf(StrategyId.BASE), StrategyId.entries.filter { policy.isStrategyAllowed(it, requireAdaptiveRecovery = true) })

        // AdaptivePolicySnapshot.toEffectivePolicy must agree identically with AdaptiveEffectivePolicy.resolve.
        val snapPolicy = AdaptivePolicySnapshot.capture(settings).toEffectivePolicy()
        assertEquals(policy, snapPolicy)

        // Release UI shows stable adaptive recovery section, but hides Debug-only controls.
        val ui = ConnectionSettingsLogic.buildUiState(settings = settings)
        assertTrue(ui.showAdaptiveSection)
        assertFalse(ui.showDebugControls)
        assertFalse(ui.showReleaseExperimentsSetting)
    }
}
