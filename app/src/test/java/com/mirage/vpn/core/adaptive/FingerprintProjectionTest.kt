package com.mirage.vpn.core.adaptive

import com.mirage.vpn.BuildConfig
import com.mirage.vpn.core.CoreValidationResult
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.SocksCredentials
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.parser.ShareLinkParsers
import com.mirage.vpn.vpn.adaptive.AdaptiveRuntimeFeatures
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FingerprintProjectionTest {

    @After
    fun tearDown() {
        AdaptiveRuntimeFeatures.setTlsFpFirefoxForTest(false)
    }

    private fun parse(uri: String) =
        requireNotNull(ShareLinkParsers.parseUri(uri, 0)) { "Failed to parse URI: $uri" }

    @Test
    fun firefoxFlagIsOffByDefaultAndRejectsProjection() {
        assertFalse(AdaptiveRuntimeFeatures.isTlsFpFirefoxEnabled)
        val profile = parse(
            "vless://11111111-1111-1111-1111-111111111111@entry.example.com:443?encryption=none&security=tls&sni=entry.example.com&type=tcp#e3",
        )
        assertTrue(StrategyProjector.project(profile, StrategyId.TLS_FP_FIREFOX) is ProjectionResult.Rejected)
    }

    @Test
    fun appliesFirefoxOnlyWhenSourceFingerprintIsAbsent() = runBlocking {
        AdaptiveRuntimeFeatures.setTlsFpFirefoxForTest(true)
        val pin = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val eligible = parse(
            "vless://11111111-1111-1111-1111-111111111111@entry.example.com:443" +
                "?encryption=none&security=tls&sni=sni.example.com&pcs=$pin&type=tcp#nofp",
        )
        val before = eligible.configJson
        val inspection = ProfileCapabilities.inspect(eligible, AppSettings())
        if (!BuildConfig.DEBUG) {
            assertEquals(setOf(StrategyId.BASE), inspection.allowedStrategies)
            assertTrue(StrategyProjector.project(eligible, StrategyId.TLS_FP_FIREFOX) is ProjectionResult.Rejected)
            assertEquals(before, eligible.configJson)
            return@runBlocking
        }
        assertTrue(StrategyId.TLS_FP_FIREFOX in inspection.allowedStrategies)

        val accepted = StrategyProjector.project(eligible, StrategyId.TLS_FP_FIREFOX) as ProjectionResult.Accepted
        assertEquals(before, eligible.configJson)
        val tls = JSONObject(accepted.profile.configJson)
            .getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("streamSettings")
            .getJSONObject("tlsSettings")
        assertEquals("firefox", tls.getString("fingerprint"))
        assertEquals("sni.example.com", tls.getString("serverName"))
        assertEquals(pin, tls.getString("pinnedPeerCertSha256"))

        val plan = AdaptivePlan.build(
            profile = eligible,
            settings = AppSettings(bypassLan = true),
            auth = SocksCredentials.generate(24103),
            strategy = StrategyId.TLS_FP_FIREFOX,
            isolateControlTargets = true,
        ) { CoreValidationResult(true, "ok") } as AdaptivePlanResult.Ready
        assertEquals(EngineKind.XRAY, plan.engineKind)
        assertEquals(StrategyId.TLS_FP_FIREFOX, plan.candidateKey.strategyId)
        val sanitizedFp = JSONObject(plan.config)
            .getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("streamSettings")
            .getJSONObject("tlsSettings")
            .getString("fingerprint")
        assertEquals("firefox", sanitizedFp)
    }

    @Test
    fun rejectsExplicitFingerprintFromMitmAlpnFlowAndReality() {
        AdaptiveRuntimeFeatures.setTlsFpFirefoxForTest(true)
        val withFp = parse(
            "vless://11111111-1111-1111-1111-111111111111@entry.example.com:443?encryption=none&security=tls&sni=entry.example.com&fp=chrome&type=tcp#fp",
        )
        val withAlpn = parse(
            "vless://11111111-1111-1111-1111-111111111111@entry.example.com:443?encryption=none&security=tls&sni=entry.example.com&alpn=h2&type=tcp#alpn",
        )
        val reality = parse(
            "vless://11111111-1111-1111-1111-111111111111@entry.example.com:443?encryption=none&security=reality&sni=entry.example.com&pbk=pubk&sid=1234&type=tcp#r",
        )

        for (p in listOf(withFp, withAlpn, reality)) {
            assertFalse(StrategyId.TLS_FP_FIREFOX in ProfileCapabilities.inspect(p, AppSettings()).allowedStrategies)
            assertTrue(StrategyProjector.project(p, StrategyId.TLS_FP_FIREFOX) is ProjectionResult.Rejected)
        }

        // Synthetic fromMitm rejection
        val base = parse(
            "vless://11111111-1111-1111-1111-111111111111@entry.example.com:443?encryption=none&security=tls&sni=entry.example.com&type=tcp#m",
        )
        val withMitm = JSONObject(base.configJson).apply {
            getJSONArray("outbounds").getJSONObject(0)
                .getJSONObject("streamSettings")
                .getJSONObject("tlsSettings")
                .put("fromMitm", "mitm")
        }
        val mitmProfile = base.copy(configJson = withMitm.toString())
        assertTrue(StrategyProjector.project(mitmProfile, StrategyId.TLS_FP_FIREFOX) is ProjectionResult.Rejected)
    }
}
