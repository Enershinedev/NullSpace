package com.mirage.vpn.adaptive

import androidx.test.platform.app.InstrumentationRegistry
import com.mirage.vpn.core.XrayCoreEngine
import com.mirage.vpn.core.adaptive.AdaptivePlan
import com.mirage.vpn.core.adaptive.AdaptivePlanResult
import com.mirage.vpn.core.adaptive.ProjectionResult
import com.mirage.vpn.core.adaptive.StrategyProjector
import com.mirage.vpn.core.adaptive.TlsFragmentProjection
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
import java.nio.charset.StandardCharsets

/**
 * E1 instrumented verification on arm64:
 * Compares BASE vs TLS_RECORD_1 (FinalMask fragment packets="tlshello", length=128, delay=0, maxSplit=3)
 * across 30/30 real TLS handshakes on a local loopback TLS stand with certificate pinning.
 */
class AdaptiveTlsRecordTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @After
    fun tearDown() {
        AdaptiveRuntimeFeatures.setTlsRecordForTest(false)
    }

    @Test
    fun adaptivePlanE1ValidatesWithPackagedLibXray() = runBlocking {
        AdaptiveRuntimeFeatures.setTlsRecordForTest(true)
        val xray = XrayCoreEngine(context)
        val profile = requireNotNull(
            ShareLinkParsers.parseUri(
                "vless://11111111-1111-1111-1111-111111111111@entry.example.com:443" +
                    "?encryption=none&security=tls&sni=entry.example.com&type=tcp#e1",
                0,
            ),
        )
        val plan = AdaptivePlan.build(
            profile = profile,
            settings = AppSettings(bypassLan = true),
            auth = SocksCredentials.generate(24201),
            strategy = StrategyId.TLS_RECORD_1,
            isolateControlTargets = true,
            validate = { xray.validateConfig(it) },
        )
        assertTrue("Expected Ready plan for E1, got: $plan", plan is AdaptivePlanResult.Ready)
        val ready = plan as AdaptivePlanResult.Ready
        assertTrue(TlsFragmentProjection.verifySanitizedMaskPreserved(ready.config, StrategyId.TLS_RECORD_1))
    }

    @Test
    fun tlsRecordFragmentationSplitsClientHelloOn30Of30HandshakesComparedToBase() = runBlocking {
        AdaptiveRuntimeFeatures.setTlsRecordForTest(true)
        val xray = XrayCoreEngine(context)
        val trials = 30

        LocalTlsStand().use { stand ->
            val rawUri = "vless://11111111-1111-1111-1111-111111111111@${stand.host}:${stand.port}" +
                "?encryption=none&security=tls&sni=${LocalTlsStand.STAND_SNI}&pcs=${stand.certPinSha256}&type=tcp#stand"
            val baseProfile = requireNotNull(ShareLinkParsers.parseUri(rawUri, 0))
            val e1Profile = (StrategyProjector.project(baseProfile, StrategyId.TLS_RECORD_1) as ProjectionResult.Accepted).profile

            // 1. BASE: 30/30 handshakes, single TLS ClientHello record
            val baseCaptures = runSeries(xray, stand, baseProfile.configJson, trials)
            assertEquals("Expected $trials BASE captures", trials, baseCaptures.size)
            val baseOk = baseCaptures.count { it.tlsHandshakeSucceeded && it.clientSentPostHandshakeBytes }
            val baseSingleRecord = baseCaptures.count { it.tlsRecordCount == 1 }
            assertEquals("BASE must succeed 30/30 on healthy stand", trials, baseOk)
            assertEquals("BASE should send ClientHello in 1 TLS record", trials, baseSingleRecord)

            // 2. E1 (TLS_RECORD_1): 30/30 handshakes, >= 95% split into >= 2 TLS records
            stand.captures.clear()
            val e1Captures = runSeries(xray, stand, e1Profile.configJson, trials)
            assertEquals("Expected $trials E1 captures", trials, e1Captures.size)
            val e1Ok = e1Captures.count { it.tlsHandshakeSucceeded && it.clientSentPostHandshakeBytes }
            val e1SplitCount = e1Captures.count { it.tlsRecordCount >= 2 }
            assertEquals("E1 must succeed 30/30 on healthy stand", trials, e1Ok)
            assertTrue(
                "E1 must split TLS ClientHello into >=2 records in >=95% trials (got $e1SplitCount/$trials)",
                e1SplitCount >= 29,
            )

            // Verify ClientHello SNI is preserved inside reassembled TLS records.
            val sniBytes = LocalTlsStand.STAND_SNI.toByteArray(StandardCharsets.US_ASCII)
            assertTrue(
                "Reassembled E1 ClientHello must contain SNI ${LocalTlsStand.STAND_SNI}",
                e1Captures.all { containsSubarray(it.clientHelloPayload, sniBytes) },
            )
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

    private fun containsSubarray(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || haystack.size < needle.size) return false
        outer@ for (i in 0..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return true
        }
        return false
    }
}
