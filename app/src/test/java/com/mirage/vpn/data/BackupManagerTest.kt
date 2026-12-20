package com.mirage.vpn.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupManagerTest {

    @Test
    fun legacyBypassIsIgnoredAndNotExportedAgain() {
        val legacy = """{"backupVersion":1,"settings":{"bypassRu":true,"mtu":1280},"subscriptions":[],"profiles":[]}"""
        val restored = BackupManager.parseBackupJson(legacy).getOrThrow().settings
        assertEquals(AppSettings(mtu = 1280), restored)
        val exported = BackupManager.exportToJson(restored, emptyList(), emptyList())
        assertTrue("bypassRu" !in exported)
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
            geoAutoUpdate = true,
            geoLastUpdatedMs = 123456L,
            autoConnectOnBoot = true,
            autoFailoverEnabled = true,
            selectedProfileId = "p1",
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
        assertEquals(true, parsed.settings.geoAutoUpdate)
        assertEquals("p1", parsed.settings.selectedProfileId)
        assertEquals(1, parsed.subscriptions.size)
        assertEquals("MySub", parsed.subscriptions[0].name)
        assertEquals(1, parsed.profiles.size)
        assertEquals(45L, parsed.profiles[0].latencyMs)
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
}
