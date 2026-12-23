package com.mirage.vpn.core.adaptive

import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.OuterTransport
import com.mirage.vpn.data.PingStatus
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.parser.ShareLinkParsers
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class ProfileCapabilitiesTest {

    private val defaultSettings = AppSettings(hy2ViaXray = true)

    private fun parse(uri: String): VpnProfile =
        requireNotNull(ShareLinkParsers.parseUri(uri, 0)) { "Failed to parse test URI: $uri" }

    private fun validEchBase64(urlSafe: Boolean = false): String {
        // ECHConfigList: totalLen=8, version=0xfe0d, len=4, body=4 bytes.
        val bytes = byteArrayOf(0x00, 0x08, 0xfe.toByte(), 0x0d, 0x00, 0x04, 0x01, 0x02, 0x03, 0x04)
        return if (urlSafe) Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        else Base64.getEncoder().encodeToString(bytes)
    }

    @Test
    fun allSixProtocolsFollowBaseEligibilityRules() {
        val vlessReality = parse(
            "vless://11111111-1111-1111-1111-111111111111@entry.example.com:443" +
                "?encryption=none&security=reality&sni=example.org&pbk=testpubkey123&sid=abcd&type=tcp&flow=xtls-rprx-vision#vr",
        )
        val vrRes = ProfileCapabilities.inspect(vlessReality, defaultSettings)
        assertTrue(vrRes.rejectionReason.orEmpty(), vrRes.eligible)
        assertEquals(OuterTransport.TCP, vrRes.outerTransport)
        assertEquals(EngineKind.XRAY, vrRes.preferredEngine)
        assertEquals(setOf(StrategyId.BASE), vrRes.allowedStrategies)

        val vmessJson = JSONObject()
            .put("v", "2")
            .put("ps", "vm")
            .put("add", "vmess.example.com")
            .put("port", "443")
            .put("id", "22222222-2222-2222-2222-222222222222")
            .put("net", "ws")
            .put("tls", "tls")
            .put("sni", "vmess.example.com")
            .toString()
        val vmess = parse("vmess://${Base64.getEncoder().encodeToString(vmessJson.toByteArray())}")
        val vmRes = ProfileCapabilities.inspect(vmess, defaultSettings)
        assertTrue(vmRes.rejectionReason.orEmpty(), vmRes.eligible)
        assertEquals(OuterTransport.TCP, vmRes.outerTransport)
        assertEquals(EngineKind.XRAY, vmRes.preferredEngine)

        val trojan = parse("trojan://secretpass@trojan.example.com:443?sni=trojan.example.com#tr")
        val trRes = ProfileCapabilities.inspect(trojan, defaultSettings)
        assertTrue(trRes.rejectionReason.orEmpty(), trRes.eligible)
        assertEquals(OuterTransport.TCP, trRes.outerTransport)
        assertEquals(EngineKind.XRAY, trRes.preferredEngine)

        val ssCreds = Base64.getEncoder().encodeToString("aes-256-gcm:sspass".toByteArray())
        val ss = parse("ss://$ssCreds@ss.example.com:8388#ss")
        val ssRes = ProfileCapabilities.inspect(ss, defaultSettings)
        assertTrue(ssRes.rejectionReason.orEmpty(), ssRes.eligible)
        assertEquals(OuterTransport.TCP, ssRes.outerTransport)
        assertEquals(EngineKind.XRAY, ssRes.preferredEngine)

        val hy2Salamander = parse(
            "hy2://authpass@hy2.example.com:443?sni=hy2.example.com&obfs=salamander&obfs-password=salapass#hy2",
        )
        val hy2Res = ProfileCapabilities.inspect(hy2Salamander, defaultSettings)
        assertTrue(hy2Res.rejectionReason.orEmpty(), hy2Res.eligible)
        assertEquals(OuterTransport.QUIC_UDP, hy2Res.outerTransport)
        assertEquals(EngineKind.XRAY_HY2, hy2Res.preferredEngine)

        val hy2Gecko = parse(
            "hy2://authpass@hy2.example.com:443?sni=hy2.example.com&obfs=gecko&obfs-password=geckopass#gecko",
        )
        val geckoRes = ProfileCapabilities.inspect(hy2Gecko, defaultSettings)
        assertTrue(geckoRes.rejectionReason.orEmpty(), geckoRes.eligible)
        assertEquals(OuterTransport.QUIC_UDP, geckoRes.outerTransport)
        assertEquals(EngineKind.NATIVE_HY2, geckoRes.preferredEngine)

        val xrayJson = VpnProfile(
            id = "raw1",
            name = "Custom JSON",
            protocol = ProfileProtocol.XRAY_JSON,
            address = "json.example.com",
            port = 443,
            rawUri = "",
            configJson = """{"outbounds":[{"protocol":"vless","settings":{}}]}""",
        )
        val jsonRes = ProfileCapabilities.inspect(xrayJson, defaultSettings)
        assertFalse(jsonRes.eligible)
        assertEquals("xray_json_disallowed", jsonRes.rejectionReason)
    }

    @Test
    fun rejectsInsecureTransportsExtraPluginsShortObfsAndInvalidEchOrPin() {
        val plainVless = parse("vless://11111111-1111-1111-1111-111111111111@entry.example.com:80?type=tcp#plain")
        assertFalse(ProfileCapabilities.inspect(plainVless, defaultSettings).eligible)

        val plainTrojan = parse("trojan://secret@entry.example.com:80?security=none#plain")
        assertFalse(ProfileCapabilities.inspect(plainTrojan, defaultSettings).eligible)

        val badSsMethod = parse("ss://${Base64.getEncoder().encodeToString("rc4-md5:pw".toByteArray())}@ss.example.com:8388")
        assertFalse(ProfileCapabilities.inspect(badSsMethod, defaultSettings).eligible)

        val pluginSsUri = "ss://${Base64.getEncoder().encodeToString("aes-256-gcm:pw".toByteArray())}@ss.example.com:8388?plugin=obfs-local#pl"
        assertEquals(null, ShareLinkParsers.parseUri(pluginSsUri, 0))
        val legacyPluginSs = parse(
            "ss://${Base64.getEncoder().encodeToString("aes-256-gcm:pw".toByteArray())}@ss.example.com:8388#pl",
        ).copy(rawUri = pluginSsUri)
        assertFalse(ProfileCapabilities.inspect(legacyPluginSs, defaultSettings).eligible)

        val xhttpWithExtra = parse(
            "vless://11111111-1111-1111-1111-111111111111@entry.example.com:443" +
                "?security=tls&sni=entry.example.com&type=xhttp&extra=%7B%22scMaxEachPostBytes%22%3A1000%7D#xh",
        )
        assertEquals("xhttp_extra_disallowed", ProfileCapabilities.inspect(xhttpWithExtra, defaultSettings).rejectionReason)

        val xhttpClean = parse(
            "vless://11111111-1111-1111-1111-111111111111@entry.example.com:443?security=tls&sni=entry.example.com&type=xhttp#xh",
        )
        val xhttpRes = ProfileCapabilities.inspect(xhttpClean, defaultSettings)
        assertTrue(xhttpRes.eligible)
        assertEquals(OuterTransport.UNKNOWN, xhttpRes.outerTransport)

        val hy2InsecureNoPin = parse("hy2://auth@hy2.example.com:443?insecure=1")
        assertEquals("hy2_insecure_without_pin", ProfileCapabilities.inspect(hy2InsecureNoPin, defaultSettings).rejectionReason)

        val validPin = "ab".repeat(32)
        val hy2InsecureWithPin = parse("hy2://auth@hy2.example.com:443?insecure=1&pinSHA256=$validPin")
        assertTrue(ProfileCapabilities.inspect(hy2InsecureWithPin, defaultSettings).eligible)

        val vlessBadPin = parse(
            "vless://11111111-1111-1111-1111-111111111111@entry.example.com:443?security=tls&sni=entry.example.com&pcs=not-a-pin",
        )
        assertEquals("invalid_pin", ProfileCapabilities.inspect(vlessBadPin, defaultSettings).rejectionReason)

        val hy2ShortObfs = parse("hy2://auth@hy2.example.com:443?obfs=salamander&obfs-password=abc")
        assertEquals("hy2_short_obfs_password", ProfileCapabilities.inspect(hy2ShortObfs, defaultSettings).rejectionReason)

        val hy2EchPath = parse("hy2://auth@hy2.example.com:443?ech=/etc/passwd")
        assertEquals("hy2_invalid_ech", ProfileCapabilities.inspect(hy2EchPath, defaultSettings).rejectionReason)

        val vlessEchUrl = parse(
            "vless://11111111-1111-1111-1111-111111111111@entry.example.com:443?security=tls&sni=entry.example.com&ech=https://dns.example/ech",
        )
        assertEquals("invalid_ech", ProfileCapabilities.inspect(vlessEchUrl, defaultSettings).rejectionReason)

        val hy2ValidEch = parse("hy2://auth@hy2.example.com:443?ech=${validEchBase64(urlSafe = true)}")
        val hy2EchRes = ProfileCapabilities.inspect(hy2ValidEch, defaultSettings)
        assertTrue(hy2EchRes.rejectionReason.orEmpty(), hy2EchRes.eligible)
        assertEquals(EngineKind.NATIVE_HY2, hy2EchRes.preferredEngine)

        val vlessValidEch = parse(
            "vless://11111111-1111-1111-1111-111111111111@entry.example.com:443?security=tls&sni=entry.example.com&ech=${validEchBase64(urlSafe = false)}",
        )
        assertTrue(ProfileCapabilities.inspect(vlessValidEch, defaultSettings).eligible)
    }

    @Test
    fun rejectsUriJsonMismatchConfigErrorAndExpiredGroupWhileKeepingSourceImmutable() {
        val base = parse(
            "vless://11111111-1111-1111-1111-111111111111@entry.example.com:443?security=tls&sni=entry.example.com&type=tcp#orig",
        )
        val origRaw = base.rawUri
        val origJson = base.configJson
        val origStatus = base.pingStatus

        assertTrue(ProfileCapabilities.inspect(base, defaultSettings).eligible)
        assertEquals(origRaw, base.rawUri)
        assertEquals(origJson, base.configJson)
        assertEquals(origStatus, base.pingStatus)

        val addressMismatch = base.copy(address = "other.example.com")
        assertEquals("uri_json_mismatch", ProfileCapabilities.inspect(addressMismatch, defaultSettings).rejectionReason)

        val configError = base.copy(pingStatus = PingStatus.CONFIG_ERROR)
        assertEquals("config_error", ProfileCapabilities.inspect(configError, defaultSettings).rejectionReason)

        val expired = SubscriptionGroup(id = "g1", name = "Sub", expireEpochSec = 1000L)
        assertEquals("group_expired", ProfileCapabilities.inspect(base, defaultSettings, expired, nowEpochSec = 1000L).rejectionReason)
        assertTrue(ProfileCapabilities.inspect(base, defaultSettings, expired, nowEpochSec = 999L).eligible)
        assertTrue(ProfileCapabilities.inspect(base, defaultSettings, expired.copy(expireEpochSec = 0L), nowEpochSec = 5000L).eligible)
    }

    @Test
    fun globalAddressPolicyEnforcesStaticIanaRangesAndHostRules() {
        val rejected = listOf(
            "0.0.0.0", "10.0.0.1", "100.64.0.1", "127.0.0.1", "169.254.1.1",
            "172.16.0.1", "192.0.2.1", "192.168.1.1", "198.18.0.1", "198.51.100.1",
            "203.0.113.1", "224.0.0.1", "240.0.0.1", "255.255.255.255",
            "::1", "::", "fe80::1", "fc00::1", "fd12:3456::1", "ff02::1",
            "2001:db8::1", "2001::1", "2002:c000:0201::1", "3fff::1", "::ffff:8.8.8.8",
            "localhost", "sub.localhost", "printer.local", "intranet", "",
        )
        for (host in rejected) {
            assertFalse("Expected rejected: $host", GlobalAddressPolicy.isAllowedEntryHost(host))
        }

        val accepted = listOf(
            "1.1.1.1", "93.184.216.34", "172.32.0.1", "192.169.0.1",
            "2606:4700:4700::1111", "2001:4860:4860::8888", "entry.example.com",
        )
        for (host in accepted) {
            assertTrue("Expected accepted: $host", GlobalAddressPolicy.isAllowedEntryHost(host))
        }
    }

    @Test
    fun reparseCacheKeyDependsOnRawUriIndependentOfCallOrder() {
        val validUri = "vless://11111111-1111-1111-1111-111111111111@entry.example.com:443?encryption=none&security=tls&sni=entry.example.com&type=tcp#ok"
        val conflictingUri = "vless://22222222-2222-2222-2222-222222222222@entry.example.com:443?encryption=none&security=tls&sni=entry.example.com&type=tcp#bad"

        // Order 1: valid -> conflicting with identical id/subscriptionId/protocol/address/port/configJson
        val valid1 = ShareLinkParsers.parseUri(validUri, 0)!!.copy(id = "cache-order-1", subscriptionId = "g1")
        val conflicting1 = valid1.copy(rawUri = conflictingUri)
        assertTrue(ProfileCapabilities.inspect(valid1, defaultSettings).eligible)
        val afterValid = ProfileCapabilities.inspect(conflicting1, defaultSettings)
        assertFalse("Conflicting rawUri must not reuse cached positive result", afterValid.eligible)
        assertEquals("uri_json_mismatch", afterValid.rejectionReason)

        // Order 2: conflicting -> valid with identical id/subscriptionId/protocol/address/port/configJson
        val valid2 = ShareLinkParsers.parseUri(validUri, 0)!!.copy(id = "cache-order-2", subscriptionId = "g1")
        val conflicting2 = valid2.copy(rawUri = conflictingUri)
        val firstBad = ProfileCapabilities.inspect(conflicting2, defaultSettings)
        assertFalse(firstBad.eligible)
        assertEquals("uri_json_mismatch", firstBad.rejectionReason)
        assertTrue(
            "Valid rawUri must not reuse cached negative result",
            ProfileCapabilities.inspect(valid2, defaultSettings).eligible,
        )
    }

    @Test
    fun legacyAdaptiveExperimentsFlagDoesNotUnlockExperimentalStrategiesInDebug() {
        val legacySettings = AppSettings(
            adaptiveRecovery = true,
            adaptiveExperiments = true,
            hy2ViaXray = true,
            ipv6Enabled = true,
        )
        val vless = ShareLinkParsers.parseUri(
            "vless://11111111-1111-1111-1111-111111111111@entry.example.com:443?encryption=none&security=tls&sni=entry.example.com&fp=chrome&type=tcp#v",
            0,
        )!!.copy(id = "v1", subscriptionId = "g1")
        val hy2 = ShareLinkParsers.parseUri(
            "hysteria2://secret-auth@hy2.example.com:443?sni=hy2.example.com#h",
            0,
        )!!.copy(id = "h1", subscriptionId = "g1")

        val vlessInspection = ProfileCapabilities.inspect(vless, legacySettings)
        assertTrue(vlessInspection.eligible)
        assertEquals(setOf(StrategyId.BASE), vlessInspection.allowedStrategies)

        val hy2Inspection = ProfileCapabilities.inspect(hy2, legacySettings)
        assertTrue(hy2Inspection.eligible)
        assertEquals(setOf(StrategyId.BASE), hy2Inspection.allowedStrategies)
    }
}
