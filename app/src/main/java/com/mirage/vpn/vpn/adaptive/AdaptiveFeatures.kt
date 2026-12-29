package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.BuildConfig
import com.mirage.vpn.data.ADAPTIVE_CONSENT_SCHEMA_VERSION
import com.mirage.vpn.data.AdaptiveFeatures
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.hasAutoNativeHy2Consent
import com.mirage.vpn.data.hasDualSlotConsent
import com.mirage.vpn.data.hasExperimentsConsent

/**
 * Runtime feature switches for adaptive recovery integration in `:vpn`.
 *
 * Card 12 acceptance decision:
 * - BASE (1 slot): remains gated to `BuildConfig.DEBUG` (`AdaptiveFeatures.enabled`) until
 *   on-device (`D`) and stand/field (`P`) measurements pass.
 * - Second slot (`:adaptive1`): remains disabled (`AdaptiveFeatures.maxProbeSlots = 1`) until
 *   30 paired arm64 trials (>= 20% p95 reduction) and PSS limits pass.
 * - Automatic `NATIVE_HY2`: remains disabled (`automaticNativeHy2Enabled = false`) until orphan
 *   child termination on parent `SIGKILL` is verified on stand.
 */
internal object AdaptiveRuntimeFeatures {
    const val MAX_PROBE_SLOTS: Int = AdaptiveFeatures.maxProbeSlots

    val enabled: Boolean
        get() = AdaptiveFeatures.enabled

    @Volatile
    private var debugAutoNativeHy2Override: Boolean? = null

    @Volatile
    private var debugAutoNativeNonBaseOverride: Boolean? = null

    val automaticNativeHy2Enabled: Boolean
        get() = if (BuildConfig.DEBUG) {
            debugAutoNativeHy2Override ?: AdaptiveFeatures.automaticNativeHy2Enabled
        } else {
            AdaptiveFeatures.automaticNativeHy2Enabled
        }

    val automaticNativeNonBaseEnabled: Boolean
        get() = if (BuildConfig.DEBUG) {
            debugAutoNativeNonBaseOverride ?: AdaptiveFeatures.automaticNativeNonBaseEnabled
        } else {
            AdaptiveFeatures.automaticNativeNonBaseEnabled
        }

    @Volatile
    private var debugDryRunSearchOverride: Boolean = false

    @Volatile
    private var debugTestSwitchOverride: Boolean = false

    @Volatile
    private var debugMaxProbeSlotsOverride: Int? = null

    @Volatile
    private var debugTlsRecordEnabled: Boolean = false

    @Volatile
    private var debugTcpWriteEnabled: Boolean = false

    @Volatile
    private var debugTlsFpFirefoxEnabled: Boolean = false

    /**
     * E4: explicit local DEBUG switch for resolving VPN entry domain via Android system DnsResolver.
     * Disabled by default because querying the system resolver discloses the VPN entry hostname to
     * the underlying network DNS resolver (spec 13, E4).
     */
    @Volatile
    private var debugAllowEndpointDns: Boolean = false

    /**
     * E4b: isolated DEBUG lab switch for Xray built-in Happy Eyeballs (not added to general strategy list).
     */
    @Volatile
    private var debugHappyEyeballsLabEnabled: Boolean = false

    /**
     * E5: isolated DEBUG switch for Gecko obfuscation over Xray Hy2 (salamander with packetSize 512-1200).
     */
    @Volatile
    private var debugGeckoXrayEnabled: Boolean = false

    /**
     * E5b: isolated DEBUG switch for disabling Chrome QUIC parroting (`disableChromeParrot = true`)
     * separately for native Hy2 (`quic.disableChromeParrot`) and Xray Hy2 (`quicParams.disableChromeParrot`).
     */
    @Volatile
    private var debugHy2NoParrotEnabled: Boolean = false

    /**
     * E6: isolated DEBUG lab switch for 64 KiB payload probe tests (no public default target, no auto-switch).
     */
    @Volatile
    private var debugPayloadProbeLabEnabled: Boolean = false

    /**
     * E7: isolated DEBUG lab switch for explicit owner-selected Xray A->B chain tests.
     * Never added to general strategies or user subscriptions (spec 13, E7).
     */
    @Volatile
    private var debugChainLabEnabled: Boolean = false

    val isTlsRecordEnabled: Boolean
        get() = BuildConfig.DEBUG && debugTlsRecordEnabled

    val isTcpWriteEnabled: Boolean
        get() = BuildConfig.DEBUG && debugTcpWriteEnabled

    val isTlsFpFirefoxEnabled: Boolean
        get() = BuildConfig.DEBUG && debugTlsFpFirefoxEnabled

    val allowEndpointDns: Boolean
        get() = BuildConfig.DEBUG && debugAllowEndpointDns

    val isHappyEyeballsLabEnabled: Boolean
        get() = BuildConfig.DEBUG && debugHappyEyeballsLabEnabled

    val isGeckoXrayEnabled: Boolean
        get() = BuildConfig.DEBUG && debugGeckoXrayEnabled

    val isHy2NoParrotEnabled: Boolean
        get() = BuildConfig.DEBUG && debugHy2NoParrotEnabled

    val isPayloadProbeLabEnabled: Boolean
        get() = BuildConfig.DEBUG && debugPayloadProbeLabEnabled

    val isChainLabEnabled: Boolean
        get() = BuildConfig.DEBUG && debugChainLabEnabled

    /**
     * Limited DEBUG field-test allowlist (B-12): E1–E3 only.
     * E4/E4b/E5/E5b/E6/E7 remain excluded.
     */
    val debugFieldExperimentalStrategies: Set<StrategyId> = setOf(
        StrategyId.TLS_RECORD_1,
        StrategyId.TCP_WRITE_1,
        StrategyId.TLS_FP_FIREFOX,
    )

    /**
     * Exact strategy list surfaced in DEBUG settings (B-14): E1, E2, E3, E5, E5b.
     * Explicitly excludes E4 (DNS_V4/DNS_V6), E4b, E6, E7 (CHAIN_LAB), and REALITY.
     * Note: E5/E5b still enforce B-13 runtime/engine gates when projected or admitted.
     */
    val debugUiExperimentalStrategies: Set<StrategyId> = setOf(
        StrategyId.TLS_RECORD_1,
        StrategyId.TCP_WRITE_1,
        StrategyId.TLS_FP_FIREFOX,
        StrategyId.GECKO_XRAY,
        StrategyId.HY2_NO_PARROT,
    )

    fun canShowDebugControls(isDebugBuild: Boolean, settings: AppSettings): Boolean =
        isDebugBuild && settings.adaptiveRecovery

    val activeExperimentalStrategies: Set<StrategyId>
        get() = buildSet {
            if (isTlsRecordEnabled) add(StrategyId.TLS_RECORD_1)
            if (isTcpWriteEnabled) add(StrategyId.TCP_WRITE_1)
            if (isTlsFpFirefoxEnabled) add(StrategyId.TLS_FP_FIREFOX)
            if (allowEndpointDns) {
                add(StrategyId.DNS_V4)
                add(StrategyId.DNS_V6)
            }
            if (isGeckoXrayEnabled) add(StrategyId.GECKO_XRAY)
            if (isHy2NoParrotEnabled) add(StrategyId.HY2_NO_PARROT)
        }

    fun isUserAdaptiveAllowed(isDebugBuild: Boolean, settings: AppSettings): Boolean =
        AdaptiveFeatures.enabled && settings.adaptiveRecovery

    fun isDualSlotAllowed(
        isDebugBuild: Boolean,
        settings: AppSettings,
        configuredMaxSlots: Int = maxProbeSlots,
    ): Boolean = isDebugBuild &&
        settings.adaptiveRecovery &&
        configuredMaxSlots >= 2 &&
        settings.hasDualSlotConsent()

    fun isAutoNativeHy2Allowed(
        isDebugBuild: Boolean,
        settings: AppSettings,
        gateEnabled: Boolean = automaticNativeHy2Enabled,
    ): Boolean = isDebugBuild &&
        settings.adaptiveRecovery &&
        gateEnabled &&
        settings.hasAutoNativeHy2Consent()

    fun isStrategyAllowedForBuild(
        isDebugBuild: Boolean,
        strategy: StrategyId,
        settings: AppSettings,
        labOverrides: Set<StrategyId> = activeExperimentalStrategies,
    ): Boolean {
        if (strategy in AdaptiveFeatures.allowedStrategies) return true
        if (settings.hasExperimentsConsent() && strategy in AdaptiveFeatures.approvedExperiments) return true
        if (isDebugBuild &&
            settings.adaptiveRecovery &&
            settings.hasExperimentsConsent() &&
            strategy in debugFieldExperimentalStrategies
        ) {
            return true
        }
        return isDebugBuild && strategy in labOverrides
    }

    fun isStrategyEnabled(strategy: StrategyId): Boolean =
        isStrategyAllowedForBuild(
            isDebugBuild = BuildConfig.DEBUG,
            strategy = strategy,
            settings = AppSettings(),
        )

    fun isStrategyEnabled(strategy: StrategyId, settings: AppSettings): Boolean =
        isStrategyAllowedForBuild(
            isDebugBuild = BuildConfig.DEBUG,
            strategy = strategy,
            settings = settings,
        )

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

    fun setAutomaticNativeHy2ForTest(enabled: Boolean?) {
        if (BuildConfig.DEBUG) {
            debugAutoNativeHy2Override = enabled
        }
    }

    fun setAutomaticNativeNonBaseForTest(enabled: Boolean?) {
        if (BuildConfig.DEBUG) {
            debugAutoNativeNonBaseOverride = enabled
        }
    }

    fun setTlsRecordForTest(enabled: Boolean) {
        if (BuildConfig.DEBUG) {
            debugTlsRecordEnabled = enabled
        }
    }

    fun setTcpWriteForTest(enabled: Boolean) {
        if (BuildConfig.DEBUG) {
            debugTcpWriteEnabled = enabled
        }
    }

    fun setTlsFpFirefoxForTest(enabled: Boolean) {
        if (BuildConfig.DEBUG) {
            debugTlsFpFirefoxEnabled = enabled
        }
    }

    fun setAllowEndpointDnsForTest(enabled: Boolean) {
        if (BuildConfig.DEBUG) {
            debugAllowEndpointDns = enabled
        }
    }

    fun setHappyEyeballsLabForTest(enabled: Boolean) {
        if (BuildConfig.DEBUG) {
            debugHappyEyeballsLabEnabled = enabled
        }
    }

    fun setGeckoXrayForTest(enabled: Boolean) {
        if (BuildConfig.DEBUG) {
            debugGeckoXrayEnabled = enabled
        }
    }

    fun setHy2NoParrotForTest(enabled: Boolean) {
        if (BuildConfig.DEBUG) {
            debugHy2NoParrotEnabled = enabled
        }
    }

    fun setPayloadProbeLabForTest(enabled: Boolean) {
        if (BuildConfig.DEBUG) {
            debugPayloadProbeLabEnabled = enabled
        }
    }

    fun setChainLabForTest(enabled: Boolean) {
        if (BuildConfig.DEBUG) {
            debugChainLabEnabled = enabled
        }
    }
}

/**
 * Single effective adaptive policy shared across planner, worker (`:adaptiveN`),
 * projector (`StrategyProjector` / `AdaptivePlan`), and adopt (`AdaptiveDecision` / `CoreVpnService`).
 *
 * Combines versioned user consents (B-06) with build/runtime gates so all processes
 * make identical allow/deny decisions for every flag and strategy.
 */
internal data class AdaptiveEffectivePolicy(
    val adaptiveRecovery: Boolean,
    val autoFailoverEnabled: Boolean,
    val adaptiveOtherGroups: Boolean,
    val adaptiveRemember: Boolean,
    val adaptiveCarrierHint: Boolean,
    val experimentsAllowed: Boolean,
    val dualSlotAllowed: Boolean,
    val autoNativeHy2Allowed: Boolean,
    val autoNativeNonBaseAllowed: Boolean = false,
    val hy2ViaXray: Boolean,
    val resetGeneration: Long,
    val maxProbeSlots: Int,
) {
    fun isStrategyAllowed(
        strategy: StrategyId,
        isDebugBuild: Boolean = BuildConfig.DEBUG,
        labOverrides: Set<StrategyId> = AdaptiveRuntimeFeatures.activeExperimentalStrategies,
        requireAdaptiveRecovery: Boolean = false,
    ): Boolean {
        if (requireAdaptiveRecovery && !adaptiveRecovery) return false
        if (strategy in AdaptiveFeatures.allowedStrategies) return true
        if (experimentsAllowed && strategy in AdaptiveFeatures.approvedExperiments) return true
        if (isDebugBuild &&
            experimentsAllowed &&
            strategy in AdaptiveRuntimeFeatures.debugFieldExperimentalStrategies
        ) {
            return true
        }
        return isDebugBuild && strategy in labOverrides
    }

    fun isEngineAllowed(engineKind: EngineKind): Boolean =
        engineKind != EngineKind.NATIVE_HY2 || autoNativeHy2Allowed

    fun isEngineAllowedForStrategy(engineKind: EngineKind, strategy: StrategyId): Boolean {
        if (engineKind != EngineKind.NATIVE_HY2) return true
        if (!autoNativeHy2Allowed) return false
        return strategy == StrategyId.BASE || autoNativeNonBaseAllowed
    }

    fun isProfileScopeAllowed(
        targetProfileId: String,
        targetGroupId: String,
        activeProfileId: String,
        rootGroupId: String,
    ): Boolean {
        if (targetProfileId == activeProfileId) return true
        if (!autoFailoverEnabled) return false
        if (targetGroupId != rootGroupId && !adaptiveOtherGroups) return false
        return true
    }

    fun applyTo(settings: AppSettings): AppSettings {
        val anyConsent = experimentsAllowed || dualSlotAllowed || autoNativeHy2Allowed
        return settings.copy(
            adaptiveRecovery = adaptiveRecovery,
            autoFailoverEnabled = autoFailoverEnabled,
            adaptiveOtherGroups = adaptiveOtherGroups,
            adaptiveRemember = adaptiveRemember,
            adaptiveCarrierHint = adaptiveCarrierHint,
            adaptiveExperiments = experimentsAllowed,
            adaptiveConsentVersion = if (anyConsent) ADAPTIVE_CONSENT_SCHEMA_VERSION else 0,
            adaptiveDualSlotConsent = dualSlotAllowed,
            adaptiveAutoNativeHy2Consent = autoNativeHy2Allowed,
            adaptiveExperimentsConsent = experimentsAllowed,
            hy2ViaXray = hy2ViaXray,
        )
    }

    companion object {
        fun resolve(
            settings: AppSettings,
            isDebugBuild: Boolean = BuildConfig.DEBUG,
            configuredMaxSlots: Int = AdaptiveRuntimeFeatures.maxProbeSlots,
            nativeHy2GateEnabled: Boolean = AdaptiveRuntimeFeatures.automaticNativeHy2Enabled,
            nativeNonBaseGateEnabled: Boolean = AdaptiveRuntimeFeatures.automaticNativeNonBaseEnabled,
        ): AdaptiveEffectivePolicy {
            val recoveryAllowed = AdaptiveRuntimeFeatures.isUserAdaptiveAllowed(isDebugBuild, settings)
            val failover = settings.autoFailoverEnabled
            val otherGroups = failover && settings.adaptiveOtherGroups
            val remember = settings.adaptiveRemember
            val carrierHint = remember && settings.adaptiveCarrierHint
            val experiments = recoveryAllowed &&
                (isDebugBuild || AdaptiveFeatures.approvedExperiments.isNotEmpty()) &&
                settings.hasExperimentsConsent()
            val dualSlot = AdaptiveRuntimeFeatures.isDualSlotAllowed(
                isDebugBuild = isDebugBuild,
                settings = settings,
                configuredMaxSlots = configuredMaxSlots,
            )
            val autoNativeHy2 = AdaptiveRuntimeFeatures.isAutoNativeHy2Allowed(
                isDebugBuild = isDebugBuild,
                settings = settings,
                gateEnabled = nativeHy2GateEnabled,
            )
            val autoNativeNonBase = autoNativeHy2 && isDebugBuild && nativeNonBaseGateEnabled
            val effectiveMaxSlots = if (dualSlot) configuredMaxSlots.coerceIn(1, 2) else 1
            return AdaptiveEffectivePolicy(
                adaptiveRecovery = recoveryAllowed,
                autoFailoverEnabled = failover,
                adaptiveOtherGroups = otherGroups,
                adaptiveRemember = remember,
                adaptiveCarrierHint = carrierHint,
                experimentsAllowed = experiments,
                dualSlotAllowed = dualSlot,
                autoNativeHy2Allowed = autoNativeHy2,
                autoNativeNonBaseAllowed = autoNativeNonBase,
                hy2ViaXray = settings.hy2ViaXray,
                resetGeneration = settings.adaptiveResetGeneration,
                maxProbeSlots = effectiveMaxSlots,
            )
        }

        /**
         * Canonical settings-level policy fields hashed identically by [AttemptToken.settingsDigest]
         * in `:vpn` and [ProbeDigest.settingsDigest] across `:vpn` <-> `:adaptiveN`.
         */
        fun canonicalDigestParts(
            settings: AppSettings,
            strategyListVersion: Int = AttemptToken.STRATEGY_LIST_VERSION,
        ): Array<String> {
            val recovery = settings.adaptiveRecovery
            val failover = settings.autoFailoverEnabled
            val otherGroups = failover && settings.adaptiveOtherGroups
            val experiments = recovery && settings.hasExperimentsConsent()
            val dualSlot = recovery && settings.hasDualSlotConsent()
            val autoNativeHy2 = recovery && settings.hasAutoNativeHy2Consent()
            val split = settings.effectiveSplitTunnelConfig()
            return arrayOf(
                recovery.toString(),
                failover.toString(),
                otherGroups.toString(),
                experiments.toString(),
                dualSlot.toString(),
                autoNativeHy2.toString(),
                settings.adaptiveResetGeneration.toString(),
                settings.hy2ViaXray.toString(),
                settings.canonicalDnsList().joinToString(","),
                settings.effectiveMtu().toString(),
                settings.ipv6Enabled.toString(),
                settings.bypassLan.toString(),
                split.mode.name,
                split.apps.joinToString(","),
                strategyListVersion.toString(),
            )
        }
    }
}
