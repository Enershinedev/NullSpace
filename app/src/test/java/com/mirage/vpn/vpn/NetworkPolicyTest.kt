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
        val settings = AppSettings(splitTunnelEnabled = true, splitTunnelMode = SplitTunnelMode.INCLUDE)
        for (apps in listOf(emptySet(), setOf("missing"), setOf("self", "shared"))) {
            assertThrows(IllegalArgumentException::class.java) { policy(settings.copy(allowedApps = apps)) }
        }
        val allowed = policy(settings.copy(allowedApps = setOf("missing", "self", "valid")))
        assertTrue(allowed.includeOnly)
        assertEquals(mapOf("valid" to 123), allowed.apps)
    }

    @Test fun excludePolicyFiltersPackageAliasesOfTheVpnUid() {
        val excluded = policy(
            AppSettings(
                splitTunnelEnabled = true,
                splitTunnelMode = SplitTunnelMode.EXCLUDE,
                excludedApps = setOf("self", "shared", "valid"),
            ),
        )
        assertFalse(excluded.includeOnly)
        assertEquals(mapOf("valid" to 123), excluded.apps)
    }

    @Test fun splitTunnelDecisionTableAndSharedUidContracts() {
        val tableUids = mapOf(
            "com.mirage.vpn" to 42,
            "self" to 42,
            "shared.self" to 42,
            "app.valid" to 123,
            "shared.a" to 200,
            "shared.b" to 200,
        )

        // 1. OFF: never reads UIDs from either list, never validates dormant empty/invalid INCLUDE,
        // and invokes ONLY addDisallowedApplication(selfPackageName).
        for (dormantMode in listOf(SplitTunnelMode.EXCLUDE, SplitTunnelMode.INCLUDE)) {
            for (dormantAllowed in listOf(emptySet(), setOf("removed.app"), setOf("self"), setOf("app.valid"))) {
                var lookups = 0
                val offSettings = AppSettings(
                    splitTunnelEnabled = false,
                    splitTunnelMode = dormantMode,
                    excludedApps = setOf("app.valid", "shared.a", "removed.app"),
                    allowedApps = dormantAllowed,
                )
                assertEquals(EffectiveSplitTunnelMode.OFF, TunPolicy.effectiveMode(offSettings))
                val resolved = TunPolicy.resolve(offSettings, ownUid = 42) {
                    lookups++
                    tableUids[it]
                }
                assertEquals("OFF must not query UIDs from saved lists", 0, lookups)
                assertFalse(resolved.includeOnly)
                assertTrue(resolved.apps.isEmpty())

                var applyLookups = 0
                val recorded = RecordingTunBuilder().also {
                    resolved.applyTo(it, "com.mirage.vpn", 42) { pkg ->
                        applyLookups++
                        tableUids.getValue(pkg)
                    }
                }
                assertEquals(0, applyLookups)
                assertEquals(listOf("com.mirage.vpn"), recorded.disallowedApps)
                assertTrue(recorded.allowedApps.isEmpty())
                assertTrue(recorded.allowedFamilies.isEmpty())
            }
        }

        // 2. EXCLUDE: empty or only-unavailable is allowed; mixed keeps available non-self + shared UID group;
        // never reads allowedApps and never calls addAllowedApplication.
        for (excludeApps in listOf(emptySet(), setOf("removed.only"), setOf("self", "shared.self"))) {
            val s = AppSettings(
                splitTunnelEnabled = true,
                splitTunnelMode = SplitTunnelMode.EXCLUDE,
                excludedApps = excludeApps,
                allowedApps = setOf("must.not.read"),
            )
            assertEquals(EffectiveSplitTunnelMode.EXCLUDE, TunPolicy.effectiveMode(s))
            val queried = mutableListOf<String>()
            val resolved = TunPolicy.resolve(s, ownUid = 42) { pkg ->
                queried += pkg
                tableUids[pkg]
            }
            assertFalse("EXCLUDE must not query allowedApps", "must.not.read" in queried)
            assertFalse(resolved.includeOnly)
            assertTrue(resolved.apps.isEmpty())
            val recorded = RecordingTunBuilder().also {
                resolved.applyTo(it, "com.mirage.vpn", 42) { pkg -> tableUids.getValue(pkg) }
            }
            assertEquals(listOf("com.mirage.vpn"), recorded.disallowedApps)
            assertTrue(recorded.allowedApps.isEmpty())
        }

        val mixedExclude = AppSettings(
            splitTunnelEnabled = true,
            splitTunnelMode = SplitTunnelMode.EXCLUDE,
            excludedApps = setOf("removed.app", "self", "shared.self", "app.valid", "shared.a", "shared.b"),
            allowedApps = setOf("must.not.read"),
        )
        val excludeQueried = mutableListOf<String>()
        val excludeResolved = TunPolicy.resolve(mixedExclude, ownUid = 42) { pkg ->
            excludeQueried += pkg
            tableUids[pkg]
        }
        assertFalse("must.not.read" in excludeQueried)
        assertEquals(mapOf("app.valid" to 123, "shared.a" to 200, "shared.b" to 200), excludeResolved.apps)
        val excludeRecorded = RecordingTunBuilder().also {
            excludeResolved.applyTo(it, "com.mirage.vpn", 42) { pkg -> tableUids.getValue(pkg) }
        }
        assertEquals(listOf("com.mirage.vpn", "app.valid", "shared.a", "shared.b"), excludeRecorded.disallowedApps)
        assertTrue(excludeRecorded.allowedApps.isEmpty())

        // 3. INCLUDE: empty, only-unavailable, or only-self aliases fail before establish;
        // mixed calls ONLY addAllowedApplication for available non-self + shared UID group; never reads excludedApps.
        val mixedInclude = AppSettings(
            splitTunnelEnabled = true,
            splitTunnelMode = SplitTunnelMode.INCLUDE,
            excludedApps = setOf("must.not.read"),
            allowedApps = setOf("removed.app", "self", "shared.self", "app.valid", "shared.a", "shared.b"),
        )
        assertEquals(EffectiveSplitTunnelMode.INCLUDE, TunPolicy.effectiveMode(mixedInclude))
        val includeQueried = mutableListOf<String>()
        val includeResolved = TunPolicy.resolve(mixedInclude, ownUid = 42) { pkg ->
            includeQueried += pkg
            tableUids[pkg]
        }
        assertFalse("must.not.read" in includeQueried)
        assertTrue(includeResolved.includeOnly)
        assertEquals(mapOf("app.valid" to 123, "shared.a" to 200, "shared.b" to 200), includeResolved.apps)
        val includeRecorded = RecordingTunBuilder().also {
            includeResolved.applyTo(it, "com.mirage.vpn", 42) { pkg -> tableUids.getValue(pkg) }
        }
        assertEquals(listOf("app.valid", "shared.a", "shared.b"), includeRecorded.allowedApps)
        assertTrue(includeRecorded.disallowedApps.isEmpty())

        // Defense-in-depth: manually constructed empty includeOnly policy still refuses applyTo before establish.
        val forgedEmptyInclude = TunPolicy(
            mtu = 1280,
            ipv6 = false,
            bypassLan = true,
            dns = listOf("1.1.1.1"),
            includeOnly = true,
            apps = emptyMap(),
        )
        val forgedBuilder = RecordingTunBuilder()
        assertThrows(IllegalStateException::class.java) {
            forgedEmptyInclude.applyTo(forgedBuilder, "com.mirage.vpn", 42) { 123 }
        }
        assertNull("Builder must not be configured for forged empty INCLUDE", forgedBuilder.recordedSession)

        // 4. Shared UID group selection forbids opposite checkmarks for known members and excludes ownUid aliases.
        val normalized = TunPolicy.normalizeSharedUidSelection(
            selected = setOf("shared.a", "self", "shared.self", "removed.app"),
            knownUids = tableUids,
            ownUid = 42,
        )
        assertEquals(setOf("shared.a", "shared.b", "removed.app"), normalized)

        val toggledOff = TunPolicy.toggleSharedUidSelection(
            selected = normalized,
            packageName = "shared.b",
            checked = false,
            knownUids = tableUids,
            ownUid = 42,
        )
        assertEquals(setOf("removed.app"), toggledOff)

        val toggledOn = TunPolicy.toggleSharedUidSelection(
            selected = toggledOff,
            packageName = "shared.a",
            checked = true,
            knownUids = tableUids,
            ownUid = 42,
        )
        assertEquals(setOf("removed.app", "shared.a", "shared.b"), toggledOn)

        val selfToggleIgnored = TunPolicy.toggleSharedUidSelection(
            selected = emptySet(),
            packageName = "shared.self",
            checked = true,
            knownUids = tableUids,
            ownUid = 42,
        )
        assertTrue(selfToggleIgnored.isEmpty())
    }

    @Test fun reverifyTunPolicyRefreshesExcludeAndIncludeWhenPackagesChangeWithoutStampBump() {
        val sampleProfile = VpnProfile(
            id = "p1",
            name = "Node 1",
            protocol = ProfileProtocol.VLESS,
            address = "203.0.113.10",
            port = 443,
            rawUri = "vless://11111111-1111-1111-1111-111111111111@203.0.113.10:443#N1",
            configJson = sampleRawXray,
        )

        // Package appears between initial check and post-lock reverify in EXCLUDE mode.
        val excludeSettings = AppSettings(
            splitTunnelEnabled = true,
            splitTunnelMode = SplitTunnelMode.EXCLUDE,
            excludedApps = setOf("com.bank.app"),
        )
        var installed = mapOf<String, Int>()
        val initialPolicy = TunPolicy.resolve(excludeSettings, 42) { installed[it] }
        assertTrue(initialPolicy.apps.isEmpty())
        val initialTarget = VerifiedStartTarget(sampleProfile, excludeSettings, initialPolicy, libraryStamp = "stamp-1")

        installed = mapOf("com.bank.app" to 300)
        val reverifiedExclude = ServiceStartTargetCheck.reverifyTunPolicy(initialTarget) { s ->
            TunPolicy.resolve(s, 42) { installed[it] }
        }
        assertTrue(reverifiedExclude is ServiceStartVerificationOutcome.Valid)
        assertEquals(
            mapOf("com.bank.app" to 300),
            (reverifiedExclude as ServiceStartVerificationOutcome.Valid).target?.tunPolicy?.apps,
        )

        // PM read failure on reverify fails closed without leaking package names.
        val readErr = ServiceStartTargetCheck.reverifyTunPolicy(initialTarget) {
            throw SecurityException("denied for com.bank.app")
        }
        assertTrue(readErr is ServiceStartVerificationOutcome.InvalidTunPolicy)
        val errMsg = (readErr as ServiceStartVerificationOutcome.InvalidTunPolicy).message
        assertFalse("Error message must not leak package names", errMsg.contains("com.bank.app"))

        // OFF with dormant empty INCLUDE skips reverify without calling resolver.
        val offDormantInclude = AppSettings(
            splitTunnelEnabled = false,
            splitTunnelMode = SplitTunnelMode.INCLUDE,
            allowedApps = emptySet(),
        )
        val offTarget = VerifiedStartTarget(
            sampleProfile,
            offDormantInclude,
            TunPolicy.resolve(offDormantInclude, 42) { error("must not read UID in OFF") },
            libraryStamp = "stamp-1",
        )
        var offResolverCalls = 0
        val reverifiedOff = ServiceStartTargetCheck.reverifyTunPolicy(offTarget) {
            offResolverCalls++
            error("must not validate dormant INCLUDE in OFF")
        }
        assertTrue(reverifiedOff is ServiceStartVerificationOutcome.Valid)
        assertEquals(0, offResolverCalls)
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
                            splitTunnelEnabled = true,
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

    @Test fun builderApplyRejectsUidDriftSelfUidAndNameNotFoundWithoutPackageLeak() {
        val p = policy(
            AppSettings(
                splitTunnelEnabled = true,
                splitTunnelMode = SplitTunnelMode.INCLUDE,
                allowedApps = setOf("valid"),
            ),
        )
        val driftErr = assertThrows(IllegalStateException::class.java) {
            applyPolicy(p) { 999 }
        }
        assertFalse("Drift error must not contain package name", driftErr.message.orEmpty().contains("valid"))
        assertThrows(IllegalStateException::class.java) {
            applyPolicy(p) { 42 }
        }
        assertThrows(android.content.pm.PackageManager.NameNotFoundException::class.java) {
            applyPolicy(p) { throw android.content.pm.PackageManager.NameNotFoundException("valid") }
        }
    }

    @Test fun tunOwnerPreservesOldFdOnUidDriftBuilderNameNotFoundAndEstablishNull() {
        val owner = TunOwner<Closeable>()
        var closed = 0
        val oldPolicy = policy(
            AppSettings(
                splitTunnelEnabled = false,
                splitTunnelMode = SplitTunnelMode.INCLUDE,
                allowedApps = emptySet(),
            ),
        )
        val oldFd = owner.acquire(oldPolicy, { true }) { Closeable { closed++ } }

        // Equal effective policy (OFF vs active empty EXCLUDE) reuses valid fd without re-establishing.
        val emptyExclude = policy(
            AppSettings(
                splitTunnelEnabled = true,
                splitTunnelMode = SplitTunnelMode.EXCLUDE,
                excludedApps = emptySet(),
            ),
        )
        assertSame(oldFd, owner.acquire(emptyExclude, { true }) { error("must reuse compatible TUN") })

        val includePolicy = policy(
            AppSettings(
                splitTunnelEnabled = true,
                splitTunnelMode = SplitTunnelMode.INCLUDE,
                allowedApps = setOf("valid"),
            ),
        )

        // 1. UID changed at Builder time -> establish never called, old fd stays open and active.
        var establishCalls = 0
        assertThrows(IllegalStateException::class.java) {
            owner.acquire(includePolicy, { true }) { req ->
                val b = RecordingTunBuilder()
                req.applyTo(b, "com.mirage.vpn", 42) { 999 }
                establishCalls++
                Closeable { closed++ }
            }
        }
        assertEquals(0, establishCalls)
        assertEquals(0, closed)
        assertSame(oldFd, owner.current)
        assertTrue(owner.matchesCurrent(oldPolicy) { true })

        // 2. NameNotFoundException thrown inside Builder.addAllowedApplication -> abort, old fd untouched.
        assertThrows(android.content.pm.PackageManager.NameNotFoundException::class.java) {
            owner.acquire(includePolicy, { true }) { req ->
                val failingBuilder = object : TunBuilderTarget by RecordingTunBuilder() {
                    override fun addAllowedApplication(packageName: String) {
                        throw android.content.pm.PackageManager.NameNotFoundException(packageName)
                    }
                }
                req.applyTo(failingBuilder, "com.mirage.vpn", 42) { 123 }
                establishCalls++
                Closeable { closed++ }
            }
        }
        assertEquals(0, establishCalls)
        assertEquals(0, closed)
        assertSame(oldFd, owner.current)

        // 3. Builder.establish() returns null -> fails cleanly, old fd stays open and policy stays oldPolicy.
        assertThrows(IllegalStateException::class.java) {
            owner.acquire(includePolicy, { true }) { req ->
                val b = RecordingTunBuilder()
                req.applyTo(b, "com.mirage.vpn", 42) { 123 }
                establishCalls++
                val established: Closeable? = null
                checkNotNull(established) { "Android не разрешил создать VPN-интерфейс" }
            }
        }
        assertEquals(1, establishCalls)
        assertEquals(0, closed)
        assertSame(oldFd, owner.current)
        assertTrue(owner.matchesCurrent(oldPolicy) { true })

        owner.close()
        assertEquals(1, closed)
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

    @Test fun heldDescriptorTracksInstalledRoutesEvenWhenBridgeFailsBeforeRunning() {
        val owner = TunOwner<Closeable>()
        val a = policy()
        val b = policy(AppSettings(mtu = 1400, splitTunnelEnabled = true, excludedApps = setOf("valid")))
        var closed = 0
        val first = owner.acquire(a, { true }) { Closeable { closed++ } }
        owner.markConnected(first, true, "profileA")
        assertThrows(IllegalStateException::class.java) {
            owner.acquire(b, { true }, false) { error("establish failed") }
        }
        assertEquals(a.appliedTunnelConfigDigest(true), owner.configDigest)
        assertEquals("profileA", owner.profileDigest)
        assertSame(first, owner.current)
        val second = owner.acquire(b, { true }, false) {
            assertEquals(a.appliedTunnelConfigDigest(true), owner.configDigest)
            Closeable { closed++ }
        }
        // Bridge startup fails. No markConnected until the next successful START.
        assertEquals(1, closed)
        assertEquals(b.mtu, owner.mtu)
        assertEquals(b.appliedTunnelConfigDigest(false), owner.configDigest)
        assertNull(owner.profileDigest)
        assertThrows(IllegalStateException::class.java) { owner.markConnected(first, true, "stale") }
        assertSame(second, owner.acquire(b, { true }) { error("unnecessary replacement") })
        assertNull(owner.profileDigest)
        owner.markConnected(second, true, "profileB")
        assertEquals(b.appliedTunnelConfigDigest(true), owner.configDigest)
        assertEquals("profileB", owner.profileDigest)
        owner.close()
        assertNull(owner.configDigest)
        assertNull(owner.profileDigest)
        assertNull(owner.mtu)
        assertEquals(2, closed)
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
            splitTunnelEnabled = true,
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

    @Test fun configuredPrivateResolversStayInTunWithoutCapturingTheirNeighbours() {
        for (mode in SplitTunnelMode.entries) for (ipv6 in listOf(false, true)) {
            val settings = AppSettings(
                bypassLan = true, ipv6Enabled = ipv6, splitTunnelEnabled = true, splitTunnelMode = mode,
                allowedApps = setOf("valid"), excludedApps = setOf("valid"),
                dnsServer = "192.168.1.1, 100.64.0.53, 10.1.2.3, 9.9.9.9",
            )
            val builder = applyPolicy(policy(settings))
            for (dns in builder.dnsServers) assertTrue(dns, cidrContains(builder.routes, dns))
            assertFalse(cidrContains(builder.routes, "192.168.1.2"))
            assertFalse(cidrContains(builder.routes, "100.64.0.54"))
            assertFalse(cidrContains(builder.routes, "10.1.2.4"))
            assertFalse(("9.9.9.9" to 32) in builder.routes)
            assertEquals(ipv6, cidrContains(builder.routes, "2001:4860:4860::8888"))
            assertTrue(builder.allowedFamilies.isEmpty())
        }
    }
}
