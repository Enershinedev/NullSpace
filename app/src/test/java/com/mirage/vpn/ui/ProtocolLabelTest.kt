package com.mirage.vpn.ui

import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.parser.ShareLinkParsers
import org.junit.Assert.assertEquals
import org.junit.Test

class ProtocolLabelTest {
    private fun displayText(type: ProfileProtocol, config: String) =
        protocolLabel(type, config).text.replace('\u00a0', ' ')

    @Test
    fun showsPrimaryProxyInsteadOfAuxiliaryOutboundOrJsonPlaceholder() {
        val config = """{"outbounds":[
            {"protocol":"freedom","tag":"direct"},
            {"protocol":"hysteria","settings":{"version":2,"auth":"private"},
             "streamSettings":{"network":"hysteria","security":"tls"}},
            {"protocol":"vless"}
        ]}"""
        assertEquals("Hysteria2 · HYSTERIA · TLS · JSON", displayText(ProfileProtocol.XRAY_JSON, config))
    }

    @Test
    fun shareLinksUseTheirActualTransportAndDoNotGetJsonBadge() {
        val links = mapOf(
            "vless://11111111-1111-4111-8111-111111111111@example.org:443?type=grpc&security=reality" to
                "VLESS · GRPC · REALITY",
            "trojan://demo@example.org:443?type=ws" to "Trojan · WS · TLS",
            "hy2://demo@example.org:443" to "Hysteria2 · HYSTERIA · TLS",
        )
        for ((link, expected) in links) {
            val profile = requireNotNull(ShareLinkParsers.parseUri(link, 0))
            assertEquals(expected, displayText(profile.protocol, profile.configJson))
        }
    }

    @Test
    fun handlesDefaultsWithoutInventingTlsOrTcpForWireGuard() {
        val cases = mapOf(
            "shadowsocks" to "Shadowsocks · TCP", "vmess" to "VMess · TCP",
            "http" to "HTTP · TCP", "socks" to "SOCKS · TCP", "wireguard" to "WireGuard",
        )
        for ((protocol, expected) in cases) {
            val config = """{"outbounds":[{"protocol":"$protocol"}]}"""
            assertEquals("$expected · JSON", displayText(ProfileProtocol.XRAY_JSON, config))
        }
    }

    @Test
    fun malformedAndUnknownValuesNeverBecomeDisplayText() {
        val config = """{"outbounds":[{"protocol":"vless",
            "streamSettings":{"network":"private","security":"private"}}]}"""
        assertEquals("VLESS · JSON", displayText(ProfileProtocol.XRAY_JSON, config))
        assertEquals("Xray JSON", displayText(ProfileProtocol.XRAY_JSON, "invalid"))
        assertEquals("VMess", displayText(ProfileProtocol.VMESS, "{}"))
    }
}
