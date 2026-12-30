package com.mirage.vpn.data

import com.mirage.vpn.parser.ShareLinkParsers
import com.mirage.vpn.vpn.adaptive.AdaptiveCapabilitiesSnapshot
import com.mirage.vpn.vpn.adaptive.AdaptiveLinkPropertiesSnapshot
import com.mirage.vpn.vpn.adaptive.AdaptiveLinkState
import com.mirage.vpn.vpn.adaptive.AdaptiveTransport
import com.mirage.vpn.vpn.adaptive.PhysicalRouteObservation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Targeted regressions for findings REV-03, REV-04, REV-05, REV-08 from the final independent review-audit.
 */
class ReviewAuditRegressionTest {

    @Test
    fun rev03_backupExportMatchesImportValidationForSubLegacyAndInvalidGroups() {
        // (a) Migrated sub_legacy with empty url must export and re-import cleanly.
        val legacyGroup = SubscriptionGroup(id = "sub_legacy", name = "Legacy", url = "", isManual = false)
        val json = BackupManager.exportToJson(AppSettings(), listOf(legacyGroup), emptyList(), nowMs = 1_000L)
        val parsed = BackupManager.parseBackupJson(json).getOrThrow()
        assertEquals(1, parsed.subscriptions.size)
        assertEquals("sub_legacy", parsed.subscriptions.single().id)

        // (b) Invalid groups (blank name, manual with url, non-http url) must be rejected at export time
        // so exportToJson never produces an unimportable backup.
        val invalidGroups = listOf(
            SubscriptionGroup(id = "sub_1", name = "   ", url = "https://example.test/sub", isManual = false),
            SubscriptionGroup(id = SubscriptionGroup.MANUAL_GROUP_ID, name = "Manual", url = "https://example.test/sub", isManual = true),
            SubscriptionGroup(id = "sub_2", name = "BadScheme", url = "ftp://example.test/sub", isManual = false),
            SubscriptionGroup(id = "sub_3", name = "BadHost", url = "https://bad host/sub", isManual = false),
        )
        for (bad in invalidGroups) {
            assertThrows("Expected exportToJson to reject $bad", IllegalArgumentException::class.java) {
                BackupManager.exportToJson(AppSettings(), listOf(bad), emptyList())
            }
        }
    }

    @Test
    fun rev04_adaptiveLinkStateOnPhysicalRouteWakesOnApi29OwnTunFallback() {
        var now = 1_000L
        val state = AdaptiveLinkState { now }
        assertTrue(state.onAvailable(100L))
        // On API 29, capabilities.ownVpn is always false, but linkProperties contains our TUN 198.18.0.1.
        assertTrue(
            state.onCapabilitiesChanged(
                100L,
                AdaptiveCapabilitiesSnapshot(
                    hasInternet = true,
                    notVpn = false,
                    notSuspended = true,
                    hasVpnTransport = true,
                    validated = true,
                    captivePortal = false,
                    notMetered = true,
                    transport = AdaptiveTransport.OTHER,
                    ownVpn = false,
                ),
            ),
        )
        assertTrue(
            state.onLinkPropertiesChanged(
                100L,
                AdaptiveLinkPropertiesSnapshot(
                    interfaceName = "tun0",
                    addresses = setOf("198.18.0.1"),
                    dnsServers = emptySet(),
                    privateDnsActive = false,
                    privateDnsServerName = null,
                    hasDefaultIpv4Route = true,
                    hasDefaultIpv6Route = false,
                    mtu = 1280,
                ),
            ),
        )
        val epochBefore = state.snapshot().linkEpoch
        now = 2_000L
        val obs = PhysicalRouteObservation(
            handle = 200L,
            capabilities = AdaptiveCapabilitiesSnapshot(
                hasInternet = true,
                notVpn = true,
                notSuspended = true,
                hasVpnTransport = false,
                validated = true,
                captivePortal = false,
                notMetered = true,
                transport = AdaptiveTransport.WIFI,
                ownVpn = false,
            ),
            properties = AdaptiveLinkPropertiesSnapshot(
                interfaceName = "wlan0",
                addresses = setOf("192.0.2.10"),
                dnsServers = setOf("1.1.1.1"),
                privateDnsActive = false,
                privateDnsServerName = null,
                hasDefaultIpv4Route = true,
                hasDefaultIpv6Route = false,
                mtu = 1500,
            ),
            blocked = false,
        )
        assertTrue("onPhysicalRoute must advance linkEpoch on API 29 own-TUN fallback", state.onPhysicalRoute(obs, sdkInt = 29))
        assertTrue(state.snapshot().linkEpoch > epochBefore)
    }

    @Test
    fun rev05_canonicalDedupKeyPreservesCaseSensitiveLegacySsBase64AndHandlesAtSignInPath() {
        // Legacy Shadowsocks without '@': case-sensitive Base64 payload must NOT be lowercased.
        val ssA = "ss://YWVzLTI1Ni1nY206UGFzc0FBQTE@example.test:8388"
        val ssLegacyUpper = "ss://YWVzLTI1Ni1nY206UGFzc0FBQTE=#A"
        val ssLegacyLower = "ss://ywvzltti1ni1ny206ugfzc0fbqte=#A"
        val keyUpper = ShareLinkParsers.canonicalDedupKey(ssLegacyUpper, "{}")
        val keyLower = ShareLinkParsers.canonicalDedupKey(ssLegacyLower, "{}")
        assertNotEquals("Legacy ss:// Base64 must stay case-sensitive", keyUpper, keyLower)
        assertNotEquals(keyUpper, ShareLinkParsers.canonicalDedupKey(ssA, "{}"))

        // URI with '@' inside path must still lowercase host correctly without corrupting path or userInfo.
        val vlessUpperHost = "vless://11111111-2222-3333-4444-555555555555@VPN.Example.COM:443/ws@v1?type=ws&security=tls#N1"
        val vlessLowerHost = "vless://11111111-2222-3333-4444-555555555555@vpn.example.com:443/ws@v1?security=tls&type=ws#N2"
        assertEquals(
            ShareLinkParsers.canonicalDedupKey(vlessUpperHost, "{}"),
            ShareLinkParsers.canonicalDedupKey(vlessLowerHost, "{}"),
        )
        // Different case in path after '/' must remain distinct.
        val vlessOtherPathCase = "vless://11111111-2222-3333-4444-555555555555@vpn.example.com:443/WS@v1?security=tls&type=ws#N3"
        assertNotEquals(
            ShareLinkParsers.canonicalDedupKey(vlessLowerHost, "{}"),
            ShareLinkParsers.canonicalDedupKey(vlessOtherPathCase, "{}"),
        )
    }

    @Test
    fun rev08_icLauncherXmlHasNoUtf8Bom() {
        val file = listOf(
            File("src/main/res/mipmap-anydpi/ic_launcher.xml"),
            File("app/src/main/res/mipmap-anydpi/ic_launcher.xml"),
        ).first { it.isFile }
        val bytes = file.readBytes()
        assertTrue(bytes.size >= 5)
        assertFalse(
            "ic_launcher.xml must not start with UTF-8 BOM",
            bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte(),
        )
        assertEquals('<'.code.toByte(), bytes[0])
    }
}
