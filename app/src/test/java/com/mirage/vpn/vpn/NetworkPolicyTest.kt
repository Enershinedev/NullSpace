package com.mirage.vpn.vpn

import com.mirage.vpn.data.*
import com.mirage.vpn.parser.NetworkValidators
import org.junit.Assert.*
import org.junit.Test
import java.io.Closeable
import java.math.BigInteger
import java.net.InetAddress

class NetworkPolicyTest {
    private fun policy(s: AppSettings = AppSettings()) = TunPolicy.resolve(s, 42) {
        mapOf("self" to 42, "shared" to 42, "valid" to 123)[it]
    }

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
        for (mtu in listOf(1200, 1240, 1280, 1500)) {
            for (lan in listOf(true, false)) {
                val p = policy(AppSettings(mtu = mtu, bypassLan = lan, dnsServer = "2001:db8::1"))
                assertEquals(mtu, p.mtu)
                assertFalse(p.ipv6)
                assertTrue(p.dns.all(NetworkValidators::isValidIpv4))
                assertTrue(p.routes().none { ':' in it.first })
            }
        }
        val ipv6 = policy(AppSettings(ipv6Enabled = true, bypassLan = false))
        assertEquals(1280, ipv6.mtu)
        assertEquals(listOf("0.0.0.0" to 0, "::" to 0), ipv6.routes())
    }

    @Test fun routesAndExcludedPrefixesExactlyPartitionEachFamily() {
        val p = policy(AppSettings(ipv6Enabled = true))
        for (bits in listOf(32, 128)) {
            val lan = if (bits == 32) NetworkValidators.IPV4_LAN_PREFIXES else NetworkValidators.IPV6_LAN_PREFIXES
            val routed = p.routes().filter { (':' in it.first) == (bits == 128) }
            if (bits == 32) assertEquals(51, routed.size)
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
