package com.mirage.vpn.adaptive

import androidx.test.platform.app.InstrumentationRegistry
import com.mirage.vpn.BuildConfig
import com.mirage.vpn.data.AdaptiveFeatures
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.NullSpaceStorage
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.vpn.VpnStateSync
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveUiStateTest {

    @Test
    fun resetHistoryIncrementsGenerationAndFeatureFlagRespectsDebugGate() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals(BuildConfig.DEBUG, AdaptiveFeatures.enabled)
        assertEquals(1, AdaptiveFeatures.maxProbeSlots)
        assertEquals(setOf(StrategyId.BASE), AdaptiveFeatures.allowedStrategies)

        val original = NullSpaceStorage.readSettings(context)
        try {
            val beforeGen = original.adaptiveResetGeneration
            val afterReset = NullSpaceStorage.resetAdaptiveHistory(context)
            assertTrue(afterReset.adaptiveResetGeneration > beforeGen)
            assertEquals(original.selectedProfileId, afterReset.selectedProfileId)

            val runningVariant = VpnStatusSnapshot(
                state = VpnConnectionState.RUNNING,
                socksPort = 10808,
                adaptiveActive = true,
                adaptivePhase = AdaptivePhase.WATCH,
                strategy = StrategyId.TLS_RECORD_1,
            )
            assertTrue(VpnStateSync.needsBaseReturnAction(runningVariant, AppSettings(adaptiveRecovery = false)))
            assertFalse(VpnStateSync.needsBaseReturnAction(runningVariant.copy(strategy = StrategyId.BASE), AppSettings(adaptiveRecovery = true)))
        } finally {
            NullSpaceStorage.saveSettings(context, original)
        }
    }
}
