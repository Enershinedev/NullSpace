package com.mirage.vpn.parser

import com.mirage.vpn.core.Hysteria2XrayConverter
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.SubscriptionInfo
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.util.Base64

class SubscriptionParserTest {
    @Test
    fun blankTrojanSecurityKeepsTlsUnlessExplicitlyDisabled() {
        for ((query, expected) in listOf("" to "tls", "security=" to "tls", "security=%20" to "tls",
            "security=none" to "none", "security=reality&security=" to "reality")) {
            val profile = SubscriptionParser.parse("trojan://demo@example.invalid:443?$query").single()
            val stream = JSONObject(profile.configJson).getJSONArray("outbounds").getJSONObject(0)
                .getJSONObject("streamSettings")
            assertEquals(expected, stream.getString("security"))
            assertEquals(expected == "tls", stream.has("tlsSettings"))
        }
    }

    @Test
    fun rejectInvalidShadowsocksEndpointsAndEscapes() {
        val legacy = Base64.getEncoder().encodeToString("aes-128-gcm:demo@example.invalid:0".toByteArray())
        for (uri in listOf("ss://$legacy", "ss://aes-128-gcm:demo@example.invalid:70000",
            "ss://aes-128-gcm:demo@bad host:443", "ss://aes-128-gcm:bad%ZZ@example.invalid:443")) {
            assertEquals(null, ShareLinkParsers.parseUri(uri, 0))
            assertTrue(SubscriptionParser.parse("hy2://demo@example.invalid:443\n$uri").isEmpty())
        }
    }

    @Test
    fun rejectInvalidVmessEndpoints() {
        for ((host, port) in listOf("example.invalid" to 0, "example.invalid" to 65536, "bad host" to 443)) {
            val json = """{"add":"$host","port":$port,"id":"demo"}"""
            val uri = "vmess://" + Base64.getEncoder().encodeToString(json.toByteArray())
            assertEquals(null, ShareLinkParsers.parseUri(uri, 0))
        }
    }

    @Test
    fun rejectBrokenXhttpExtraInsteadOfDroppingItsSettings() {
        for (scheme in listOf("vless", "trojan")) {
            for (extra in listOf("%7Bbroken", "%5B%5D", "%7B%7Dtrailing")) {
                val uri = "$scheme://demo@example.invalid:443?type=xhttp&extra=$extra"
                assertEquals(null, ShareLinkParsers.parseUri(uri, 0))
            }
        }
    }


    @Test
    fun malformedEndpointsAndPartialResponsesAreRejected() {
        val valid = "vless://id@example.org:443"
        for (invalid in listOf(
            "vless://id@example.org:70000", "hy2://pass@example.org:0",
            "hy2://pass@[::1]443", "hy2://pass@example.org:443?mport=900-800",
            "vless://id@example.org:443?path=%ZZ",
        )) {
            assertEquals(null, ShareLinkParsers.parseUri(invalid, 0))
            assertEquals(0, SubscriptionParser.parse("$valid\n$invalid").size)
        }
        assertEquals(0, SubscriptionParser.parse("""{"outbounds":[]}""").size)
        assertEquals(1, SubscriptionParser.parse("# comment\n$valid").size)
    }

    @Test
    fun hy2RangePreservedForIpv6() {
        val profile = SubscriptionParser.parse("hy2://a+b@[::1]:20000-20100").single()
        val config = JSONObject(profile.configJson)
        assertEquals("a+b", config.getString("auth"))
        assertEquals("[::1]:20000-20100", config.getString("server"))
    }

    @Test
    fun parseBase64Subscription_unpaddedUrlSafe_parsesVlessAndHysteria2() {
        val vlessReality = "vless://11111111-1111-1111-1111-111111111111@1.2.3.4:443" +
            "?encryption=none&flow=xtls-rprx-vision&type=tcp&headerType=none" +
            "&security=reality&fp=chrome&pbk=PUBKEY&sid=abcd&spx=%2F&sni=example.com#DE%20Reality"
        val vlessGrpcPcs = "vless://22222222-2222-2222-2222-222222222222@5.6.7.8:443" +
            "?encryption=none&type=grpc&serviceName=grpcSvc&mode=multi&security=tls" +
            "&fp=firefox&sni=cdn.example.com&pcs=deadbeef#NL%20gRPC"
        val hy2 = "hy2://secretPass@9.8.7.6:443?sni=hy.example.com&alpn=h3" +
            "&obfs=salamander&obfs-password=obfsPass&insecure=1&mport=20000-20500#FI%20Hy2"

        val joined = "$vlessReality\n$vlessGrpcPcs\n$hy2"
        val urlSafeUnpadded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(joined.toByteArray(StandardCharsets.UTF_8))

        val profiles = SubscriptionParser.parse(urlSafeUnpadded)
        assertEquals(3, profiles.size)

        val p0 = profiles[0]
        assertEquals(ProfileProtocol.VLESS, p0.protocol)
        assertEquals("DE Reality", p0.name)
        val json0 = JSONObject(p0.configJson)
        val stream0 = json0.getJSONArray("outbounds").getJSONObject(0).getJSONObject("streamSettings")
        assertEquals("reality", stream0.getString("security"))
        assertEquals("PUBKEY", stream0.getJSONObject("realitySettings").getString("publicKey"))
        assertEquals("/", stream0.getJSONObject("realitySettings").getString("spiderX"))

        val p1 = profiles[1]
        assertEquals(ProfileProtocol.VLESS, p1.protocol)
        assertEquals("NL gRPC", p1.name)
        val stream1 = JSONObject(p1.configJson).getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("streamSettings")
        assertEquals("grpc", stream1.getString("network"))
        assertTrue(stream1.getJSONObject("grpcSettings").getBoolean("multiMode"))
        assertEquals("deadbeef", stream1.getJSONObject("tlsSettings").getString("pinnedPeerCertSha256"))

        val p2 = profiles[2]
        assertEquals(ProfileProtocol.HYSTERIA2, p2.protocol)
        assertEquals("FI Hy2", p2.name)
        val hyJson = JSONObject(p2.configJson)
        assertEquals("9.8.7.6:443,20000-20500", hyJson.getString("server"))
        assertEquals("salamander", hyJson.getJSONObject("obfs").getString("type"))
        assertTrue(hyJson.getJSONObject("tls").getBoolean("insecure"))
    }

    @Test
    fun parseVlessXhttp_withExtraJson_preservesXhttpSettings() {
        val uri = "vless://11111111-1111-1111-1111-111111111111@10.20.30.40:443" +
            "?type=xhttp&path=%2Fapi&host=cdn.test&mode=auto&security=tls&sni=cdn.test" +
            "&extra=%7B%22scMaxEachPostBytes%22%3A1000000%7D#XHTTP"
        val profiles = SubscriptionParser.parse(uri)
        assertEquals(1, profiles.size)
        val stream = JSONObject(profiles[0].configJson)
            .getJSONArray("outbounds").getJSONObject(0).getJSONObject("streamSettings")
        assertEquals("xhttp", stream.getString("network"))
        val xhttp = stream.getJSONObject("xhttpSettings")
        assertEquals("/api", xhttp.getString("path"))
        assertEquals(1000000, xhttp.getJSONObject("extra").getInt("scMaxEachPostBytes"))
    }

    @Test
    fun parseVmessTrojanShadowsocksAndJsonArray() {
        val vmessPayload = Base64.getEncoder().encodeToString(
            """{"add":"vm.test","port":"8443","id":"uuid-1","net":"ws","path":"/ws","tls":"tls","sni":"vm.test","ps":"VMessNode"}"""
                .toByteArray(StandardCharsets.UTF_8),
        )
        val trojan = "trojan://trpass@tr.test:443?sni=tr.test&allowInsecure=1#TrojanNode"
        val ssCreds = Base64.getEncoder().withoutPadding()
            .encodeToString("aes-256-gcm:sspass".toByteArray(StandardCharsets.UTF_8))
        val ss = "ss://$ssCreds@ss.test:8388#SSNode"

        val profiles = SubscriptionParser.parse("vmess://$vmessPayload\n$trojan\n$ss")
        assertEquals(3, profiles.size)
        assertEquals(ProfileProtocol.VMESS, profiles[0].protocol)
        assertEquals("VMessNode", profiles[0].name)
        assertEquals(ProfileProtocol.TROJAN, profiles[1].protocol)
        assertEquals(ProfileProtocol.SHADOWSOCKS, profiles[2].protocol)

        val jsonArr = """[{"remarks":"J1","outbounds":[{"protocol":"vless","settings":{"vnext":[{"address":"1.1.1.1","port":443,"users":[{"id":"11111111-1111-1111-1111-111111111111","encryption":"none"}]}]}}]}]"""
        val jsonProfiles = SubscriptionParser.parse(jsonArr)
        assertEquals(1, jsonProfiles.size)
        assertEquals(ProfileProtocol.XRAY_JSON, jsonProfiles[0].protocol)
        assertEquals("J1", jsonProfiles[0].name)
        assertEquals("1.1.1.1", jsonProfiles[0].address)
        assertEquals(443, jsonProfiles[0].port)
    }

    @Test
    fun parseHeaders_extractsUserInfoAndBase64Title() {
        val titleB64 = Base64.getEncoder().encodeToString("Quattro VPN".toByteArray(StandardCharsets.UTF_8))
        val info = SubscriptionFetcher.parseHeaders(
            url = "https://example.com/sub",
            userInfoHeader = "upload=100; download=200; total=1000; expire=1798534596",
            titleHeader = "base64:$titleB64",
            updateIntervalHeader = "3",
        )
        assertEquals("Quattro VPN", info.title)
        assertEquals(100L, info.uploadBytes)
        assertEquals(200L, info.downloadBytes)
        assertEquals(1000L, info.totalBytes)
        assertEquals(1798534596L, info.expireEpochSec)
        assertEquals(3, info.updateIntervalHours)
        assertNotNull(info.url)
    }

    @Test
    fun fetchAndParse_usesDefaultUserAgentWithoutFallbackWhenValid() {
        val seenAgents = mutableListOf<String>()
        val validBody = "vless://11111111-1111-1111-1111-111111111111@1.2.3.4:443?security=tls#OK"

        val result = SubscriptionFetcher.fetchAndParse(
            url = "https://example.com/sub",
            fetcher = { url, ua ->
                seenAgents.add(ua)
                FetchedSubscription(validBody, SubscriptionInfo(url = url))
            },
        )

        assertEquals(listOf(SubscriptionFetcher.DEFAULT_USER_AGENT), seenAgents)
        assertEquals(SubscriptionFetcher.DEFAULT_USER_AGENT, result.usedUserAgent)
        assertEquals(1, result.profiles.size)
    }

    @Test
    fun fetchAndParse_retriesWithFallbackUserAgentOnHtmlResponse() {
        val seenAgents = mutableListOf<String>()
        val validBody = "hy2://pass@5.6.7.8:443?sni=hy.test#FallbackNode"

        val result = SubscriptionFetcher.fetchAndParse(
            url = "https://example.com/sub",
            fetcher = { url, ua ->
                seenAgents.add(ua)
                val body = if (ua == SubscriptionFetcher.DEFAULT_USER_AGENT) {
                    "<!DOCTYPE html><html><body>Panel Page</body></html>"
                } else {
                    validBody
                }
                FetchedSubscription(body, SubscriptionInfo(url = url))
            },
        )

        assertEquals(
            listOf(SubscriptionFetcher.DEFAULT_USER_AGENT, SubscriptionFetcher.FALLBACK_USER_AGENTS.first()),
            seenAgents,
        )
        assertEquals(SubscriptionFetcher.FALLBACK_USER_AGENTS.first(), result.usedUserAgent)
        assertEquals("FallbackNode", result.profiles.first().name)
    }

    @Test(expected = IllegalStateException::class)
    fun fetchAndParse_throwsWhenAllAttemptsReturnHtml() {
        SubscriptionFetcher.fetchAndParse(
            url = "https://example.com/sub",
            fetcher = { url, _ ->
                FetchedSubscription("<html>not a subscription</html>", SubscriptionInfo(url = url))
            },
        )
    }

    @Test
    fun parseLinks_preservesLiteralPlusInPasswordsAndKeys() {
        val vless = "vless://11111111-1111-1111-1111-111111111111@1.2.3.4:443?security=reality&pbk=AB+CD/EF=&sni=ex.com#Plus%20Key"
        val trojan = "trojan://pass+with%2Bplus@tr.test:443#Tr+Name"
        val hy2 = "hy2://hy+pass@hy.test:443?obfs=salamander&obfs-password=obfs+pw&pinSHA256=abababababababababababababababababababababababababababababababab&alpn=h3,h2&up=100&down=200#Hy+2"
        val ss = "ss://aes-256-gcm%3Ass%2Bpass%401@ss.test:8388#SS+Plus"

        val profiles = SubscriptionParser.parse("$vless\n$trojan\n$hy2\n$ss")
        assertEquals(4, profiles.size)

        val reality = JSONObject(profiles[0].configJson).getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("streamSettings").getJSONObject("realitySettings")
        assertEquals("AB+CD/EF=", reality.getString("publicKey"))
        assertEquals("Plus Key", profiles[0].name)

        val trojanPwd = JSONObject(profiles[1].configJson).getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("settings").getJSONArray("servers").getJSONObject(0).getString("password")
        assertEquals("pass+with+plus", trojanPwd)
        assertEquals("Tr+Name", profiles[1].name)

        val hyJson = JSONObject(profiles[2].configJson)
        assertEquals("hy+pass", hyJson.getString("auth"))
        assertEquals("obfs+pw", hyJson.getJSONObject("obfs").getJSONObject("salamander").getString("password"))
        assertEquals("abababababababababababababababababababababababababababababababab", hyJson.getJSONObject("tls").getString("pinSHA256"))
        assertEquals("h3", hyJson.getJSONObject("tls").getJSONArray("alpn").getString(0))
        assertEquals("100 mbps", hyJson.getJSONObject("bandwidth").getString("up"))
        assertEquals("200 mbps", hyJson.getJSONObject("bandwidth").getString("down"))

        val ssPwd = JSONObject(profiles[3].configJson).getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("settings").getJSONArray("servers").getJSONObject(0).getString("password")
        assertEquals("ss+pass@1", ssPwd)
    }

    @Test
    fun parseVmessGrpc_andVlessHttpObfs_andConvertHy2ToXray() {
        val vmessPayload = Base64.getEncoder().encodeToString(
            """{"add":"vm.grpc","port":443,"id":"uuid-2","net":"grpc","path":"myGrpcSvc","type":"multi","tls":"tls","sni":"vm.grpc","allowInsecure":"1","ps":"VMessGRPC"}"""
                .toByteArray(StandardCharsets.UTF_8),
        )
        val vlessHttp = "vless://11111111-1111-1111-1111-111111111111@2.3.4.5:80?type=tcp&headerType=http&host=cdn.a,cdn.b&path=/v1,/v2#HTTP"
        val hy2 = "hy2://pw123@9.8.7.6:443?sni=hy.test&alpn=h3&obfs=salamander&obfs-password=salpw&mport=20000-20500&up=50&down=100#HyXray"

        val profiles = SubscriptionParser.parse("vmess://$vmessPayload\n$vlessHttp\n$hy2")
        assertEquals(3, profiles.size)

        val vmStream = JSONObject(profiles[0].configJson).getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("streamSettings")
        assertEquals("myGrpcSvc", vmStream.getJSONObject("grpcSettings").getString("serviceName"))
        assertTrue(vmStream.getJSONObject("grpcSettings").getBoolean("multiMode"))
        assertFalse(vmStream.getJSONObject("tlsSettings").has("allowInsecure"))

        val tcpReq = JSONObject(profiles[1].configJson).getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("streamSettings").getJSONObject("tcpSettings").getJSONObject("header").getJSONObject("request")
        assertEquals("/v1", tcpReq.getJSONArray("path").getString(0))
        assertEquals("cdn.a", tcpReq.getJSONObject("headers").getJSONArray("Host").getString(0))

        val converted = Hysteria2XrayConverter.toXrayOutboundConfig(profiles[2].configJson).getOrThrow()
        val ob = JSONObject(converted).getJSONArray("outbounds").getJSONObject(0)
        assertEquals("hysteria", ob.getString("protocol"))
        assertEquals(2, ob.getJSONObject("settings").getInt("version"))
        assertEquals("9.8.7.6", ob.getJSONObject("settings").getString("address"))
        assertEquals(443, ob.getJSONObject("settings").getInt("port"))

        val stream = ob.getJSONObject("streamSettings")
        assertEquals("pw123", stream.getJSONObject("hysteriaSettings").getString("auth"))
        assertEquals("h3", stream.getJSONObject("tlsSettings").getJSONArray("alpn").getString(0))
        val fm = stream.getJSONObject("finalmask")
        val udp = fm.getJSONArray("udp")
        assertEquals("salamander", udp.getJSONObject(0).getString("type"))
        assertEquals("salpw", udp.getJSONObject(0).getJSONObject("settings").getString("password"))
        assertEquals("udphop", udp.getJSONObject(1).getString("type"))
        assertEquals("443,20000-20500", udp.getJSONObject(1).getJSONObject("settings").getString("remotePorts"))
        assertEquals("50 mbps", fm.getJSONObject("quicParams").getString("brutalUp"))
    }

    @Test
    fun parseVless_ignoresAllowInsecureAndSupportsVerifyPeerCertByName() {
        val uri = "vless://11111111-1111-1111-1111-111111111111@1.2.3.4:443" +
            "?security=tls&sni=cdn.test&allowInsecure=1&vcn=example.com#VcnTest"
        val profiles = SubscriptionParser.parse(uri)
        assertEquals(1, profiles.size)
        val tls = JSONObject(profiles[0].configJson).getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("streamSettings").getJSONObject("tlsSettings")
        assertFalse(tls.has("allowInsecure"))
        assertEquals("example.com", tls.getString("verifyPeerCertByName"))
    }

    @Test(expected = IllegalStateException::class)
    fun readBoundedUtf8_throwsWhenExceedingLimit() {
        val data = ByteArray(1024) { 'a'.code.toByte() }
        SubscriptionFetcher.readBoundedUtf8(ByteArrayInputStream(data), maxBytes = 512)
    }

    @Test
    fun shadowsocksWithPluginIsRejectedWhilePlainShadowsocksStillWorks() {
        val ssCreds = Base64.getEncoder().withoutPadding()
            .encodeToString("aes-256-gcm:synthetic-pass".toByteArray(StandardCharsets.UTF_8))
        val plain = "ss://$ssCreds@198.51.100.5:8388#PlainSS"
        val withPlugin = "ss://$ssCreds@198.51.100.5:8388?plugin=obfs-local%3Bobfs%3Dhttp%3Bobfs-host%3Dexample.test#PluginSS"

        assertNotNull(ShareLinkParsers.parseUri(plain, 0))
        var reason: String? = null
        val rejected = ShareLinkParsers.parseUri(withPlugin, 0) { reason = it }
        assertEquals(null, rejected)
        assertTrue("Expected safe plugin rejection reason, got: $reason", reason.orEmpty().contains("plugin", ignoreCase = true))
        assertFalse(reason.orEmpty().contains("198.51.100.5"))
        assertFalse(reason.orEmpty().contains("synthetic-pass"))
    }

    @Test
    fun fetchAndParse_doesNotSwallowCancellationExceptionOnFallback() {
        var thrown: Throwable? = null
        try {
            SubscriptionFetcher.fetchAndParse(
                url = "https://example.test/sub",
                fetcher = { url, ua ->
                    if (ua == SubscriptionFetcher.DEFAULT_USER_AGENT) {
                        FetchedSubscription("<html>not a sub</html>", SubscriptionInfo(url = url))
                    } else {
                        throw kotlinx.coroutines.CancellationException("cancelled during fallback")
                    }
                },
            )
        } catch (t: Throwable) {
            thrown = t
        }
        assertTrue(
            "Expected CancellationException, got: ${thrown?.javaClass?.name}: ${thrown?.message}",
            thrown is kotlinx.coroutines.CancellationException,
        )
    }

    @Test
    fun fetchAndParse_unusableSubscriptionGivesSafeReasonWithoutLeakingSecrets() {
        val nativeHy2Json = """{"server":"198.51.100.77:443","auth":"secret-hy2-auth","tls":{"sni":"secret.test"}}"""
        val hy2Err = runCatching {
            SubscriptionFetcher.fetchAndParse(
                url = "https://sub.example.test/hy2",
                fallbackUserAgents = emptyList(),
                fetcher = { url, _ -> FetchedSubscription(nativeHy2Json, SubscriptionInfo(url = url)) },
            )
        }.exceptionOrNull()
        assertNotNull(hy2Err)
        val hy2Msg = SubscriptionFetcher.safeUserMessage(hy2Err!!)
        assertTrue("Expected native Hy2 reason, got: $hy2Msg", hy2Msg.contains("Hysteria 2"))
        assertFalse(hy2Msg.contains("198.51.100.77"))
        assertFalse(hy2Msg.contains("secret-hy2-auth"))

        val ssCreds = Base64.getEncoder().withoutPadding()
            .encodeToString("aes-256-gcm:ss-secret-pwd".toByteArray(StandardCharsets.UTF_8))
        val pluginOnly = "ss://$ssCreds@198.51.100.88:8388?plugin=obfs-local%3Bobfs%3Dhttp#OnlyPlugin"
        val pluginErr = runCatching {
            SubscriptionFetcher.fetchAndParse(
                url = "https://sub.example.test/ss",
                fallbackUserAgents = emptyList(),
                fetcher = { url, _ -> FetchedSubscription(pluginOnly, SubscriptionInfo(url = url)) },
            )
        }.exceptionOrNull()
        assertNotNull(pluginErr)
        val pluginMsg = SubscriptionFetcher.safeUserMessage(pluginErr!!)
        assertTrue("Expected plugin reason, got: $pluginMsg", pluginMsg.contains("plugin", ignoreCase = true))
        assertFalse(pluginMsg.contains("198.51.100.88"))
        assertFalse(pluginMsg.contains("ss-secret-pwd"))

        val hostErrMsg = SubscriptionFetcher.safeUserMessage(
            java.net.UnknownHostException("Unable to resolve host \"private-sub.internal.example\": No address"),
        )
        assertFalse(hostErrMsg.contains("private-sub.internal.example"))
    }

    @Test
    fun d04_unusableXrayJsonResponseDoesNotReplaceWorkingSubscriptionAndAllowsValidFallback() {
        val subUrl = "https://sub.example.test/xray"
        val p1 = SubscriptionParser.parse("vless://11111111-1111-1111-1111-111111111111@198.51.100.1:443?security=tls#Working-1").single()
        val p2 = SubscriptionParser.parse("vless://22222222-2222-2222-2222-222222222222@198.51.100.2:443?security=tls#Working-2").single()
        val initial = com.mirage.vpn.data.SubscriptionManager.upsertUrlSubscription(
            com.mirage.vpn.data.LibraryState(emptyList(), emptyList(), null),
            FetchedSubscription("", SubscriptionInfo(url = subUrl, title = "Working", lastUpdatedMs = 100L)),
            listOf(p1, p2),
        ).first
        val group = initial.subscriptions.single()

        val brokenVlessJson = """{"remarks":"Broken","outbounds":[{"protocol":"vless","settings":{}}]}"""

        // 1. Все ответы содержат структурно непригодный VLESS JSON -> fetchAndParse падает, группа не меняется.
        val err = runCatching {
            SubscriptionFetcher.fetchAndParse(
                url = subUrl,
                fallbackUserAgents = listOf("FallbackUA/1.0"),
                fetcher = { url, _ -> FetchedSubscription(brokenVlessJson, SubscriptionInfo(url = url, lastUpdatedMs = 200L)) },
            )
        }.exceptionOrNull()
        assertNotNull("D04: broken VLESS Xray JSON must be rejected by fetchAndParse", err)

        // Даже если испорченный профиль попадёт в refreshExisting напрямую, рабочая группа остаётся нетронутой.
        val fakeBrokenProfile = p1.copy(configJson = brokenVlessJson)
        val refreshed = com.mirage.vpn.data.SubscriptionManager.refreshExisting(
            state = initial,
            original = group,
            fetched = FetchedSubscription("", SubscriptionInfo(url = subUrl, lastUpdatedMs = 200L)),
            profiles = listOf(fakeBrokenProfile),
        )
        assertEquals(null, refreshed)
        assertEquals(listOf(p1.configJson, p2.configJson), initial.profiles.map { it.configJson })

        // 2. Ложный непустой первичный ответ (сломанный VLESS JSON) -> переход на корректный fallback.
        val validFallbackBody = "vless://33333333-3333-3333-3333-333333333333@198.51.100.3:443?security=tls#Fallback-OK"
        val fetched = SubscriptionFetcher.fetchAndParse(
            url = subUrl,
            fallbackUserAgents = listOf("FallbackUA/1.0"),
            fetcher = { url, ua ->
                val body = if (ua == SubscriptionFetcher.DEFAULT_USER_AGENT) brokenVlessJson else validFallbackBody
                FetchedSubscription(body, SubscriptionInfo(url = url, lastUpdatedMs = 300L))
            },
        )
        assertEquals("FallbackUA/1.0", fetched.usedUserAgent)
        assertEquals(1, fetched.profiles.size)
        assertEquals("Fallback-OK", fetched.profiles.single().name)
    }

    @Test
    fun d04_jsonArrayMixedAndInvalidEntriesReportAccurateCountsAndRejectSilentlyBrokenGroup() {
        val validObj = """{"remarks":"OK","outbounds":[{"tag":"direct","protocol":"freedom"},{"tag":"main","protocol":"vless","settings":{"vnext":[{"address":"198.51.100.10","port":443,"users":[{"id":"11111111-1111-1111-1111-111111111111"}]}]}}]}"""
        val missingUsers = """{"remarks":"NoUsers","outbounds":[{"protocol":"vless","settings":{"vnext":[{"address":"198.51.100.11","port":443}]}}]}"""
        val nativeHy2 = """{"server":"198.51.100.12:443","auth":"secret-token","tls":{"sni":"hy2.test"}}"""

        // Валидный массив с auxiliary outbound в начале извлекает адрес/порт из primary outbound.
        val okReport = SubscriptionParser.parseDetailed("[$validObj]")
        assertEquals(1, okReport.profiles.size)
        assertEquals("198.51.100.10", okReport.profiles.single().address)
        assertEquals(443, okReport.profiles.single().port)

        // Смешанный массив не скрывает точное число отклонённых и не отдаёт частичный список для молчаливой замены.
        val mixedReport = SubscriptionParser.parseDetailed("[$validObj,$missingUsers,$nativeHy2]")
        assertTrue(mixedReport.profiles.isEmpty())
        assertEquals(1, mixedReport.invalidCount)
        assertEquals(1, mixedReport.unsupportedCount)
        assertNotNull(mixedReport.firstReason)
        assertFalse(mixedReport.firstReason.orEmpty().contains("secret-token"))
    }

    @Test
    fun d05_shadowsocksPluginCannotBeBypassedByDuplicateEmptyQueryParamAndQueryPreservesMeaningfulValues() {
        val ssCreds = Base64.getEncoder().withoutPadding()
            .encodeToString("aes-256-gcm:synthetic-pass".toByteArray(StandardCharsets.UTF_8))

        val rejectedUris = listOf(
            "ss://$ssCreds@198.51.100.5:8388?plugin=obfs-local%3Bobfs%3Dhttp&plugin=#Bypass1",
            "ss://$ssCreds@198.51.100.5:8388?plugin=&plugin=obfs-local%3Bobfs%3Dhttp#Bypass2",
            "ss://$ssCreds@198.51.100.5:8388?PLUGIN=obfs-local%3Bobfs%3Dhttp&plugin=#Bypass3",
            "ss://$ssCreds@198.51.100.5:8388?plugin=&PLUGIN=obfs-local%3Bobfs%3Dhttp#Bypass4",
        )
        for (uri in rejectedUris) {
            var reason: String? = null
            val parsed = ShareLinkParsers.parseUri(uri, 0) { reason = it }
            assertEquals("D05: SS with plugin must be rejected: $uri", null, parsed)
            assertEquals(ShareLinkParsers.UNSUPPORTED_SS_PLUGIN_REASON, reason)
        }

        // Поддерживаемые формы без плагина сохраняются.
        val acceptedUris = listOf(
            "ss://$ssCreds@198.51.100.5:8388#Plain",
            "ss://$ssCreds@198.51.100.5:8388?plugin=#EmptyPlugin",
            "ss://$ssCreds@198.51.100.5:8388?plugin=&other=1#EmptyPluginWithOther",
        )
        for (uri in acceptedUris) {
            assertNotNull("Expected plain/empty-plugin SS to be accepted: $uri", ShareLinkParsers.parseUri(uri, 0))
        }

        // Повтор параметра с пустым значением не затирает значимый sni в VLESS.
        val vlessDup = "vless://11111111-1111-1111-1111-111111111111@198.51.100.6:443?security=tls&sni=keep.example.test&sni=#DupSni"
        val vless = ShareLinkParsers.parseUri(vlessDup, 0)
        assertNotNull(vless)
        val sni = JSONObject(vless!!.configJson)
            .getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("streamSettings").getJSONObject("tlsSettings")
            .getString("serverName")
        assertEquals("keep.example.test", sni)
    }
}
