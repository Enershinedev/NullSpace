package com.mirage.vpn.vpn

import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.SplitTunnelMode
import com.mirage.vpn.parser.NetworkValidators
import com.mirage.vpn.parser.XrayConfigSanitizer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DnsRouteTest {

    private val sampleRawXray = """{"outbounds":[{"tag":"proxy","protocol":"vless","settings":{"vnext":[{"address":"203.0.113.10","port":443,"users":[{"id":"11111111-1111-1111-1111-111111111111","encryption":"none"}]}]}}]}"""

    private fun resolveAndRecord(settings: AppSettings): RecordingTunBuilder {
        val policy = TunPolicy.resolve(settings, 42) { mapOf("valid" to 123)[it] }
        return RecordingTunBuilder().also {
            policy.applyTo(it, "com.mirage.vpn", 42) { 123 }
        }
    }

    private fun xrayDnsServers(settings: AppSettings): List<String> {
        val root = JSONObject(XrayConfigSanitizer.sanitize(sampleRawXray, 10808, settings))
        val arr = root.getJSONObject("dns").getJSONArray("servers")
        return List(arr.length()) { arr.getString(it) }
    }

    private fun xrayDirectCidrs(settings: AppSettings): List<Pair<String, Int>> {
        val root = JSONObject(XrayConfigSanitizer.sanitize(sampleRawXray, 10808, settings))
        val rules = root.getJSONObject("routing").getJSONArray("rules")
        val cidrs = mutableListOf<Pair<String, Int>>()
        for (i in 0 until rules.length()) {
            val rule = rules.getJSONObject(i)
            if (rule.optString("outboundTag") == "direct") {
                val ips = rule.optJSONArray("ip") ?: continue
                for (j in 0 until ips.length()) {
                    val token = ips.getString(j)
                    cidrs += token.substringBefore('/') to token.substringAfter('/').toInt()
                }
            }
        }
        return cidrs
    }

    @Test
    fun standardFourDnsAddressesAreRoutedThroughTunInAllModes() {
        val expected = listOf("1.1.1.1", "8.8.8.8", "1.0.0.1", "8.8.4.4")
        for (mode in listOf(SplitTunnelMode.EXCLUDE, SplitTunnelMode.INCLUDE)) {
            for (bypassLan in listOf(false, true)) {
                for (ipv6 in listOf(false, true)) {
                    val settings = AppSettings(
                        dnsServer = NetworkValidators.DEFAULT_DNS_STRING,
                        bypassLan = bypassLan,
                        ipv6Enabled = ipv6,
                        splitTunnelEnabled = true,
                        splitTunnelMode = mode,
                        allowedApps = setOf("valid"),
                    )
                    val recorded = resolveAndRecord(settings)
                    assertEquals(expected, recorded.dnsServers)
                    assertEquals(expected, xrayDnsServers(settings))
                    assertEquals("1.1.1.1", NetworkValidators.sanitizeDns(settings.dnsServer))
                    for (dns in recorded.dnsServers) {
                        assertTrue("Default DNS $dns must be covered by TUN routes", cidrContains(recorded.routes, dns))
                        assertFalse(
                            "Default DNS $dns must not match Xray direct LAN rule",
                            cidrContains(xrayDirectCidrs(settings), dns),
                        )
                    }
                }
            }
        }
    }

    @Test
    fun customPublicDnsIsNotMixedWithDefaultOrFallbackServers() {
        val cases = listOf(
            "9.9.9.9" to listOf("9.9.9.9"),
            "9.9.9.9, 1.1.1.1" to listOf("9.9.9.9", "1.1.1.1"),
            "8.8.8.8, 1.1.1.1" to listOf("8.8.8.8", "1.1.1.1"),
            "77.88.8.8; 77.88.8.1  77.88.8.8" to listOf("77.88.8.8", "77.88.8.1"),
        )
        for ((raw, expected) in cases) {
            assertTrue(NetworkValidators.isValidDnsList(raw))
            for (bypassLan in listOf(false, true)) {
                val settings = AppSettings(dnsServer = raw, bypassLan = bypassLan)
                val recorded = resolveAndRecord(settings)
                assertEquals("Custom DNS must not append fallback servers", expected, recorded.dnsServers)
                assertEquals(expected, xrayDnsServers(settings))
                assertEquals(expected.first(), NetworkValidators.sanitizeDns(raw))
                for (dns in expected) {
                    assertTrue("Custom public DNS $dns must belong to TUN routes", cidrContains(recorded.routes, dns))
                    assertFalse(cidrContains(xrayDirectCidrs(settings), dns))
                }
            }
        }
    }

    @Test
    fun privateDnsUsesHostRouteAndOverridesDirectLanOnPort53() {
        // Static routing contract only. Actual netd egress needs an independent observer.
        val localAddresses = listOf("192.168.1.1", "10.0.0.53", "172.16.0.1", "100.64.0.1", "169.254.1.1")
        for (localDns in localAddresses) {
            assertTrue("Current validator accepts local DNS $localDns", NetworkValidators.isValidDnsList(localDns))

            val withBypassLan = AppSettings(dnsServer = localDns, bypassLan = true)
            val recordedBypass = resolveAndRecord(withBypassLan)
            assertEquals(listOf(localDns), recordedBypass.dnsServers)
            assertEquals(listOf(localDns), xrayDnsServers(withBypassLan))
            assertEquals(localDns, NetworkValidators.sanitizeDns(localDns))
            assertEquals(1, recordedBypass.routes.count { it == (localDns to 32) })
            assertTrue(cidrContains(xrayDirectCidrs(withBypassLan), localDns))
            val config = JSONObject(XrayConfigSanitizer.sanitize(sampleRawXray, 10808, withBypassLan))
            val rules = config.getJSONObject("routing").getJSONArray("rules")
            val firstMatch = (0 until rules.length()).map { rules.getJSONObject(it) }.first {
                it.optString("outboundTag") == "direct" || it.optJSONArray("ip")?.optString(0) == "$localDns/32"
            }
            assertEquals("proxy", firstMatch.getString("outboundTag"))
            assertEquals(53, firstMatch.getInt("port"))
            assertFalse(firstMatch.has("network"))

            val withoutBypassLan = AppSettings(dnsServer = localDns, bypassLan = false)
            val recordedFull = resolveAndRecord(withoutBypassLan)
            assertEquals(listOf(localDns), recordedFull.dnsServers)
            assertTrue(
                "With bypassLan=false, $localDns is covered by 0.0.0.0/0 TUN route",
                cidrContains(recordedFull.routes, localDns),
            )
            assertTrue(xrayDirectCidrs(withoutBypassLan).isEmpty())
        }
    }

    @Test
    fun mixedLocalAndPublicDnsListPreservesOrderAndCoversBothUnderBypassLan() {
        val localFirst = AppSettings(dnsServer = "192.168.1.1, 1.1.1.1", bypassLan = true)
        assertTrue(NetworkValidators.isValidDnsList(localFirst.dnsServer))
        val recordedLocalFirst = resolveAndRecord(localFirst)
        assertEquals(listOf("192.168.1.1", "1.1.1.1"), recordedLocalFirst.dnsServers)
        assertEquals(listOf("192.168.1.1", "1.1.1.1"), xrayDnsServers(localFirst))
        assertEquals("192.168.1.1", NetworkValidators.sanitizeDns(localFirst.dnsServer))
        assertTrue(cidrContains(recordedLocalFirst.routes, "192.168.1.1"))
        assertTrue(cidrContains(recordedLocalFirst.routes, "1.1.1.1"))

        val publicFirst = AppSettings(dnsServer = "1.1.1.1, 192.168.1.1", bypassLan = true)
        val recordedPublicFirst = resolveAndRecord(publicFirst)
        assertEquals(listOf("1.1.1.1", "192.168.1.1"), recordedPublicFirst.dnsServers)
        assertEquals(listOf("1.1.1.1", "192.168.1.1"), xrayDnsServers(publicFirst))
        assertEquals("1.1.1.1", NetworkValidators.sanitizeDns(publicFirst.dnsServer))
        assertTrue(cidrContains(recordedPublicFirst.routes, "1.1.1.1"))
        assertTrue(cidrContains(recordedPublicFirst.routes, "192.168.1.1"))

        val fullTunnel = publicFirst.copy(bypassLan = false)
        val recordedFull = resolveAndRecord(fullTunnel)
        assertTrue(cidrContains(recordedFull.routes, "1.1.1.1"))
        assertTrue(cidrContains(recordedFull.routes, "192.168.1.1"))
    }
}
