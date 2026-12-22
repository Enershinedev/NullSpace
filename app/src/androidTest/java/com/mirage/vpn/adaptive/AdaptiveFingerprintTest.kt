package com.mirage.vpn.adaptive

import androidx.test.platform.app.InstrumentationRegistry
import com.mirage.vpn.core.XrayCoreEngine
import com.mirage.vpn.core.adaptive.AdaptivePlan
import com.mirage.vpn.core.adaptive.AdaptivePlanResult
import com.mirage.vpn.core.adaptive.ProjectionResult
import com.mirage.vpn.core.adaptive.StrategyProjector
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * E3 instrumented verification on arm64:
 * Compares BASE (default Chrome uTLS) vs TLS_FP_FIREFOX across 30/30 handshakes on LocalTlsStand,
 * and verifies 0/10 false successes on invalid certificate pin for both variants.
 */
class AdaptiveFingerprintTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @After
    fun tearDown() {
        AdaptiveRuntimeFeatures.setTlsFpFirefoxForTest(false)
    }

    @Test
    fun adaptivePlanE3ValidatesWithPackagedLibXray() = runBlocking {
        AdaptiveRuntimeFeatures.setTlsFpFirefoxForTest(true)
        val xray = XrayCoreEngine(context)
        val profile = requireNotNull(
            ShareLinkParsers.parseUri(
                "vless://11111111-1111-1111-1111-111111111111@entry.example.com:443" +
                    "?encryption=none&security=tls&sni=entry.example.com&type=tcp#e3",
                0,
            ),
        )
        val plan = AdaptivePlan.build(
            profile = profile,
            settings = AppSettings(bypassLan = true),
            auth = SocksCredentials.generate(24203),
            strategy = StrategyId.TLS_FP_FIREFOX,
            isolateControlTargets = true,
            validate = { xray.validateConfig(it) },
        )
        assertTrue("Expected Ready plan for E3, got: $plan", plan is AdaptivePlanResult.Ready)
    }

    @Test
    fun firefoxFingerprintSucceeds30Of30AndRejectsInvalidPin0Of10() = runBlocking {
        AdaptiveRuntimeFeatures.setTlsFpFirefoxForTest(true)
        val xray = XrayCoreEngine(context)
        val trials = 30
        val badPin = "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff"

        LocalTlsStand().use { stand ->
            val goodUri = "vless://11111111-1111-1111-1111-111111111111@${stand.host}:${stand.port}" +
                "?encryption=none&security=tls&sni=${LocalTlsStand.STAND_SNI}&pcs=${stand.certPinSha256}&type=tcp#good"
            val baseGood = requireNotNull(ShareLinkParsers.parseUri(goodUri, 0))
            val firefoxGood = (StrategyProjector.project(baseGood, StrategyId.TLS_FP_FIREFOX) as ProjectionResult.Accepted).profile

            val baseCaptures = runSeries(xray, stand, baseGood.configJson, trials)
            assertEquals(trials, baseCaptures.count { it.tlsHandshakeSucceeded && it.clientSentPostHandshakeBytes })

            stand.captures.clear()
            val ffCaptures = runSeries(xray, stand, firefoxGood.configJson, trials)
            assertEquals(trials, ffCaptures.count { it.tlsHandshakeSucceeded && it.clientSentPostHandshakeBytes })

            // TLS version and ALPN semantics must remain consistent; ClientHello length differs (Firefox vs Chrome).
            val baseProto = baseCaptures.first().tlsProtocol
            val ffProto = ffCaptures.first().tlsProtocol
            assertEquals(baseProto, ffProto)
            assertNotEquals(
                "Expected distinct ClientHello shape between default uTLS and firefox",
                baseCaptures.first().clientHelloPayload.size,
                ffCaptures.first().clientHelloPayload.size,
            )

            // Negative pin test: 0/10 post-handshake successes for both BASE and E3.
            val badUri = "vless://11111111-1111-1111-1111-111111111111@${stand.host}:${stand.port}" +
                "?encryption=none&security=tls&sni=${LocalTlsStand.STAND_SNI}&pcs=$badPin&type=tcp#bad"
            val baseBad = requireNotNull(ShareLinkParsers.parseUri(badUri, 0))
            val firefoxBad = (StrategyProjector.project(baseBad, StrategyId.TLS_FP_FIREFOX) as ProjectionResult.Accepted).profile

            stand.captures.clear()
            val baseBadCaptures = runSeries(xray, stand, baseBad.configJson, 10)
            assertEquals("BASE must reject wrong pin 0/10", 0, baseBadCaptures.count { it.clientSentPostHandshakeBytes })

            stand.captures.clear()
            val ffBadCaptures = runSeries(xray, stand, firefoxBad.configJson, 10)
            assertEquals("E3 must reject wrong pin 0/10", 0, ffBadCaptures.count { it.clientSentPostHandshakeBytes })
        }
    }

    private suspend fun runSeries(
        xray: XrayCoreEngine,
        stand: LocalTlsStand,
        rawConfigJson: String,
        trials: Int,
    ): List<LocalTlsStand.CapturedConnection> {
        withSocksPort(rollback = { xray.stopChecked() }) { auth ->
            val sanitized = XrayConfigSanitizer.sanitize(
                rawXrayJson = rawConfigJson,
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
        return stand.captures.toList()
    }
}
