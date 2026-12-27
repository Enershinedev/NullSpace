package com.mirage.vpn.vpn

import com.mirage.vpn.core.HevConfigGenerator
import com.mirage.vpn.data.*
import com.mirage.vpn.parser.NetworkValidators
import com.mirage.vpn.parser.XrayConfigSanitizer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.Closeable
import java.math.BigInteger
import java.net.InetAddress

internal class RecordingTunBuilder : TunBuilderTarget {
    var recordedSession: String? = null
        private set
    var recordedMtu: Int? = null
        private set
    var recordedMetered: Boolean? = null
        private set
    var underlyingNetworksSet: Boolean = false
        private set
    var recordedUnderlyingNetworks: Array<android.net.Network>? = null
        private set
    val addresses = mutableListOf<Pair<String, Int>>()
    val routes = mutableListOf<Pair<String, Int>>()
    val dnsServers = mutableListOf<String>()
    val allowedApps = mutableListOf<String>()
    val disallowedApps = mutableListOf<String>()
    val allowedFamilies = mutableListOf<Int>()

    override fun setSession(session: String) { this.recordedSession = session }
    override fun setMtu(mtu: Int) { this.recordedMtu = mtu }
    override fun setMetered(isMetered: Boolean) { this.recordedMetered = isMetered }
    override fun setUnderlyingNetworks(networks: Array<android.net.Network>?) {
        this.underlyingNetworksSet = true
        this.recordedUnderlyingNetworks = networks
    }
    override fun addAddress(address: String, prefixLength: Int) { addresses += address to prefixLength }
    override fun addRoute(address: String, prefixLength: Int) { routes += address to prefixLength }
    override fun addDnsServer(address: String) { dnsServers += address }
    override fun addAllowedApplication(packageName: String) { allowedApps += packageName }
    override fun addDisallowedApplication(packageName: String) { disallowedApps += packageName }
    override fun allowFamily(family: Int) { allowedFamilies += family }
}

internal fun cidrContains(routes: List<Pair<String, Int>>, ip: String): Boolean {
    val targetBytes = InetAddress.getByName(ip).address
    val target = BigInteger(1, targetBytes)
    val bits = targetBytes.size * 8
    return routes.any { (cidrIp, prefix) ->
        val netBytes = InetAddress.getByName(cidrIp).address
        if (netBytes.size != targetBytes.size) return@any false
        val base = BigInteger(1, netBytes)
        val size = BigInteger.ONE.shiftLeft(bits - prefix)
        target >= base && target < base + size
    }
}

class NetworkPolicyTest {
    private val sampleRawXray = """{"outbounds":[{"tag":"proxy","protocol":"vless","settings":{"vnext":[{"address":"203.0.113.10","port":443,"users":[{"id":"11111111-1111-1111-1111-111111111111","encryption":"none"}]}]}}]}"""
    private val uids = mapOf("com.mirage.vpn" to 42, "self" to 42, "shared" to 42, "valid" to 123)

    private fun policy(s: AppSettings = AppSettings()) = TunPolicy.resolve(s, 42) { uids[it] }

    private fun applyPolicy(p: TunPolicy, resolveUid: (String) -> Int = { uids.getValue(it) }): RecordingTunBuilder =
        RecordingTunBuilder().also { p.applyTo(it, "com.mirage.vpn", 42, resolveUid) }

    @Test fun noWideningOfEmptyOrInvalidInclude() {
        val settings = AppSettings(splitTunnelMode = SplitTunnelMode.INCLUDE)
        for (apps in listOf(emptySet(), setOf("missing"), setOf("self", "shared"))) {
            assertThrows(IllegalArgumentException::class.java) { policy(settings.copy(allowedApps = apps)) }
        }
        val allowed = policy(settings.copy(allowedApps = setOf("missing", "self", "valid")))
        assertTrue(allowed.includeOnly)
        assertEquals(mapOf("valid" to 123), allowed.apps)
    }

    @Test fun excludePolicyFiltersPackageAliasesOfTheVpnUid() {
        val excluded = policy(AppSettings(splitTunnelMode = SplitTunnelMode.EXCLUDE,
            excludedApps = setOf("self", "shared", "valid")))
        assertFalse(excluded.includeOnly)
        assertEquals(mapOf("valid" to 123), excluded.apps)
    }

    @Test fun ipv6OffNeverAddsIpv6RoutesOrDns() {
        for (mode in listOf(SplitTunnelMode.EXCLUDE, SplitTunnelMode.INCLUDE)) {
            for (mtu in listOf(1200, 1240, 1280, 1500)) {
                for (lan in listOf(true, false)) {
                    for (ipv6 in listOf(false, true)) {
                        val settings = AppSettings(
                            mtu = mtu,
                            ipv6Enabled = ipv6,
                            bypassLan = lan,
                            dnsServer = "2001:db8::1",
                            splitTunnelMode = mode,
                            excludedApps = setOf("self", "valid"),
                            allowedApps = setOf("self", "valid"),
                        )
                        val p = policy(settings)
                        val recorded = applyPolicy(p)

                        assertEquals("NullSpace VPN", recorded.recordedSession)
                        assertEquals(false, recorded.recordedMetered)
                        assertTrue(recorded.underlyingNetworksSet)
                        assertNull(recorded.recordedUnderlyingNetworks)
                        assertTrue("allowFamily must never be invoked", recorded.allowedFamilies.isEmpty())
                        assertTrue(recorded.dnsServers.all(NetworkValidators::isValidIpv4))
                        assertEquals(NetworkValidators.DEFAULT_DNS_SERVERS + NetworkValidators.FALLBACK_DNS_SERVERS, recorded.dnsServers)

                        if (mode == SplitTunnelMode.EXCLUDE) {
                            assertEquals(listOf("com.mirage.vpn", "valid"), recorded.disallowedApps)
                            assertTrue(recorded.allowedApps.isEmpty())
                        } else {
                            assertEquals(listOf("valid"), recorded.allowedApps)
                            assertTrue(recorded.disallowedApps.isEmpty())
                            assertFalse("Self package must never enter allowedApps", "com.mirage.vpn" in recorded.allowedApps)
                            assertFalse("Self UID alias must never enter allowedApps", "self" in recorded.allowedApps)
                        }

                        val hevYaml = HevConfigGenerator.buildYaml(p.mtu, 10808, p.ipv6)
                        val xrayJson = JSONObject(XrayConfigSanitizer.sanitize(sampleRawXray, 10808, settings))
                        val rules = xrayJson.getJSONObject("routing").getJSONArray("rules")
                        val hasIpv6Block = (0 until rules.length()).any { idx ->
                            val r = rules.getJSONObject(idx)
                            r.optString("outboundTag") == "block" &&
                                r.optJSONArray("ip")?.let { arr ->
                                    (0 until arr.length()).any { arr.getString(it) == "::/0" }
                                } == true
                        }

                        if (!ipv6) {
                            assertEquals(mtu, p.mtu)
                            assertEquals(mtu, recorded.recordedMtu)
                            assertFalse(p.ipv6)
                            assertEquals(listOf("198.18.0.1" to 24), recorded.addresses)
                            assertTrue(recorded.routes.none { ':' in it.first })
                            assertEquals(if (lan) 51 else 1, recorded.routes.size)
                            if (!lan) assertEquals(listOf("0.0.0.0" to 0), recorded.routes)
                            assertFalse(hevYaml.contains("ipv6:"))
                            assertTrue("Xray must block ::/0 when IPv6 is disabled", hasIpv6Block)
                            assertEquals("UseIPv4", xrayJson.getJSONObject("dns").getString("queryStrategy"))
                        } else {
                            val expectedMtu = mtu.coerceAtLeast(1280)
                            assertEquals(expectedMtu, p.mtu)
                            assertEquals(expectedMtu, recorded.recordedMtu)
                            assertTrue("IPv6 requires MTU >= 1280", p.mtu >= 1280)
                            assertEquals(listOf("198.18.0.1" to 24, "fc00::1" to 128), recorded.addresses)
                            val v6Routes = recorded.routes.filter { ':' in it.first }
                            if (!lan) {
                                assertEquals(listOf("0.0.0.0" to 0, "::" to 0), recorded.routes)
                            } else {
                                assertEquals(51, recorded.routes.count { ':' !in it.first })
                                assertEquals(8, v6Routes.size)
                                assertTrue(cidrContains(v6Routes, "2001:4860:4860::8888"))
                                assertFalse(cidrContains(v6Routes, "fc00::1"))
                            }
                            assertTrue(hevYaml.contains("ipv6: 'fc00::1'"))
                            assertFalse("Xray must not block ::/0 when IPv6 is enabled", hasIpv6Block)
                            assertEquals("UseIP", xrayJson.getJSONObject("dns").getString("queryStrategy"))
                        }
                    }
                }
            }
        }
    }

    @Test fun builderApplyRejectsUidDriftAndSelfUid() {
        val p = policy(AppSettings(splitTunnelMode = SplitTunnelMode.INCLUDE, allowedApps = setOf("valid")))
        assertThrows(IllegalStateException::class.java) {
            applyPolicy(p) { 999 }
        }
        assertThrows(IllegalStateException::class.java) {
            applyPolicy(p) { 42 }
        }
    }

    @Test fun routesAndExcludedPrefixesExactlyPartitionEachFamily() {
        val p = policy(AppSettings(ipv6Enabled = true, bypassLan = true))
        val recorded = applyPolicy(p)
        for (bits in listOf(32, 128)) {
            val lan = if (bits == 32) NetworkValidators.IPV4_LAN_PREFIXES else NetworkValidators.IPV6_LAN_PREFIXES
            val routed = recorded.routes.filter { (':' in it.first) == (bits == 128) }
            if (bits == 32) assertEquals(51, routed.size)
            if (bits == 128) assertEquals(8, routed.size)
            val intervals = (routed + lan).map { (ip, prefix) ->
                val base = BigInteger(1, InetAddress.getByName(ip).address)
                val size = BigInteger.ONE.shiftLeft(bits - prefix)
                assertEquals(BigInteger.ZERO, base.mod(size))
                base to base + size
            }.sortedBy { it.first }
            var next = BigInteger.ZERO
            for ((start, end) in intervals) {
                assertEquals(next, start)
                next = end
            }
            assertEquals(BigInteger.ONE.shiftLeft(bits), next)
        }

        val v4Routed = recorded.routes.filter { ':' !in it.first }
        val v4Excluded = listOf(
            // 10.0.0.0/8
            "10.0.0.0", "10.255.255.255",
            // 100.64.0.0/10
            "100.64.0.0", "100.127.255.255",
            // 172.16.0.0/12
            "172.16.0.0", "172.31.255.255",
            // 192.168.0.0/16
            "192.168.0.0", "192.168.1.1", "192.168.255.255",
            // Other excluded IPv4 LAN/reserved ranges
            "0.0.0.0", "0.255.255.255",
            "127.0.0.0", "127.255.255.255",
            "169.254.0.0", "169.254.255.255",
            "224.0.0.0", "239.255.255.255",
            "240.0.0.0", "255.255.255.255",
        )
        for (ip in v4Excluded) {
            assertFalse("IPv4 boundary $ip must be excluded from TUN routes", cidrContains(v4Routed, ip))
        }
        val v4Included = listOf(
            // Adjacent to 0/8 and 10/8
            "1.0.0.0", "9.255.255.255", "11.0.0.0",
            // Adjacent to 100.64/10
            "100.63.255.255", "100.128.0.0",
            // Adjacent to 127/8 and 169.254/16
            "126.255.255.255", "128.0.0.0",
            "169.253.255.255", "169.255.0.0",
            // Adjacent to 172.16/12
            "172.15.255.255", "172.32.0.0",
            // Adjacent to 192.168/16
            "192.167.255.255", "192.169.0.0",
            // Adjacent to 224/4
            "223.255.255.255",
        )
        for (ip in v4Included) {
            assertTrue("IPv4 boundary $ip must be routed through TUN", cidrContains(v4Routed, ip))
        }

        val v6Routed = recorded.routes.filter { ':' in it.first }
        val v6Excluded = listOf(
            // fc00::/7
            "fc00::", "fc00::1", "fdff:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
            // fe80::/10
            "fe80::", "fe80::1", "febf:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
            // ff00::/8
            "ff00::", "ff02::1", "ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
        )
        for (ip in v6Excluded) {
            assertFalse("IPv6 boundary $ip must be excluded from TUN routes", cidrContains(v6Routed, ip))
        }
        val v6Included = listOf(
            // Adjacent to fc00::/7
            "fbff:ffff:ffff:ffff:ffff:ffff:ffff:ffff", "fe00::",
            // Adjacent to fe80::/10
            "fe7f:ffff:ffff:ffff:ffff:ffff:ffff:ffff", "fec0::",
            // Adjacent to ff00::/8
            "feff:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
            // Standard public IPv6
            "2001:4860:4860::8888", "2606:4700:4700::1111",
        )
        for (ip in v6Included) {
            assertTrue("IPv6 boundary $ip must be routed through TUN", cidrContains(v6Routed, ip))
        }
    }

    @Test fun badDnsListUsesSameDefaultsForVpnAndBootstrap() {
        for (invalid in listOf("127.0.0.1", "0.0.0.0", "224.1.1.1", "9.9.9.9,::1", "+1.2.3.4")) {
            assertFalse(NetworkValidators.isValidDnsList(invalid))
            assertEquals(policy().dns, policy(AppSettings(dnsServer = invalid)).dns)
            assertEquals(policy().dns.first(), NetworkValidators.sanitizeDns(invalid))
        }
    }

    @Test fun switchKeepsCompatibleTunAndHandoverIsTransactional() {
        val owner = TunOwner<Closeable>()
        var closed = 0
        val old = owner.acquire(policy(), { true }) { Closeable { closed++ } }
        assertSame(old, owner.acquire(policy(AppSettings(hy2ViaXray = false)), { true }) { error("reopened") })
        val changed = policy(AppSettings(ipv6Enabled = true))
        assertThrows(IllegalStateException::class.java) {
            owner.acquire(changed, { true }) { error("establish failed") }
        }
        assertSame(old, owner.current)
        val new = owner.acquire(changed, { true }) {
            assertEquals(0, closed)
            Closeable { closed++ }
        }
        assertSame(new, owner.current)
        assertEquals(1, closed)
        owner.acquire(changed, { false }) { Closeable { closed++ } }
        assertEquals(2, closed)
        owner.close()
        owner.close()
        assertEquals(3, closed)
    }

    @Test fun tunOwnerMatchesCurrentDetectsUidAndDnsChangesWithoutReopening() {
        val owner = TunOwner<Closeable>()
        val baseSettings = AppSettings(
            dnsServer = "1.1.1.1",
            splitTunnelMode = SplitTunnelMode.EXCLUDE,
            excludedApps = setOf("valid"),
        )
        val initialPolicy = TunPolicy.resolve(baseSettings, 42) { if (it == "valid") 123 else null }
        val fd = owner.acquire(initialPolicy, { true }) { Closeable {} }
        assertTrue(owner.matchesCurrent(initialPolicy) { true })
        assertFalse(owner.matchesCurrent(initialPolicy) { false })

        val changedUid = TunPolicy.resolve(baseSettings, 42) { if (it == "valid") 456 else null }
        assertFalse(owner.matchesCurrent(changedUid) { true })

        val changedDns = TunPolicy.resolve(baseSettings.copy(dnsServer = "9.9.9.9"), 42) { if (it == "valid") 123 else null }
        assertFalse(owner.matchesCurrent(changedDns) { true })
        assertSame(fd, owner.current)
        owner.close()
    }

    @Test fun failoverRequiresTwoFailedRoundsOnOneValidatedNetwork() {
        val f = ProbeFailures()
        assertEquals(1, f.record(1, 1, false, true))
        assertEquals(0, f.record(1, 2, false, true))
        assertEquals(0, f.record(2, 2, false, false))
        assertEquals(1, f.record(2, 2, false, true))
        assertEquals(1, f.record(3, 3, false, true))
        assertEquals(0, f.record(3, 3, true, true))
        assertEquals(1, f.record(3, 3, false, true))
        assertEquals(2, f.record(3, 3, false, true))
    }

    @Test fun failoverSettingComparedToActualSession() {
        val snapshot = VpnStatusSnapshot(state = VpnConnectionState.RUNNING, failoverActive = true)
        assertTrue(VpnStateSync.needsFailoverReconnect(snapshot, false))
        assertFalse(VpnStateSync.needsFailoverReconnect(snapshot, true))
        assertFalse(VpnStateSync.needsFailoverReconnect(VpnStatusSnapshot(), true))
        assertEquals(0, VpnStatusSnapshot().socksPort)
    }

    @Test fun persistedStopSupersedesQueuedStartUntilNextStart() {
        assertNull(VpnIpc.stopId(null))
        assertEquals(102L, VpnIpc.stopId("stop:102"))
        assertNull(VpnIpc.stopId("start:103"))
        assertNull(VpnIpc.stopId("stop:"))
    }
}
