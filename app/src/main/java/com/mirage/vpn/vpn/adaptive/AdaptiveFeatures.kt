package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.BuildConfig
import com.mirage.vpn.data.AdaptiveFeatures

/**
 * Runtime feature switches for adaptive recovery integration in `:vpn`.
 *
 * User-facing adaptive mode remains closed (`AdaptiveFeatures.enabled == false`).
 * The debug-only dry-run switch enables card 08a search-without-switch testing
 * (`WouldSwitch`) and is unreachable in release builds (`BuildConfig.DEBUG == false`).
 */
internal object AdaptiveRuntimeFeatures {
    const val MAX_PROBE_SLOTS: Int = AdaptiveFeatures.maxProbeSlots

    val enabled: Boolean
        get() = AdaptiveFeatures.enabled

    val automaticNativeHy2Enabled: Boolean
        get() = AdaptiveFeatures.automaticNativeHy2Enabled

    @Volatile
    private var debugDryRunSearchOverride: Boolean = false

    @Volatile
    private var debugTestSwitchOverride: Boolean = false

    @Volatile
    private var debugMaxProbeSlotsOverride: Int? = null

    val maxProbeSlots: Int
        get() = if (BuildConfig.DEBUG) {
            (debugMaxProbeSlotsOverride ?: AdaptiveFeatures.maxProbeSlots).coerceIn(1, 2)
        } else {
            AdaptiveFeatures.maxProbeSlots.coerceIn(1, 2)
        }

    val isDryRunSearchEnabled: Boolean
        get() = BuildConfig.DEBUG && debugDryRunSearchOverride

    val isTestSwitchEnabled: Boolean
        get() = BuildConfig.DEBUG && debugTestSwitchOverride

    val isAdaptiveRuntimeEnabled: Boolean
        get() = AdaptiveFeatures.enabled || isDryRunSearchEnabled || isTestSwitchEnabled

    /**
     * When true, `AdaptiveController` emits `WouldSwitch` instead of `Admit`.
     * Explicit dry-run override always forces `WouldSwitch` for 08a tests; otherwise real
     * switching is permitted when user-facing `AdaptiveFeatures.enabled` or `isTestSwitchEnabled` is true.
     */
    val isDryRunSwitch: Boolean
        get() = isDryRunSearchEnabled || (!AdaptiveFeatures.enabled && !isTestSwitchEnabled)

    fun setDryRunSearchForTest(enabled: Boolean) {
        if (BuildConfig.DEBUG) {
            debugDryRunSearchOverride = enabled
        }
    }

    fun setTestSwitchForTest(enabled: Boolean) {
        if (BuildConfig.DEBUG) {
            debugTestSwitchOverride = enabled
        }
    }

    fun setMaxProbeSlotsForTest(slots: Int?) {
        if (BuildConfig.DEBUG) {
            debugMaxProbeSlotsOverride = slots?.coerceIn(1, 2)
        }
    }
}
