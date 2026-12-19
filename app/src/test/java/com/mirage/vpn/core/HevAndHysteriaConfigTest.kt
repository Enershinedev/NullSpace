package com.mirage.vpn.core

import com.mirage.vpn.data.SocksCredentials
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HevAndHysteriaConfigTest {

    @Test
    fun hevYaml_ipv4Only_setsMtu1240AndUdp() {
        val yaml = HevConfigGenerator.buildYaml(mtu = 1240, socksPort = 10808, ipv6Enabled = false)
        assertTrue(yaml.contains("mtu: 1240"))
        assertTrue(yaml.contains("port: 10808"))
        assertTrue(yaml.contains("udp: 'udp'"))
        assertTrue(yaml.contains("udp-new-timeout: 10000"))
        assertTrue(yaml.contains("tcp-buffer-size: 131072"))
        assertTrue(yaml.contains("limit-nofile: 65535"))
        assertFalse(yaml.contains("ipv6:"))
        assertFalse(yaml.contains("username:"))
    }

    @Test
    fun hevYaml_withIpv6AndAuth_includesCredentialsAndIpv6Address() {
        val yaml = HevConfigGenerator.buildYaml(
            mtu = 1280,
            socksPort = 10809,
            ipv6Enabled = true,
            socksUser = "ns_user",
            socksPassword = "ns_password",
        )
        assertTrue(yaml.contains("mtu: 1280"))
        assertTrue(yaml.contains("ipv6: 'fc00::1'"))
        assertTrue(yaml.contains("username: 'ns_user'"))
        assertTrue(yaml.contains("password: 'ns_password'"))
    }

    @Test
    fun hysteria2PrepareConfig_injectsSocksAuthAndStripsAlpn() {
        val prepared = Hysteria2ConfigHelper.prepareConfig(
            rawConfigJson = """{"server":"1.2.3.4:443","auth":"pw","tls":{"sni":"ex.com","alpn":["h3"]}}""",
            socksPort = 10809,
            socksAuth = SocksCredentials(10809, "u1", "p1"),
        )
        val json = JSONObject(prepared)
        assertTrue(json.getBoolean("lazy"))
        assertFalse(json.getJSONObject("tls").has("alpn"))
        val socks = json.getJSONObject("socks5")
        assertEquals("127.0.0.1:10809", socks.getString("listen"))
        assertFalse(socks.getBoolean("disableUDP"))
        assertEquals("u1", socks.getString("username"))
        assertEquals("p1", socks.getString("password"))
    }

    @Test
    fun hysteria2XrayConverter_insecureWithoutPinFailsForNativeFallback() {
        val hyCfg = """{"server":"1.2.3.4:443","auth":"pw","tls":{"sni":"ex.com","insecure":true}}"""
        val res = Hysteria2XrayConverter.toXrayOutboundConfig(hyCfg)
        assertTrue(res.isFailure)
    }

    @Test
    fun hysteria2XrayConverter_insecureWithPinSucceedsWithoutAllowInsecure() {
        val hyCfg = """{"server":"1.2.3.4:443","auth":"pw","tls":{"sni":"ex.com","insecure":true,"pinSHA256":"abababababababababababababababababababababababababababababababab"}}"""
        val res = Hysteria2XrayConverter.toXrayOutboundConfig(hyCfg)
        assertTrue(res.isSuccess)
        val tls = JSONObject(res.getOrThrow())
            .getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("streamSettings").getJSONObject("tlsSettings")
        assertEquals("abababababababababababababababababababababababababababababababab", tls.getString("pinnedPeerCertSha256"))
        assertFalse(tls.has("allowInsecure"))
    }

    @Test
    fun hysteria2XrayConverter_standardConfigDoesNotEmitAllowInsecure_andAddsMobileQuicParams() {
        val hyCfg = """{"server":"1.2.3.4:443","auth":"pw","tls":{"sni":"ex.com","insecure":false}}"""
        val res = Hysteria2XrayConverter.toXrayOutboundConfig(hyCfg)
        assertTrue(res.isSuccess)
        val stream = JSONObject(res.getOrThrow())
            .getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("streamSettings")
        val tls = stream.getJSONObject("tlsSettings")
        assertFalse(tls.has("allowInsecure"))

        val quicParams = stream.getJSONObject("finalmask").getJSONObject("quicParams")
        assertEquals("bbr", quicParams.getString("congestion"))
        assertEquals(10, quicParams.getInt("keepAlivePeriod"))
        assertEquals(60, quicParams.getInt("maxIdleTimeout"))
        assertTrue(quicParams.getBoolean("disablePathMTUDiscovery"))
        assertEquals(4_194_304, quicParams.getInt("initStreamReceiveWindow"))
        assertEquals(8_388_608, quicParams.getInt("maxStreamReceiveWindow"))
        assertEquals(10_485_760, quicParams.getInt("initConnectionReceiveWindow"))
        assertEquals(20_971_520, quicParams.getInt("maxConnectionReceiveWindow"))
    }

    @Test
    fun hysteria2XrayConverter_withBandwidth_usesBrutalAndKeepsKeepAlive() {
        val hyCfg = """{"server":"1.2.3.4:443","auth":"pw","bandwidth":{"up":"50 mbps","down":"100 mbps"},"tls":{"sni":"ex.com"}}"""
        val res = Hysteria2XrayConverter.toXrayOutboundConfig(hyCfg)
        assertTrue(res.isSuccess)
        val quicParams = JSONObject(res.getOrThrow())
            .getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("streamSettings")
            .getJSONObject("finalmask")
            .getJSONObject("quicParams")
        assertEquals("brutal", quicParams.getString("congestion"))
        assertEquals("50 mbps", quicParams.getString("brutalUp"))
        assertEquals("100 mbps", quicParams.getString("brutalDown"))
        assertEquals(10, quicParams.getInt("keepAlivePeriod"))
        assertTrue(quicParams.getBoolean("disablePathMTUDiscovery"))
    }
}
