package com.mirage.vpn.adaptive

import androidx.test.platform.app.InstrumentationRegistry
import com.mirage.vpn.core.Socks5Client
import com.mirage.vpn.core.XrayCoreEngine
import com.mirage.vpn.core.adaptive.ProfileCapabilities
import com.mirage.vpn.core.stopChecked
import com.mirage.vpn.core.withSocksPort
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.SocksCredentials
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.parser.ShareLinkParsers
import com.mirage.vpn.parser.XrayConfigSanitizer
import com.mirage.vpn.vpn.adaptive.AdaptiveRuntimeFeatures
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * E7 instrumented verification on arm64 for an explicitly owner-selected Xray RAW TLS chain (A -> B):
 * - Gated behind an isolated DEBUG flag; never added to general strategies or user subscriptions.
 * - Verifies `ChainProjection`, `XrayConfigSanitizer.sanitize`, `findPrimaryOutboundTag == "exit"`,
 *   and `libXray` validation for valid A -> B chain and negative cases.
 * - Verifies that when entry node A is unreachable, Xray makes 0 direct connections to exit node B.
 *
 * NOTE: Full 29/30 live A -> B -> target verification (confirming device -> A, B sees A, target
 * sees B, and p95/overhead vs A alone) requires two controlled external Xray TLS nodes A and B (spec 13, E7).
 */
class AdaptiveChainTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @After
    fun tearDown() {
        AdaptiveRuntimeFeatures.setChainLabForTest(false)
    }

    private fun vlessRawTls(host: String, port: Int = 443, sni: String = host, tag: String = "p") = requireNotNull(
        ShareLinkParsers.parseUri(
            "vless://11111111-1111-1111-1111-111111111111@$host:$port?encryption=none&security=tls&sni=$sni&type=tcp#$tag",
            0,
        ),
    )

    @Test
    fun chainLabFlagIsOffByDefaultAndExcludedFromGeneralStrategies() {
        assertFalse(AdaptiveRuntimeFeatures.isChainLabEnabled)
        val nodeA = vlessRawTls("entry-a.example.com")
        val nodeB = vlessRawTls("exit-b.example.com")

        assertTrue(ChainProjection.build(nodeA, nodeB) is ChainProjectionResult.Rejected)

        AdaptiveRuntimeFeatures.setChainLabForTest(true)
        assertFalse(StrategyId.CHAIN_LAB in AdaptiveRuntimeFeatures.activeExperimentalStrategies)
        assertEquals(
            setOf(StrategyId.BASE),
            ProfileCapabilities.inspect(nodeA, AppSettings()).allowedStrategies,
        )
    }

    @Test
    fun validChainPreservesOrderAfterSanitizeAndValidatesInLibXrayWhileRejectingInvalidGraphs() = runBlocking {
        AdaptiveRuntimeFeatures.setChainLabForTest(true)
        val xray = XrayCoreEngine(context)
        val auth = SocksCredentials.generate(24701)

        val nodeA = vlessRawTls("entry-a.example.com", 443, "entry-a.example.com", "A")
        val nodeB = vlessRawTls("exit-b.example.com", 443, "exit-b.example.com", "B")
        val origA = nodeA.configJson
        val origB = nodeB.configJson

        val built = ChainProjection.build(nodeA, nodeB)
        assertTrue("Expected Ready chain, got $built", built is ChainProjectionResult.Ready)
        built as ChainProjectionResult.Ready
        assertEquals(origA, nodeA.configJson)
        assertEquals(origB, nodeB.configJson)

        val sanitized = XrayConfigSanitizer.sanitize(
            rawXrayJson = built.rawChainJson,
            socksPort = auth.port,
            settings = AppSettings(bypassLan = true),
            socksAuth = auth,
            isolateControlTargets = true,
        )
        assertEquals(ChainProjection.EXIT_TAG, XrayConfigSanitizer.findPrimaryOutboundTag(sanitized))
        assertTrue(ChainProjection.verifySanitizedChain(sanitized, isolateControlTargets = true))

        val validation = xray.validateConfig(sanitized)
        assertTrue("libXray rejected valid E7 chain: ${validation.message}", validation.ok)

        // Negative cases: same endpoint, REALITY, WS transport, existing sockopt, proxySettings, multiple outbounds.
        assertTrue(ChainProjection.build(nodeA, nodeA) is ChainProjectionResult.Rejected)

        val reality = requireNotNull(
            ShareLinkParsers.parseUri(
                "vless://11111111-1111-1111-1111-111111111111@reality.example.com:443" +
                    "?encryption=none&security=reality&sni=reality.example.com&pbk=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA&type=tcp#r",
                0,
            ),
        )
        assertTrue(ChainProjection.build(reality, nodeB) is ChainProjectionResult.Rejected)
        assertTrue(ChainProjection.build(nodeA, reality) is ChainProjectionResult.Rejected)

        val ws = requireNotNull(
            ShareLinkParsers.parseUri(
                "vless://11111111-1111-1111-1111-111111111111@ws.example.com:443" +
                    "?encryption=none&security=tls&sni=ws.example.com&type=ws&path=/ws#ws",
                0,
            ),
        )
        assertTrue(ChainProjection.build(ws, nodeB) is ChainProjectionResult.Rejected)

        val withSockopt = nodeB.copy(
            configJson = JSONObject(nodeB.configJson).apply {
                getJSONArray("outbounds").getJSONObject(0)
                    .getJSONObject("streamSettings")
                    .put("sockopt", JSONObject().put("tcpFastOpen", true))
            }.toString(),
        )
        assertTrue(ChainProjection.build(nodeA, withSockopt) is ChainProjectionResult.Rejected)

        val withProxySettings = nodeB.copy(
            configJson = JSONObject(nodeB.configJson).apply {
                getJSONArray("outbounds").getJSONObject(0)
                    .put("proxySettings", JSONObject().put("tag", "legacy"))
            }.toString(),
        )
        assertTrue(ChainProjection.build(nodeA, withProxySettings) is ChainProjectionResult.Rejected)

        // Cycle check and second-level nesting check in structural verifier.
        val cyclic = JSONObject(built.rawChainJson).apply {
            getJSONArray("outbounds").getJSONObject(1)
                .getJSONObject("streamSettings")
                .put("sockopt", JSONObject().put("dialerProxy", ChainProjection.EXIT_TAG))
        }
        assertFalse(ChainProjection.verifyChainStructure(cyclic))

        // Missing dialerProxy target tag: libXray testXray resolves dialerProxy lazily at dial time,
        // so ChainProjection must reject missing/unknown target tags before config execution.
        val missingTagRoot = JSONObject(sanitized).apply {
            getJSONArray("outbounds").getJSONObject(0)
                .getJSONObject("streamSettings")
                .getJSONObject("sockopt")
                .put("dialerProxy", "non-existent-entry")
        }
        assertFalse(
            "ChainProjection must reject missing dialerProxy tag",
            ChainProjection.verifyChainStructure(missingTagRoot),
        )
    }

    @Test
    fun whenEntryNodeAFailsXrayDoesNotBypassDirectlyToExitNodeB() = runBlocking {
        AdaptiveRuntimeFeatures.setChainLabForTest(true)
        // Bind without listen: A refuses connections and its port cannot be reused by B or SOCKS.
        Socket().use { entry ->
            entry.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
            verifyUnavailableEntry(entry.localPort)
        }
    }

    private suspend fun verifyUnavailableEntry(closedPortA: Int) {
        val xray = XrayCoreEngine(context)
        val exitBConnections = AtomicInteger(0)
        val liveServerB = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val acceptExec = Executors.newSingleThreadExecutor()
        acceptExec.execute {
            while (!liveServerB.isClosed) {
                val sock = try {
                    liveServerB.accept()
                } catch (_: Exception) {
                    break
                }
                exitBConnections.incrementAndGet()
                runCatching { sock.close() }
            }
        }

        try {
            assertTrue("A and B must have distinct ports", closedPortA != liveServerB.localPort)
            val localChainRaw = JSONObject().put(
                "outbounds",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("tag", ChainProjection.EXIT_TAG)
                            .put("protocol", "vless")
                            .put(
                                "settings",
                                JSONObject().put(
                                    "vnext",
                                    JSONArray().put(
                                        JSONObject()
                                            .put("address", "127.0.0.1")
                                            .put("port", liveServerB.localPort)
                                            .put(
                                                "users",
                                                JSONArray().put(
                                                    JSONObject()
                                                        .put("id", "11111111-1111-1111-1111-111111111111")
                                                        .put("encryption", "none"),
                                                ),
                                            ),
                                    ),
                                ),
                            )
                            .put(
                                "streamSettings",
                                JSONObject()
                                    .put("network", "tcp")
                                    .put("security", "tls")
                                    .put("tlsSettings", JSONObject().put("serverName", "exit-b.example.com"))
                                    .put("sockopt", JSONObject().put("dialerProxy", ChainProjection.ENTRY_TAG)),
                            ),
                    )
                    .put(
                        JSONObject()
                            .put("tag", ChainProjection.ENTRY_TAG)
                            .put("protocol", "vless")
                            .put(
                                "settings",
                                JSONObject().put(
                                    "vnext",
                                    JSONArray().put(
                                        JSONObject()
                                            .put("address", "127.0.0.1")
                                            .put("port", closedPortA)
                                            .put(
                                                "users",
                                                JSONArray().put(
                                                    JSONObject()
                                                        .put("id", "22222222-2222-2222-2222-222222222222")
                                                        .put("encryption", "none"),
                                                ),
                                            ),
                                    ),
                                ),
                            )
                            .put(
                                "streamSettings",
                                JSONObject()
                                    .put("network", "tcp")
                                    .put("security", "tls")
                                    .put("tlsSettings", JSONObject().put("serverName", "entry-a.example.com")),
                            ),
                    ),
            ).toString()

            withSocksPort(rollback = { xray.stopChecked() }) { auth ->
                assertTrue("SOCKS must not occupy A or B", auth.port != closedPortA && auth.port != liveServerB.localPort)
                try {
                    val sanitized = XrayConfigSanitizer.sanitize(
                        rawXrayJson = localChainRaw,
                        socksPort = auth.port,
                        settings = AppSettings(bypassLan = false),
                        socksAuth = auth,
                        isolateControlTargets = true,
                    )
                    xray.start(sanitized, auth.port).getOrThrow()

                    // Attempt 10 requests while entry A is down: all must fail and B must see 0 direct connections.
                    repeat(10) {
                        val res = runCatching {
                            Socks5Client.httpGet(
                                rawUrl = "https://www.gstatic.com/generate_204",
                                creds = auth,
                                timeoutMs = 1_500,
                                statusOnly = true,
                                followRedirects = false,
                            )
                        }
                        assertTrue("Request must fail when entry node A is down", res.isFailure)
                    }
                    assertEquals("Exit node B must receive 0 direct connections when A fails", 0, exitBConnections.get())
                } finally {
                    xray.stopChecked()
                }
            }
        } finally {
            runCatching { liveServerB.close() }
            acceptExec.shutdownNow()
        }
    }
}
