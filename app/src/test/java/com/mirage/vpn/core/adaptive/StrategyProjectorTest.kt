package com.mirage.vpn.core.adaptive

import com.mirage.vpn.core.CoreValidationResult
import com.mirage.vpn.data.AdaptiveFeatures
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.OuterTransport
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.SocksCredentials
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.parser.ShareLinkParsers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class StrategyProjectorTest {

    private fun parse(uri: String): VpnProfile =
        requireNotNull(ShareLinkParsers.parseUri(uri, 0)) { "Failed to parse URI: $uri" }

    @Test
    fun adaptiveFeatureFlagIsDisabledByDefaultAndOnlyBaseProjectionIsAllowed() {
        assertEquals(com.mirage.vpn.BuildConfig.DEBUG, AdaptiveFeatures.enabled)
        assertFalse(com.mirage.vpn.data.AppSettings().adaptiveRecovery)

        val profile = parse(
            "vless://11111111-1111-1111-1111-111111111111@entry.example.com:443?security=tls&sni=entry.example.com&type=tcp#p",
        )
        val accepted = StrategyProjector.project(profile, StrategyId.BASE) as ProjectionResult.Accepted
        assertSame(profile, accepted.profile)
        assertEquals(StrategyId.BASE, accepted.strategyId)

        for (strategy in StrategyId.entries.filter { it != StrategyId.BASE }) {
            assertTrue(StrategyProjector.project(profile, strategy) is ProjectionResult.Rejected)
        }
        assertTrue(StrategyProjector.project(profile, StrategyId.BASE, ephemeralAddress = "1.1.1.1") is ProjectionResult.Rejected)
    }

    @Test
    fun n04_legacyAdaptiveExperimentsFlagRejectedOnBothProjectionAndPlanBoundaries() = runBlocking {
        val vless = parse(
            "vless://11111111-1111-1111-1111-111111111111@entry.example.com:443?security=tls&sni=entry.example.com&fp=chrome&type=tcp#p",
        )
        val hy2 = parse("hy2://secret-auth@hy2.example.com:443?sni=hy2.example.com")
        val legacySettings = AppSettings(
            adaptiveRecovery = true,
            adaptiveExperiments = true,
            hy2ViaXray = true,
            ipv6Enabled = true,
        )
        val auth = SocksCredentials.generate(23459)

        // BASE passes through both projection and AdaptivePlan.build.
        assertTrue(StrategyProjector.project(vless, StrategyId.BASE, settings = legacySettings) is ProjectionResult.Accepted)
        assertTrue(
            AdaptivePlan.build(vless, legacySettings, auth, strategy = StrategyId.BASE) {
                CoreValidationResult(true, "ok")
            } is AdaptivePlanResult.Ready,
        )

        // All E1-E7 strategies are rejected on both boundaries even with legacy adaptiveExperiments=true.
        for (strategy in StrategyId.entries.filter { it != StrategyId.BASE }) {
            val target = if (strategy == StrategyId.GECKO_XRAY || strategy == StrategyId.HY2_NO_PARROT) hy2 else vless
            val projDefault = StrategyProjector.project(target, strategy)
            val projLegacy = StrategyProjector.project(target, strategy, settings = legacySettings)
            assertTrue("Default projection must reject $strategy", projDefault is ProjectionResult.Rejected)
            assertTrue("Legacy settings projection must reject $strategy", projLegacy is ProjectionResult.Rejected)

            val plan = AdaptivePlan.build(target, legacySettings, auth, strategy = strategy) {
                error("Rejected strategy $strategy must not invoke Xray validation")
            }
            assertTrue("AdaptivePlan must reject $strategy", plan is AdaptivePlanResult.Rejected)
        }
    }

    @Test
    fun adaptivePlanIsolatesControlTargetsBeforeLanDirectRuleAndProtectsSecrets() = runBlocking {
        val profile = parse(
            "vless://secret-uuid-9999@entry.example.com:443" +
                "?encryption=none&security=reality&sni=example.org&pbk=pubk&sid=1234&type=tcp#vr",
        )
        val settings = AppSettings(bypassLan = true, ipv6Enabled = false, hy2ViaXray = true)
        val auth = SocksCredentials.generate(23456)

        val result = AdaptivePlan.build(
            profile = profile,
            settings = settings,
            auth = auth,
            strategy = StrategyId.BASE,
            isolateControlTargets = true,
        ) { CoreValidationResult(true, "ok") } as AdaptivePlanResult.Ready

        assertEquals(EngineKind.XRAY, result.engineKind)
        assertEquals(OuterTransport.TCP, result.outerTransport)
        assertEquals("proxy", result.primaryOutboundTag)
        assertFalse(result.candidateKey.toString().contains("secret-uuid-9999"))
        assertFalse(result.candidateKey.toString().contains("entry.example.com"))

        val rules = JSONObject(result.config).getJSONObject("routing").getJSONArray("rules")
        val controlRule = rules.getJSONObject(0)
        assertEquals("field", controlRule.getString("type"))
        assertEquals("tcp", controlRule.getString("network"))
        assertEquals("443", controlRule.getString("port"))
        assertEquals("proxy", controlRule.getString("outboundTag"))
        assertEquals("socks-in", controlRule.getJSONArray("inboundTag").getString(0))
        val domains = controlRule.getJSONArray("domain")
        assertEquals(2, domains.length())
        assertEquals("full:www.gstatic.com", domains.getString(0))
        assertEquals("full:cp.cloudflare.com", domains.getString(1))

        val dnsRule = rules.getJSONObject(1)
        assertEquals("dns-out", dnsRule.getString("outboundTag"))
        assertEquals(53, dnsRule.getInt("port"))

        val directRule = rules.getJSONObject(rules.length() - 1)
        assertEquals("direct", directRule.getString("outboundTag"))
    }

    @Test
    fun adaptivePlanHandlesHy2GeckoAndXrayFallbackToNative() = runBlocking {
        val settings = AppSettings(hy2ViaXray = true)
        val auth = SocksCredentials.generate(23457)

        val gecko = parse("hy2://secret-auth@hy2.example.com:443?sni=hy2.example.com&obfs=gecko&obfs-password=geckopass")
        val geckoPlan = AdaptivePlan.build(gecko, settings, auth) { error("gecko must not invoke xray") } as AdaptivePlanResult.Ready
        assertEquals(EngineKind.NATIVE_HY2, geckoPlan.engineKind)
        assertEquals(EngineKind.NATIVE_HY2, geckoPlan.candidateKey.engineKind)
        assertEquals(OuterTransport.QUIC_UDP, geckoPlan.outerTransport)

        val salamander = parse("hy2://secret-auth@hy2.example.com:443?sni=hy2.example.com&obfs=salamander&obfs-password=salapass")
        val fallbackPlan = AdaptivePlan.build(salamander, settings, auth) {
            CoreValidationResult(false, "unsupported")
        } as AdaptivePlanResult.Ready
        assertEquals(EngineKind.NATIVE_HY2, fallbackPlan.engineKind)
        assertEquals(EngineKind.NATIVE_HY2, fallbackPlan.candidateKey.engineKind)
        assertEquals("unsupported", fallbackPlan.fallbackReason)
    }

    @Test
    fun adaptivePlanRejectsXrayJsonWithoutAffectingManualProfile() = runBlocking {
        val raw = VpnProfile(
            id = "raw",
            name = "Manual JSON",
            protocol = ProfileProtocol.XRAY_JSON,
            address = "json.example.com",
            port = 443,
            rawUri = "",
            configJson = """{"outbounds":[{"protocol":"vless","settings":{}}]}""",
        )
        val res = AdaptivePlan.build(raw, AppSettings(), SocksCredentials.generate(23458)) {
            error("must reject before validation")
        }
        assertTrue(res is AdaptivePlanResult.Rejected)
        assertEquals("xray_json_disallowed", (res as AdaptivePlanResult.Rejected).reason)
    }
}
