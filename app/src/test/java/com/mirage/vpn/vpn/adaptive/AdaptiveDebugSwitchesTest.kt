package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.data.ADAPTIVE_CONSENT_SCHEMA_VERSION
import com.mirage.vpn.data.AdaptiveFeatures
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.LibraryJsonCodec
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.data.hasAutoNativeHy2Consent
import com.mirage.vpn.data.hasDualSlotConsent
import com.mirage.vpn.data.hasExperimentsConsent
import com.mirage.vpn.data.withAutoNativeHy2Consent
import com.mirage.vpn.data.withDualSlotConsent
import com.mirage.vpn.data.withExperimentsConsent
import com.mirage.vpn.vpn.VpnStateSync
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B-14 acceptance unit tests for independent DEBUG switches:
 * - Exact UI list: E1, E2, E3, E5, E5b (excludes E4, E4b, E6, E7, REALITY).
 * - Hidden when BASE (adaptiveRecovery) is OFF or in release builds.
 * - Legacy true flags without consent schema version grant no activation.
 * - Independent toggle, round-trip persistence (rotation / re-entry), and rollback of each flag.
 */
class AdaptiveDebugSwitchesTest {

    @Test
    fun debugUiListIsExactlyE1E2E3E5E5bAndExcludesOthers() {
        assertEquals(
            setOf(
                StrategyId.TLS_RECORD_1,
                StrategyId.TCP_WRITE_1,
                StrategyId.TLS_FP_FIREFOX,
                StrategyId.GECKO_XRAY,
                StrategyId.HY2_NO_PARROT,
            ),
            AdaptiveRuntimeFeatures.debugUiExperimentalStrategies,
        )
        assertFalse(StrategyId.DNS_V4 in AdaptiveRuntimeFeatures.debugUiExperimentalStrategies)
        assertFalse(StrategyId.DNS_V6 in AdaptiveRuntimeFeatures.debugUiExperimentalStrategies)
        assertFalse(StrategyId.CHAIN_LAB in AdaptiveRuntimeFeatures.debugUiExperimentalStrategies)
        assertFalse(StrategyId.BASE in AdaptiveRuntimeFeatures.debugUiExperimentalStrategies)

        // B-12 field allowlist remains strictly E1–E3.
        assertEquals(
            setOf(StrategyId.TLS_RECORD_1, StrategyId.TCP_WRITE_1, StrategyId.TLS_FP_FIREFOX),
            AdaptiveRuntimeFeatures.debugFieldExperimentalStrategies,
        )
        assertFalse(AdaptiveFeatures.showExperimentsSetting)
    }

    @Test
    fun debugControlsHiddenWhenOffOrInRelease() {
        val off = AppSettings(adaptiveRecovery = false)
        val on = AppSettings(adaptiveRecovery = true)

        assertFalse(AdaptiveRuntimeFeatures.canShowDebugControls(isDebugBuild = false, settings = off))
        assertFalse(AdaptiveRuntimeFeatures.canShowDebugControls(isDebugBuild = false, settings = on))
        assertFalse(AdaptiveRuntimeFeatures.canShowDebugControls(isDebugBuild = true, settings = off))
        assertTrue(AdaptiveRuntimeFeatures.canShowDebugControls(isDebugBuild = true, settings = on))
    }

    @Test
    fun legacyTrueWithoutVersionDoesNotActivateOrPrecheckAnySwitch() {
        val legacy = AppSettings(
            adaptiveRecovery = true,
            adaptiveConsentVersion = 0,
            adaptiveDualSlotConsent = true,
            adaptiveAutoNativeHy2Consent = true,
            adaptiveExperimentsConsent = true,
            adaptiveExperiments = true,
        )
        assertFalse(legacy.hasDualSlotConsent())
        assertFalse(legacy.hasAutoNativeHy2Consent())
        assertFalse(legacy.hasExperimentsConsent())

        // Enabling one switch from legacy clears all stale unversioned flags.
        val dualOnly = legacy.withDualSlotConsent(true)
        assertEquals(ADAPTIVE_CONSENT_SCHEMA_VERSION, dualOnly.adaptiveConsentVersion)
        assertTrue(dualOnly.hasDualSlotConsent())
        assertFalse(dualOnly.hasAutoNativeHy2Consent())
        assertFalse(dualOnly.hasExperimentsConsent())
        assertFalse(dualOnly.adaptiveExperiments)

        val nativeOnly = legacy.withAutoNativeHy2Consent(true)
        assertEquals(ADAPTIVE_CONSENT_SCHEMA_VERSION, nativeOnly.adaptiveConsentVersion)
        assertFalse(nativeOnly.hasDualSlotConsent())
        assertTrue(nativeOnly.hasAutoNativeHy2Consent())
        assertFalse(nativeOnly.hasExperimentsConsent())
        assertFalse(nativeOnly.adaptiveExperiments)

        val expOnly = legacy.withExperimentsConsent(true)
        assertEquals(ADAPTIVE_CONSENT_SCHEMA_VERSION, expOnly.adaptiveConsentVersion)
        assertFalse(expOnly.hasDualSlotConsent())
        assertFalse(expOnly.hasAutoNativeHy2Consent())
        assertTrue(expOnly.hasExperimentsConsent())
        assertTrue(expOnly.adaptiveExperiments)
    }

    @Test
    fun independentToggleRoundTripAndRollbackOfEachFlag() {
        val allOn = AppSettings(adaptiveRecovery = true)
            .withDualSlotConsent(true)
            .withAutoNativeHy2Consent(true)
            .withExperimentsConsent(true)

        val encoded = LibraryJsonCodec.serializeSettings(allOn, includeRuntimeTimestamps = true)
        val (restored, _) = LibraryJsonCodec.parseSettings(encoded, false, includeRuntimeTimestamps = true)
        assertEquals(allOn, restored)
        assertTrue(restored.hasDualSlotConsent())
        assertTrue(restored.hasAutoNativeHy2Consent())
        assertTrue(restored.hasExperimentsConsent())

        // Rollback dual-slot only.
        val noDual = restored.withDualSlotConsent(false)
        assertFalse(noDual.hasDualSlotConsent())
        assertTrue(noDual.hasAutoNativeHy2Consent())
        assertTrue(noDual.hasExperimentsConsent())
        assertEquals(
            1,
            AdaptiveEffectivePolicy.resolve(noDual, isDebugBuild = true, configuredMaxSlots = 2).maxProbeSlots,
        )
        assertTrue(
            AdaptiveEffectivePolicy.resolve(noDual, isDebugBuild = true, nativeHy2GateEnabled = true).autoNativeHy2Allowed,
        )
        assertTrue(
            AdaptiveEffectivePolicy.resolve(noDual, isDebugBuild = true).experimentsAllowed,
        )

        // Rollback auto-native-hy2 only.
        val noNative = restored.withAutoNativeHy2Consent(false)
        assertTrue(noNative.hasDualSlotConsent())
        assertFalse(noNative.hasAutoNativeHy2Consent())
        assertTrue(noNative.hasExperimentsConsent())
        assertEquals(
            2,
            AdaptiveEffectivePolicy.resolve(noNative, isDebugBuild = true, configuredMaxSlots = 2).maxProbeSlots,
        )
        assertFalse(
            AdaptiveEffectivePolicy.resolve(noNative, isDebugBuild = true, nativeHy2GateEnabled = true).autoNativeHy2Allowed,
        )
        assertTrue(
            AdaptiveEffectivePolicy.resolve(noNative, isDebugBuild = true).experimentsAllowed,
        )

        // Rollback experiments only.
        val noExp = restored.withExperimentsConsent(false)
        assertTrue(noExp.hasDualSlotConsent())
        assertTrue(noExp.hasAutoNativeHy2Consent())
        assertFalse(noExp.hasExperimentsConsent())
        assertFalse(noExp.adaptiveExperiments)
        assertFalse(
            AdaptiveEffectivePolicy.resolve(noExp, isDebugBuild = true).experimentsAllowed,
        )
        val runningExp = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            socksPort = 10808,
            strategy = StrategyId.TLS_RECORD_1,
        )
        assertTrue(VpnStateSync.needsBaseReturnAction(runningExp, noExp))

        // Turning BASE off hides DEBUG controls and disables all effective permissions immediately.
        val baseOff = restored.copy(adaptiveRecovery = false)
        assertFalse(AdaptiveRuntimeFeatures.canShowDebugControls(isDebugBuild = true, settings = baseOff))
        val offPolicy = AdaptiveEffectivePolicy.resolve(
            baseOff,
            isDebugBuild = true,
            configuredMaxSlots = 2,
            nativeHy2GateEnabled = true,
        )
        assertFalse(offPolicy.adaptiveRecovery)
        assertFalse(offPolicy.dualSlotAllowed)
        assertEquals(1, offPolicy.maxProbeSlots)
        assertFalse(offPolicy.autoNativeHy2Allowed)
        assertFalse(offPolicy.experimentsAllowed)
        assertTrue(VpnStateSync.needsBaseReturnAction(runningExp, baseOff))
    }
}
