package com.mirage.vpn.adaptive

import androidx.test.platform.app.InstrumentationRegistry
import com.mirage.vpn.core.Hysteria2Engine
import com.mirage.vpn.core.XrayCoreEngine
import com.mirage.vpn.core.XrayInvokeCodec
import com.mirage.vpn.core.stopChecked
import com.mirage.vpn.core.withSocksPort
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.SocksCredentials
import com.mirage.vpn.parser.SubscriptionParser
import com.mirage.vpn.parser.XrayConfigSanitizer
import kotlinx.coroutines.runBlocking
import libXray.LibXray
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract tests for packaged arm64 libXray and native Hysteria 2.
 * Distinguishes configuration acceptance (testXray) from live remote connectivity.
 */
class AdaptiveCoreContractTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun baseVlessConfig(auth: SocksCredentials): String {
        val profile = SubscriptionParser.parse(
            "vless://11111111-1111-1111-1111-111111111111@entry.example:443?encryption=none&security=tls&sni=entry.example&type=tcp#base",
        ).single()
        return XrayConfigSanitizer.sanitize(profile.configJson, auth.port, AppSettings(), auth)
    }

    private fun withTcpFinalMask(baseConfig: String, maskObject: JSONObject): String {
        val root = JSONObject(baseConfig)
        val outbound = root.getJSONArray("outbounds").getJSONObject(0)
        val stream = outbound.getJSONObject("streamSettings")
        stream.put("finalmask", JSONObject().put("tcp", JSONArray().put(maskObject)))
        return root.toString()
    }

    private fun xhGeckoConfig(auth: SocksCredentials, packetSize: String = "512-1200"): String {
        val outbound = JSONObject()
            .put("tag", "proxy")
            .put("protocol", "hysteria")
            .put(
                "settings",
                JSONObject()
                    .put("version", 2)
                    .put("address", "entry.example")
                    .put("port", 443),
            )
            .put(
                "streamSettings",
                JSONObject()
                    .put("network", "hysteria")
                    .put("security", "tls")
                    .put(
                        "tlsSettings",
                        JSONObject()
                            .put("serverName", "entry.example")
                            .put("alpn", JSONArray().put("h3")),
                    )
                    .put(
                        "hysteriaSettings",
                        JSONObject()
                            .put("version", 2)
                            .put("auth", "test-auth"),
                    )
                    .put(
                        "finalmask",
                        JSONObject()
                            .put(
                                "udp",
                                JSONArray().put(
                                    JSONObject()
                                        .put("type", "salamander")
                                        .put(
                                            "settings",
                                            JSONObject()
                                                .put("password", "test-gecko-secret")
                                                .put("packetSize", packetSize),
                                        ),
                                ),
                            )
                            .put(
                                "quicParams",
                                JSONObject()
                                    .put("congestion", "bbr")
                                    .put("disablePathMTUDiscovery", true),
                            ),
                    ),
            )
        val raw = JSONObject().put("outbounds", JSONArray().put(outbound)).toString()
        return XrayConfigSanitizer.sanitize(raw, auth.port, AppSettings(), auth)
    }

    @Test
    fun apiVersionAndEngineVersionsMatchPackagedContract() = runBlocking {
        assertEquals(3L, LibXray.LibXrayAPIVersion)
        val xray = XrayCoreEngine(context)
        val hy2 = Hysteria2Engine(context)
        try {
            val xrayVersion = xray.version()
            assertFalse("Unexpected Xray version error: $xrayVersion", xrayVersion.startsWith("error:"))
            assertTrue("Expected Xray 26.11.9, got: $xrayVersion", xrayVersion.contains("26.11.9"))

            val hy2Version = hy2.version()
            assertTrue("Expected non-blank Hy2 version, got: $hy2Version", hy2Version.isNotBlank())
            assertFalse("Unexpected Hy2 version error: $hy2Version", hy2Version.startsWith("error:") || hy2Version.startsWith("missing:"))
        } finally {
            hy2.release()
        }
    }

    @Test
    fun testXrayAcceptsBaseE1E2AndXhGeckoConfigWithoutLiveConnection() = runBlocking {
        val xray = XrayCoreEngine(context)
        val auth = SocksCredentials.generate(20101)
        val base = baseVlessConfig(auth)

        val baseRes = xray.validateConfig(base)
        assertTrue("BASE rejected: ${baseRes.message}", baseRes.ok)

        val e1Mask = JSONObject()
            .put("type", "fragment")
            .put(
                "settings",
                JSONObject()
                    .put("packets", "tlshello")
                    .put("length", 128)
                    .put("delay", 0)
                    .put("maxSplit", 3),
            )
        val e1Res = xray.validateConfig(withTcpFinalMask(base, e1Mask))
        assertTrue("E1 rejected: ${e1Res.message}", e1Res.ok)

        val e2Mask = JSONObject()
            .put("type", "fragment")
            .put(
                "settings",
                JSONObject()
                    .put("packets", "1-1")
                    .put("length", 128)
                    .put("delay", 2)
                    .put("maxSplit", 2),
            )
        val e2Res = xray.validateConfig(withTcpFinalMask(base, e2Mask))
        assertTrue("E2 rejected: ${e2Res.message}", e2Res.ok)

        val geckoRes = xray.validateConfig(xhGeckoConfig(auth))
        assertTrue("XH Gecko rejected: ${geckoRes.message}", geckoRes.ok)

        val isolatedBase = XrayConfigSanitizer.sanitize(
            SubscriptionParser.parse(
                "vless://11111111-1111-1111-1111-111111111111@entry.example:443?encryption=none&security=tls&sni=entry.example&type=tcp#iso",
            ).single().configJson,
            auth.port,
            AppSettings(bypassLan = true),
            auth,
            isolateControlTargets = true,
        )
        val isolatedRes = xray.validateConfig(isolatedBase)
        assertTrue("Isolated BASE rejected: ${isolatedRes.message}", isolatedRes.ok)
    }

    @Test
    fun testXrayRejectsUnknownMaskAndInvalidFinalLength() = runBlocking {
        val xray = XrayCoreEngine(context)
        val auth = SocksCredentials.generate(20102)
        val base = baseVlessConfig(auth)

        val unknownMask = JSONObject()
            .put("type", "unknown_mask_type")
            .put("settings", JSONObject())
        val unknownRes = xray.validateConfig(withTcpFinalMask(base, unknownMask))
        assertFalse("Unknown mask should be rejected", unknownRes.ok)

        val invalidFragmentLength = JSONObject()
            .put("type", "fragment")
            .put(
                "settings",
                JSONObject()
                    .put("packets", "tlshello")
                    .put("length", "invalid-len")
                    .put("delay", 0)
                    .put("maxSplit", 3),
            )
        val invalidFragRes = xray.validateConfig(withTcpFinalMask(base, invalidFragmentLength))
        assertFalse("Invalid fragment length should be rejected", invalidFragRes.ok)

        val invalidGeckoSize = xray.validateConfig(xhGeckoConfig(auth, packetSize = "invalid-range"))
        assertFalse("Invalid Gecko packetSize should be rejected", invalidGeckoSize.ok)
    }

    @Test
    fun testXrayRejectsValidationWhileManagedXrayInstanceIsRunning() = runBlocking {
        val xray = XrayCoreEngine(context)
        val validationAuth = SocksCredentials.generate(20103)
        val validConfig = baseVlessConfig(validationAuth)

        withSocksPort(rollback = { xray.stopChecked() }) { auth ->
            try {
                xray.start(XrayInvokeCodec.buildMinimalSmokeConfig(auth.port), auth.port).getOrThrow()
                assertTrue("Managed Xray should report running", xray.isRunning())

                val whileRunning = xray.validateConfig(validConfig)
                assertFalse("testXray must fail while managed instance is active", whileRunning.ok)
            } finally {
                xray.stopChecked()
            }
        }
        assertFalse("Managed Xray should be stopped after cleanup", xray.isRunning())
    }
}
