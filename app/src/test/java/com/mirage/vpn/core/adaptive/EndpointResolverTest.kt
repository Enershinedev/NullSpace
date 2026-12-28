package com.mirage.vpn.core.adaptive

import com.mirage.vpn.BuildConfig
import com.mirage.vpn.core.CoreValidationResult
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.SocksCredentials
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.parser.ShareLinkParsers
import com.mirage.vpn.vpn.adaptive.AdaptiveRuntimeFeatures
import com.mirage.vpn.vpn.adaptive.EndpointDnsClient
import com.mirage.vpn.vpn.adaptive.EndpointDnsPolicy
import com.mirage.vpn.vpn.adaptive.EndpointResolver
import com.mirage.vpn.vpn.adaptive.Nat64State
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class EndpointResolverTest {

    @After
    fun tearDown() {
        AdaptiveRuntimeFeatures.setAllowEndpointDnsForTest(false)
    }

    private fun parse(uri: String) =
        requireNotNull(ShareLinkParsers.parseUri(uri, 0)) { "Failed to parse URI: $uri" }

    @Test
    fun endpointDnsFlagIsOffByDefault() = runBlocking {
        assertFalse(AdaptiveRuntimeFeatures.allowEndpointDns)
        val profile = parse(
            "vless://11111111-1111-1111-1111-111111111111@entry.example.com:443?encryption=none&security=tls&sni=entry.example.com&type=tcp#e4",
        )
        assertTrue(StrategyProjector.project(profile, StrategyId.DNS_V4, "1.1.1.1") is ProjectionResult.Rejected)

        val resolver = EndpointResolver(
            dnsClient = object : EndpointDnsClient {
                override suspend fun query(domain: String, timeoutMs: Long): List<InetAddress> =
                    listOf(InetAddress.getByName("1.1.1.1"))
            },
        )
        val candidates = resolver.resolveCandidates(
            domain = "entry.example.com",
            linkEpoch = 1L,
            policy = EndpointDnsPolicy(ipv6Enabled = true, hasExternalIpv6Route = true),
        )
        assertTrue(candidates.isEmpty())
    }

    @Test
    fun projectionUpdatesOnlyAddressFieldForVlessTrojanAndNativeHy2() = runBlocking {
        AdaptiveRuntimeFeatures.setAllowEndpointDnsForTest(true)
        val pin = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

        val vless = parse(
            "vless://11111111-1111-1111-1111-111111111111@entry.example.com:443?encryption=none&security=tls&sni=sni.example.com&pcs=$pin&type=tcp#v",
        )
        if (!BuildConfig.DEBUG) {
            assertFalse(AdaptiveRuntimeFeatures.allowEndpointDns)
            for (strategy in listOf(StrategyId.DNS_V4, StrategyId.DNS_V6)) {
                assertEquals(
                    ProjectionResult.Rejected("strategy_not_enabled:${strategy.name}"),
                    StrategyProjector.project(vless, strategy),
                )
            }
            return@runBlocking
        }
        val vlessProj = StrategyProjector.project(vless, StrategyId.DNS_V4, "1.1.1.1") as ProjectionResult.Accepted
        assertEquals("entry.example.com", vlessProj.profile.address) // VpnProfile.address unchanged
        val vlessJson = JSONObject(vlessProj.profile.configJson)
        val vlessOut = vlessJson.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("1.1.1.1", vlessOut.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0).getString("address"))
        assertEquals("sni.example.com", vlessOut.getJSONObject("streamSettings").getJSONObject("tlsSettings").getString("serverName"))
        assertEquals(pin, vlessOut.getJSONObject("streamSettings").getJSONObject("tlsSettings").getString("pinnedPeerCertSha256"))

        val trojan = parse("trojan://secret-pass@entry.example.com:443?security=tls&sni=sni.example.com&type=tcp#t")
        val trojanProj = StrategyProjector.project(trojan, StrategyId.DNS_V6, "2606:4700:4700::1111") as ProjectionResult.Accepted
        assertEquals("entry.example.com", trojanProj.profile.address)
        val trojanOut = JSONObject(trojanProj.profile.configJson).getJSONArray("outbounds").getJSONObject(0)
        assertEquals("2606:4700:4700::1111", trojanOut.getJSONObject("settings").getJSONArray("servers").getJSONObject(0).getString("address"))
        assertEquals("sni.example.com", trojanOut.getJSONObject("streamSettings").getJSONObject("tlsSettings").getString("serverName"))

        val hy2 = parse("hy2://secret-auth@hy2.example.com:8443?sni=hy2.example.com&pinSHA256=$pin#h")
        val nativeSettings = AppSettings(hy2ViaXray = false, ipv6Enabled = true)
        val hy2Proj = StrategyProjector.project(hy2, StrategyId.DNS_V6, "2606:4700:4700::1111", nativeSettings) as ProjectionResult.Accepted
        val hy2Json = JSONObject(hy2Proj.profile.configJson)
        assertEquals("[2606:4700:4700::1111]:8443", hy2Json.getString("server"))
        assertEquals("hy2.example.com", hy2Json.getJSONObject("tls").getString("sni"))
        assertEquals(pin, hy2Json.getJSONObject("tls").getString("pinSHA256"))

        // Plan preserves ephemeralAddressKey (hashed, never raw IP in toString)
        val plan = AdaptivePlan.build(
            profile = vless,
            settings = AppSettings(bypassLan = true, ipv6Enabled = true),
            auth = SocksCredentials.generate(24104),
            strategy = StrategyId.DNS_V4,
            ephemeralAddress = "1.1.1.1",
        ) { CoreValidationResult(true, "ok") } as AdaptivePlanResult.Ready
        assertEquals(EngineKind.XRAY, plan.engineKind)
        assertFalse(plan.candidateKey.toString().contains("1.1.1.1"))
    }

    @Test
    fun rejectsLiteralIpHoppingObfsXrayHy2PrivateAndMappedAddresses() {
        AdaptiveRuntimeFeatures.setAllowEndpointDnsForTest(true)
        val literalIp = parse(
            "vless://11111111-1111-1111-1111-111111111111@1.1.1.1:443?encryption=none&security=tls&sni=sni.example.com&type=tcp#ip",
        )
        assertTrue(StrategyProjector.project(literalIp, StrategyId.DNS_V4, "8.8.8.8") is ProjectionResult.Rejected)

        val hy2Hopping = parse("hy2://secret-auth@hy2.example.com:443?sni=hy2.example.com&mport=443-450#hop")
        val hy2Obfs = parse("hy2://secret-auth@hy2.example.com:443?sni=hy2.example.com&obfs=salamander&obfs-password=salapass#obfs")
        val hy2Plain = parse("hy2://secret-auth@hy2.example.com:443?sni=hy2.example.com#plain")
        assertTrue(StrategyProjector.project(hy2Hopping, StrategyId.DNS_V4, "1.1.1.1", AppSettings(hy2ViaXray = false)) is ProjectionResult.Rejected)
        assertTrue(StrategyProjector.project(hy2Obfs, StrategyId.DNS_V4, "1.1.1.1", AppSettings(hy2ViaXray = false)) is ProjectionResult.Rejected)
        assertTrue(StrategyProjector.project(hy2Plain, StrategyId.DNS_V4, "1.1.1.1", AppSettings(hy2ViaXray = true)) is ProjectionResult.Rejected)

        val vless = parse(
            "vless://11111111-1111-1111-1111-111111111111@entry.example.com:443?encryption=none&security=tls&sni=sni.example.com&type=tcp#v",
        )
        assertTrue(StrategyProjector.project(vless, StrategyId.DNS_V4, "10.0.0.1") is ProjectionResult.Rejected)
        assertTrue(StrategyProjector.project(vless, StrategyId.DNS_V4, "127.0.0.1") is ProjectionResult.Rejected)
        assertTrue(StrategyProjector.project(vless, StrategyId.DNS_V6, "::ffff:1.1.1.1") is ProjectionResult.Rejected)
        assertTrue(StrategyProjector.project(vless, StrategyId.DNS_V6, "64:ff9b::1.1.1.1") is ProjectionResult.Rejected)
        assertTrue(StrategyProjector.project(vless, StrategyId.DNS_V6, "fe80::1%wlan0") is ProjectionResult.Rejected)
    }

    @Test
    fun resolverEnforcesGlobalFilterNat64Ttl30sNetworkChangePreAdoptAndControlDomains() = runBlocking {
        AdaptiveRuntimeFeatures.setAllowEndpointDnsForTest(true)
        val policy = EndpointDnsPolicy(ipv6Enabled = true, hasExternalIpv6Route = true)
        if (!BuildConfig.DEBUG) {
            val guarded = EndpointResolver(object : EndpointDnsClient {
                override suspend fun query(domain: String, timeoutMs: Long): List<InetAddress> =
                    error("Release must not query the network for an entry hostname")
            })
            assertTrue(guarded.resolveCandidates("entry.example.com", 1L, policy).isEmpty())
            assertTrue(guarded.getCachedValid("entry.example.com", 1L).isEmpty())
        }
        var nowMs = 1_000L
        var answers: List<InetAddress> = listOf(
            InetAddress.getByName("192.168.1.1"),        // private -> skip
            InetAddress.getByName("64:ff9b::101:101"),   // DNS64 well-known prefix -> skip
            InetAddress.getByName("1.1.1.1"),            // global IPv4
            InetAddress.getByName("8.8.8.8"),            // second IPv4
            InetAddress.getByName("2606:4700:4700::1111"), // global IPv6
        )

        val resolver = EndpointResolver(
            dnsClient = object : EndpointDnsClient {
                override suspend fun query(domain: String, timeoutMs: Long): List<InetAddress> = answers
            },
            clockElapsedMs = { nowMs },
            // Exercise filtering and cache expiry on synthetic answers in both variants.
            allowEndpointDns = { true },
        )

        // Control domains must NEVER be resolved directly.
        assertTrue(
            resolver.resolveCandidates(
                "www.gstatic.com",
                1L,
                EndpointDnsPolicy(ipv6Enabled = true, hasExternalIpv6Route = true),
            ).isEmpty(),
        )
        assertTrue(
            resolver.resolveCandidates(
                "cp.cloudflare.com",
                1L,
                EndpointDnsPolicy(ipv6Enabled = true, hasExternalIpv6Route = true),
            ).isEmpty(),
        )

        // IPv6-only with indeterminate NAT64 -> empty (keep BASE)
        assertTrue(
            resolver.resolveCandidates(
                "entry.example.com",
                1L,
                EndpointDnsPolicy(
                    ipv6Enabled = true,
                    hasExternalIpv6Route = true,
                    isIpv6OnlyNetwork = true,
                    nat64State = Nat64State.UNKNOWN_OR_SYNTHESIZED,
                ),
            ).isEmpty(),
        )

        // Normal dual-stack -> picks 1 distinct global per family in Android order
        val dualPolicy = EndpointDnsPolicy(ipv6Enabled = true, hasExternalIpv6Route = true)
        val picked = resolver.resolveCandidates("entry.example.com", 1L, dualPolicy)
        assertEquals(2, picked.size)
        assertEquals(StrategyId.DNS_V4, picked[0].strategy)
        assertEquals("1.1.1.1", picked[0].address)
        assertEquals(StrategyId.DNS_V6, picked[1].strategy)
        assertEquals(InetAddress.getByName("2606:4700:4700::1111"), InetAddress.getByName(picked[1].address))

        // Pre-adopt verification succeeds within 30s while address is still in DNS
        nowMs = 31_000L // exactly 30s elapsed
        assertTrue(resolver.verifyBeforeAdopt("entry.example.com", picked[0], 1L, dualPolicy))

        // After 30s TTL -> 0 stale admissions
        nowMs = 31_001L
        assertFalse(resolver.verifyBeforeAdopt("entry.example.com", picked[0], 1L, dualPolicy))

        // Address changed between probe and start -> rejected
        nowMs = 5_000L
        answers = listOf(InetAddress.getByName("8.8.8.8"))
        assertFalse(resolver.verifyBeforeAdopt("entry.example.com", picked[0], 1L, dualPolicy))

        // Network change -> clears cache and rejects previous linkEpoch
        resolver.onNetworkChanged(2L)
        assertTrue(resolver.getCachedValid("entry.example.com", 2L).isEmpty())
        assertFalse(resolver.verifyBeforeAdopt("entry.example.com", picked[0], 2L, dualPolicy))
    }
}
