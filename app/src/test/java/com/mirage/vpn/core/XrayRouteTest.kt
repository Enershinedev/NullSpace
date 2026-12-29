package com.mirage.vpn.core

import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.SocksCredentials
import com.mirage.vpn.data.SplitTunnelMode
import com.mirage.vpn.parser.XrayConfigSanitizer
import com.mirage.vpn.vpn.RecordingTunBuilder
import com.mirage.vpn.vpn.TunPolicy
import libXray.DialerController
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class XrayRouteTest {

    @Test fun onlySuccessfulValidationIsCached() = kotlinx.coroutines.runBlocking {
        var calls = 0
        val bridge = object : FakeXrayNativeBridge() {
            override fun invoke(requestJson: String): String =
                if (++calls == 1) """{"success":false,"error":"temporary"}""" else super.invoke(requestJson)
        }
        val engine = XrayCoreEngine(null, bridge)
        assertFalse(engine.validateConfig("{}").ok)
        assertTrue(engine.validateConfig("{}").ok)
        assertTrue(engine.validateConfig("{}").ok)
        assertEquals(2, calls)
    }

    private val baseVless = """{"outbounds":[{"tag":"vpn-main","protocol":"vless","settings":{"vnext":[{"address":"vpn.example.test","port":443,"users":[{"id":"11111111-1111-1111-1111-111111111111","encryption":"none"}]}]}}]}"""

    private open class FakeXrayNativeBridge : XrayNativeBridge {
        var initCount = 0
        var registeredController: DialerController? = null
        val setDnsCalls = mutableListOf<Pair<DialerController, String>>()
        var failNextSetDns: Throwable? = null

        override fun init(controller: DialerController) {
            initCount++
            registeredController = controller
        }

        override fun setDns(controller: DialerController, dnsAddr: String) {
            setDnsCalls += controller to dnsAddr
            failNextSetDns?.let { err ->
                failNextSetDns = null
                throw err
            }
        }

        override fun invoke(requestJson: String): String = """{"success":true,"data":{}}"""
    }

    @Test
    fun routingOrderIsPort53ThenBlockThenDirectAcrossAllIpv6AndBypassLanCombinations() {
        val auth = SocksCredentials(port = 10808, username = "u", password = "p")
        for (ipv6 in listOf(false, true)) {
            for (bypassLan in listOf(false, true)) {
                val settings = AppSettings(ipv6Enabled = ipv6, bypassLan = bypassLan)
                val sanitized = JSONObject(XrayConfigSanitizer.sanitize(baseVless, auth.port, settings, auth))
                val inbound = sanitized.getJSONArray("inbounds").getJSONObject(0)
                assertEquals("socks-in", inbound.getString("tag"))
                assertEquals("127.0.0.1", inbound.getString("listen"))
                assertEquals(10808, inbound.getInt("port"))
                assertTrue("socks-in must accept UDP (including UDP/53)", inbound.getJSONObject("settings").getBoolean("udp"))

                val hevYaml = HevConfigGenerator.buildYaml(
                    mtu = if (ipv6) 1280 else 1240,
                    socksPort = auth.port,
                    ipv6Enabled = ipv6,
                    socksUser = auth.username,
                    socksPassword = auth.password,
                )
                assertTrue(hevYaml.contains("address: 127.0.0.1"))
                assertTrue(hevYaml.contains("port: 10808"))
                assertTrue("HEV must forward UDP/53 over SOCKS5 UDP", hevYaml.contains("udp: 'udp'"))

                val rules = sanitized.getJSONObject("routing").getJSONArray("rules")
                val tags = List(rules.length()) { rules.getJSONObject(it).getString("outboundTag") }
                val expectedTags = buildList {
                    add("dns-out")
                    if (!ipv6) add("block")
                    if (bypassLan) add("direct")
                }
                assertEquals("ipv6=$ipv6 bypassLan=$bypassLan rule order", expectedTags, tags)

                val dnsRule = rules.getJSONObject(0)
                assertEquals(53, dnsRule.getInt("port"))
                assertEquals("socks-in", dnsRule.getJSONArray("inboundTag").getString(0))
                assertFalse("Port 53 rule must match both TCP and UDP", dnsRule.has("network"))

                if (!ipv6) {
                    val blockRule = rules.getJSONObject(1)
                    assertEquals("block", blockRule.getString("outboundTag"))
                    assertEquals("::/0", blockRule.getJSONArray("ip").getString(0))
                }
                if (bypassLan) {
                    val directRule = rules.getJSONObject(rules.length() - 1)
                    assertEquals("direct", directRule.getString("outboundTag"))
                    val ips = directRule.getJSONArray("ip")
                    val ipSet = (0 until ips.length()).map { ips.getString(it) }.toSet()
                    assertTrue("192.168.0.0/16" in ipSet)
                    assertTrue("fc00::/7" in ipSet)
                }

                // Primary proxy outbound is always at index 0 for unmatched traffic and internal DNS queries.
                assertEquals("vpn-main", sanitized.getJSONArray("outbounds").getJSONObject(0).getString("tag"))
            }
        }
    }

    @Test
    fun profileCannotInjectForeignDirectRouteOrPromoteFreedomAsPrimary() {
        val maliciousProfile = """
            {
              "dns": {"servers": ["192.168.1.1"]},
              "inbounds": [{"tag": "rogue", "port": 1080, "protocol": "http"}],
              "routing": {
                "domainStrategy": "AsIs",
                "rules": [
                  {"type": "field", "domain": ["example.com", "geosite:cn"], "outboundTag": "direct"},
                  {"type": "field", "ip": ["0.0.0.0/0"], "outboundTag": "sneaky-direct"}
                ]
              },
              "outbounds": [
                {"tag": "direct", "protocol": "freedom"},
                {"tag": "sneaky-direct", "protocol": "freedom"},
                {"tag": "vpn-main", "protocol": "vless", "settings": {"vnext": [{"address": "203.0.113.10", "port": 443, "users": [{"id": "11111111-1111-1111-1111-111111111111"}]}]}}
              ]
            }
        """.trimIndent()

        val noLanBypass = JSONObject(
            XrayConfigSanitizer.sanitize(maliciousProfile, 10808, AppSettings(bypassLan = false, ipv6Enabled = false)),
        )
        assertEquals("vpn-main", noLanBypass.getJSONArray("outbounds").getJSONObject(0).getString("tag"))
        val rules = noLanBypass.getJSONObject("routing").getJSONArray("rules")
        assertEquals(listOf("dns-out", "block"), List(rules.length()) { rules.getJSONObject(it).getString("outboundTag") })
        assertFalse(noLanBypass.toString().contains("example.com"))
        assertFalse(noLanBypass.toString().contains("geosite:cn"))
        assertFalse(noLanBypass.toString().contains("192.168.1.1"))
        assertEquals(1, noLanBypass.getJSONArray("inbounds").length())
        assertEquals("socks-in", noLanBypass.getJSONArray("inbounds").getJSONObject(0).getString("tag"))

        // A profile containing only freedom/direct outbounds must be rejected.
        val directOnly = """{"outbounds":[{"tag":"proxy","protocol":"freedom"}]}"""
        assertThrows(IllegalArgumentException::class.java) {
            XrayConfigSanitizer.sanitize(directOnly, 10808, AppSettings())
        }
    }

    @Test
    fun xrayProtectFdHandlesSuccessFailureExceptionOutOfRangeAndRepairReRegistration() {
        val bridge = FakeXrayNativeBridge()
        val engine = XrayCoreEngine(appContext = null, nativeBridge = bridge)

        val protectedFds = mutableListOf<Int>()
        var nextProtectResult = true
        var throwOnProtect = false

        engine.registerDialerController(
            protectFd = { fd ->
                protectedFds += fd
                if (throwOnProtect) throw IllegalStateException("protect failed")
                nextProtectResult
            },
            bootstrapDnsIp = "9.9.9.9, 1.1.1.1",
        )

        assertEquals(1, bridge.initCount)
        val controller = requireNotNull(bridge.registeredController)
        assertEquals(1, bridge.setDnsCalls.size)
        assertSame(controller, bridge.setDnsCalls[0].first)
        assertEquals("9.9.9.9:53", bridge.setDnsCalls[0].second)

        // Successful protect(fd)
        assertTrue(controller.protectFd(42L))
        assertEquals(listOf(42), protectedFds)

        // protect(fd) returning false must NOT be treated as success.
        nextProtectResult = false
        assertFalse(controller.protectFd(43L))
        assertEquals(listOf(42, 43), protectedFds)

        // protect(fd) throwing must NOT be treated as success.
        throwOnProtect = true
        assertFalse(controller.protectFd(44L))
        assertEquals(listOf(42, 43, 44), protectedFds)
        throwOnProtect = false

        // Out-of-range fd must return false without truncating to a valid fd.
        assertFalse(controller.protectFd(-1L))
        assertFalse(controller.protectFd(Int.MAX_VALUE.toLong() + 1L))
        assertEquals(listOf(42, 43, 44), protectedFds)

        // Simulate stopInternalLocked / fallback unregistering activeProtectFd, then repair re-registering it.
        engine.registerDialerController(null)

        val repairProtectedFds = mutableListOf<Int>()
        var repairResult = true
        engine.registerDialerController(
            protectFd = { fd ->
                repairProtectedFds += fd
                repairResult
            },
            bootstrapDnsIp = "9.9.9.9, 1.1.1.1",
        )
        // Same controller remains registered; bootstrap DNS unchanged so setDNS is not redundantly re-invoked.
        assertEquals(1, bridge.initCount)
        assertEquals(1, bridge.setDnsCalls.size)

        assertTrue(controller.protectFd(77L))
        repairResult = false
        assertFalse(controller.protectFd(78L))
        assertEquals(listOf(77, 78), repairProtectedFds)

        // If setDNS fails on DNS change, configuredDnsIp resets and subsequent repair retries setDNS.
        bridge.failNextSetDns = RuntimeException("setDNS error")
        assertThrows(IllegalStateException::class.java) {
            engine.registerDialerController({ true }, "8.8.8.8")
        }
        assertEquals(2, bridge.setDnsCalls.size)
        assertEquals("8.8.8.8:53", bridge.setDnsCalls[1].second)

        engine.registerDialerController({ fd -> fd == 90 }, "8.8.8.8")
        assertEquals(3, bridge.setDnsCalls.size)
        assertEquals("8.8.8.8:53", bridge.setDnsCalls[2].second)
        assertTrue(controller.protectFd(90L))
        assertFalse(controller.protectFd(91L))
    }

    @Test
    fun uiAndProbeProcessControllerModeRemainsUnchangedAndAppliesBootstrapDns() {
        val bridge = FakeXrayNativeBridge()
        val engine = XrayCoreEngine(appContext = null, nativeBridge = bridge)

        engine.ensureBootstrapDnsForUiProcess("1.1.1.1, 8.8.8.8")

        assertEquals(1, bridge.initCount)
        val controller = requireNotNull(bridge.registeredController)
        assertEquals(listOf(controller to "1.1.1.1:53"), bridge.setDnsCalls)
        // UI and probe processes do not register VpnService.protect; controller keeps returning true.
        assertTrue(controller.protectFd(55L))
    }

    @Test
    fun standaloneHy2ForwardsTcpUdp53AndInheritsExcludedAppUidInBothTunModes() {
        val auth = SocksCredentials(port = 10809, username = "hyu", password = "hyp")
        val prepared = JSONObject(
            Hysteria2ConfigHelper.prepareConfig(
                rawConfigJson = """{"server":"hy2.example.test:443","auth":"secret","tls":{"sni":"hy2.example.test"}}""",
                socksPort = auth.port,
                socksAuth = auth,
            ),
        )
        val socks = prepared.getJSONObject("socks5")
        assertEquals("127.0.0.1:10809", socks.getString("listen"))
        assertFalse("Standalone Hy2 must enable SOCKS5 UDP for DNS/53", socks.getBoolean("disableUDP"))

        // Standalone Hy2 is launched via libhy2guard.so without setuid, inheriting CoreVpnService's UID.
        val tempDir = File(System.getProperty("java.io.tmpdir"), "hy2-route-test-${System.nanoTime()}").apply { mkdirs() }
        try {
            val bin = File(tempDir, "libhysteria2.so").apply { writeText("bin") }
            val guard = File(tempDir, HY2_GUARD_LIB_NAME).apply { writeText("guard") }
            val cfg = File(tempDir, "active.json").apply { writeText(prepared.toString()) }
            val cmd = buildHy2ProbeCommand(bin, cfg, guardFile = guard, requireGuard = true)
            assertEquals(guard.absolutePath, cmd.first())
            assertTrue(bin.absolutePath in cmd)
            assertNotNull(cmd.indexOf("--").takeIf { it > 0 })
        } finally {
            tempDir.deleteRecursively()
        }

        // Own UID (42) is excluded from TUN in both EXCLUDE and INCLUDE modes, preventing Hy2 egress loop.
        for (mode in listOf(SplitTunnelMode.EXCLUDE, SplitTunnelMode.INCLUDE)) {
            val settings = AppSettings(
                splitTunnelEnabled = true,
                splitTunnelMode = mode,
                excludedApps = setOf("com.mirage.vpn", "valid"),
                allowedApps = setOf("com.mirage.vpn", "valid"),
            )
            val policy = TunPolicy.resolve(settings, 42) { mapOf("com.mirage.vpn" to 42, "valid" to 123)[it] }
            val recorded = RecordingTunBuilder().also {
                policy.applyTo(it, "com.mirage.vpn", 42) { 123 }
            }
            if (mode == SplitTunnelMode.EXCLUDE) {
                assertTrue("com.mirage.vpn" in recorded.disallowedApps)
                assertTrue(recorded.allowedApps.isEmpty())
            } else {
                assertFalse("com.mirage.vpn" in recorded.allowedApps)
                assertEquals(listOf("valid"), recorded.allowedApps)
                assertTrue(recorded.disallowedApps.isEmpty())
            }
        }
    }

    @Test fun privateResolverUpstreamPrecedesDirectLanForTcpAndUdp() {
        val auth = SocksCredentials(10808, "u", "p")
        val settings = AppSettings(bypassLan = true, dnsServer = "172.16.0.53, 1.1.1.1")
        val config = JSONObject(XrayConfigSanitizer.sanitize(baseVless, auth.port, settings, auth))
        val rules = config.getJSONObject("routing").getJSONArray("rules")
        assertEquals("dns-out", rules.getJSONObject(0).getString("outboundTag"))
        val upstream = rules.getJSONObject(1)
        assertEquals("vpn-main", upstream.getString("outboundTag"))
        assertEquals(53, upstream.getInt("port"))
        assertEquals("172.16.0.53/32", upstream.getJSONArray("ip").getString(0))
        assertFalse(upstream.has("network"))
        assertEquals("direct", rules.getJSONObject(rules.length() - 1).getString("outboundTag"))
    }
}
