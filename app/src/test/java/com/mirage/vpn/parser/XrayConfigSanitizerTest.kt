package com.mirage.vpn.parser

import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.SocksCredentials
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class XrayConfigSanitizerTest {

    @Test
    fun sanitize_primaryMatchesProbeEvenWithAuxiliaryOutboundsFirst() {
        val raw = """{"outbounds":[
            {"tag":"block","protocol":"blackhole"},
            {"tag":"alternate","protocol":"freedom"},
            {"tag":"dns-helper","protocol":"dns"},
            {"tag":"primary","protocol":"socks"},
            {"tag":"second","protocol":"vless"}
        ]}"""
        val json = XrayConfigSanitizer.sanitize(raw, 12345, AppSettings())
        val outbounds = JSONObject(json).getJSONArray("outbounds")
        val first = outbounds.getJSONObject(0)
        assertEquals("primary", first.getString("tag"))
        assertEquals(first.getString("tag"), XrayConfigSanitizer.findPrimaryOutboundTag(json))
        assertEquals("block", outbounds.getJSONObject(1).getString("tag"))
        assertEquals("second", outbounds.getJSONObject(4).getString("tag"))
    }

    @Test
    fun sanitize_generatesUnambiguousPrimaryTag() {
        val raw = """{"outbounds":[{"protocol":"freedom"},{"protocol":"vless"},{"tag":"proxy","protocol":"socks"}]}"""
        val json = XrayConfigSanitizer.sanitize(raw, 12345, AppSettings())
        assertEquals("proxy-1", XrayConfigSanitizer.findPrimaryOutboundTag(json))
        assertEquals("vless", JSONObject(json).getJSONArray("outbounds").getJSONObject(0).getString("protocol"))
    }

    @Test
    fun sanitize_rejectsDuplicateTagsAndInvalidRoles() {
        for (outbounds in listOf(
            """{"tag":"other","protocol":"blackhole"}""",
            """{"tag":"direct","protocol":"vless"}""",
            """{"tag":"block","protocol":"freedom"},{"protocol":"vmess"}""",
            """{"tag":"dns-out","protocol":"socks"},{"protocol":"vmess"}""",
            """{"tag":"a","protocol":"socks"},{"tag":"a","protocol":"vless"}""",
        )) {
            val result = runCatching {
                XrayConfigSanitizer.sanitize("""{"outbounds":[$outbounds]}""", 12345, AppSettings())
            }
            assertTrue(outbounds, result.exceptionOrNull() is IllegalArgumentException)
        }
    }

    @Test
    fun sanitize_replacesInboundsAndAppliesDnsAndRouting() {
        val raw = """
            {
              "inbounds": [{"port": 9999, "protocol": "http"}],
              "outbounds": [{"protocol": "vless", "settings": {}}]
            }
        """.trimIndent()

        val settings = AppSettings(
            mtu = 1240,
            dnsServer = "8.8.8.8",
            ipv6Enabled = false,
            bypassLan = true,
        )

        val sanitized = JSONObject(XrayConfigSanitizer.sanitize(raw, socksPort = 10808, settings = settings))
        assertEquals("none", sanitized.getJSONObject("log").getString("access"))
        val inbounds = sanitized.getJSONArray("inbounds")
        assertEquals(1, inbounds.length())

        val socks = inbounds.getJSONObject(0)
        assertEquals("127.0.0.1", socks.getString("listen"))
        assertEquals(10808, socks.getInt("port"))
        assertEquals("socks", socks.getString("protocol"))
        assertEquals("noauth", socks.getJSONObject("settings").getString("auth"))
        assertTrue(socks.getJSONObject("settings").getBoolean("udp"))
        assertTrue(socks.getJSONObject("sniffing").getBoolean("routeOnly"))

        val dns = sanitized.getJSONObject("dns")
        assertEquals("UseIPv4", dns.getString("queryStrategy"))
        val dnsServers = dns.getJSONArray("servers")
        assertEquals(1, dnsServers.length())
        assertEquals("8.8.8.8", dnsServers.getString(0))

        val rules = sanitized.getJSONObject("routing").getJSONArray("rules")
        assertEquals(3, rules.length())
        assertEquals("dns-out", rules.getJSONObject(0).getString("outboundTag"))
        assertEquals(53, rules.getJSONObject(0).getInt("port"))
        assertEquals("block", rules.getJSONObject(1).getString("outboundTag"))
        assertEquals("::/0", rules.getJSONObject(1).getJSONArray("ip").getString(0))
        assertEquals("direct", rules.getJSONObject(2).getString("outboundTag"))
    }

    @Test
    fun sanitize_stripsDangerousRootSectionsAndReverseOutbound_andAppliesSocksAuth() {
        val raw = """
            {
              "api": {"tag": "api"},
              "reverse": {"portals": []},
              "fakedns": [{"ipPool": "198.18.0.0/15"}],
              "metrics": {"tag": "metrics"},
              "policy": {"levels": {}},
              "outbounds": [
                {"tag": "rev", "protocol": "reverse"},
                {"protocol": "vless", "settings": {}}
              ]
            }
        """.trimIndent()

        val creds = SocksCredentials(port = 45123, username = "ns_user", password = "secret_pw")
        val sanitized = JSONObject(
            XrayConfigSanitizer.sanitize(
                rawXrayJson = raw,
                socksPort = 45123,
                settings = AppSettings(ipv6Enabled = true, bypassLan = false),
                socksAuth = creds,
            ),
        )

        assertFalse(sanitized.has("api"))
        assertFalse(sanitized.has("reverse"))
        assertFalse(sanitized.has("fakedns"))
        assertFalse(sanitized.has("metrics"))
        assertFalse(sanitized.has("policy"))

        val socksSettings = sanitized.getJSONArray("inbounds").getJSONObject(0).getJSONObject("settings")
        assertEquals("password", socksSettings.getString("auth"))
        val account = socksSettings.getJSONArray("accounts").getJSONObject(0)
        assertEquals("ns_user", account.getString("user"))
        assertEquals("secret_pw", account.getString("pass"))

        val outbounds = sanitized.getJSONArray("outbounds")
        for (i in 0 until outbounds.length()) {
            assertFalse(outbounds.getJSONObject(i).optString("protocol") == "reverse")
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun sanitize_emptyOutbounds_throwsIllegalArgumentException() {
        val raw = """{"outbounds": []}"""
        XrayConfigSanitizer.sanitize(raw, socksPort = 10808, settings = AppSettings())
    }

    @Test
    fun sanitize_invalidDns_fallsBackToDefaultCloudflareAndGoogle() {
        val raw = """{"outbounds": [{"protocol": "vless", "settings": {}}]}"""
        val settings = AppSettings(dnsServer = "not-an-ip")
        val sanitized = JSONObject(XrayConfigSanitizer.sanitize(raw, socksPort = 10808, settings = settings))
        val servers = sanitized.getJSONObject("dns").getJSONArray("servers")
        assertEquals(4, servers.length())
        assertEquals("1.1.1.1", servers.getString(0))
        assertEquals("8.8.8.8", servers.getString(1))
        assertEquals("1.0.0.1", servers.getString(2))
        assertEquals("8.8.4.4", servers.getString(3))
    }

    @Test
    fun sanitize_multiDns_preservesOrderAndIgnoresSpaces() {
        val raw = """{"outbounds": [{"protocol": "vless", "settings": {}}]}"""
        val settings = AppSettings(dnsServer = "9.9.9.9, 1.1.1.1")
        val sanitized = JSONObject(XrayConfigSanitizer.sanitize(raw, socksPort = 10808, settings = settings))
        val servers = sanitized.getJSONObject("dns").getJSONArray("servers")
        assertEquals(2, servers.length())
        assertEquals("9.9.9.9", servers.getString(0))
        assertEquals("1.1.1.1", servers.getString(1))
    }

    @Test
    fun networkValidators_validatesMultiDnsList() {
        assertTrue(NetworkValidators.isValidDnsList("1.1.1.1, 8.8.8.8"))
        assertEquals(listOf("1.1.1.1", "8.8.8.8"), NetworkValidators.parseDnsList("1.1.1.1, 8.8.8.8; 1.1.1.1"))
        assertTrue(!NetworkValidators.isValidDnsList("1.1.1.1, bad_ip"))
    }

    @Test
    fun findPrimaryOutboundTag_skipsDirectBlockAndDnsOut() {
        val raw = """{"outbounds": [{"tag":"dns-out","protocol":"dns"},{"tag":"direct","protocol":"freedom"},{"tag":"custom-vless","protocol":"vless"}]}"""
        assertEquals("custom-vless", XrayConfigSanitizer.findPrimaryOutboundTag(raw))
    }

    @Test
    fun computeIpv4PublicRoutesExcludingLan_excludesPrivateAndIncludesPublic() {
        val routes = NetworkValidators.computeIpv4PublicRoutesExcludingLan()
        assertTrue(routes.isNotEmpty())

        fun isRouted(ip: String): Boolean {
            val parts = ip.split('.').map { it.toLong() }
            val v = (parts[0] shl 24) or (parts[1] shl 16) or (parts[2] shl 8) or parts[3]
            return routes.any { (cidrIp, prefix) ->
                val cp = cidrIp.split('.').map { it.toLong() }
                val base = (cp[0] shl 24) or (cp[1] shl 16) or (cp[2] shl 8) or cp[3]
                val mask = if (prefix == 0) 0L else (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL
                (v and mask) == (base and mask)
            }
        }

        for (priv in listOf("10.1.2.3", "192.168.0.1", "172.20.0.1", "100.64.5.5", "169.254.1.1", "127.0.0.1", "224.0.0.251", "255.255.255.255")) {
            assertFalse("Expected $priv to be excluded", isRouted(priv))
        }
        for (pub in listOf("1.1.1.1", "8.8.8.8", "77.88.8.8", "93.184.216.34", "172.32.0.1", "192.169.0.1")) {
            assertTrue("Expected $pub to be routed", isRouted(pub))
        }
    }

    @Test
    fun sanitize_doesNotAddHiddenDnsOrDirectDomainRules() {
        val raw = """{"outbounds": [{"protocol": "vless", "settings": {}}]}"""
        val settings = AppSettings(bypassLan = false, ipv6Enabled = true)
        val sanitizedText = XrayConfigSanitizer.sanitize(
            rawXrayJson = raw,
            socksPort = 10808,
            settings = settings,
        )
        assertFalse(sanitizedText.contains("geosite:"))
        assertFalse(sanitizedText.contains("geoip:"))
        assertFalse(sanitizedText.contains("ext:"))

        val sanitized = JSONObject(sanitizedText)
        assertFalse(sanitizedText.contains("77.88.8.8"))
        assertFalse(sanitizedText.contains("domain:"))
        val rules = sanitized.getJSONObject("routing").getJSONArray("rules")
        assertEquals(1, rules.length())
        assertEquals("dns-out", rules.getJSONObject(0).getString("outboundTag"))
    }

    @Test
    fun sanitize_removesLegacyAllowInsecureFromOutbounds() {
        val raw = """
            {
              "outbounds": [
                {
                  "protocol": "vless",
                  "settings": {},
                  "streamSettings": {
                    "security": "tls",
                    "tlsSettings": {"serverName": "ex.com", "allowInsecure": true},
                    "realitySettings": {"allowInsecure": true},
                    "xhttpSettings": {
                      "extra": {
                        "downloadSettings": {
                          "tlsSettings": {"serverName": "dl.ex.com", "allowInsecure": true}
                        }
                      }
                    }
                  }
                }
              ]
            }
        """.trimIndent()
        val sanitized = JSONObject(XrayConfigSanitizer.sanitize(raw, socksPort = 10808, settings = AppSettings()))
        val stream = sanitized.getJSONArray("outbounds").getJSONObject(0).getJSONObject("streamSettings")
        assertFalse(stream.getJSONObject("tlsSettings").has("allowInsecure"))
        assertFalse(stream.getJSONObject("realitySettings").has("allowInsecure"))
        assertFalse(
            stream.getJSONObject("xhttpSettings")
                .getJSONObject("extra")
                .getJSONObject("downloadSettings")
                .getJSONObject("tlsSettings")
                .has("allowInsecure"),
        )
    }

    @Test
    fun sanitize_controlTargetIsolationIsOptInAndPrecedesLanDirectRule() {
        val raw = """{"outbounds":[{"tag":"my-proxy","protocol":"vless","settings":{}}]}"""
        val settings = AppSettings(bypassLan = true, ipv6Enabled = false)

        val normal = JSONObject(XrayConfigSanitizer.sanitize(raw, socksPort = 10808, settings = settings))
        val normalRules = normal.getJSONObject("routing").getJSONArray("rules")
        assertEquals(3, normalRules.length())
        assertEquals("dns-out", normalRules.getJSONObject(0).getString("outboundTag"))

        val isolated = JSONObject(
            XrayConfigSanitizer.sanitize(
                rawXrayJson = raw,
                socksPort = 10808,
                settings = settings,
                isolateControlTargets = true,
            ),
        )
        val isolatedRules = isolated.getJSONObject("routing").getJSONArray("rules")
        assertEquals(4, isolatedRules.length())
        val first = isolatedRules.getJSONObject(0)
        assertEquals("my-proxy", first.getString("outboundTag"))
        assertEquals("tcp", first.getString("network"))
        assertEquals("443", first.getString("port"))
        assertEquals("full:www.gstatic.com", first.getJSONArray("domain").getString(0))
        assertEquals("full:cp.cloudflare.com", first.getJSONArray("domain").getString(1))
        assertEquals("dns-out", isolatedRules.getJSONObject(1).getString("outboundTag"))
        assertEquals("direct", isolatedRules.getJSONObject(3).getString("outboundTag"))
    }
}
