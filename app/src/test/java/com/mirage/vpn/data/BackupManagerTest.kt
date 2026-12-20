package com.mirage.vpn.data

import com.mirage.vpn.parser.NetworkValidators
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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

        val emptyProfiles = """{"backupVersion":1,"settings":{"selectedProfileId":"x"},"subscriptions":[],"profiles":[]}"""
        assertNull(BackupManager.parseBackupJson(emptyProfiles).getOrThrow().settings.selectedProfileId)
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
}
