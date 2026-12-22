package com.mirage.vpn.adaptive

import androidx.test.platform.app.InstrumentationRegistry
import com.mirage.vpn.core.XrayCoreEngine
import com.mirage.vpn.core.adaptive.EndpointProjection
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * E4b laboratory test for Xray built-in Happy Eyeballs (`sockopt.domainStrategy=UseIP` +
 * `happyEyeballs`). Isolated from E4 and never added to the general strategy list.
 *
 * NOTE: 30 dual-stack pairs with a broken primary address family (>=20% p95 reduction vs BASE)
 * and closed-stand non-recursive DNS verification require a controlled dual-stack stand.
 */
class AdaptiveHappyEyeballsTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @After
    fun tearDown() {
        AdaptiveRuntimeFeatures.setHappyEyeballsLabForTest(false)
        AdaptiveRuntimeFeatures.setAllowEndpointDnsForTest(false)
    }

    /** Test-only projection for E4b (spec 13, E4b). */
    private object HappyEyeballsLabProjection {
        fun buildSockopt(): JSONObject = JSONObject()
            .put("domainStrategy", "UseIP")
            .put(
                "happyEyeballs",
                JSONObject()
                    .put("prioritizeIPv6", false)
                    .put("tryDelayMs", 250)
                    .put("interleave", 1)
                    .put("maxConcurrentTry", 2),
            )

        fun applyOrNull(profile: VpnProfile): VpnProfile? {
            if (!AdaptiveRuntimeFeatures.isHappyEyeballsLabEnabled) return null
            if (!EndpointProjection.isDomainEntryHost(profile.address)) return null
            val originalRoot = runCatching { JSONObject(profile.configJson) }.getOrNull() ?: return null
            if (!TlsFragmentProjection.isRawTlsEligible(profile, originalRoot)) return null

            val stream = originalRoot.optJSONArray("outbounds")
                ?.optJSONObject(0)
                ?.optJSONObject("streamSettings")
                ?: return null
            if (stream.has("sockopt")) return null

            val updated = JSONObject(profile.configJson)
            val updatedStream = updated.getJSONArray("outbounds")
                .getJSONObject(0)
                .getJSONObject("streamSettings")
            updatedStream.put("sockopt", buildSockopt())
            return profile.copy(configJson = updated.toString())
        }
    }

    @Test
    fun happyEyeballsLabFlagIsIsolatedFromE4AndGeneralStrategies() {
        assertFalse(AdaptiveRuntimeFeatures.isHappyEyeballsLabEnabled)
        assertFalse(AdaptiveRuntimeFeatures.allowEndpointDns)

        val profile = requireNotNull(
            ShareLinkParsers.parseUri(
                "vless://11111111-1111-1111-1111-111111111111@entry.example.com:443" +
                    "?encryption=none&security=tls&sni=entry.example.com&type=tcp#e4b",
                0,
            ),
        )
        assertNull(HappyEyeballsLabProjection.applyOrNull(profile))

        AdaptiveRuntimeFeatures.setHappyEyeballsLabForTest(true)
        assertFalse("E4b must not enable E4", AdaptiveRuntimeFeatures.allowEndpointDns)
        val inspection = ProfileCapabilities.inspect(profile, AppSettings(ipv6Enabled = true))
        assertEquals(
            "E4b must not be added to general allowedStrategies",
            setOf(StrategyId.BASE),
            inspection.allowedStrategies,
        )
    }

    @Test
    fun happyEyeballsConfigPreservesSockoptAfterSanitizeAndValidatesWithLibXray() = runBlocking {
        AdaptiveRuntimeFeatures.setHappyEyeballsLabForTest(true)
        val xray = XrayCoreEngine(context)
        val auth = SocksCredentials.generate(24206)

        val profile = requireNotNull(
            ShareLinkParsers.parseUri(
                "vless://11111111-1111-1111-1111-111111111111@entry.example.com:443" +
                    "?encryption=none&security=tls&sni=entry.example.com&type=tcp#e4b",
                0,
            ),
        )
        val projected = HappyEyeballsLabProjection.applyOrNull(profile)
        assertNotNull("Expected E4b lab projection to accept domain RAW TLS", projected)

        val sanitized = XrayConfigSanitizer.sanitize(
            rawXrayJson = projected!!.configJson,
            socksPort = auth.port,
            settings = AppSettings(bypassLan = true, ipv6Enabled = true),
            socksAuth = auth,
            isolateControlTargets = true,
        )
        val actualSockopt = JSONObject(sanitized)
            .getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("streamSettings")
            .getJSONObject("sockopt")
        assertTrue(ProfileCapabilities.jsonStructurallyEquals(HappyEyeballsLabProjection.buildSockopt(), actualSockopt))

        val validation = xray.validateConfig(sanitized)
        assertTrue("libXray rejected E4b Happy Eyeballs config: ${validation.message}", validation.ok)

        // Reject literal IP and existing sockopt.
        val literalIp = requireNotNull(
            ShareLinkParsers.parseUri(
                "vless://11111111-1111-1111-1111-111111111111@1.1.1.1:443" +
                    "?encryption=none&security=tls&sni=entry.example.com&type=tcp#ip",
                0,
            ),
        )
        assertNull(HappyEyeballsLabProjection.applyOrNull(literalIp))
        assertNull("Must reject profile that already has sockopt", HappyEyeballsLabProjection.applyOrNull(projected))
    }
}
