package com.mirage.vpn.adaptive

import androidx.test.platform.app.InstrumentationRegistry
import com.mirage.vpn.core.XrayCoreEngine
import com.mirage.vpn.core.adaptive.AdaptivePlan
import com.mirage.vpn.core.adaptive.AdaptivePlanResult
import com.mirage.vpn.core.adaptive.EndpointProjection
import com.mirage.vpn.core.adaptive.ProjectionResult
import com.mirage.vpn.core.stopChecked
import com.mirage.vpn.core.withSocksPort
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.SocksCredentials
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.parser.ShareLinkParsers
import com.mirage.vpn.parser.XrayConfigSanitizer
import com.mirage.vpn.vpn.adaptive.AdaptiveRuntimeFeatures
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * E4 instrumented verification on arm64:
 * Validates DNS_V4 / DNS_V6 projections with packaged libXray and verifies 30/30 TLS handshakes
 * when dialing a resolved IP while preserving explicit SNI and certificate pin.
 */
class AdaptiveAddressTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @After
    fun tearDown() {
        AdaptiveRuntimeFeatures.setAllowEndpointDnsForTest(false)
    }

    @Test
    fun adaptivePlanDnsV4AndDnsV6ValidateWithPackagedLibXray() = runBlocking {
        AdaptiveRuntimeFeatures.setAllowEndpointDnsForTest(true)
        val xray = XrayCoreEngine(context)
        val profile = requireNotNull(
            ShareLinkParsers.parseUri(
                "vless://11111111-1111-1111-1111-111111111111@entry.example.com:443" +
                    "?encryption=none&security=tls&sni=entry.example.com&type=tcp#e4",
                0,
            ),
        )

        val v4Plan = AdaptivePlan.build(
            profile = profile,
            settings = AppSettings(bypassLan = true, ipv6Enabled = true),
            auth = SocksCredentials.generate(24204),
            strategy = StrategyId.DNS_V4,
            isolateControlTargets = true,
            ephemeralAddress = "1.1.1.1",
            validate = { xray.validateConfig(it) },
        )
        assertTrue("Expected Ready plan for DNS_V4, got: $v4Plan", v4Plan is AdaptivePlanResult.Ready)

        val v6Plan = AdaptivePlan.build(
            profile = profile,
            settings = AppSettings(bypassLan = true, ipv6Enabled = true),
            auth = SocksCredentials.generate(24205),
            strategy = StrategyId.DNS_V6,
            isolateControlTargets = true,
            ephemeralAddress = "2606:4700:4700::1111",
            validate = { xray.validateConfig(it) },
        )
        assertTrue("Expected Ready plan for DNS_V6, got: $v6Plan", v6Plan is AdaptivePlanResult.Ready)
    }

    @Test
    fun projectedIpAddressPreservesSniAndPinOn30Of30Handshakes() = runBlocking {
        AdaptiveRuntimeFeatures.setAllowEndpointDnsForTest(true)
        val xray = XrayCoreEngine(context)
        val trials = 30

        LocalTlsStand().use { stand ->
            // Domain profile whose hostname is replaced by resolved IP (loopback permitted only via test hook).
            val domainUri = "vless://11111111-1111-1111-1111-111111111111@unreachable.example:${stand.port}" +
                "?encryption=none&security=tls&sni=${LocalTlsStand.STAND_SNI}&pcs=${stand.certPinSha256}&type=tcp#e4stand"
            val profile = requireNotNull(ShareLinkParsers.parseUri(domainUri, 0))
            val projected = EndpointProjection.applyEphemeralAddress(
                profile = profile,
                strategy = StrategyId.DNS_V4,
                ephemeralAddress = stand.host,
                allowLoopbackForTest = true,
            ) as ProjectionResult.Accepted

            assertEquals("unreachable.example", projected.profile.address)

            withSocksPort(rollback = { xray.stopChecked() }) { auth ->
                val sanitized = XrayConfigSanitizer.sanitize(
                    rawXrayJson = projected.profile.configJson,
                    socksPort = auth.port,
                    settings = AppSettings(bypassLan = false),
                    socksAuth = auth,
                    isolateControlTargets = false,
                )
                try {
                    xray.start(sanitized, auth.port).getOrThrow()
                    repeat(trials) {
                        val before = stand.captures.size
                        runCatching { LocalTlsStand.triggerSocksConnect(auth) }
                        val deadline = System.currentTimeMillis() + 3000L
                        while (stand.captures.size <= before && System.currentTimeMillis() < deadline) {
                            delay(20)
                        }
                    }
                } finally {
                    xray.stopChecked()
                }
            }

            assertEquals(trials, stand.captures.size)
            assertEquals(
                "E4 projected IP must preserve SNI and pin on 30/30 handshakes",
                trials,
                stand.captures.count { it.tlsHandshakeSucceeded && it.clientSentPostHandshakeBytes },
            )
        }
    }
}
