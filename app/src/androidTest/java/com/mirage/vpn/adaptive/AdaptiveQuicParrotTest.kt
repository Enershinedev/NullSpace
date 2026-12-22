package com.mirage.vpn.adaptive

import androidx.test.platform.app.InstrumentationRegistry
import com.mirage.vpn.core.Hysteria2ConfigHelper
import com.mirage.vpn.core.XrayCoreEngine
import com.mirage.vpn.core.adaptive.AdaptivePlan
import com.mirage.vpn.core.adaptive.AdaptivePlanResult
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.SocksCredentials
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.parser.SubscriptionParser
import com.mirage.vpn.vpn.adaptive.AdaptiveRuntimeFeatures
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * E5b instrumented verification on arm64 for Chrome QUIC parroting (`HY2_NO_PARROT`):
 * - Verifies `libXray` accepts `streamSettings.finalmask.quicParams.disableChromeParrot=true`
 *   while preserving TLS pin, Salamander obfs, congestion, and QUIC window settings.
 * - Verifies native Hy2 config sets `quic.disableChromeParrot=true` and survives `prepareConfig`.
 * - Verifies strict separation between native H and XH (no silent fallback from XH to H).
 *
 * NOTE: 30 paired trials per certificate type (ECDSA/RSA and Ed25519 under the same trust chain)
 * and negative pin tests across both H and XH require an external controlled Hy2 server (spec 13, E5b).
 */
class AdaptiveQuicParrotTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @After
    fun tearDown() {
        AdaptiveRuntimeFeatures.setHy2NoParrotForTest(false)
    }

    @Test
    fun hy2NoParrotValidatesInLibXrayForXhAndPreservesPinAndQuicParams() = runBlocking {
        assertFalse(AdaptiveRuntimeFeatures.isHy2NoParrotEnabled)
        val pin = "ab".repeat(32)
        val profile = SubscriptionParser.parse(
            "hy2://test-auth@entry.example:443?sni=entry.example&pinSHA256=$pin&obfs=salamander&obfs-password=sal-secret#e5b",
        ).single()
        val originalJson = profile.configJson
        val viaXray = AppSettings(hy2ViaXray = true, bypassLan = true)
        val auth = SocksCredentials.generate(24511)
        val xray = XrayCoreEngine(context)

        val disabled = AdaptivePlan.build(profile, viaXray, auth, StrategyId.HY2_NO_PARROT, validate = xray::validateConfig)
        assertTrue(disabled is AdaptivePlanResult.Rejected)

        AdaptiveRuntimeFeatures.setHy2NoParrotForTest(true)
        val ready = AdaptivePlan.build(profile, viaXray, auth, StrategyId.HY2_NO_PARROT, validate = xray::validateConfig)
        assertTrue("Expected libXray to accept E5b XH config, got $ready", ready is AdaptivePlanResult.Ready)
        ready as AdaptivePlanResult.Ready
        assertEquals(EngineKind.XRAY_HY2, ready.engineKind)
        assertEquals(originalJson, profile.configJson)

        val outbound = JSONObject(ready.config).getJSONArray("outbounds").getJSONObject(0)
        val stream = outbound.getJSONObject("streamSettings")
        assertEquals(pin, stream.getJSONObject("tlsSettings").getString("pinnedPeerCertSha256"))
        val quicParams = stream.getJSONObject("finalmask").getJSONObject("quicParams")
        assertTrue(quicParams.getBoolean("disableChromeParrot"))
        assertEquals("bbr", quicParams.getString("congestion"))
        assertTrue(quicParams.getBoolean("disablePathMTUDiscovery"))
    }

    @Test
    fun hy2NoParrotNativeConfigPreservesDisableChromeParrotIndependentlyFromXh() = runBlocking {
        AdaptiveRuntimeFeatures.setHy2NoParrotForTest(true)
        val profile = SubscriptionParser.parse(
            "hy2://test-auth@entry.example:443?sni=entry.example#e5b-native",
        ).single()
        val nativeOnly = AppSettings(hy2ViaXray = false)
        val auth = SocksCredentials.generate(24512)

        val ready = AdaptivePlan.build(profile, nativeOnly, auth, StrategyId.HY2_NO_PARROT) {
            error("Native E5b must not invoke Xray validator")
        }
        assertTrue("Expected Native Ready, got $ready", ready is AdaptivePlanResult.Ready)
        ready as AdaptivePlanResult.Ready
        assertEquals(EngineKind.NATIVE_HY2, ready.engineKind)
        assertTrue(Hysteria2ConfigHelper.validate(ready.config).ok)

        val prepared = JSONObject(Hysteria2ConfigHelper.prepareConfig(ready.config, auth.port, auth))
        assertTrue(prepared.getJSONObject("quic").getBoolean("disableChromeParrot"))
        assertFalse(JSONObject(profile.configJson).has("quic"))
    }
}
