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

class TlsFragmentProjectionTest {

    @After
    fun tearDown() {
        AdaptiveRuntimeFeatures.setTlsRecordForTest(false)
        AdaptiveRuntimeFeatures.setTcpWriteForTest(false)
    }

    private fun parse(uri: String) =
        requireNotNull(ShareLinkParsers.parseUri(uri, 0)) { "Failed to parse URI: $uri" }

    @Test
    fun tlsRecordFlagIsOffByDefaultAndRejectsProjection() {
        assertFalse(AdaptiveRuntimeFeatures.isTlsRecordEnabled)
        val profile = parse(
            "vless://11111111-1111-1111-1111-111111111111@entry.example.com:443?encryption=none&security=tls&sni=entry.example.com&type=tcp#raw",
        )
        val inspection = ProfileCapabilities.inspect(profile, AppSettings())
        assertTrue(inspection.eligible)
        assertEquals(setOf(StrategyId.BASE), inspection.allowedStrategies)
        assertTrue(StrategyProjector.project(profile, StrategyId.TLS_RECORD_1) is ProjectionResult.Rejected)
    }

    @Test
    fun rawTlsVlessVmessTrojanAreEligibleAndPreserveAllOriginalFields() {
        AdaptiveRuntimeFeatures.setTlsRecordForTest(true)
        val pin = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val vless = parse(
            "vless://11111111-1111-1111-1111-111111111111@entry.example.com:443" +
                "?encryption=none&security=tls&sni=sni.example.com&type=tcp&pcs=$pin&vcn=verify.example.com#vless",
        )
        val trojan = parse(
            "trojan://secret-pass@entry.example.com:443?security=tls&sni=sni.example.com&type=tcp#trojan",
        )

        for (profile in listOf(vless, trojan)) {
            val beforeJson = profile.configJson
            val inspection = ProfileCapabilities.inspect(profile, AppSettings())
            assertTrue(inspection.eligible)
            if (!BuildConfig.DEBUG) {
                assertEquals(setOf(StrategyId.BASE), inspection.allowedStrategies)
                assertTrue(StrategyProjector.project(profile, StrategyId.TLS_RECORD_1) is ProjectionResult.Rejected)
                assertEquals(beforeJson, profile.configJson)
                continue
            }
            assertTrue(StrategyId.TLS_RECORD_1 in inspection.allowedStrategies)

            val accepted = StrategyProjector.project(profile, StrategyId.TLS_RECORD_1) as ProjectionResult.Accepted
            assertEquals(StrategyId.TLS_RECORD_1, accepted.strategyId)
            assertEquals(beforeJson, profile.configJson) // original immutable

            val projectedRoot = JSONObject(accepted.profile.configJson)
            val stream = projectedRoot.getJSONArray("outbounds").getJSONObject(0).getJSONObject("streamSettings")
            val mask = stream.getJSONObject("finalmask")
            val tcpEntry = mask.getJSONArray("tcp").getJSONObject(0)
            assertEquals("fragment", tcpEntry.getString("type"))
            val settings = tcpEntry.getJSONObject("settings")
            assertEquals("tlshello", settings.getString("packets"))
            assertEquals(128, settings.getInt("length"))
            assertEquals(0, settings.getInt("delay"))
            assertEquals(3, settings.getInt("maxSplit"))

            val tls = stream.getJSONObject("tlsSettings")
            assertEquals("sni.example.com", tls.getString("serverName"))
            if (profile == vless) {
                assertEquals(pin, tls.getString("pinnedPeerCertSha256"))
                assertEquals("verify.example.com", tls.getString("verifyPeerCertByName"))
            }
        }
    }

    @Test
    fun ineligibleProfilesAreRejectedForTlsRecord() {
        AdaptiveRuntimeFeatures.setTlsRecordForTest(true)
        val cases = listOf(
            // REALITY
            parse("vless://11111111-1111-1111-1111-111111111111@entry.example.com:443?encryption=none&security=reality&sni=example.org&pbk=pubk&sid=1234&type=tcp#r"),
            // WS
            parse("vless://11111111-1111-1111-1111-111111111111@entry.example.com:443?encryption=none&security=tls&sni=entry.example.com&type=ws&path=/ws#ws"),
            // gRPC
            parse("vless://11111111-1111-1111-1111-111111111111@entry.example.com:443?encryption=none&security=tls&sni=entry.example.com&type=grpc&serviceName=svc#grpc"),
            // Missing explicit SNI
            parse("vless://11111111-1111-1111-1111-111111111111@entry.example.com:443?encryption=none&security=tls&type=tcp#nosni"),
            // Flow present
            parse("vless://11111111-1111-1111-1111-111111111111@entry.example.com:443?encryption=none&security=tls&sni=entry.example.com&type=tcp&flow=xtls-rprx-vision#flow"),
            // Special ALPN present
            parse("vless://11111111-1111-1111-1111-111111111111@entry.example.com:443?encryption=none&security=tls&sni=entry.example.com&type=tcp&alpn=h2,http/1.1#alpn"),
            // HTTP header present
            parse("vless://11111111-1111-1111-1111-111111111111@entry.example.com:443?encryption=none&security=tls&sni=entry.example.com&type=tcp&headerType=http&host=cdn.example.com#hdr"),
            // Hy2
            parse("hy2://secret-auth@hy2.example.com:443?sni=hy2.example.com#hy2"),
            // Shadowsocks
            parse("ss://YWVzLTI1Ni1nY206cGFzc3dvcmQ=@ss.example.com:8388#ss"),
        )

        for (profile in cases) {
            val inspection = ProfileCapabilities.inspect(profile, AppSettings())
            assertFalse("Unexpectedly allowed TLS_RECORD_1 for ${profile.name}", StrategyId.TLS_RECORD_1 in inspection.allowedStrategies)
            assertTrue("Expected rejection for ${profile.name}", StrategyProjector.project(profile, StrategyId.TLS_RECORD_1) is ProjectionResult.Rejected)
        }
    }

    @Test
    fun adaptivePlanPreservesTlsRecordFinalMaskAfterSanitize() = runBlocking {
        AdaptiveRuntimeFeatures.setTlsRecordForTest(true)
        val profile = parse(
            "vless://11111111-1111-1111-1111-111111111111@entry.example.com:443?encryption=none&security=tls&sni=entry.example.com&type=tcp#raw",
        )
        val result = AdaptivePlan.build(
            profile = profile,
            settings = AppSettings(bypassLan = true),
            auth = SocksCredentials.generate(24101),
            strategy = StrategyId.TLS_RECORD_1,
            isolateControlTargets = true,
        ) {
            check(BuildConfig.DEBUG) { "Disabled projection reached core validation" }
            CoreValidationResult(true, "ok")
        }
        if (!BuildConfig.DEBUG) {
            assertEquals(AdaptivePlanResult.Rejected("strategy_disallowed:TLS_RECORD_1"), result)
            return@runBlocking
        }
        val plan = result as AdaptivePlanResult.Ready

        assertEquals(EngineKind.XRAY, plan.engineKind)
        assertEquals(StrategyId.TLS_RECORD_1, plan.candidateKey.strategyId)
        assertTrue(TlsFragmentProjection.verifySanitizedMaskPreserved(plan.config, StrategyId.TLS_RECORD_1))
    }

    @Test
    fun tcpWriteFlagIsIsolatedAppliesExactJsonAndRejectsDoublePatching() = runBlocking {
        assertFalse(AdaptiveRuntimeFeatures.isTcpWriteEnabled)
        val profile = parse(
            "trojan://secret-pass@entry.example.com:443?security=tls&sni=entry.example.com&type=tcp#e2",
        )
        assertTrue(StrategyProjector.project(profile, StrategyId.TCP_WRITE_1) is ProjectionResult.Rejected)

        AdaptiveRuntimeFeatures.setTcpWriteForTest(true)
        assertFalse("Enabling E2 must not enable E1", AdaptiveRuntimeFeatures.isTlsRecordEnabled)
        val inspection = ProfileCapabilities.inspect(profile, AppSettings())
        if (!BuildConfig.DEBUG) {
            assertEquals(setOf(StrategyId.BASE), inspection.allowedStrategies)
            assertTrue(StrategyProjector.project(profile, StrategyId.TCP_WRITE_1) is ProjectionResult.Rejected)
            return@runBlocking
        }
        assertEquals(setOf(StrategyId.BASE, StrategyId.TCP_WRITE_1), inspection.allowedStrategies)

        val accepted = StrategyProjector.project(profile, StrategyId.TCP_WRITE_1) as ProjectionResult.Accepted
        val tcpMask = JSONObject(accepted.profile.configJson)
            .getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("streamSettings")
            .getJSONObject("finalmask")
            .getJSONArray("tcp").getJSONObject(0)
        assertEquals("fragment", tcpMask.getString("type"))
        val settings = tcpMask.getJSONObject("settings")
        assertEquals("1-1", settings.getString("packets"))
        assertEquals(128, settings.getInt("length"))
        assertEquals(2, settings.getInt("delay"))
        assertEquals(2, settings.getInt("maxSplit"))

        // Patching over an already patched profile must be rejected (no stacking).
        AdaptiveRuntimeFeatures.setTlsRecordForTest(true)
        assertTrue(StrategyProjector.project(accepted.profile, StrategyId.TLS_RECORD_1) is ProjectionResult.Rejected)

        val plan = AdaptivePlan.build(
            profile = profile,
            settings = AppSettings(bypassLan = true),
            auth = SocksCredentials.generate(24102),
            strategy = StrategyId.TCP_WRITE_1,
            isolateControlTargets = true,
        ) { CoreValidationResult(true, "ok") } as AdaptivePlanResult.Ready
        assertEquals(StrategyId.TCP_WRITE_1, plan.candidateKey.strategyId)
        assertTrue(TlsFragmentProjection.verifySanitizedMaskPreserved(plan.config, StrategyId.TCP_WRITE_1))
    }
}
