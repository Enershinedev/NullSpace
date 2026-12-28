package com.mirage.vpn.core

import com.mirage.vpn.BuildConfig
import com.mirage.vpn.core.adaptive.AdaptivePlan
import com.mirage.vpn.core.adaptive.AdaptivePlanResult
import com.mirage.vpn.core.adaptive.ProfileCapabilities
import com.mirage.vpn.data.*
import com.mirage.vpn.parser.*
import com.mirage.vpn.vpn.adaptive.AdaptiveRuntimeFeatures
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class Hy2PlanTest {
    @After
    fun resetFlags() {
        AdaptiveRuntimeFeatures.setGeckoXrayForTest(false)
        AdaptiveRuntimeFeatures.setHy2NoParrotForTest(false)
    }

    private fun profile(server: String) = SubscriptionParser.parse("hy2://p%40ss@$server").single()

    @Test fun onlyExplicitConfigErrorsPermitStartupFallback() {
        assertTrue(isXrayConfigFailure(IllegalStateException("infra/conf: invalid mode x")))
        for (msg in listOf("network unreachable", "bind: address already in use", "xray is already running")) {
            assertFalse(isXrayConfigFailure(IllegalStateException(msg)))
        }
    }

    @Test fun defaultsAndBounds() {
        for (server in listOf("example.org", "[2001:db8::2]")) {
            val p = profile("$server/?sni=host#test")
            assertEquals(443, p.port)
            val native = JSONObject(p.configJson)
            assertEquals("$server:443", native.getString("server"))
            assertFalse(native.has("socks5"))
            assertEquals("p@ss", native.getString("auth"))
        }
        assertEquals(1, profile("host:1").port)
        assertEquals(65535, profile("host:65535").port)
    }

    @Test fun rejectsBrokenOrAmbiguousEndpointsBeforeSelection() {
        for (server in listOf("host:0", "host:", "host:65536", "host:42,0", "host:2-1", "host:1-65536",
            "host:443,", "host:443,,444", "host:-1", "host:443?mport=42,0", "host?mport=",
            "[hostname]:443", "[::1]443", "[::1", "::1", "[::1]::443", "host:1-2-3")) {
            val parsed = BatchImportParser.parse("hy2://pw@$server")
            assertTrue(server, parsed.manualProfiles.isEmpty())
            assertFalse(server, parsed.firstError.isNullOrBlank())
            if ('?' !in server) assertFalse(Hysteria2ConfigHelper.validate("""{"server":"$server"}""").ok)
        }
    }

    @Test fun hoppingPreservesAllPortsInBothEngines() {
        for ((authority, ports) in listOf(
            "host:443,8443" to "443,8443",
            "[::1]:21000-21010" to "21000-21010",
            "host:443?mport=443,1000-1100" to "443,1000-1100",
            "host:443?mport=400-500" to "443-500,400-442",
            "host:443,8443?mport=2000-2010" to "443,2000-2010,8443",
            "host?mport=2000%2D2010" to "443,2000-2010",
        )) {
            val p = profile(authority)
            val native = JSONObject(Hysteria2ConfigHelper.prepareConfig(p.configJson, 12345))
            assertEquals(ports, native.getString("server").substringAfterLast(':'))
            val ob = JSONObject(Hysteria2XrayConverter.toXrayOutboundConfig(p.configJson).getOrThrow())
                .getJSONArray("outbounds").getJSONObject(0)
            assertEquals(p.port, ob.getJSONObject("settings").getInt("port"))
            val hop = ob.getJSONObject("streamSettings").getJSONObject("finalmask")
                .getJSONArray("udp").getJSONObject(0).getJSONObject("settings")
            assertEquals(ports, hop.getString("remotePorts"))
            assertEquals("intervalRemote", hop.getString("mode"))
            assertEquals(30, hop.getInt("interval"))
            assertFalse(hop.has("intervalMin") || hop.has("intervalMax"))
        }
    }

    @Test fun legacySavedRangesAndExtraPortsNormalized() {
        val old = """{"server":"[::1]:20000,20000-20100","mport":"20001,65535"}"""
        val normalized = JSONObject(Hysteria2ConfigHelper.prepareConfig(old, 8080))
        assertEquals("[::1]:20000-20100,65535", normalized.getString("server"))
        assertFalse(normalized.has("mport"))
    }

    @Test fun pinAndBandwidthFormats() {
        val pin = List(32) { "aB" }.joinToString(":")
        val normalized = JSONObject(profile("host?pinSHA256=$pin&up=1G&down=25%20Mbps").configJson)
        assertEquals("ab".repeat(32), normalized.getJSONObject("tls").getString("pinSHA256"))
        assertEquals("1 gbps", normalized.getJSONObject("bandwidth").getString("up"))
        assertEquals("25 mbps", normalized.getJSONObject("bandwidth").getString("down"))
        for (field in listOf("pinSHA256=abc123", "pinSHA256=" + "zz".repeat(32), "up=1.5mbps", "down=100ms", "up=0")) {
            assertNull(ShareLinkParsers.parseUri("hy2://pw@host?$field", 0))
        }
        for (raw in listOf(
            """{"server":"host","tls":{"pinSHA256":"abc123"}}""",
            """{"server":"host","bandwidth":{"down":"100 MHz"}}""",
        )) {
            assertFalse(Hysteria2ConfigHelper.validate(raw).ok)
            assertTrue(Hysteria2XrayConverter.toXrayOutboundConfig(raw).isFailure)
        }
    }

    @Test fun onlyProfileErrorsAreEligibleForStartupFailover() = runBlocking {
        val p = profile("host").copy(
            protocol = com.mirage.vpn.data.ProfileProtocol.VLESS,
            configJson = """{"outbounds":[{"protocol":"vless"}]}""",
        )
        val invalid = runCatching {
            planEngine(p, AppSettings(), null) { CoreValidationResult(false, "bad config") }
        }
        assertTrue(invalid.exceptionOrNull() is ProfileConfigException)
        val local = runCatching {
            planEngine(p, AppSettings(), null) { throw java.io.IOException("local") }
        }
        assertTrue(local.exceptionOrNull() is java.io.IOException)
    }

    @Test fun validationFallbackAndProbeUseSameChoice() = runBlocking {
        val settings = AppSettings()
        for (auth in listOf(null, SocksCredentials.generate(4321))) {
            val p = profile("host:443?mport=8443")
            val ok = planEngine(p, settings, auth) { CoreValidationResult(true, "ok") }
            assertFalse(ok.nativeHy2)
            assertEquals(auth != null, JSONObject(ok.config).has("inbounds"))
            assertEquals("proxy", XrayConfigSanitizer.findPrimaryOutboundTag(ok.config))
            val fallback = planEngine(p, settings, auth) { CoreValidationResult(false, "unsupported") }
            assertTrue(fallback.nativeHy2)
            assertEquals("unsupported", fallback.fallbackReason)
            assertTrue(fallback.notice().contains("нативную Hysteria 2"))
            for (query in listOf("insecure=1", "obfs=gecko&obfs-password=testpass")) {
                assertTrue(planEngine(profile("host?$query"), settings, auth) { error("unexpected") }.nativeHy2)
            }
        }
    }

    @Test fun geckoAndEchSelectNativeWhileSalamanderUsesXrayWhenEnabled() = runBlocking {
        val viaXray = AppSettings(hy2ViaXray = true)
        val nativeOnly = AppSettings(hy2ViaXray = false)
        val auth = SocksCredentials.generate(14321)

        val gecko = profile("entry.example:443?sni=entry.example&obfs=gecko&obfs-password=secretpass")
        val geckoPlan = planEngine(gecko, viaXray, auth) { error("gecko must bypass Xray validator") }
        assertTrue(geckoPlan.nativeHy2)
        assertNotNull(geckoPlan.fallbackReason)

        val ech = profile("entry.example:443?sni=entry.example&ech=AA==")
        val echPlan = planEngine(ech, viaXray, auth) { error("ech must bypass Xray validator") }
        assertTrue(echPlan.nativeHy2)
        assertNotNull(echPlan.fallbackReason)

        val salamander = profile("entry.example:443?sni=entry.example&obfs=salamander&obfs-password=secretpass")
        var validatedConfig: String? = null
        val salamanderPlan = planEngine(salamander, viaXray, auth) { cfg ->
            validatedConfig = cfg
            CoreValidationResult(true, "ok")
        }
        assertFalse(salamanderPlan.nativeHy2)
        assertNull(salamanderPlan.fallbackReason)
        assertNotNull(validatedConfig)
        val outbound = JSONObject(salamanderPlan.config).getJSONArray("outbounds").getJSONObject(0)
        val udpMask = outbound.getJSONObject("streamSettings").getJSONObject("finalmask")
            .getJSONArray("udp").getJSONObject(0)
        assertEquals("salamander", udpMask.getString("type"))
        assertEquals("secretpass", udpMask.getJSONObject("settings").getString("password"))
        assertFalse(udpMask.getJSONObject("settings").has("packetSize"))

        val nativePlan = planEngine(salamander, nativeOnly, auth) { error("hy2ViaXray=false must stay native") }
        assertTrue(nativePlan.nativeHy2)
        assertNull(nativePlan.fallbackReason)
    }

    @Test fun planEngineControlTargetIsolationIsDisabledByDefaultAndEnabledExplicitly() = runBlocking {
        val p = profile("entry.example:443?sni=entry.example&obfs=salamander&obfs-password=secretpass")
        val settings = AppSettings(hy2ViaXray = true, bypassLan = true)
        val auth = SocksCredentials.generate(14322)

        val defaultPlan = planEngine(p, settings, auth) { CoreValidationResult(true, "ok") }
        val defaultRules = JSONObject(defaultPlan.config).getJSONObject("routing").getJSONArray("rules")
        assertEquals("dns-out", defaultRules.getJSONObject(0).getString("outboundTag"))

        val isolatedPlan = planEngine(p, settings, auth, isolateControlTargets = true) { CoreValidationResult(true, "ok") }
        val isolatedRules = JSONObject(isolatedPlan.config).getJSONObject("routing").getJSONArray("rules")
        assertEquals("proxy", isolatedRules.getJSONObject(0).getString("outboundTag"))
        assertEquals("full:www.gstatic.com", isolatedRules.getJSONObject(0).getJSONArray("domain").getString(0))
    }

    @Test fun geckoXrayConversionRequiresExplicitOptInAndStrictEligibility() = runBlocking {
        val gecko = profile("entry.example:443?sni=entry.example&obfs=gecko&obfs-password=gecko-secret")
        assertTrue(Hysteria2XrayConverter.toXrayOutboundConfig(gecko.configJson).isFailure)

        val converted = Hysteria2XrayConverter.toXrayOutboundConfig(gecko.configJson, allowGecko = true).getOrThrow()
        val outbound = JSONObject(converted).getJSONArray("outbounds").getJSONObject(0)
        val finalmask = outbound.getJSONObject("streamSettings").getJSONObject("finalmask")
        val udpMask = finalmask.getJSONArray("udp").getJSONObject(0)
        assertEquals("salamander", udpMask.getString("type"))
        val settingsObj = udpMask.getJSONObject("settings")
        assertEquals("gecko-secret", settingsObj.getString("password"))
        assertEquals("512-1200", settingsObj.getString("packetSize"))
        assertEquals("bbr", finalmask.getJSONObject("quicParams").getString("congestion"))
        assertTrue(finalmask.getJSONObject("quicParams").getBoolean("disablePathMTUDiscovery"))

        // Reject mport, pin, insecure, ech, custom alpn, custom quic, custom gecko packet sizes, short password.
        val pin = "ab".repeat(32)
        val rejectedCases = listOf(
            profile("entry.example:443?sni=entry.example&mport=8443&obfs=gecko&obfs-password=gecko-secret").configJson,
            profile("entry.example:443?sni=entry.example&pinSHA256=$pin&obfs=gecko&obfs-password=gecko-secret").configJson,
            profile("entry.example:443?sni=entry.example&insecure=1&obfs=gecko&obfs-password=gecko-secret").configJson,
            profile("entry.example:443?sni=entry.example&ech=AA==&obfs=gecko&obfs-password=gecko-secret").configJson,
            """{"server":"entry.example:443","auth":"pw","tls":{"sni":"entry.example","alpn":["h3","http/1.1"]},"obfs":{"type":"gecko","gecko":{"password":"gecko-secret"}}}""",
            """{"server":"entry.example:443","auth":"pw","tls":{"sni":"entry.example"},"quic":{"maxIdleTimeout":"30s"},"obfs":{"type":"gecko","gecko":{"password":"gecko-secret"}}}""",
            """{"server":"entry.example:443","auth":"pw","tls":{"sni":"entry.example"},"obfs":{"type":"gecko","gecko":{"password":"gecko-secret","minPacketSize":400,"maxPacketSize":1200}}}""",
            """{"server":"entry.example:443","auth":"pw","tls":{"sni":"entry.example"},"obfs":{"type":"gecko","gecko":{"password":"abc"}}}""",
        )
        for (raw in rejectedCases) {
            assertTrue("Expected E5 rejection for: $raw", Hysteria2XrayConverter.toXrayOutboundConfig(raw, allowGecko = true).isFailure)
        }

        // Standard Salamander remains unaffected and has no packetSize.
        val salamander = profile("entry.example:443?sni=entry.example&obfs=salamander&obfs-password=sal-secret")
        val salConverted = Hysteria2XrayConverter.toXrayOutboundConfig(salamander.configJson, allowGecko = true).getOrThrow()
        val salMask = JSONObject(salConverted).getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("streamSettings").getJSONObject("finalmask").getJSONArray("udp").getJSONObject(0)
        assertEquals("salamander", salMask.getString("type"))
        assertFalse(salMask.getJSONObject("settings").has("packetSize"))
    }

    @Test fun adaptivePlanGeckoXrayIsDebugGatedAndRejectsFallback() = runBlocking {
        val gecko = profile("entry.example:443?sni=entry.example&obfs=gecko&obfs-password=gecko-secret")
        val viaXray = AppSettings(hy2ViaXray = true, bypassLan = true)
        val nativeOnly = AppSettings(hy2ViaXray = false)
        val auth = SocksCredentials.generate(14325)

        assertFalse(AdaptiveRuntimeFeatures.isGeckoXrayEnabled)
        assertEquals(setOf(StrategyId.BASE), ProfileCapabilities.inspect(gecko, viaXray).allowedStrategies)
        val disabled = AdaptivePlan.build(gecko, viaXray, auth, StrategyId.GECKO_XRAY) { CoreValidationResult(true, "ok") }
        assertTrue(disabled is AdaptivePlanResult.Rejected)

        AdaptiveRuntimeFeatures.setGeckoXrayForTest(true)
        if (!BuildConfig.DEBUG) {
            assertFalse(AdaptiveRuntimeFeatures.isGeckoXrayEnabled)
            for (settings in listOf(viaXray, nativeOnly)) {
                assertEquals(setOf(StrategyId.BASE), ProfileCapabilities.inspect(gecko, settings).allowedStrategies)
                val result = AdaptivePlan.build(gecko, settings, auth, StrategyId.GECKO_XRAY) {
                    error("Disabled strategy reached validation")
                }
                assertEquals(AdaptivePlanResult.Rejected("strategy_disallowed:GECKO_XRAY"), result)
            }
            return@runBlocking
        }
        assertEquals(
            setOf(StrategyId.BASE, StrategyId.GECKO_XRAY),
            ProfileCapabilities.inspect(gecko, viaXray).allowedStrategies,
        )
        assertEquals(
            setOf(StrategyId.BASE),
            ProfileCapabilities.inspect(gecko, nativeOnly).allowedStrategies,
        )

        val ready = AdaptivePlan.build(gecko, viaXray, auth, StrategyId.GECKO_XRAY) { CoreValidationResult(true, "ok") }
        assertTrue("Expected Ready, got $ready", ready is AdaptivePlanResult.Ready)
        ready as AdaptivePlanResult.Ready
        assertEquals(EngineKind.XRAY_HY2, ready.engineKind)
        assertEquals(StrategyId.GECKO_XRAY, ready.candidateKey.strategyId)
        val udpMask = JSONObject(ready.config).getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("streamSettings").getJSONObject("finalmask").getJSONArray("udp").getJSONObject(0)
        assertEquals("salamander", udpMask.getString("type"))
        assertEquals("512-1200", udpMask.getJSONObject("settings").getString("packetSize"))

        // If Xray validation fails during E5, fallback to native must be REJECTED (spec 6.3).
        val fallbackRejected = AdaptivePlan.build(gecko, viaXray, auth, StrategyId.GECKO_XRAY) {
            CoreValidationResult(false, "unsupported")
        }
        assertTrue(fallbackRejected is AdaptivePlanResult.Rejected)
    }

    @Test fun hy2NoParrotSeparatesNativeAndXrayWithoutMutatingOtherQuicParams() = runBlocking {
        val plain = profile("entry.example:443?sni=entry.example")
        val salamander = profile("entry.example:443?sni=entry.example&obfs=salamander&obfs-password=sal-secret")
        val gecko = profile("entry.example:443?sni=entry.example&obfs=gecko&obfs-password=gecko-secret")
        val viaXray = AppSettings(hy2ViaXray = true, bypassLan = true)
        val nativeOnly = AppSettings(hy2ViaXray = false)
        val auth = SocksCredentials.generate(14326)

        assertFalse(AdaptiveRuntimeFeatures.isHy2NoParrotEnabled)
        assertTrue(
            AdaptivePlan.build(plain, viaXray, auth, StrategyId.HY2_NO_PARROT) { CoreValidationResult(true, "ok") }
                is AdaptivePlanResult.Rejected,
        )

        AdaptiveRuntimeFeatures.setHy2NoParrotForTest(true)
        if (!BuildConfig.DEBUG) {
            assertFalse(AdaptiveRuntimeFeatures.isHy2NoParrotEnabled)
            for (settings in listOf(viaXray, nativeOnly)) {
                assertEquals(setOf(StrategyId.BASE), ProfileCapabilities.inspect(plain, settings).allowedStrategies)
                val result = AdaptivePlan.build(plain, settings, auth, StrategyId.HY2_NO_PARROT) {
                    error("Disabled strategy reached validation")
                }
                assertEquals(AdaptivePlanResult.Rejected("strategy_disallowed:HY2_NO_PARROT"), result)
            }
            return@runBlocking
        }
        assertEquals(
            setOf(StrategyId.BASE, StrategyId.HY2_NO_PARROT),
            ProfileCapabilities.inspect(plain, viaXray).allowedStrategies,
        )
        assertEquals(
            setOf(StrategyId.BASE, StrategyId.HY2_NO_PARROT),
            ProfileCapabilities.inspect(salamander, nativeOnly).allowedStrategies,
        )
        assertEquals(
            setOf(StrategyId.BASE),
            ProfileCapabilities.inspect(gecko, viaXray).allowedStrategies,
        )

        // XH mode: sets quicParams.disableChromeParrot=true, leaves congestion/windows/MTU/obfs unchanged.
        val xhReady = AdaptivePlan.build(salamander, viaXray, auth, StrategyId.HY2_NO_PARROT) {
            CoreValidationResult(true, "ok")
        }
        assertTrue("Expected XH Ready, got $xhReady", xhReady is AdaptivePlanResult.Ready)
        xhReady as AdaptivePlanResult.Ready
        assertEquals(EngineKind.XRAY_HY2, xhReady.engineKind)
        val xhFinalmask = JSONObject(xhReady.config).getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("streamSettings").getJSONObject("finalmask")
        val xhQuic = xhFinalmask.getJSONObject("quicParams")
        assertTrue(xhQuic.getBoolean("disableChromeParrot"))
        assertEquals("bbr", xhQuic.getString("congestion"))
        assertTrue(xhQuic.getBoolean("disablePathMTUDiscovery"))
        assertEquals("salamander", xhFinalmask.getJSONArray("udp").getJSONObject(0).getString("type"))

        // XH mode must reject fallback to native if validation fails.
        val xhFallbackRejected = AdaptivePlan.build(plain, viaXray, auth, StrategyId.HY2_NO_PARROT) {
            CoreValidationResult(false, "invalid")
        }
        assertTrue(xhFallbackRejected is AdaptivePlanResult.Rejected)

        // Native mode: sets quic.disableChromeParrot=true and preserves it through prepareConfig.
        val nativeReady = AdaptivePlan.build(plain, nativeOnly, auth, StrategyId.HY2_NO_PARROT) {
            error("native mode must not call Xray validator")
        }
        assertTrue("Expected Native Ready, got $nativeReady", nativeReady is AdaptivePlanResult.Ready)
        nativeReady as AdaptivePlanResult.Ready
        assertEquals(EngineKind.NATIVE_HY2, nativeReady.engineKind)
        assertTrue(JSONObject(nativeReady.config).getJSONObject("quic").getBoolean("disableChromeParrot"))
        val prepared = JSONObject(Hysteria2ConfigHelper.prepareConfig(nativeReady.config, auth.port, auth))
        assertTrue(prepared.getJSONObject("quic").getBoolean("disableChromeParrot"))
        assertFalse("Source profile JSON must remain untouched", JSONObject(plain.configJson).has("quic"))
    }
}
