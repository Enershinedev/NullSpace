package com.mirage.vpn.data

import com.mirage.vpn.parser.NetworkValidators
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream

class BackupManagerTest {

    @Test
    fun legacyBypassAndGeoKeysAreIgnoredAndNotExportedAgain() {
        val legacy = """{"backupVersion":1,"settings":{"bypassRu":true,"geoAutoUpdate":true,"geoLastUpdatedMs":123,"mtu":1280},"subscriptions":[],"profiles":[]}"""
        val restored = BackupManager.parseBackupJson(legacy).getOrThrow().settings
        assertEquals(AppSettings(mtu = 1280), restored)
        val exported = BackupManager.exportToJson(restored, emptyList(), emptyList())
        assertTrue("bypassRu" !in exported)
        assertTrue("geoAutoUpdate" !in exported)
        assertTrue("geoLastUpdatedMs" !in exported)
    }

    @Test
    fun exportAndParse_roundTripPreservesSettingsSubsAndProfiles() {
        val settings = AppSettings(
            mtu = 1220,
            dnsServer = "9.9.9.9",
            dnsCustomSet = true,
            ipv6Enabled = true,
            bypassLan = true,
            hy2ViaXray = false,
            excludedApps = setOf("com.bank.app"),
            splitTunnelMode = SplitTunnelMode.INCLUDE,
            allowedApps = setOf("org.mozilla.firefox"),
            autoConnectOnBoot = true,
            autoFailoverEnabled = true,
            selectedProfileId = "p1",
            accent = 2,
            amoled = true,
        )
        val subs = listOf(
            SubscriptionGroup(id = "sub_1", name = "MySub", url = "https://example.com/sub", isFavorite = true),
        )
        val profiles = listOf(
            VpnProfile(
                id = "p1",
                name = "DE-1",
                protocol = ProfileProtocol.VLESS,
                address = "1.2.3.4",
                port = 443,
                rawUri = "vless://uuid@1.2.3.4:443#DE-1",
                configJson = """{"outbounds":[{"protocol":"vless"}]}""",
                latencyMs = 45L,
                subscriptionId = "sub_1",
                isFavorite = true,
            ),
        )

        val json = BackupManager.exportToJson(settings, subs, profiles, nowMs = 999L)
        val parsed = BackupManager.parseBackupJson(json).getOrThrow()

        assertEquals(settings.mtu, parsed.settings.mtu)
        assertEquals(SplitTunnelMode.INCLUDE, parsed.settings.splitTunnelMode)
        assertEquals(setOf("org.mozilla.firefox"), parsed.settings.allowedApps)
        assertEquals(true, parsed.settings.autoConnectOnBoot)
        assertEquals(true, parsed.settings.autoFailoverEnabled)
        assertEquals(2, parsed.settings.accent)
        assertEquals(true, parsed.settings.amoled)
        assertEquals("p1", parsed.settings.selectedProfileId)
        assertEquals(1, parsed.subscriptions.size)
        assertEquals("MySub", parsed.subscriptions[0].name)
        assertEquals(1, parsed.profiles.size)
        assertEquals(45L, parsed.profiles[0].latencyMs)
        assertNull(parsed.profiles[0].pingMeasurement)

        val metadata = PingMeasurement(1_234L, PingNetworkType.WIFI, PingEngine.XRAY, false, PingMethod.SOCKS_HTTPS)
        val withMetadata = BackupManager.exportToJson(
            settings, subs, listOf(profiles.single().copy(pingMeasurement = metadata)),
        )
        val root = JSONObject(withMetadata)
        assertEquals(1, root.getInt("backupVersion"))
        assertEquals(metadata, BackupManager.parseBackupJson(withMetadata).getOrThrow().profiles.single().pingMeasurement)
        val fields = root.getJSONArray("profiles").getJSONObject(0).getJSONObject("pingMeasurement")
        fields.put("networkType", "FUTURE_TRANSPORT")
        val unknownNetwork = BackupManager.parseBackupJson(root.toString()).getOrThrow().profiles.single()
        assertEquals(metadata.copy(networkType = null), unknownNetwork.pingMeasurement)
        val legacy = JSONObject(withMetadata)
        val oldProfile = legacy.getJSONArray("profiles").getJSONObject(0)
        oldProfile.put("pingStatus", "UNREACHABLE").put("lastPingError", "timeout")
        oldProfile.getJSONObject("pingMeasurement").remove("method")
        val migrated = BackupManager.parseBackupJson(legacy.toString()).getOrThrow().profiles.single()
        assertEquals(PingStatus.INCONCLUSIVE, migrated.pingStatus)
        assertEquals("timeout", migrated.lastPingError)
        assertEquals(metadata.copy(method = null), migrated.pingMeasurement)
        assertNull(migrated.latencyMs)
        fields.put("measuredAtMs", -1)
        val invalidTimestamp = BackupManager.parseBackupJson(root.toString()).getOrThrow().profiles.single()
        assertEquals(45L, invalidTimestamp.latencyMs)
        assertNull(invalidTimestamp.pingMeasurement)
    }

    @Test
    fun parseBackupJson_rejectsUnsupportedVersionAndFallsBackSelectedProfile() {
        val badVersion = """{"backupVersion":99,"subscriptions":[],"profiles":[]}"""
        assertTrue(BackupManager.parseBackupJson(badVersion).isFailure)

        val missingSelected = """
            {
              "backupVersion": 1,
              "settings": {"selectedProfileId": "missing_id"},
              "subscriptions": [],
              "profiles": [{"id": "p2", "name": "NL", "configJson": "{}"}]
            }
        """.trimIndent()
        val parsed = BackupManager.parseBackupJson(missingSelected).getOrThrow()
        assertEquals("p2", parsed.settings.selectedProfileId)
        assertEquals(SubscriptionGroup.manualGroup(), parsed.subscriptions.single())
        assertEquals(SubscriptionGroup.MANUAL_GROUP_ID, parsed.profiles.single().subscriptionId)
        assertEquals(ProfileProtocol.XRAY_JSON, parsed.profiles.single().protocol)

        val emptyProfiles = """{"backupVersion":1,"settings":{"selectedProfileId":"x"},"subscriptions":[],"profiles":[]}"""
        assertNull(BackupManager.parseBackupJson(emptyProfiles).getOrThrow().settings.selectedProfileId)
    }

    @Test
    fun damagedProfileRejectsBackupEvenWithValidProfiles() {
        val damagedEntries = listOf(
            JSONObject.NULL,
            profile().put("id", " "),
            profile().put("name", JSONArray()),
            profile().apply { remove("configJson") },
            profile().put("configJson", JSONObject()),
            profile().put("configJson", "{"),
            profile().put("configJson", "{} garbage"),
            profile().put("subscriptionId", 1),
            profile().put("protocol", "unknown"),
        )
        for (entry in damagedEntries) {
            val root = backup(profiles = JSONArray().put(profile("ok")).put(entry))
            val failure = BackupManager.parseBackupJson(root.toString()).exceptionOrNull()
            assertTrue(failure?.message.orEmpty().contains("Профиль №2"))
        }
    }

    @Test
    fun rejectsDamagedGroupsAndUnresolvedReferences() {
        val damagedGroups = listOf(
            "bad",
            group().put("id", 1),
            group().put("name", " "),
            group().apply { remove("url") },
            group().put("url", "invalid"),
            group().put("isManual", true),
            group().put("id", SubscriptionGroup.MANUAL_GROUP_ID).put("isManual", false),
        )
        for (entry in damagedGroups) {
            val root = backup(groups = JSONArray().put(group("ok")).put(entry))
            val failure = BackupManager.parseBackupJson(root.toString()).exceptionOrNull()
            assertTrue(failure?.message.orEmpty().contains("Группа №2"))
        }
        val orphan = profile().put("subscriptionId", "missing")
        val root = backup(profiles = JSONArray().put(orphan))
        assertTrue(BackupManager.parseBackupJson(root.toString()).isFailure)
    }

    @Test
    fun legacyGroupsAndManualProfilesAreKept() {
        val legacy = group("sub_legacy").put("url", "")
        val manual = group(SubscriptionGroup.MANUAL_GROUP_ID).apply { remove("url") }
        val groups = JSONArray().put(legacy).put(manual)
        val root = backup(groups, JSONArray().put(profile().put("subscriptionId", "")))
        val restored = BackupManager.parseBackupJson(root.toString()).getOrThrow()
        assertEquals(listOf("sub_legacy", SubscriptionGroup.MANUAL_GROUP_ID), restored.subscriptions.map { it.id })
        assertTrue(restored.subscriptions.last().isManual)
        assertEquals(SubscriptionGroup.MANUAL_GROUP_ID, restored.profiles.single().subscriptionId)
        assertEquals(restored.profiles.single().id, restored.settings.selectedProfileId)
    }

    @Test
    fun rejectsDuplicateIdsInEitherCollection() {
        val duplicateProfiles = backup(profiles = JSONArray().put(profile()).put(profile()))
        val duplicateGroups = backup(groups = JSONArray().put(group()).put(group()))
        assertTrue(BackupManager.parseBackupJson(duplicateProfiles.toString()).isFailure)
        assertTrue(BackupManager.parseBackupJson(duplicateGroups.toString()).isFailure)
    }

    @Test
    fun rejectsIncompleteBackupAndTrailingContent() {
        val complete = backup().toString()
        assertTrue(BackupManager.parseBackupJson(complete.dropLast(1)).isFailure)
        assertTrue(BackupManager.parseBackupJson("$complete {}").isFailure)
        for (field in listOf("settings", "subscriptions", "profiles")) {
            val incomplete = backup().apply { remove(field) }
            assertTrue(BackupManager.parseBackupJson(incomplete.toString()).isFailure)
        }
    }

    @Test
    fun emptyBackupRequiresConfirmationAndCancellationConsumesThePreview() {
        val empty = BackupManager.parseBackupJson(backup().toString()).getOrThrow()
        val cancelled = BackupRestorePreview(empty)
        assertTrue(cancelled.clearsLibrary)
        assertEquals(0, cancelled.profileCount)
        assertEquals(0, cancelled.groupCount)
        assertNull(cancelled.finish(confirmed = false))
        assertNull(cancelled.finish(confirmed = true))
        assertSame(empty, BackupRestorePreview(empty).finish(confirmed = true))
    }

    @Test
    fun previewConsumesTheSameValidatedRecordsAtMostOnce() {
        val root = backup(profiles = JSONArray().put(profile()))
        val payload = BackupManager.parseBackupJson(root.toString()).getOrThrow()
        val preview = BackupRestorePreview(payload)
        assertFalse(preview.clearsLibrary)
        val chosen = checkNotNull(preview.finish(confirmed = true))
        assertEquals(preview.profileCount, chosen.profiles.size)
        assertEquals(preview.groupCount, chosen.subscriptions.size)
        assertSame(payload, chosen)
        assertNull(preview.finish(confirmed = true))
    }

    @Test
    fun exportAndImportEnforceTheSameUtf8ByteLimit() {
        val base = BackupManager.exportToJson(AppSettings(dnsServer = ""), emptyList(), emptyList(), nowMs = 0)
        val available = BackupManager.MAX_BACKUP_BYTES - base.toByteArray(Charsets.UTF_8).size
        val text = "я".repeat(available / 2) + "a".repeat(available % 2)
        val settings = AppSettings(dnsServer = text)
        val exact = BackupManager.exportToJson(settings, emptyList(), emptyList(), nowMs = 0).toByteArray(Charsets.UTF_8)
        assertEquals(BackupManager.MAX_BACKUP_BYTES, exact.size)
        val imported = ByteArrayInputStream(exact).use(BackupManager::readBackup)
        assertTrue(text == imported.settings.dnsServer)

        assertThrows(IllegalArgumentException::class.java) {
            BackupManager.exportToJson(settings.copy(dnsServer = text + "a"), emptyList(), emptyList(), nowMs = 0)
        }
        assertThrows(IllegalStateException::class.java) {
            ByteArrayInputStream(exact + ' '.code.toByte()).use(BackupManager::readBackup)
        }
    }

    @Test
    fun rejectsMalformedUtf8InsteadOfRepairingBackup() {
        val valid = backup(profiles = JSONArray().put(profile())).toString().toByteArray(Charsets.UTF_8)
        val offset = valid.indexOf('N'.code.toByte())
        valid[offset] = 0xC0.toByte()
        assertThrows(IllegalArgumentException::class.java) {
            ByteArrayInputStream(valid).use(BackupManager::readBackup)
        }
    }

    @Test
    fun codecMigratesLegacySingleDnsAndCommandIdsRejectMalformedText() {
        val (migrated, changed) = LibraryJsonCodec.parseSettings(
            obj = JSONObject("""{"dnsServer":"1.1.1.1"}"""),
            migrateLegacyDefaultDns = true,
            includeRuntimeTimestamps = true,
        )
        assertTrue(changed)
        assertEquals(NetworkValidators.DEFAULT_DNS_STRING, migrated.dnsServer)
        assertFalse(migrated.dnsCustomSet)

        assertEquals(42L, VpnIpc.startId("start:42"))
        assertEquals(99L, VpnIpc.stopId("stop: 99\n"))
        assertNull(VpnIpc.startId("start:"))
        assertNull(VpnIpc.startId("start:corrupt"))
        assertNull(VpnIpc.stopId("stop:corrupt"))
    }

    @Test
    fun adaptiveSettingsMigrateFromEmptyJsonAndParseStrictly() {
        val (fromEmpty, _) = LibraryJsonCodec.parseSettings(
            obj = JSONObject("{}"),
            migrateLegacyDefaultDns = true,
            includeRuntimeTimestamps = true,
        )
        assertFalse(fromEmpty.adaptiveRecovery)
        assertTrue(fromEmpty.adaptiveRemember)
        assertFalse(fromEmpty.adaptiveOtherGroups)
        assertFalse(fromEmpty.adaptiveCarrierHint)
        assertFalse(fromEmpty.adaptiveExperiments)
        assertEquals(0L, fromEmpty.adaptiveResetGeneration)
        assertFalse(fromEmpty.adaptiveMonitoring)

        val malformed = JSONObject(
            """{
              "adaptiveRecovery": "true",
              "adaptiveRemember": "false",
              "adaptiveOtherGroups": 1,
              "adaptiveCarrierHint": "yes",
              "adaptiveExperiments": "true",
              "adaptiveResetGeneration": -5
            }""",
        )
        val (safe, _) = LibraryJsonCodec.parseSettings(
            obj = malformed,
            migrateLegacyDefaultDns = false,
            includeRuntimeTimestamps = true,
        )
        assertFalse(safe.adaptiveRecovery)
        assertTrue(safe.adaptiveRemember)
        assertFalse(safe.adaptiveOtherGroups)
        assertFalse(safe.adaptiveCarrierHint)
        assertFalse(safe.adaptiveExperiments)
        assertEquals(0L, safe.adaptiveResetGeneration)

        val valid = AppSettings(
            adaptiveRecovery = true,
            adaptiveRemember = false,
            adaptiveOtherGroups = true,
            adaptiveCarrierHint = true,
            adaptiveExperiments = true,
            adaptiveResetGeneration = 7L,
        )
        val encoded = LibraryJsonCodec.serializeSettings(valid, includeRuntimeTimestamps = true)
        val (decoded, _) = LibraryJsonCodec.parseSettings(encoded, false, includeRuntimeTimestamps = true)
        assertEquals(valid, decoded)

        assertEquals(1L, nextAdaptiveResetGeneration(0L))
        assertEquals(1L, nextAdaptiveResetGeneration(Long.MAX_VALUE))
        assertEquals(1L, nextAdaptiveResetGeneration(-10L))
    }

    @Test
    fun backupNeverExportsAdaptiveKeysAndForcesDisabledOnRestore() {
        val settings = AppSettings(
            adaptiveRecovery = true,
            adaptiveRemember = false,
            adaptiveOtherGroups = true,
            adaptiveCarrierHint = true,
            adaptiveExperiments = true,
            adaptiveResetGeneration = 42L,
        )
        val exported = BackupManager.exportToJson(settings, emptyList(), emptyList())
        for (key in listOf(
            "adaptiveRecovery",
            "adaptiveRemember",
            "adaptiveOtherGroups",
            "adaptiveCarrierHint",
            "adaptiveExperiments",
            "adaptiveResetGeneration",
        )) {
            assertFalse("Backup must not contain $key", key in exported)
        }

        val injected = JSONObject(exported)
        injected.getJSONObject("settings")
            .put("adaptiveRecovery", true)
            .put("adaptiveRemember", false)
            .put("adaptiveOtherGroups", true)
            .put("adaptiveCarrierHint", true)
            .put("adaptiveExperiments", true)
            .put("adaptiveResetGeneration", 99L)
        val restored = BackupManager.parseBackupJson(injected.toString()).getOrThrow().settings
        assertFalse(restored.adaptiveRecovery)
        assertTrue(restored.adaptiveRemember)
        assertFalse(restored.adaptiveOtherGroups)
        assertFalse(restored.adaptiveCarrierHint)
        assertFalse(restored.adaptiveExperiments)
        assertEquals(0L, restored.adaptiveResetGeneration)
    }

    @Test
    fun vpnStateJsonCodecHandlesLegacyAndUnknownAdaptiveEnums() {
        val legacy = LibraryJsonCodec.parseVpnState(JSONObject("""{"state":"RUNNING","socksPort":10808}"""))
        assertEquals(VpnConnectionState.RUNNING, legacy.state)
        assertFalse(legacy.adaptiveActive)
        assertEquals(AdaptivePhase.OFF, legacy.adaptivePhase)
        assertEquals(AdaptiveReason.NONE, legacy.adaptiveReason)
        assertEquals(StrategyId.BASE, legacy.strategy)
        assertEquals(0, legacy.attemptCount)
        assertEquals(0L, legacy.nextRetryAtElapsedMs)
        assertFalse(legacy.trafficHeld)

        val rich = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            socksPort = 10808,
            adaptiveActive = true,
            adaptivePhase = AdaptivePhase.SEARCH,
            adaptiveReason = AdaptiveReason.UNVALIDATED,
            strategy = StrategyId.BASE,
            attemptCount = 3,
            nextRetryAtElapsedMs = 55_000L,
            trafficHeld = false,
        )
        val roundTripped = LibraryJsonCodec.parseVpnState(LibraryJsonCodec.serializeVpnState(rich))
        assertEquals(rich, roundTripped)

        val unknownPhase = LibraryJsonCodec.serializeVpnState(rich)
            .put("adaptivePhase", "FUTURE_PHASE")
        val fallbackPhase = LibraryJsonCodec.parseVpnState(unknownPhase)
        assertEquals(AdaptivePhase.OFF, fallbackPhase.adaptivePhase)
        assertEquals(StrategyId.BASE, fallbackPhase.strategy)
        assertFalse(fallbackPhase.adaptiveActive)
        assertEquals(0L, fallbackPhase.nextRetryAtElapsedMs)

        val unknownStrategy = LibraryJsonCodec.serializeVpnState(rich)
            .put("strategy", "FUTURE_STRATEGY")
        val fallbackStrategy = LibraryJsonCodec.parseVpnState(unknownStrategy)
        assertEquals(AdaptivePhase.OFF, fallbackStrategy.adaptivePhase)
        assertEquals(StrategyId.BASE, fallbackStrategy.strategy)
        assertFalse(fallbackStrategy.adaptiveActive)
    }

    private fun backup(groups: JSONArray = JSONArray(), profiles: JSONArray = JSONArray()) = JSONObject()
        .put("backupVersion", 1)
        .put("settings", JSONObject())
        .put("subscriptions", groups)
        .put("profiles", profiles)

    private fun group(id: String = "sub_1") = JSONObject()
        .put("id", id)
        .put("name", "Example")
        .put("url", "https://example.com/sub")

    private fun profile(id: String = "p1") = JSONObject()
        .put("id", id)
        .put("name", "NL")
        .put("configJson", "{}")
}
