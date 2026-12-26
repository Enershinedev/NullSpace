package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.data.ADAPTIVE_CONSENT_SCHEMA_VERSION
import com.mirage.vpn.data.AdaptiveFeatures
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.BackupManager
import com.mirage.vpn.data.LibraryJsonCodec
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.hasAutoNativeHy2Consent
import com.mirage.vpn.data.hasDualSlotConsent
import com.mirage.vpn.data.hasExperimentsConsent
import com.mirage.vpn.data.hasValidAdaptiveConsentVersion
import com.mirage.vpn.data.withExperimentsConsent
import com.mirage.vpn.vpn.VpnStateSync
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnStatusSnapshot
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveConsentMigrationTest {

    @Test
    fun cleanInstallDefaultsToSingleSlotNativeOffAndNoConsents() {
        val (settings, _) = LibraryJsonCodec.parseSettings(
            obj = JSONObject("{}"),
            migrateLegacyDefaultDns = true,
            includeRuntimeTimestamps = true,
        )
        assertEquals(0, settings.adaptiveConsentVersion)
        assertFalse(settings.hasValidAdaptiveConsentVersion())
        assertFalse(settings.adaptiveDualSlotConsent)
        assertFalse(settings.adaptiveAutoNativeHy2Consent)
        assertFalse(settings.adaptiveExperimentsConsent)
        assertFalse(settings.adaptiveExperiments)
        assertFalse(settings.adaptiveRecovery)
        assertEquals(1, AdaptiveFeatures.maxProbeSlots)
        assertEquals(setOf(StrategyId.BASE), AdaptiveFeatures.allowedStrategies)
        assertTrue(AdaptiveFeatures.approvedExperiments.isEmpty())
        assertFalse(AdaptiveFeatures.showExperimentsSetting)
        assertFalse(AdaptiveFeatures.automaticNativeHy2Enabled)
        assertFalse(AdaptiveRuntimeFeatures.isDualSlotAllowed(isDebugBuild = true, settings = settings))
        assertFalse(AdaptiveRuntimeFeatures.isAutoNativeHy2Allowed(isDebugBuild = true, settings = settings))
        assertTrue(
            AdaptiveRuntimeFeatures.isStrategyAllowedForBuild(
                isDebugBuild = true,
                strategy = StrategyId.BASE,
                settings = settings,
                labOverrides = emptySet(),
            ),
        )
        for (strategy in StrategyId.entries.filter { it != StrategyId.BASE }) {
            assertFalse(
                AdaptiveRuntimeFeatures.isStrategyAllowedForBuild(
                    isDebugBuild = true,
                    strategy = strategy,
                    settings = settings,
                    labOverrides = emptySet(),
                ),
            )
        }
    }

    @Test
    fun legacyTrueFromVersionCode8GrantsNoImplicitConsent() {
        val legacyJson = JSONObject(
            """{
              "adaptiveRecovery": true,
              "adaptiveExperiments": true,
              "adaptiveDualSlotConsent": true,
              "adaptiveAutoNativeHy2Consent": true,
              "adaptiveExperimentsConsent": true
            }""",
        )
        val (migrated, _) = LibraryJsonCodec.parseSettings(
            obj = legacyJson,
            migrateLegacyDefaultDns = false,
            includeRuntimeTimestamps = true,
        )
        assertEquals(0, migrated.adaptiveConsentVersion)
        assertFalse(migrated.adaptiveDualSlotConsent)
        assertFalse(migrated.adaptiveAutoNativeHy2Consent)
        assertFalse(migrated.adaptiveExperimentsConsent)
        assertFalse(migrated.hasDualSlotConsent())
        assertFalse(migrated.hasAutoNativeHy2Consent())
        assertFalse(migrated.hasExperimentsConsent())
        assertFalse(
            AdaptiveRuntimeFeatures.isDualSlotAllowed(
                isDebugBuild = true,
                settings = migrated,
                configuredMaxSlots = 2,
            ),
        )
        assertFalse(
            AdaptiveRuntimeFeatures.isAutoNativeHy2Allowed(
                isDebugBuild = true,
                settings = migrated,
                gateEnabled = true,
            ),
        )
        for (strategy in StrategyId.entries.filter { it != StrategyId.BASE }) {
            assertFalse(
                "legacy true must not unlock $strategy",
                AdaptiveRuntimeFeatures.isStrategyAllowedForBuild(
                    isDebugBuild = true,
                    strategy = strategy,
                    settings = migrated,
                    labOverrides = emptySet(),
                ),
            )
        }
        val runningExperimental = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            socksPort = 10808,
            strategy = StrategyId.TLS_RECORD_1,
        )
        assertTrue(VpnStateSync.needsBaseReturnAction(runningExperimental, migrated))
    }

    @Test
    fun unknownConsentVersionResetsAllConsentsAndDeniesRuntime() {
        val invalidVersions = listOf<Any?>(2, 99, -1, 0, "1", 1.5, JSONObject.NULL)
        for (badVersion in invalidVersions) {
            val json = JSONObject()
                .put("adaptiveRecovery", true)
                .put("adaptiveConsentVersion", badVersion)
                .put("adaptiveDualSlotConsent", true)
                .put("adaptiveAutoNativeHy2Consent", true)
                .put("adaptiveExperimentsConsent", true)
                .put("adaptiveExperiments", true)
            val (parsed, _) = LibraryJsonCodec.parseSettings(
                obj = json,
                migrateLegacyDefaultDns = false,
                includeRuntimeTimestamps = true,
            )
            assertEquals("badVersion=$badVersion", 0, parsed.adaptiveConsentVersion)
            assertFalse("badVersion=$badVersion", parsed.adaptiveDualSlotConsent)
            assertFalse("badVersion=$badVersion", parsed.adaptiveAutoNativeHy2Consent)
            assertFalse("badVersion=$badVersion", parsed.adaptiveExperimentsConsent)
        }

        val inMemoryUnknown = AppSettings(
            adaptiveRecovery = true,
            adaptiveConsentVersion = 99,
            adaptiveDualSlotConsent = true,
            adaptiveAutoNativeHy2Consent = true,
            adaptiveExperimentsConsent = true,
            adaptiveExperiments = true,
        )
        assertFalse(inMemoryUnknown.hasDualSlotConsent())
        assertFalse(inMemoryUnknown.hasAutoNativeHy2Consent())
        assertFalse(inMemoryUnknown.hasExperimentsConsent())
        assertFalse(
            AdaptiveRuntimeFeatures.isDualSlotAllowed(
                isDebugBuild = true,
                settings = inMemoryUnknown,
                configuredMaxSlots = 2,
            ),
        )
        assertFalse(
            AdaptiveRuntimeFeatures.isAutoNativeHy2Allowed(
                isDebugBuild = true,
                settings = inMemoryUnknown,
                gateEnabled = true,
            ),
        )
    }

    @Test
    fun backupExportOmitsConsentsAndRestoreForcesAllOff() {
        val consented = AppSettings(
            adaptiveRecovery = true,
            adaptiveConsentVersion = ADAPTIVE_CONSENT_SCHEMA_VERSION,
            adaptiveDualSlotConsent = true,
            adaptiveAutoNativeHy2Consent = true,
            adaptiveExperimentsConsent = true,
            adaptiveExperiments = true,
        )
        val exported = BackupManager.exportToJson(consented, emptyList(), emptyList())
        for (key in listOf(
            "adaptiveConsentVersion",
            "adaptiveDualSlotConsent",
            "adaptiveAutoNativeHy2Consent",
            "adaptiveExperimentsConsent",
            "adaptiveExperiments",
        )) {
            assertFalse("Backup must not contain $key", key in exported)
        }

        val injected = JSONObject(exported)
        injected.getJSONObject("settings")
            .put("adaptiveRecovery", true)
            .put("adaptiveConsentVersion", ADAPTIVE_CONSENT_SCHEMA_VERSION)
            .put("adaptiveDualSlotConsent", true)
            .put("adaptiveAutoNativeHy2Consent", true)
            .put("adaptiveExperimentsConsent", true)
            .put("adaptiveExperiments", true)
        val restored = BackupManager.parseBackupJson(injected.toString()).getOrThrow().settings
        assertEquals(0, restored.adaptiveConsentVersion)
        assertFalse(restored.adaptiveRecovery)
        assertFalse(restored.adaptiveDualSlotConsent)
        assertFalse(restored.adaptiveAutoNativeHy2Consent)
        assertFalse(restored.adaptiveExperimentsConsent)
        assertFalse(restored.adaptiveExperiments)
    }

    @Test
    fun offAndReleaseDenyAllConsentsAndManualHy2StaysUnchanged() {
        val allConsented = AppSettings(
            adaptiveRecovery = true,
            adaptiveConsentVersion = ADAPTIVE_CONSENT_SCHEMA_VERSION,
            adaptiveDualSlotConsent = true,
            adaptiveAutoNativeHy2Consent = true,
            adaptiveExperimentsConsent = true,
            adaptiveExperiments = true,
            hy2ViaXray = false,
        )
        val off = allConsented.copy(adaptiveRecovery = false)
        assertFalse(
            AdaptiveRuntimeFeatures.isDualSlotAllowed(
                isDebugBuild = true,
                settings = off,
                configuredMaxSlots = 2,
            ),
        )
        assertFalse(
            AdaptiveRuntimeFeatures.isAutoNativeHy2Allowed(
                isDebugBuild = true,
                settings = off,
                gateEnabled = true,
            ),
        )

        // Release build ignores consents, slot/native overrides, and labOverrides.
        assertFalse(
            AdaptiveRuntimeFeatures.isDualSlotAllowed(
                isDebugBuild = false,
                settings = allConsented,
                configuredMaxSlots = 2,
            ),
        )
        assertFalse(
            AdaptiveRuntimeFeatures.isAutoNativeHy2Allowed(
                isDebugBuild = false,
                settings = allConsented,
                gateEnabled = true,
            ),
        )
        for (strategy in StrategyId.entries) {
            assertEquals(
                "release strategy gate for $strategy",
                strategy == StrategyId.BASE,
                AdaptiveRuntimeFeatures.isStrategyAllowedForBuild(
                    isDebugBuild = false,
                    strategy = strategy,
                    settings = allConsented,
                    labOverrides = StrategyId.entries.toSet(),
                ),
            )
        }

        // Manual Hy2 selection stays decoupled from automatic native Hy2 consent/gate.
        assertFalse(allConsented.hy2ViaXray)
        assertFalse(off.hy2ViaXray)
        assertFalse(AdaptiveFeatures.automaticNativeHy2Enabled)
    }

    @Test
    fun validVersionGrantsEachConsentIndependentlyAndRoundTrips() {
        val dualOnly = AppSettings(
            adaptiveRecovery = true,
            adaptiveConsentVersion = ADAPTIVE_CONSENT_SCHEMA_VERSION,
            adaptiveDualSlotConsent = true,
        )
        assertTrue(dualOnly.hasDualSlotConsent())
        assertFalse(dualOnly.hasAutoNativeHy2Consent())
        assertFalse(dualOnly.hasExperimentsConsent())
        assertTrue(
            AdaptiveRuntimeFeatures.isDualSlotAllowed(
                isDebugBuild = true,
                settings = dualOnly,
                configuredMaxSlots = 2,
            ),
        )
        assertFalse(
            AdaptiveRuntimeFeatures.isDualSlotAllowed(
                isDebugBuild = true,
                settings = dualOnly,
                configuredMaxSlots = 1,
            ),
        )
        assertFalse(
            AdaptiveRuntimeFeatures.isAutoNativeHy2Allowed(
                isDebugBuild = true,
                settings = dualOnly,
                gateEnabled = true,
            ),
        )

        val encoded = LibraryJsonCodec.serializeSettings(dualOnly, includeRuntimeTimestamps = true)
        val (decoded, _) = LibraryJsonCodec.parseSettings(encoded, false, includeRuntimeTimestamps = true)
        assertEquals(dualOnly, decoded)

        // Turning experiments on from an unversioned object clears stale unversioned flags.
        val unversioned = AppSettings(
            adaptiveConsentVersion = 0,
            adaptiveDualSlotConsent = true,
            adaptiveAutoNativeHy2Consent = true,
        )
        val updated = unversioned.withExperimentsConsent(true)
        assertEquals(ADAPTIVE_CONSENT_SCHEMA_VERSION, updated.adaptiveConsentVersion)
        assertFalse(updated.adaptiveDualSlotConsent)
        assertFalse(updated.adaptiveAutoNativeHy2Consent)
        assertTrue(updated.adaptiveExperimentsConsent)
        assertTrue(updated.adaptiveExperiments)
    }
}
