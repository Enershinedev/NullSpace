package com.mirage.vpn.core.adaptive

import com.mirage.vpn.BuildConfig
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.SocksCredentials
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.parser.ShareLinkParsers
import com.mirage.vpn.parser.XrayConfigSanitizer
import com.mirage.vpn.vpn.adaptive.AdaptiveRuntimeFeatures
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * E7 JVM unit check: verifies `AdaptiveRuntimeFeatures.isChainLabEnabled` isolation and that
 * `XrayConfigSanitizer.sanitize` preserves `exit` (first, with `dialerProxy="entry"`) -> `entry`
 * ordering and `findPrimaryOutboundTag == "exit"`.
 */
class ChainSanitizeOrderTest {

    @After
    fun tearDown() {
        AdaptiveRuntimeFeatures.setChainLabForTest(false)
    }

    @Test
    fun chainLabFlagIsIsolatedAndSanitizerPreservesExitFirstOrdering() {
        assertFalse(AdaptiveRuntimeFeatures.isChainLabEnabled)
        AdaptiveRuntimeFeatures.setChainLabForTest(true)
        assertEquals(BuildConfig.DEBUG, AdaptiveRuntimeFeatures.isChainLabEnabled)
        assertFalse(StrategyId.CHAIN_LAB in AdaptiveRuntimeFeatures.activeExperimentalStrategies)

        val nodeA = requireNotNull(
            ShareLinkParsers.parseUri(
                "vless://11111111-1111-1111-1111-111111111111@entry-a.example.com:443" +
                    "?encryption=none&security=tls&sni=entry-a.example.com&type=tcp#a",
                0,
            ),
        )
        val nodeB = requireNotNull(
            ShareLinkParsers.parseUri(
                "vless://22222222-2222-2222-2222-222222222222@exit-b.example.com:443" +
                    "?encryption=none&security=tls&sni=exit-b.example.com&type=tcp#b",
                0,
            ),
        )
        assertEquals(setOf(StrategyId.BASE), ProfileCapabilities.inspect(nodeA, AppSettings()).allowedStrategies)

        val exitOb = JSONObject(nodeB.configJson).getJSONArray("outbounds").getJSONObject(0).apply {
            put("tag", "exit")
            getJSONObject("streamSettings").put("sockopt", JSONObject().put("dialerProxy", "entry"))
        }
        val entryOb = JSONObject(nodeA.configJson).getJSONArray("outbounds").getJSONObject(0).apply {
            put("tag", "entry")
        }
        val raw = JSONObject().put("outbounds", JSONArray().put(exitOb).put(entryOb)).toString()
        val auth = SocksCredentials.generate(14701)

        val sanitized = XrayConfigSanitizer.sanitize(
            rawXrayJson = raw,
            socksPort = auth.port,
            settings = AppSettings(bypassLan = true),
            socksAuth = auth,
            isolateControlTargets = true,
        )
        assertEquals("exit", XrayConfigSanitizer.findPrimaryOutboundTag(sanitized))
        val outbounds = JSONObject(sanitized).getJSONArray("outbounds")
        assertEquals("exit", outbounds.getJSONObject(0).getString("tag"))
        assertEquals(
            "entry",
            outbounds.getJSONObject(0).getJSONObject("streamSettings").getJSONObject("sockopt").getString("dialerProxy"),
        )
        assertEquals("entry", outbounds.getJSONObject(1).getString("tag"))
        assertFalse(outbounds.getJSONObject(1).getJSONObject("streamSettings").has("sockopt"))

        val firstRule = JSONObject(sanitized).getJSONObject("routing").getJSONArray("rules").getJSONObject(0)
        assertEquals("exit", firstRule.getString("outboundTag"))
    }
}
