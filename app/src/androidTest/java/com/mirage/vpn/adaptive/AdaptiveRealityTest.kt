package com.mirage.vpn.adaptive

import androidx.test.platform.app.InstrumentationRegistry
import com.mirage.vpn.core.XrayCoreEngine
import com.mirage.vpn.core.adaptive.ProfileCapabilities
import com.mirage.vpn.core.adaptive.TlsFragmentProjection
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.SocksCredentials
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.parser.ShareLinkParsers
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
 * E1R independent laboratory test factory for VLESS + REALITY (with and without Vision).
 *
 * NOTE: Full live 30/30 server verification and negative shortId/publicKey tests are gated
 * on E1 stand confirmation and a controlled VLESS+REALITY test server (spec 13, E1R).
 * Production ProfileCapabilities keeps REALITY restricted to BASE.
 */
class AdaptiveRealityTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @After
    fun tearDown() {
        AdaptiveRuntimeFeatures.setTlsRecordForTest(false)
    }

    /** Test-only permission factory for E1R (never enabled in production StrategyProjector). */
    private object RealityLabProjection {
        fun applyE1MaskToReality(profile: VpnProfile): VpnProfile {
            val root = JSONObject(profile.configJson)
            val outbound = root.getJSONArray("outbounds").getJSONObject(0)
            val stream = outbound.getJSONObject("streamSettings")
            require(stream.optString("network").lowercase() in setOf("", "tcp", "raw")) { "REALITY lab requires tcp/raw" }
            require(stream.optString("security").lowercase() == "reality") { "REALITY lab requires security=reality" }
            require(stream.has("realitySettings") && !stream.has("tlsSettings")) { "Must keep realitySettings only" }
            stream.put("finalmask", TlsFragmentProjection.buildTlsRecordMask())
            return profile.copy(configJson = root.toString())
        }
    }

    private fun realityProfile(withVision: Boolean): VpnProfile {
        val flowParam = if (withVision) "&flow=xtls-rprx-vision" else ""
        val uri = "vless://11111111-1111-1111-1111-111111111111@entry.example.com:443" +
            "?encryption=none&security=reality&sni=cover.example.com" +
            "&fp=chrome&pbk=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA&sid=01234567&type=tcp$flowParam#reality"
        return requireNotNull(ShareLinkParsers.parseUri(uri, 0))
    }

    @Test
    fun productionCapabilitiesKeepRealityOnBaseEvenWhenE1FlagEnabled() {
        AdaptiveRuntimeFeatures.setTlsRecordForTest(true)
        for (withVision in listOf(false, true)) {
            val profile = realityProfile(withVision)
            val inspection = ProfileCapabilities.inspect(profile, AppSettings())
            assertTrue(inspection.eligible)
            assertEquals(setOf(StrategyId.BASE), inspection.allowedStrategies)
        }
    }

    @Test
    fun labFactoryPreservesAllRealityFieldsAndValidatesBothVisionAndNoFlowSets() = runBlocking {
        val xray = XrayCoreEngine(context)
        val auth = SocksCredentials.generate(24301)

        for (withVision in listOf(false, true)) {
            val source = realityProfile(withVision)
            val projected = RealityLabProjection.applyE1MaskToReality(source)

            val root = JSONObject(projected.configJson)
            val outbound = root.getJSONArray("outbounds").getJSONObject(0)
            val user = outbound.getJSONObject("settings")
                .getJSONArray("vnext").getJSONObject(0)
                .getJSONArray("users").getJSONObject(0)
            assertEquals("11111111-1111-1111-1111-111111111111", user.getString("id"))
            assertEquals("none", user.getString("encryption"))
            assertEquals(if (withVision) "xtls-rprx-vision" else "", user.optString("flow"))

            val stream = outbound.getJSONObject("streamSettings")
            assertFalse("Must not copy REALITY settings into tlsSettings", stream.has("tlsSettings"))
            val reality = stream.getJSONObject("realitySettings")
            assertEquals("cover.example.com", reality.getString("serverName"))
            assertEquals("chrome", reality.getString("fingerprint"))
            assertEquals("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", reality.getString("publicKey"))
            assertEquals("01234567", reality.getString("shortId"))

            val sanitized = XrayConfigSanitizer.sanitize(
                rawXrayJson = projected.configJson,
                socksPort = auth.port,
                settings = AppSettings(bypassLan = true),
                socksAuth = auth,
                isolateControlTargets = true,
            )
            assertTrue(TlsFragmentProjection.verifySanitizedMaskPreserved(sanitized, StrategyId.TLS_RECORD_1))
            val validation = xray.validateConfig(sanitized)
            assertTrue(
                "libXray rejected E1R config (vision=$withVision): ${validation.message}",
                validation.ok,
            )
        }
    }
}
