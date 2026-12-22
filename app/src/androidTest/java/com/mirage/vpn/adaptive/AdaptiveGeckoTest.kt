package com.mirage.vpn.adaptive

import androidx.test.platform.app.InstrumentationRegistry
import com.mirage.vpn.core.Hysteria2XrayConverter
import com.mirage.vpn.core.XrayCoreEngine
import com.mirage.vpn.core.adaptive.AdaptivePlan
import com.mirage.vpn.core.adaptive.AdaptivePlanResult
import com.mirage.vpn.core.adaptive.ProfileCapabilities
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.SocksCredentials
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.parser.SubscriptionParser
import com.mirage.vpn.parser.XrayConfigSanitizer
import com.mirage.vpn.vpn.adaptive.AdaptiveRuntimeFeatures
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * E5 instrumented verification on arm64 libXray:
 * - GECKO_XRAY is gated behind an isolated DEBUG flag and produces `salamander` + `packetSize="512-1200"`.
 * - libXray accepts the generated XH Gecko config and rejects malformed packetSize.
 * - Source native Hy2 JSON is never mutated; hy2ViaXray=false and ineligible profiles stay native/rejected.
 *
 * NOTE: Live wire-level comparison against a reference Hysteria 2 app/v2.14.1 Gecko server
 * (30/30 clean, 0/10 wrong password, TCP+UDP, 1% packet loss, 1280/1350 MTU, memory/p95 <= +15% vs H)
 * requires an external controlled Gecko server and network emulator (spec 13, E5).
 */
class AdaptiveGeckoTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @After
    fun tearDown() {
        AdaptiveRuntimeFeatures.setGeckoXrayForTest(false)
    }

    @Test
    fun geckoXrayFlagIsOffByDefaultAndValidatesWithLibXrayWhenEnabled() = runBlocking {
        assertFalse(AdaptiveRuntimeFeatures.isGeckoXrayEnabled)

        val gecko = SubscriptionParser.parse(
            "hy2://test-auth@entry.example:443?sni=entry.example&obfs=gecko&obfs-password=gecko-secret#e5",
        ).single()
        val originalJson = gecko.configJson
        val viaXray = AppSettings(hy2ViaXray = true, bypassLan = true)
        val auth = SocksCredentials.generate(24501)
        val xray = XrayCoreEngine(context)

        val disabled = AdaptivePlan.build(
            profile = gecko,
            settings = viaXray,
            auth = auth,
            strategy = StrategyId.GECKO_XRAY,
            validate = xray::validateConfig,
        )
        assertTrue("GECKO_XRAY must be rejected when DEBUG flag is off", disabled is AdaptivePlanResult.Rejected)

        AdaptiveRuntimeFeatures.setGeckoXrayForTest(true)
        val ready = AdaptivePlan.build(
            profile = gecko,
            settings = viaXray,
            auth = auth,
            strategy = StrategyId.GECKO_XRAY,
            validate = xray::validateConfig,
        )
        assertTrue("Expected libXray to accept E5 XH Gecko config, got $ready", ready is AdaptivePlanResult.Ready)
        ready as AdaptivePlanResult.Ready
        assertEquals(EngineKind.XRAY_HY2, ready.engineKind)
        assertEquals(originalJson, gecko.configJson)

        val root = JSONObject(ready.config)
        val outbound = root.getJSONArray("outbounds").getJSONObject(0)
        val finalmask = outbound.getJSONObject("streamSettings").getJSONObject("finalmask")
        val udpMask = finalmask.getJSONArray("udp").getJSONObject(0)
        assertEquals("salamander", udpMask.getString("type"))
        assertEquals("gecko-secret", udpMask.getJSONObject("settings").getString("password"))
        assertEquals(Hysteria2XrayConverter.GECKO_DEFAULT_PACKET_SIZE, udpMask.getJSONObject("settings").getString("packetSize"))
        assertTrue(finalmask.getJSONObject("quicParams").getBoolean("disablePathMTUDiscovery"))

        // Mutating packetSize to invalid range must be rejected by libXray.
        val badRoot = JSONObject(ready.config)
        badRoot.getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("streamSettings").getJSONObject("finalmask")
            .getJSONArray("udp").getJSONObject(0)
            .getJSONObject("settings").put("packetSize", "invalid-size")
        val badRes = xray.validateConfig(badRoot.toString())
        assertFalse("libXray must reject invalid Gecko packetSize", badRes.ok)
    }

    @Test
    fun geckoXrayRejectsIneligibleProfilesAndPreservesSalamanderWithoutPacketSize() = runBlocking {
        AdaptiveRuntimeFeatures.setGeckoXrayForTest(true)
        val viaXray = AppSettings(hy2ViaXray = true, bypassLan = true)
        val nativeOnly = AppSettings(hy2ViaXray = false)
        val auth = SocksCredentials.generate(24502)
        val xray = XrayCoreEngine(context)

        val hoppingGecko = SubscriptionParser.parse(
            "hy2://test-auth@entry.example:443?sni=entry.example&mport=8443&obfs=gecko&obfs-password=gecko-secret#hop",
        ).single()
        assertEquals(setOf(StrategyId.BASE), ProfileCapabilities.inspect(hoppingGecko, viaXray).allowedStrategies)

        val pin = "ab".repeat(32)
        val pinnedGecko = SubscriptionParser.parse(
            "hy2://test-auth@entry.example:443?sni=entry.example&pinSHA256=$pin&obfs=gecko&obfs-password=gecko-secret#pin",
        ).single()
        assertEquals(setOf(StrategyId.BASE), ProfileCapabilities.inspect(pinnedGecko, viaXray).allowedStrategies)

        val gecko = SubscriptionParser.parse(
            "hy2://test-auth@entry.example:443?sni=entry.example&obfs=gecko&obfs-password=gecko-secret#native",
        ).single()
        assertEquals(setOf(StrategyId.BASE), ProfileCapabilities.inspect(gecko, nativeOnly).allowedStrategies)

        // Regular Salamander stays without packetSize and validates in libXray.
        val salamander = SubscriptionParser.parse(
            "hy2://test-auth@entry.example:443?sni=entry.example&obfs=salamander&obfs-password=sal-secret#sal",
        ).single()
        val salXray = Hysteria2XrayConverter.toXrayOutboundConfig(salamander.configJson, allowGecko = true).getOrThrow()
        val salSanitized = XrayConfigSanitizer.sanitize(salXray, auth.port, viaXray, auth, isolateControlTargets = true)
        val salValidation = xray.validateConfig(salSanitized)
        assertTrue("Regular Salamander must validate: ${salValidation.message}", salValidation.ok)
        val salMask = JSONObject(salSanitized).getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("streamSettings").getJSONObject("finalmask").getJSONArray("udp").getJSONObject(0)
        assertFalse(salMask.getJSONObject("settings").has("packetSize"))
    }
}
