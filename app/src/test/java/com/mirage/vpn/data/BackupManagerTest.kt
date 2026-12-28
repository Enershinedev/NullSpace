package com.mirage.vpn.data

import com.mirage.vpn.parser.NetworkValidators
import com.mirage.vpn.parser.ShareLinkParsers
import com.mirage.vpn.vpn.TunPolicy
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
    fun diskSnapshotCannotClaimSuccessForUnknownPhaseOrStrategy() {
        val running = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING, socksPort = 1080, health = ConnectionHealth.HEALTHY,
        )
        for (field in listOf("adaptivePhase", "strategy")) {
            for (held in listOf(false, true)) {
                val json = LibraryJsonCodec.serializeVpnState(running.copy(trafficHeld = held))
                val result = LibraryJsonCodec.parseVpnState(json.put(field, "FUTURE"))
                assertEquals(held, result.trafficHeld)
                assertEquals(ConnectionHealth.CHECKING, result.health)
            }
        }
        assertEquals(running, LibraryJsonCodec.parseVpnState(LibraryJsonCodec.serializeVpnState(running)))
    }


    @Test
    fun legacyBypassAndGeoKeysAreIgnoredAndNotExportedAgain() {
        val legacy = """{"backupVersion":1,"settings":{"bypassRu":true,"geoAutoUpdate":true,"geoLastUpdatedMs":123,"mtu":1280},"subscriptions":[],"profiles":[]}"""
        val restored = BackupManager.parseBackupJson(legacy).getOrThrow().settings
        assertFalse(restored.reduceMotion)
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
            splitTunnelEnabled = true,
            excludedApps = setOf("com.bank.app"),
            splitTunnelMode = SplitTunnelMode.INCLUDE,
            allowedApps = setOf("org.mozilla.firefox"),
            autoConnectOnBoot = true,
            autoFailoverEnabled = true,
            selectedProfileId = "p1",
            accent = 2,
            amoled = true,
            reduceMotion = true,
        )
        val subs = listOf(
            SubscriptionGroup(id = "sub_1", name = "MySub", url = "https://example.com/sub", isFavorite = true),
        )
        val profiles = listOf(
            VpnProfile(
                id = "p1",
                name = "DE-1",
                protocol = ProfileProtocol.VLESS,
                address = "198.51.100.10",
                port = 443,
                rawUri = "vless://11111111-2222-3333-4444-555555555555@198.51.100.10:443#DE-1",
                configJson = validVlessConfigJson(),
                latencyMs = 45L,
                subscriptionId = "sub_1",
                isFavorite = true,
            ),
        )

        val json = BackupManager.exportToJson(settings, subs, profiles, nowMs = 999L)
        val parsed = BackupManager.parseBackupJson(json).getOrThrow()

        assertEquals(settings.mtu, parsed.settings.mtu)
        assertTrue(parsed.settings.splitTunnelEnabled)
        assertEquals(SplitTunnelMode.INCLUDE, parsed.settings.splitTunnelMode)
        assertEquals(setOf("com.bank.app"), parsed.settings.excludedApps)
        assertEquals(setOf("org.mozilla.firefox"), parsed.settings.allowedApps)
        assertEquals(true, parsed.settings.autoConnectOnBoot)
        assertEquals(true, parsed.settings.autoFailoverEnabled)
        assertEquals(2, parsed.settings.accent)
        assertEquals(true, parsed.settings.amoled)
        assertTrue(parsed.settings.reduceMotion)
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

        val missingSelected = JSONObject()
            .put("backupVersion", 1)
            .put("settings", JSONObject().put("selectedProfileId", "missing_id"))
            .put("subscriptions", JSONArray())
            .put(
                "profiles",
                JSONArray().put(
                    JSONObject()
                        .put("id", "p2")
                        .put("name", "NL")
                        .put("configJson", validLegacyXrayConfigJson()),
                ),
            )
            .toString()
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
        val baseGroup = SubscriptionGroup(id = "sub_pad", name = "x", url = "https://example.test/sub")
        val base = BackupManager.exportToJson(AppSettings(), listOf(baseGroup), emptyList(), nowMs = 0)
        val available = BackupManager.MAX_BACKUP_BYTES - base.toByteArray(Charsets.UTF_8).size + 1
        val text = "я".repeat(available / 2) + "a".repeat(available % 2)
        val paddedGroup = baseGroup.copy(name = text)
        val exact = BackupManager.exportToJson(AppSettings(), listOf(paddedGroup), emptyList(), nowMs = 0)
            .toByteArray(Charsets.UTF_8)
        assertEquals(BackupManager.MAX_BACKUP_BYTES, exact.size)
        val imported = ByteArrayInputStream(exact).use(BackupManager::readBackup)
        assertEquals(text, imported.subscriptions.single().name)

        assertThrows(IllegalArgumentException::class.java) {
            BackupManager.exportToJson(AppSettings(), listOf(baseGroup.copy(name = text + "a")), emptyList(), nowMs = 0)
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
        .put("configJson", validLegacyXrayConfigJson())

    private fun validVlessConfigJson(): String =
        checkNotNull(
            ShareLinkParsers.parseUri(
                "vless://11111111-2222-3333-4444-555555555555@198.51.100.10:443?encryption=none&type=tcp&security=none#vless-sample",
                0,
            ),
        ).configJson

    private fun validLegacyXrayConfigJson(): String =
        """{"outbounds":[{"protocol":"vless","settings":{"vnext":[{"address":"198.51.100.10","port":443,"users":[{"id":"11111111-2222-3333-4444-555555555555","encryption":"none"}]}]}}]}"""

    @Test
    fun r01_rejectsEmptyObjectVlessConfigJsonViaPublicImport() {
        val damaged = backup(
            profiles = JSONArray().put(
                JSONObject()
                    .put("id", "p-empty")
                    .put("name", "Broken VLESS")
                    .put("protocol", ProfileProtocol.VLESS.name)
                    .put("configJson", "{}"),
            ),
        )
        val result = BackupManager.parseBackupJson(damaged.toString())
        assertTrue("R01: VLESS with empty {} configJson must be rejected", result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("Профиль №1"))
    }

    @Test
    fun r01_sixProtocolFamiliesRoundTripExportAndImportPreserveConfigAndGroup() {
        val vless = checkNotNull(
            ShareLinkParsers.parseUri(
                "vless://11111111-2222-3333-4444-555555555555@198.51.100.1:443?encryption=none&type=tcp&security=tls&sni=example.test#VLESS-1",
                0,
            ),
        ).copy(id = "p-vless", subscriptionId = "sub_a")
        val vmessJson = """{"v":"2","ps":"VMESS-1","add":"198.51.100.2","port":"443","id":"22222222-2222-3333-4444-555555555555","net":"ws","tls":"tls"}"""
        val vmessB64 = java.util.Base64.getEncoder().encodeToString(vmessJson.toByteArray(Charsets.UTF_8))
        val vmess = checkNotNull(ShareLinkParsers.parseUri("vmess://$vmessB64", 1))
            .copy(id = "p-vmess", subscriptionId = "sub_a")
        val trojan = checkNotNull(
            ShareLinkParsers.parseUri("trojan://synthetic-trojan-pass@198.51.100.3:443?sni=example.test#TROJAN-1", 2),
        ).copy(id = "p-trojan", subscriptionId = "sub_b")
        val ssCreds = java.util.Base64.getEncoder().encodeToString("aes-256-gcm:synthetic-ss-pass".toByteArray(Charsets.UTF_8))
        val ss = checkNotNull(ShareLinkParsers.parseUri("ss://$ssCreds@198.51.100.4:8388#SS-1", 3))
            .copy(id = "p-ss", subscriptionId = "sub_b")
        // Native-only Hy2 (insecure=1 without pinSHA256 + gecko obfs) that Hysteria2XrayConverter rejects.
        val hy2 = checkNotNull(
            ShareLinkParsers.parseUri(
                "hy2://synthetic-hy2-auth@198.51.100.5:443?sni=example.test&insecure=1&obfs=gecko&obfs-password=gecko-secret#HY2-1",
                4,
            ),
        ).copy(id = "p-hy2", subscriptionId = SubscriptionGroup.MANUAL_GROUP_ID)
        val multiOutboundXray = VpnProfile(
            id = "p-xray",
            name = "XRAY-CHAIN",
            protocol = ProfileProtocol.XRAY_JSON,
            address = "198.51.100.6",
            port = 443,
            rawUri = "",
            configJson = """{
                "outbounds": [
                    {"tag":"direct","protocol":"freedom"},
                    {"tag":"hop-a","protocol":"vless","settings":{"vnext":[{"address":"198.51.100.6","port":443,"users":[{"id":"33333333-2222-3333-4444-555555555555"}]}]},"streamSettings":{"sockopt":{"dialerProxy":"hop-b"}}},
                    {"tag":"hop-b","protocol":"socks","settings":{"servers":[{"address":"198.51.100.7","port":1080}]}}
                ]
            }""",
            subscriptionId = SubscriptionGroup.MANUAL_GROUP_ID,
        )

        val groups = listOf(
            SubscriptionGroup(id = "sub_a", name = "Sub A", url = "https://sub-a.example.test/list"),
            SubscriptionGroup(id = "sub_b", name = "Sub B", url = "https://sub-b.example.test/list"),
            SubscriptionGroup.manualGroup(),
        )
        val all = listOf(vless, vmess, trojan, ss, hy2, multiOutboundXray)

        val exported = BackupManager.exportToJson(AppSettings(selectedProfileId = "p-hy2"), groups, all, nowMs = 10_000L)
        val restored = BackupManager.parseBackupJson(exported).getOrThrow()

        assertEquals(all.size, restored.profiles.size)
        for ((expected, actual) in all.zip(restored.profiles)) {
            assertEquals(expected.id, actual.id)
            assertEquals(expected.protocol, actual.protocol)
            assertEquals(expected.subscriptionId, actual.subscriptionId)
            assertEquals("configJson must not be mutated", expected.configJson, actual.configJson)
            assertEquals("rawUri must not be mutated", expected.rawUri, actual.rawUri)
        }
    }

    @Test
    fun r01_rejectsDamagedConfigsInMiddleAndPreventsPreviewOrWriteAndLeaksNoSecrets() {
        val secretHost = "secret-node.internal.test"
        val secretPass = "ultra-secret-password-999"
        val ok1 = JSONObject()
            .put("id", "ok-1")
            .put("name", "OK 1")
            .put("protocol", ProfileProtocol.VLESS.name)
            .put("configJson", validVlessConfigJson())
        val ok2 = JSONObject()
            .put("id", "ok-2")
            .put("name", "OK 2")
            .put("protocol", ProfileProtocol.VLESS.name)
            .put("configJson", validVlessConfigJson())

        val invalidConfigs = listOf(
            // Empty object for explicit VLESS and for legacy omitted protocol.
            JSONObject().put("id", "bad").put("name", "Empty VLESS").put("protocol", ProfileProtocol.VLESS.name).put("configJson", "{}"),
            JSONObject().put("id", "bad").put("name", "Empty Legacy").put("configJson", "{}"),
            // Missing required branch (vnext / servers / users / server).
            JSONObject().put("id", "bad").put("name", "No vnext").put("protocol", ProfileProtocol.VLESS.name)
                .put("configJson", """{"outbounds":[{"protocol":"vless","settings":{}}]}"""),
            JSONObject().put("id", "bad").put("name", "Empty users").put("protocol", ProfileProtocol.VMESS.name)
                .put("configJson", """{"outbounds":[{"protocol":"vmess","settings":{"vnext":[{"address":"$secretHost","port":443,"users":[]}]}}]}"""),
            JSONObject().put("id", "bad").put("name", "No password").put("protocol", ProfileProtocol.TROJAN.name)
                .put("configJson", """{"outbounds":[{"protocol":"trojan","settings":{"servers":[{"address":"$secretHost","port":443}]}}]}"""),
            JSONObject().put("id", "bad").put("name", "No method").put("protocol", ProfileProtocol.SHADOWSOCKS.name)
                .put("configJson", """{"outbounds":[{"protocol":"shadowsocks","settings":{"servers":[{"address":"$secretHost","port":8388,"password":"$secretPass"}]}}]}"""),
            JSONObject().put("id", "bad").put("name", "No server").put("protocol", ProfileProtocol.HYSTERIA2.name)
                .put("configJson", """{"auth":"$secretPass"}"""),
            // Wrong types and invalid ports.
            JSONObject().put("id", "bad").put("name", "Port zero").put("protocol", ProfileProtocol.VLESS.name)
                .put("configJson", """{"outbounds":[{"protocol":"vless","settings":{"vnext":[{"address":"$secretHost","port":0,"users":[{"id":"$secretPass"}]}]}}]}"""),
            JSONObject().put("id", "bad").put("name", "Port string").put("protocol", ProfileProtocol.TROJAN.name)
                .put("configJson", """{"outbounds":[{"protocol":"trojan","settings":{"servers":[{"address":"$secretHost","port":"443","password":"$secretPass"}]}}]}"""),
            JSONObject().put("id", "bad").put("name", "Outbounds not array").put("protocol", ProfileProtocol.XRAY_JSON.name)
                .put("configJson", """{"outbounds":{}}"""),
            JSONObject().put("id", "bad").put("name", "Hy2 bad tls type").put("protocol", ProfileProtocol.HYSTERIA2.name)
                .put("configJson", """{"server":"$secretHost:443","auth":"$secretPass","tls":"bad"}"""),
            // Incompatible explicit protocol.
            JSONObject().put("id", "bad").put("name", "Mismatch VLESS vs Trojan").put("protocol", ProfileProtocol.VLESS.name)
                .put("configJson", """{"outbounds":[{"protocol":"trojan","settings":{"servers":[{"address":"$secretHost","port":443,"password":"$secretPass"}]}}]}"""),
            JSONObject().put("id", "bad").put("name", "Mismatch Hy2 vs Xray").put("protocol", ProfileProtocol.HYSTERIA2.name)
                .put("configJson", validVlessConfigJson()),
            // Missing dialerProxy target outbound.
            JSONObject().put("id", "bad").put("name", "Missing dialerProxy").put("protocol", ProfileProtocol.XRAY_JSON.name)
                .put("configJson", """{"outbounds":[{"tag":"p","protocol":"vless","settings":{"vnext":[{"address":"$secretHost","port":443,"users":[{"id":"$secretPass"}]}]},"streamSettings":{"sockopt":{"dialerProxy":"nonexistent-hop"}}}]}"""),
        )

        for (bad in invalidConfigs) {
            val root = backup(profiles = JSONArray().put(ok1).put(bad).put(ok2))
            var previewCreated = false
            var writeCalls = 0
            val failure = runCatching {
                val payload = ByteArrayInputStream(root.toString().toByteArray(Charsets.UTF_8))
                    .use(BackupManager::readBackup)
                previewCreated = true
                BackupRestorePreview(payload).finish(confirmed = true)?.let { writeCalls++ }
            }.exceptionOrNull()

            assertTrue("Expected failure for ${bad.optString("name")}", failure != null)
            assertFalse("No preview may be created on damaged backup", previewCreated)
            assertEquals("Zero write calls allowed on damaged backup", 0, writeCalls)
            val msg = failure?.message.orEmpty()
            assertTrue("Error must mention ordinal Профиль №2: $msg", msg.contains("Профиль №2"))
            assertFalse("Error must not leak host: $msg", msg.contains(secretHost))
            assertFalse("Error must not leak secret: $msg", msg.contains(secretPass))
        }
    }

    @Test
    fun r01_exportToJsonRejectsUnrestorableProfile() {
        val broken = VpnProfile(
            id = "p-broken",
            name = "Broken",
            protocol = ProfileProtocol.VLESS,
            address = "198.51.100.1",
            port = 443,
            rawUri = "",
            configJson = "{}",
        )
        assertThrows(IllegalArgumentException::class.java) {
            BackupManager.exportToJson(AppSettings(), emptyList(), listOf(broken))
        }
    }

    @Test
    fun r02_rejectsCorruptedRoutingSettingsInsteadOfSilentFallback() {
        val invalidSettings = listOf(
            // Unknown enum values.
            JSONObject().put("splitTunnelMode", "UNKNOWN_MODE"),
            JSONObject().put("autoUpdateMode", "WEEKLY"),
            // Explicit null on non-nullable fields.
            JSONObject().put("splitTunnelMode", JSONObject.NULL),
            JSONObject().put("allowedApps", JSONObject.NULL),
            JSONObject().put("excludedApps", JSONObject.NULL),
            JSONObject().put("ipv6Enabled", JSONObject.NULL),
            JSONObject().put("bypassLan", JSONObject.NULL),
            JSONObject().put("hy2ViaXray", JSONObject.NULL),
            JSONObject().put("mtu", JSONObject.NULL),
            JSONObject().put("dnsServer", JSONObject.NULL),
            JSONObject().put("checkIntervalSec", JSONObject.NULL),
            // Wrong types for app lists (including inactive list!).
            JSONObject().put("splitTunnelMode", "EXCLUDE").put("allowedApps", "org.mozilla.firefox"),
            JSONObject().put("splitTunnelMode", "INCLUDE").put("excludedApps", "com.bank.app"),
            // Mixed, blank, or null elements in active and inactive app lists.
            JSONObject().put("splitTunnelMode", "INCLUDE").put("allowedApps", JSONArray().put("org.mozilla.firefox"))
                .put("excludedApps", JSONArray().put("com.bank.app").put(123)),
            JSONObject().put("splitTunnelMode", "EXCLUDE").put("allowedApps", JSONArray().put("   ")),
            JSONObject().put("splitTunnelMode", "EXCLUDE").put("excludedApps", JSONArray().put(JSONObject.NULL)),
            // Wrong types for flags and numbers.
            JSONObject().put("ipv6Enabled", "true"),
            JSONObject().put("bypassLan", 1),
            JSONObject().put("hy2ViaXray", "false"),
            JSONObject().put("autoFailoverEnabled", 0),
            JSONObject().put("mtu", "1240"),
            JSONObject().put("mtu", 900),
            JSONObject().put("mtu", 1600),
            JSONObject().put("checkIntervalSec", "15"),
            JSONObject().put("autoUpdateDailyHour", 25),
            JSONObject().put("autoUpdateIntervalMinutes", 5),
            JSONObject().put("accent", 9),
            JSONObject().put("selectedProfileId", 42),
            // Invalid DNS list.
            JSONObject().put("dnsServer", "not-an-ip"),
            JSONObject().put("dnsServer", 123),
        )
        for (badSettings in invalidSettings) {
            val root = backup().put("settings", badSettings)
            val result = BackupManager.parseBackupJson(root.toString())
            assertTrue("R02: expected rejection for $badSettings", result.isFailure)
        }
    }

    @Test
    fun r02_preservesUninstalledAppsAndEmptyIncludeAndEnforcesTunPolicy() {
        val uninstalledPkg = "com.uninstalled.synthetic.app"
        val withUninstalled = BackupManager.exportToJson(
            AppSettings(
                splitTunnelEnabled = true,
                splitTunnelMode = SplitTunnelMode.INCLUDE,
                allowedApps = setOf(uninstalledPkg),
                excludedApps = setOf("com.other.uninstalled"),
            ),
            emptyList(),
            emptyList(),
        )
        val restored = BackupManager.parseBackupJson(withUninstalled).getOrThrow().settings
        assertTrue(restored.splitTunnelEnabled)
        assertEquals(SplitTunnelMode.INCLUDE, restored.splitTunnelMode)
        assertEquals(setOf(uninstalledPkg), restored.allowedApps)
        assertEquals(setOf("com.other.uninstalled"), restored.excludedApps)
        // TunPolicy refuses to widen routes when none of the INCLUDE apps are installed.
        assertThrows(IllegalArgumentException::class.java) {
            TunPolicy.resolve(restored, ownUid = 10001) { null }
        }

        // Empty INCLUDE must NOT be silently converted to EXCLUDE.
        val emptyIncludeJson = backup().put(
            "settings",
            JSONObject()
                .put("splitTunnelMode", SplitTunnelMode.INCLUDE.name)
                .put("allowedApps", JSONArray()),
        )
        val emptyInclude = BackupManager.parseBackupJson(emptyIncludeJson.toString()).getOrThrow().settings
        assertTrue(emptyInclude.splitTunnelEnabled)
        assertEquals(SplitTunnelMode.INCLUDE, emptyInclude.splitTunnelMode)
        assertTrue(emptyInclude.allowedApps.isEmpty())
        assertThrows(IllegalArgumentException::class.java) {
            TunPolicy.resolve(emptyInclude, ownUid = 10001) { 10002 }
        }
    }

    @Test
    fun r02_acceptsBomLegacyV1AndKeepsLocalLibraryParsingLenient() {
        val legacyV1 = "\uFEFF" + backup(
            groups = JSONArray().put(group("sub_1")),
            profiles = JSONArray().put(profile("p1").put("subscriptionId", "sub_1")),
        ).toString()
        val restored = ByteArrayInputStream(legacyV1.toByteArray(Charsets.UTF_8))
            .use(BackupManager::readBackup)
        assertEquals(1, restored.profiles.size)
        assertEquals(SplitTunnelMode.EXCLUDE, restored.settings.splitTunnelMode)
        assertEquals(NetworkValidators.DEFAULT_DNS_STRING, restored.settings.dnsServer)
        assertTrue(restored.settings.hy2ViaXray)

        // Local library read (fromBackup = false) remains lenient for existing installs.
        val (localLenient, _) = LibraryJsonCodec.parseSettings(
            obj = JSONObject()
                .put("splitTunnelMode", "UNKNOWN_MODE")
                .put("allowedApps", "not-an-array")
                .put("mtu", 900),
            migrateLegacyDefaultDns = false,
            includeRuntimeTimestamps = true,
            fromBackup = false,
        )
        assertEquals(SplitTunnelMode.EXCLUDE, localLenient.splitTunnelMode)
        assertTrue(localLenient.allowedApps.isEmpty())
        assertEquals(1200, localLenient.mtu)
    }

    @Test
    fun r02_zeroProfilesWithNonEmptyGroupsWarnsExplicitlyAndSideEffectsWaitForConfirmation() {
        val groupsOnly = backup(groups = JSONArray().put(group("sub_only")))
        var storageWrites = 0
        var historyMutations = 0
        var workManagerSyncs = 0

        val payload = ByteArrayInputStream(groupsOnly.toString().toByteArray(Charsets.UTF_8))
            .use(BackupManager::readBackup)
        val preview = BackupRestorePreview(payload)
        assertEquals(0, preview.profileCount)
        assertEquals(1, preview.groupCount)
        assertFalse(preview.clearsLibrary)
        assertTrue(preview.clearsProfiles)
        val warning = checkNotNull(preview.warningText())
        assertTrue("Warning must explain 0 profiles consequence: $warning", warning.contains("нет серверов"))

        // Before confirmation: zero side effects.
        assertEquals(0, storageWrites)
        assertEquals(0, historyMutations)
        assertEquals(0, workManagerSyncs)

        // Cancel consumes preview with zero side effects.
        assertNull(preview.finish(confirmed = false))
        assertNull(preview.finish(confirmed = true))
        assertEquals(0, storageWrites)
        assertEquals(0, historyMutations)
        assertEquals(0, workManagerSyncs)

        // Confirmed once -> executes once; second confirm is a no-op.
        val secondPreview = BackupRestorePreview(payload)
        fun applyIfConfirmed(p: BackupRestorePreview, confirmed: Boolean) {
            val chosen = p.finish(confirmed) ?: return
            storageWrites++
            if (chosen.settings.adaptiveRecovery) historyMutations++
            workManagerSyncs++
        }
        applyIfConfirmed(secondPreview, confirmed = true)
        applyIfConfirmed(secondPreview, confirmed = true)
        assertEquals(1, storageWrites)
        assertEquals(0, historyMutations)
        assertEquals(1, workManagerSyncs)
    }

    @Test
    fun r12_backupRoundTripAndLegacyLibraryPreserveCustomNameFlagAccurately() {
        val subUrl = "https://backup-names.example/sub"
        val uri1 = "vless://11111111-2222-3333-4444-555555555555@198.51.100.10:443?security=tls#Orig-1"
        val uri2 = "vless://22222222-3333-4444-5555-666666666666@198.51.100.11:443?security=tls#Orig-2"
        val p1 = ShareLinkParsers.parseUri(uri1, 0)!!
        val p2 = ShareLinkParsers.parseUri(uri2, 1)!!

        var state = SubscriptionManager.upsertUrlSubscription(
            LibraryState(emptyList(), emptyList(), null),
            com.mirage.vpn.parser.FetchedSubscription("", SubscriptionInfo(url = subUrl, title = "Sub", lastUpdatedMs = 100L)),
            listOf(p1, p2),
        ).first
        val p1Id = state.profiles.first { it.name == "Orig-1" }.id
        val p2Id = state.profiles.first { it.name == "Orig-2" }.id
        state = SubscriptionManager.renameProfile(state, p1Id, "Pinned Name")

        // Полный цикл резервной копии v1
        val exported = BackupManager.exportToJson(
            settings = AppSettings(selectedProfileId = p1Id),
            subscriptions = state.subscriptions,
            profiles = state.profiles,
            nowMs = 1_000L,
        )
        val restored = BackupManager.parseBackupJson(exported).getOrThrow()
        assertEquals(1, JSONObject(exported).getInt("backupVersion"))
        assertEquals("Pinned Name", restored.profiles.first { it.id == p1Id }.name)
        assertTrue(restored.profiles.first { it.id == p1Id }.customName)
        assertEquals("Orig-2", restored.profiles.first { it.id == p2Id }.name)
        assertFalse(restored.profiles.first { it.id == p2Id }.customName)

        // Последующее обновление подписки после восстановления сохраняет имя только у p1
        val p1New = ShareLinkParsers.parseUri(uri1.replace("#Orig-1", "#Provider-1-v2"), 0)!!
        val p2New = ShareLinkParsers.parseUri(uri2.replace("#Orig-2", "#Provider-2-v2"), 1)!!
        val refreshed = SubscriptionManager.upsertUrlSubscription(
            LibraryState(restored.subscriptions, restored.profiles, restored.settings.selectedProfileId),
            com.mirage.vpn.parser.FetchedSubscription("", SubscriptionInfo(url = subUrl, title = "Sub", lastUpdatedMs = 200L)),
            listOf(p1New, p2New),
        ).first
        assertEquals("Pinned Name", refreshed.profiles.first { it.id == p1Id }.name)
        assertTrue(refreshed.profiles.first { it.id == p1Id }.customName)
        assertEquals("Provider-2-v2", refreshed.profiles.first { it.id == p2Id }.name)
        assertFalse(refreshed.profiles.first { it.id == p2Id }.customName)

        // Старая библиотека / копия без поля customName сохраняет видимое имя без выдумывания признака
        val legacyRoot = JSONObject(exported)
        val legacyArr = legacyRoot.getJSONArray("profiles")
        for (i in 0 until legacyArr.length()) {
            legacyArr.getJSONObject(i).remove("customName")
        }
        val fromLegacyBackup = BackupManager.parseBackupJson(legacyRoot.toString()).getOrThrow()
        assertEquals("Pinned Name", fromLegacyBackup.profiles.first { it.id == p1Id }.name)
        assertFalse(fromLegacyBackup.profiles.first { it.id == p1Id }.customName)
        val fromLegacyLocal = LibraryJsonCodec.parseProfiles(legacyArr, fromBackup = false)
        assertEquals("Pinned Name", fromLegacyLocal.first { it.id == p1Id }.name)
        assertFalse(fromLegacyLocal.first { it.id == p1Id }.customName)

        // Повреждённый тип customName отклоняется в копии
        val damaged = JSONObject(exported)
        damaged.getJSONArray("profiles").getJSONObject(0).put("customName", "yes")
        val failure = BackupManager.parseBackupJson(damaged.toString()).exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains("Профиль №1"))
    }

    @Test
    fun d03_rejectsDamagedLinkedOutboundCycleAndUnknownXrayProtocol() {
        val secretHost = "linked-secret.internal.test"
        val secretUuid = "99999999-aaaa-bbbb-cccc-dddddddddddd"
        val validPrimaryWithBrokenTrojanLink = """{
            "outbounds": [
                {
                    "tag": "entry",
                    "protocol": "vless",
                    "settings": {"vnext": [{"address": "$secretHost", "port": 443, "users": [{"id": "$secretUuid", "encryption": "none"}]}]},
                    "proxySettings": {"tag": "next-hop"}
                },
                {
                    "tag": "next-hop",
                    "protocol": "trojan",
                    "settings": {}
                }
            ]
        }"""
        val dialerCycle = """{
            "outbounds": [
                {
                    "tag": "hop-a",
                    "protocol": "vless",
                    "settings": {"vnext": [{"address": "$secretHost", "port": 443, "users": [{"id": "$secretUuid"}]}]},
                    "streamSettings": {"sockopt": {"dialerProxy": "hop-b"}}
                },
                {
                    "tag": "hop-b",
                    "protocol": "socks",
                    "settings": {"servers": [{"address": "$secretHost", "port": 1080}]},
                    "streamSettings": {"sockopt": {"dialerProxy": "hop-a"}}
                }
            ]
        }"""
        val unknownProto = """{"outbounds":[{"protocol":"bogus_proto","settings":{"address":"$secretHost","port":443}}]}"""
        val selfCycle = """{"outbounds":[{"tag":"self","protocol":"vless","settings":{"vnext":[{"address":"$secretHost","port":443,"users":[{"id":"$secretUuid"}]}]},"proxySettings":{"tag":"self"}}]}"""
        val dnsOutRef = """{"outbounds":[{"tag":"dns-out","protocol":"dns"},{"tag":"entry","protocol":"vless","settings":{"vnext":[{"address":"$secretHost","port":443,"users":[{"id":"$secretUuid"}]}]},"streamSettings":{"sockopt":{"dialerProxy":"dns-out"}}}]}"""
        val deepChainOutbounds = JSONArray().apply {
            for (i in 0..17) {
                val ob = JSONObject()
                    .put("tag", "hop-$i")
                    .put("protocol", "socks")
                    .put("settings", JSONObject().put("servers", JSONArray().put(JSONObject().put("address", secretHost).put("port", 1080))))
                if (i < 17) {
                    ob.put("streamSettings", JSONObject().put("sockopt", JSONObject().put("dialerProxy", "hop-${i + 1}")))
                }
                put(ob)
            }
        }
        val deepChain = JSONObject().put("outbounds", deepChainOutbounds).toString()

        for ((label, cfg, proto) in listOf(
            Triple("broken linked trojan", validPrimaryWithBrokenTrojanLink, ProfileProtocol.VLESS.name),
            Triple("dialerProxy cycle", dialerCycle, ProfileProtocol.XRAY_JSON.name),
            Triple("self cycle", selfCycle, ProfileProtocol.XRAY_JSON.name),
            Triple("dns-out ref", dnsOutRef, ProfileProtocol.XRAY_JSON.name),
            Triple("excessive depth", deepChain, ProfileProtocol.XRAY_JSON.name),
            Triple("unknown protocol", unknownProto, ProfileProtocol.XRAY_JSON.name),
        )) {
            val root = backup(
                profiles = JSONArray()
                    .put(profile("ok-1"))
                    .put(JSONObject().put("id", "bad").put("name", label).put("protocol", proto).put("configJson", cfg)),
            )
            var previewCreated = false
            var writeCalls = 0
            val failure = runCatching {
                val payload = BackupManager.parseBackupJson(root.toString()).getOrThrow()
                previewCreated = true
                BackupRestorePreview(payload).finish(confirmed = true)?.let { writeCalls++ }
            }.exceptionOrNull()

            assertTrue("D03: expected rejection for $label", failure != null)
            assertFalse("No preview for $label", previewCreated)
            assertEquals("No writes for $label", 0, writeCalls)
            val msg = failure?.message.orEmpty()
            assertTrue("Must mention Профиль №2 for $label: $msg", msg.contains("Профиль №2"))
            assertFalse("Must not leak host: $msg", msg.contains(secretHost))
            assertFalse("Must not leak uuid: $msg", msg.contains(secretUuid))
        }
    }

    @Test
    fun a03_outboundDepthBoundaryAndChain8000With1mStack() {
        fun buildChainConfig(maxEdgeIndex: Int): String {
            val outbounds = JSONArray()
            for (i in 0..maxEdgeIndex) {
                val ob = JSONObject()
                    .put("tag", "hop-$i")
                    .put("protocol", "socks")
                    .put(
                        "settings",
                        JSONObject().put(
                            "servers",
                            JSONArray().put(
                                JSONObject().put("address", "198.51.100.1").put("port", 1080),
                            ),
                        ),
                    )
                if (i < maxEdgeIndex) {
                    ob.put("streamSettings", JSONObject().put("sockopt", JSONObject().put("dialerProxy", "hop-${i + 1}")))
                }
                outbounds.put(ob)
            }
            return JSONObject().put("outbounds", outbounds).toString()
        }

        fun backupWithChain(id: String, configJson: String): ByteArray = backup(
            profiles = JSONArray()
                .put(profile("ok-1"))
                .put(
                    JSONObject()
                        .put("id", id)
                        .put("name", id)
                        .put("protocol", ProfileProtocol.XRAY_JSON.name)
                        .put("configJson", configJson),
                ),
        ).toString().toByteArray(Charsets.UTF_8)

        // Exact boundary: 16 edges (17 outbounds) is accepted.
        val valid16Bytes = backupWithChain("chain-16", buildChainConfig(16))
        val valid16 = ByteArrayInputStream(valid16Bytes).use(BackupManager::readBackup)
        assertEquals(2, valid16.profiles.size)

        // Exceeding boundary: 17 edges (18 outbounds) is rejected with controlled error before preview/write.
        val invalid17Bytes = backupWithChain("chain-17", buildChainConfig(17))
        var preview17 = false
        val err17 = runCatching {
            ByteArrayInputStream(invalid17Bytes).use(BackupManager::readBackup)
            preview17 = true
        }.exceptionOrNull()
        assertTrue("Expected IllegalArgumentException for depth 17, got $err17", err17 is IllegalArgumentException)
        assertFalse(preview17)
        assertTrue(err17?.message.orEmpty().contains("Профиль №2"))

        // Chain of 8000 edges on a 1 MiB stack must fail cleanly without StackOverflowError.
        val invalid8000Bytes = backupWithChain("chain-8000", buildChainConfig(8000))
        var threadResult: Throwable? = null
        var preview8000 = false
        val worker = Thread(
            null,
            {
                threadResult = try {
                    ByteArrayInputStream(invalid8000Bytes).use(BackupManager::readBackup)
                    preview8000 = true
                    null
                } catch (t: Throwable) {
                    t
                }
            },
            "a03-depth-8000",
            1L * 1024 * 1024,
        )
        worker.start()
        worker.join()
        assertFalse("StackOverflowError must not occur", threadResult is StackOverflowError)
        assertTrue("Expected IllegalArgumentException for chain 8000, got $threadResult", threadResult is IllegalArgumentException)
        assertFalse(preview8000)
        assertTrue(threadResult?.message.orEmpty().contains("Профиль №2"))
    }

    @Test
    fun s2_splitTunnelMigrationTableMatchesAcrossDiskReaderCodecAndBackupV1() {
        data class Case(
            val label: String,
            val json: JSONObject,
            val expectedEnabled: Boolean,
            val expectedMode: SplitTunnelMode,
            val expectedExcluded: Set<String>,
            val expectedAllowed: Set<String>,
        )

        val cases = listOf(
            Case(
                label = "missing key + INCLUDE empty",
                json = JSONObject().put("splitTunnelMode", "INCLUDE").put("allowedApps", JSONArray()),
                expectedEnabled = true,
                expectedMode = SplitTunnelMode.INCLUDE,
                expectedExcluded = emptySet(),
                expectedAllowed = emptySet(),
            ),
            Case(
                label = "missing key + INCLUDE non-empty",
                json = JSONObject()
                    .put("splitTunnelMode", "INCLUDE")
                    .put("allowedApps", JSONArray().put("org.mozilla.firefox")),
                expectedEnabled = true,
                expectedMode = SplitTunnelMode.INCLUDE,
                expectedExcluded = emptySet(),
                expectedAllowed = setOf("org.mozilla.firefox"),
            ),
            Case(
                label = "missing key + EXCLUDE non-empty excludedApps",
                json = JSONObject()
                    .put("splitTunnelMode", "EXCLUDE")
                    .put("excludedApps", JSONArray().put("com.bank.app")),
                expectedEnabled = true,
                expectedMode = SplitTunnelMode.EXCLUDE,
                expectedExcluded = setOf("com.bank.app"),
                expectedAllowed = emptySet(),
            ),
            Case(
                label = "missing key + EXCLUDE empty excludedApps + non-empty inactive allowedApps",
                json = JSONObject()
                    .put("splitTunnelMode", "EXCLUDE")
                    .put("excludedApps", JSONArray())
                    .put("allowedApps", JSONArray().put("org.mozilla.firefox")),
                expectedEnabled = false,
                expectedMode = SplitTunnelMode.EXCLUDE,
                expectedExcluded = emptySet(),
                expectedAllowed = setOf("org.mozilla.firefox"),
            ),
            Case(
                label = "missing key + default empty",
                json = JSONObject(),
                expectedEnabled = false,
                expectedMode = SplitTunnelMode.EXCLUDE,
                expectedExcluded = emptySet(),
                expectedAllowed = emptySet(),
            ),
            Case(
                label = "explicit false overrides INCLUDE and non-empty lists",
                json = JSONObject()
                    .put("splitTunnelEnabled", false)
                    .put("splitTunnelMode", "INCLUDE")
                    .put("excludedApps", JSONArray().put("com.bank.app"))
                    .put("allowedApps", JSONArray().put("org.mozilla.firefox")),
                expectedEnabled = false,
                expectedMode = SplitTunnelMode.INCLUDE,
                expectedExcluded = setOf("com.bank.app"),
                expectedAllowed = setOf("org.mozilla.firefox"),
            ),
            Case(
                label = "explicit true with EXCLUDE empty",
                json = JSONObject()
                    .put("splitTunnelEnabled", true)
                    .put("splitTunnelMode", "EXCLUDE")
                    .put("excludedApps", JSONArray()),
                expectedEnabled = true,
                expectedMode = SplitTunnelMode.EXCLUDE,
                expectedExcluded = emptySet(),
                expectedAllowed = emptySet(),
            ),
        )

        val store = LibraryFileStore()
        val tempDir = java.nio.file.Files.createTempDirectory("ns-split-migration").toFile()
        try {
            for (c in cases) {
                val settingsFile = java.io.File(tempDir, "settings.json")
                settingsFile.writeText(c.json.toString(), Charsets.UTF_8)

                // Disk reader (strict) used by NullSpaceStorage and LibraryTransaction.
                val fromDiskStrict = store.readSettingsUnlocked(tempDir, noBackupDir = null, strict = true)
                assertEquals("${c.label}: disk strict enabled", c.expectedEnabled, fromDiskStrict.splitTunnelEnabled)
                assertEquals("${c.label}: disk strict mode", c.expectedMode, fromDiskStrict.splitTunnelMode)
                assertEquals("${c.label}: disk strict excluded", c.expectedExcluded, fromDiskStrict.excludedApps)
                assertEquals("${c.label}: disk strict allowed", c.expectedAllowed, fromDiskStrict.allowedApps)

                // Disk reader (lenient).
                val fromDiskLenient = store.readSettingsUnlocked(tempDir, noBackupDir = null, strict = false)
                assertEquals("${c.label}: disk lenient", fromDiskStrict, fromDiskLenient)

                // Backup v1 reader.
                val fromV1 = BackupManager.parseBackupJson(backup().put("settings", JSONObject(c.json.toString())).toString())
                    .getOrThrow().settings
                assertEquals("${c.label}: v1 enabled", c.expectedEnabled, fromV1.splitTunnelEnabled)
                assertEquals("${c.label}: v1 mode", c.expectedMode, fromV1.splitTunnelMode)
                assertEquals("${c.label}: v1 excluded", c.expectedExcluded, fromV1.excludedApps)
                assertEquals("${c.label}: v1 allowed", c.expectedAllowed, fromV1.allowedApps)

                // Re-saving preserves explicit flag and both sets.
                store.saveSettingsUnlocked(tempDir, noBackupDir = null, settings = fromDiskStrict)
                val savedJson = JSONObject(settingsFile.readText(Charsets.UTF_8))
                assertTrue("${c.label}: re-saved JSON must contain splitTunnelEnabled", savedJson.has("splitTunnelEnabled"))
                assertEquals("${c.label}: re-saved flag", c.expectedEnabled, savedJson.getBoolean("splitTunnelEnabled"))
                val reloaded = store.readSettingsUnlocked(tempDir, noBackupDir = null, strict = true)
                assertEquals("${c.label}: reloaded after re-save", fromDiskStrict, reloaded)
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun s2_b1_backupV1V2ExportImportRejectionsAndNoConsentLeak() {
        // Paused INCLUDE -> v2 (incompatible with old v1-only importer).
        val pausedInclude = AppSettings(
            splitTunnelEnabled = false,
            splitTunnelMode = SplitTunnelMode.INCLUDE,
            excludedApps = setOf("com.bank.app"),
            allowedApps = setOf("org.mozilla.firefox", "com.uninstalled.pkg"),
            adaptiveRecovery = true,
            adaptiveConsentVersion = 1,
            adaptiveDualSlotConsent = true,
            adaptiveAutoNativeHy2Consent = true,
            adaptiveExperimentsConsent = true,
            adaptiveResetGeneration = 7L,
            lastAutoUpdateMs = 111L,
            nextAutoUpdateMs = 222L,
        )
        val exportedPausedInclude = BackupManager.exportToJson(pausedInclude, emptyList(), emptyList(), nowMs = 500L)
        val pausedIncludeRoot = JSONObject(exportedPausedInclude)
        assertEquals(BackupManager.BACKUP_VERSION_V2, pausedIncludeRoot.getInt("backupVersion"))
        // Old v1-only importer refuses incompatible backupVersion != 1.
        assertFalse(pausedIncludeRoot.getInt("backupVersion") == BackupManager.BACKUP_VERSION)
        val pausedSettingsJson = pausedIncludeRoot.getJSONObject("settings")
        assertEquals(false, pausedSettingsJson.getBoolean("splitTunnelEnabled"))
        assertEquals("INCLUDE", pausedSettingsJson.getString("splitTunnelMode"))
        assertEquals(1, pausedSettingsJson.getJSONArray("excludedApps").length())
        assertEquals(2, pausedSettingsJson.getJSONArray("allowedApps").length())
        // Must not export runtime timers or DEBUG/adaptive consents.
        for (forbidden in listOf(
            "lastAutoUpdateMs", "nextAutoUpdateMs", "adaptiveRecovery", "adaptiveConsentVersion",
            "adaptiveDualSlotConsent", "adaptiveAutoNativeHy2Consent", "adaptiveExperimentsConsent",
            "adaptiveResetGeneration",
        )) {
            assertFalse("Must not export $forbidden", pausedSettingsJson.has(forbidden))
        }
        val restoredPausedInclude = BackupManager.parseBackupJson(exportedPausedInclude).getOrThrow().settings
        assertFalse(restoredPausedInclude.splitTunnelEnabled)
        assertEquals(SplitTunnelMode.INCLUDE, restoredPausedInclude.splitTunnelMode)
        assertEquals(setOf("com.bank.app"), restoredPausedInclude.excludedApps)
        assertEquals(setOf("org.mozilla.firefox", "com.uninstalled.pkg"), restoredPausedInclude.allowedApps)
        assertFalse(restoredPausedInclude.adaptiveRecovery)
        assertEquals(0, restoredPausedInclude.adaptiveConsentVersion)
        assertFalse(restoredPausedInclude.adaptiveDualSlotConsent)
        assertFalse(restoredPausedInclude.adaptiveAutoNativeHy2Consent)
        assertFalse(restoredPausedInclude.adaptiveExperimentsConsent)

        // Paused EXCLUDE with non-empty excludedApps -> v2, preserves both lists when OFF.
        val pausedExclude = AppSettings(
            splitTunnelEnabled = false,
            splitTunnelMode = SplitTunnelMode.EXCLUDE,
            excludedApps = setOf("com.bank.app"),
            allowedApps = setOf("org.mozilla.firefox"),
        )
        val exportedPausedExclude = BackupManager.exportToJson(pausedExclude, emptyList(), emptyList(), nowMs = 500L)
        assertEquals(BackupManager.BACKUP_VERSION_V2, JSONObject(exportedPausedExclude).getInt("backupVersion"))
        val restoredPausedExclude = BackupManager.parseBackupJson(exportedPausedExclude).getOrThrow().settings
        assertFalse(restoredPausedExclude.splitTunnelEnabled)
        assertEquals(SplitTunnelMode.EXCLUDE, restoredPausedExclude.splitTunnelMode)
        assertEquals(setOf("com.bank.app"), restoredPausedExclude.excludedApps)
        assertEquals(setOf("org.mozilla.firefox"), restoredPausedExclude.allowedApps)

        // Enabled EXCLUDE with empty excludedApps -> v1 (same routing on legacy clients).
        val enabledEmptyExclude = AppSettings(splitTunnelEnabled = true, splitTunnelMode = SplitTunnelMode.EXCLUDE)
        val exportedEnabledEmpty = BackupManager.exportToJson(enabledEmptyExclude, emptyList(), emptyList(), nowMs = 500L)
        assertEquals(BackupManager.BACKUP_VERSION, JSONObject(exportedEnabledEmpty).getInt("backupVersion"))
        assertTrue(BackupManager.parseBackupJson(exportedEnabledEmpty).getOrThrow().settings.splitTunnelEnabled)

        // v2 without splitTunnelEnabled key -> rejected.
        val v2MissingKey = backup()
            .put("backupVersion", BackupManager.BACKUP_VERSION_V2)
            .put("settings", JSONObject().put("splitTunnelMode", "EXCLUDE"))
        assertTrue(BackupManager.parseBackupJson(v2MissingKey.toString()).isFailure)

        // Version 99 -> rejected.
        val v99 = backup().put("backupVersion", 99)
        assertTrue(BackupManager.parseBackupJson(v99.toString()).isFailure)

        // Corrupted split-tunnel fields rejected in BOTH v1 and v2.
        val corruptedPayloads = listOf(
            JSONObject().put("splitTunnelEnabled", JSONObject.NULL),
            JSONObject().put("splitTunnelEnabled", "false"),
            JSONObject().put("splitTunnelEnabled", 0),
            JSONObject().put("splitTunnelEnabled", true).put("splitTunnelMode", "UNKNOWN_MODE"),
            JSONObject().put("splitTunnelEnabled", true).put("excludedApps", JSONArray().put("")),
            JSONObject().put("splitTunnelEnabled", true).put("allowedApps", JSONArray().put("   ")),
        )
        for (version in listOf(BackupManager.BACKUP_VERSION, BackupManager.BACKUP_VERSION_V2)) {
            for (bad in corruptedPayloads) {
                val root = backup().put("backupVersion", version).put("settings", bad)
                assertTrue("Expected failure for v$version $bad", BackupManager.parseBackupJson(root.toString()).isFailure)
            }
        }

        // Restoring backup with injected DEBUG/adaptive consents drops all consents and disables adaptiveRecovery.
        val withInjectedConsents = backup()
            .put("backupVersion", BackupManager.BACKUP_VERSION_V2)
            .put(
                "settings",
                JSONObject()
                    .put("splitTunnelEnabled", false)
                    .put("splitTunnelMode", "INCLUDE")
                    .put("adaptiveRecovery", true)
                    .put("adaptiveConsentVersion", 1)
                    .put("adaptiveDualSlotConsent", true)
                    .put("adaptiveAutoNativeHy2Consent", true)
                    .put("adaptiveExperimentsConsent", true),
            )
        val restoredNoConsents = BackupManager.parseBackupJson(withInjectedConsents.toString()).getOrThrow().settings
        assertFalse(restoredNoConsents.adaptiveRecovery)
        assertEquals(0, restoredNoConsents.adaptiveConsentVersion)
        assertFalse(restoredNoConsents.adaptiveDualSlotConsent)
        assertFalse(restoredNoConsents.adaptiveAutoNativeHy2Consent)
        assertFalse(restoredNoConsents.adaptiveExperimentsConsent)
    }

    @Test
    fun s2_corruptedDiskSettingsFailStrictReadWithoutOverwritingOrWideningToAllApps() {
        val store = LibraryFileStore()
        val tempDir = java.nio.file.Files.createTempDirectory("ns-split-corrupt").toFile()
        try {
            val settingsFile = java.io.File(tempDir, "settings.json")
            val corruptedCases = listOf(
                JSONObject().put("splitTunnelMode", "INCLUDE").put("splitTunnelEnabled", JSONObject.NULL),
                JSONObject().put("splitTunnelMode", "INCLUDE").put("splitTunnelEnabled", "false"),
                JSONObject().put("splitTunnelMode", "EXCLUDE")
                    .put("excludedApps", JSONArray().put("com.bank.app"))
                    .put("splitTunnelEnabled", 0),
                JSONObject().put("splitTunnelMode", "UNKNOWN_MODE").put("dnsServer", "1.1.1.1"),
                JSONObject().put("splitTunnelMode", "INCLUDE").put("allowedApps", JSONArray().put("")),
                JSONObject().put("splitTunnelMode", "EXCLUDE").put("excludedApps", JSONArray().put("   ")),
            )
            for (bad in corruptedCases) {
                val originalText = bad.toString()
                settingsFile.writeText(originalText, Charsets.UTF_8)
                assertThrows(IllegalArgumentException::class.java) {
                    store.readSettingsUnlocked(tempDir, noBackupDir = null, strict = true)
                }
                // File on disk must remain untouched (no silent overwrite with defaults).
                assertEquals(originalText, settingsFile.readText(Charsets.UTF_8))
            }

            for (bad in corruptedCases) {
                val original = bad.put("dnsServer", "1.1.1.1").toString()
                settingsFile.writeText(original)
                repeat(2) {
                    store.readSettingsUnlocked(tempDir, null, strict = false)
                    assertEquals(original, settingsFile.readText())
                    assertThrows(IllegalArgumentException::class.java) {
                        store.readSettingsUnlocked(tempDir, null, strict = true)
                    }
                }
            }
            settingsFile.writeText("""{"dnsServer":"1.1.1.1","excludedApps":["com.bank.app"]}""")
            val migrated = store.readSettingsUnlocked(tempDir, null)
            assertEquals(setOf("com.bank.app"), migrated.excludedApps)
            assertTrue(JSONObject(settingsFile.readText()).has("dnsCustomSet"))
            assertEquals(migrated, store.readSettingsUnlocked(tempDir, null, strict = true))

            // Even in non-strict codec parse, corrupted splitTunnelEnabled on an active rule must not become false.
            for (badFlag in listOf(JSONObject.NULL, "false", 0)) {
                val (parsedInclude, _) = LibraryJsonCodec.parseSettings(
                    obj = JSONObject().put("splitTunnelMode", "INCLUDE").put("splitTunnelEnabled", badFlag),
                    migrateLegacyDefaultDns = false,
                    includeRuntimeTimestamps = true,
                    strictSplitTunnel = false,
                )
                assertTrue("Corrupted flag $badFlag must not disable INCLUDE", parsedInclude.splitTunnelEnabled)

                val (parsedExclude, _) = LibraryJsonCodec.parseSettings(
                    obj = JSONObject()
                        .put("splitTunnelMode", "EXCLUDE")
                        .put("excludedApps", JSONArray().put("com.bank.app"))
                        .put("splitTunnelEnabled", badFlag),
                    migrateLegacyDefaultDns = false,
                    includeRuntimeTimestamps = true,
                    strictSplitTunnel = false,
                )
                assertTrue("Corrupted flag $badFlag must not disable non-empty EXCLUDE", parsedExclude.splitTunnelEnabled)
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
