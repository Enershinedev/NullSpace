package com.mirage.vpn.parser

import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.ui.protocolLabel
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * Cross-protocol regression suite covering PROTO-01..PROTO-06 and SEC-06 canonicalization.
 */
class ProtocolAndConfigRegressionTest {

    @Test
    fun proto01_percentInFragmentDoesNotRejectValidShareLinksOrSubscriptions() {
        val links = listOf(
            "vless://11111111-1111-1111-1111-111111111111@198.51.100.1:443?security=tls&sni=example.org#DE 100% Fast",
            "trojan://secretpass@198.51.100.2:443?security=tls&sni=example.org#NL 99.9% Uptime",
            "ss://YWVzLTI1Ni1nY206cGFzc3dvcmQ=@198.51.100.3:8388#US 50% Load",
            "hy2://hy2pass@198.51.100.4:443?sni=example.org#FI 100%",
        )
        val detailed = SubscriptionParser.parseDetailed(links.joinToString("\n"))
        assertEquals(0, detailed.invalidCount)
        assertEquals(4, detailed.profiles.size)
        assertEquals("DE 100% Fast", detailed.profiles[0].name)
        assertEquals("NL 99.9% Uptime", detailed.profiles[1].name)
        assertEquals("US 50% Load", detailed.profiles[2].name)
        assertEquals("FI 100%", detailed.profiles[3].name)

        // Broken percent escape BEFORE '#' must still be rejected.
        assertNull(
            ShareLinkParsers.parseUri(
                "vless://11111111-1111-1111-1111-111111111111@198.51.100.1:443?sni=bad%ZZ#OK",
                0,
            ),
        )
    }

    @Test
    fun proto02_shadowsocksRejectsBlankPasswordAndBlankMethodAtParserBoundary() {
        assertNull(ShareLinkParsers.parseUri("ss://aes-256-gcm:@198.51.100.1:8388#NoPass", 0))
        assertNull(ShareLinkParsers.parseUri("ss://   :secret@198.51.100.1:8388#BlankMethod", 0))
        val encodedNoPass = Base64.getEncoder().encodeToString("aes-256-gcm:@198.51.100.1:8388".toByteArray())
        assertNull(ShareLinkParsers.parseUri("ss://$encodedNoPass#LegacyNoPass", 0))

        // Method "none" with empty password remains permitted.
        val noneProfile = ShareLinkParsers.parseUri("ss://none:@198.51.100.1:8388#NoneMethod", 0)
        assertNotNull(noneProfile)
        assertTrue(ProfileConfigValidator.isUsable(noneProfile!!))

        // Subscription with broken SS password reports invalidCount == 1 cleanly.
        val detailed = SubscriptionParser.parseDetailed("ss://aes-256-gcm:@198.51.100.1:8388#NoPass")
        assertEquals(1, detailed.invalidCount)
        assertTrue(detailed.profiles.isEmpty())
    }

    @Test
    fun proto03_vmessSupportsBracketedIpv6TlsSniFallbackXhttpExtraAndGrpcAuthority() {
        // 1) Bracketed IPv6 + WS + TLS with sni fallback to host
        val vmessJson = JSONObject()
            .put("v", "2")
            .put("ps", "VMess IPv6 CDN")
            .put("add", "[2001:db8::1]")
            .put("port", "443")
            .put("id", "11111111-1111-1111-1111-111111111111")
            .put("net", "ws")
            .put("host", "cdn.example.org")
            .put("path", "/ws")
            .put("tls", "tls")
        val vmessUri = "vmess://" + Base64.getEncoder().encodeToString(vmessJson.toString().toByteArray())
        val p1 = ShareLinkParsers.parseUri(vmessUri, 0)
        assertNotNull(p1)
        assertEquals("2001:db8::1", p1!!.address)
        val ob1 = JSONObject(p1.configJson).getJSONArray("outbounds").getJSONObject(0)
        assertEquals("2001:db8::1", ob1.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0).getString("address"))
        assertEquals("cdn.example.org", ob1.getJSONObject("streamSettings").getJSONObject("tlsSettings").getString("serverName"))

        // 2) VMess XHTTP preserves mode and extra JSON
        val xhttpJson = JSONObject()
            .put("v", "2")
            .put("ps", "VMess XHTTP")
            .put("add", "198.51.100.10")
            .put("port", "443")
            .put("id", "11111111-1111-1111-1111-111111111111")
            .put("net", "xhttp")
            .put("type", "packet-up")
            .put("path", "/xh")
            .put("extra", JSONObject().put("noGRPCHeader", true))
            .put("tls", "tls")
            .put("sni", "xh.example.org")
        val p2 = ShareLinkParsers.parseUri(
            "vmess://" + Base64.getEncoder().encodeToString(xhttpJson.toString().toByteArray()),
            1,
        )
        assertNotNull(p2)
        val xhttpSettings = JSONObject(p2!!.configJson).getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("streamSettings").getJSONObject("xhttpSettings")
        assertEquals("packet-up", xhttpSettings.getString("mode"))
        assertTrue(xhttpSettings.getJSONObject("extra").getBoolean("noGRPCHeader"))

        // 3) VLESS gRPC preserves authority
        val grpcProfile = ShareLinkParsers.parseUri(
            "vless://11111111-1111-1111-1111-111111111111@198.51.100.20:443?type=grpc&serviceName=svc&authority=auth.example.org&security=tls&sni=auth.example.org#Grpc",
            2,
        )
        assertNotNull(grpcProfile)
        val grpcSettings = JSONObject(grpcProfile!!.configJson).getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("streamSettings").getJSONObject("grpcSettings")
        assertEquals("auth.example.org", grpcSettings.getString("authority"))
        assertEquals("svc", grpcSettings.getString("serviceName"))
    }

    @Test
    fun proto04_hy2IgnoresBlankPinAndEchAndConvertsByteBandwidthToBits() {
        val hy2 = ShareLinkParsers.parseUri(
            "hy2://pw@198.51.100.5:443?sni=example.org&pinSHA256=&ech=&up=10%20mb&down=500%20kb#Hy2Test",
            0,
        )
        assertNotNull(hy2)
        val root = JSONObject(hy2!!.configJson)
        assertTrue(!root.getJSONObject("tls").has("pinSHA256"))
        assertTrue(!root.getJSONObject("tls").has("ech"))
        assertEquals("80 mbps", root.getJSONObject("bandwidth").getString("up"))
        assertEquals("4000 kbps", root.getJSONObject("bandwidth").getString("down"))

        // Explicit bit units are preserved as-is.
        val hy2Bits = ShareLinkParsers.parseUri(
            "hy2://pw@198.51.100.5:443?sni=example.org&up=50%20mbps&down=100%20mbps#Hy2Bits",
            1,
        )
        assertNotNull(hy2Bits)
        val bitsRoot = JSONObject(hy2Bits!!.configJson)
        assertEquals("50 mbps", bitsRoot.getJSONObject("bandwidth").getString("up"))
        assertEquals("100 mbps", bitsRoot.getJSONObject("bandwidth").getString("down"))
    }

    @Test
    fun proto05_sanitizerRegeneratesDirectAndBlockAndCanonicalizationIgnoresKeyAndQueryOrder() {
        // External "direct" with redirect settings must be replaced with NullSpace's UseIPv4 freedom outbound.
        val raw = """
            {
              "outbounds": [
                {"tag":"direct","protocol":"freedom","settings":{"redirect":"127.0.0.1:1234"}},
                {"tag":"block","protocol":"blackhole","settings":{"response":{"type":"http"}}},
                {"tag":"proxy","protocol":"vless","settings":{"vnext":[{"address":"198.51.100.1","port":443,"users":[{"id":"11111111-1111-1111-1111-111111111111","encryption":"none"}]}]}}
              ]
            }
        """.trimIndent()
        val sanitized = JSONObject(XrayConfigSanitizer.sanitize(raw, 10808, AppSettings(ipv6Enabled = false)))
        val outbounds = sanitized.getJSONArray("outbounds")
        val direct = (0 until outbounds.length()).map { outbounds.getJSONObject(it) }
            .single { it.optString("tag") == "direct" }
        assertTrue(!direct.has("settings"))
        assertEquals("UseIPv4", direct.getJSONObject("streamSettings").getJSONObject("sockopt").getString("domainStrategy"))

        // Query order and scheme/host case invariance (SEC-06).
        val k1 = ShareLinkParsers.canonicalDedupKey(
            "VLESS://11111111-1111-1111-1111-111111111111@Node.Example.Org:443?type=tcp&security=tls&sni=example.org#A",
            "",
        )
        val k2 = ShareLinkParsers.canonicalDedupKey(
            "vless://11111111-1111-1111-1111-111111111111@node.example.org:443?sni=example.org&security=tls&type=tcp#B",
            "",
        )
        assertEquals(k1, k2)

        // Nested Xray JSON key order invariance (PROTO-05).
        val j1 = ShareLinkParsers.canonicalDedupKey("", """{"outbounds":[{"protocol":"vless","tag":"proxy"}]}""")
        val j2 = ShareLinkParsers.canonicalDedupKey("", """{"remarks":"new","outbounds":[{"tag":"proxy","protocol":"vless"}]}""")
        assertEquals(j1, j2)
    }

    @Test
    fun proto06_protocolLabelDetectsNativeHy2InXrayJsonAndDropsLegacyXtls() {
        val hy2Json = """{"server":"198.51.100.1:443","auth":"secret"}"""
        assertEquals(
            "Hysteria2 · HYSTERIA · TLS · JSON",
            protocolLabel(ProfileProtocol.XRAY_JSON, hy2Json).text.replace('\u00a0', ' '),
        )
        assertEquals(
            "Hysteria2",
            protocolLabel(ProfileProtocol.HYSTERIA2, "{}").text.replace('\u00a0', ' '),
        )
        val xtlsJson = """{"outbounds":[{"protocol":"vless","streamSettings":{"network":"tcp","security":"xtls"}}]}"""
        assertEquals(
            "VLESS · TCP · JSON",
            protocolLabel(ProfileProtocol.XRAY_JSON, xtlsJson).text.replace('\u00a0', ' '),
        )
    }
}
