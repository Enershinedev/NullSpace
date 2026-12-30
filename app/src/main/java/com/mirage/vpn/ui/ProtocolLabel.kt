package com.mirage.vpn.ui

import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.sp
import com.mirage.vpn.data.LibraryJsonCodec
import com.mirage.vpn.data.ProfileConfigCache
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.parser.XrayConfigSanitizer
import org.json.JSONException

@Composable
internal fun ProtocolLabel(profile: VpnProfile) {
    val label = remember(profile.protocol, profile.configJson) {
        protocolLabel(profile.protocol, profile.configJson)
    }
    Text(
        label,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.sp,
        style = LocalTextStyle.current.copy(lineBreak = LineBreak.Heading),
    )
}

// Only display known labels. Arbitrary settings and credentials must never become UI text.
private val protocols = mapOf(
    "vless" to "VLESS", "vmess" to "VMess", "trojan" to "Trojan",
    "shadowsocks" to "Shadowsocks", "hysteria" to "Hysteria2",
    "socks" to "SOCKS", "http" to "HTTP", "wireguard" to "WireGuard",
)
private val transports = setOf(
    "tcp", "raw", "ws", "grpc", "http", "h2", "httpupgrade", "xhttp", "splithttp",
    "quic", "kcp", "mkcp", "hysteria",
)

private val protocolLabelCache = ProfileConfigCache<AnnotatedString>()

internal fun protocolLabel(type: ProfileProtocol, config: String): AnnotatedString =
    protocolLabelCache.getOrCompute(type, config) { computeProtocolLabel(type, config) }

private fun computeProtocolLabel(type: ProfileProtocol, config: String): AnnotatedString {
    if (type == ProfileProtocol.HYSTERIA2) {
        val parsed = runCatching { LibraryJsonCodec.readJsonObject(config) }.getOrNull()
        val hasServer = parsed != null && parsed.optString("server").isNotBlank()
        return if (hasServer) label("Hysteria2", "HYSTERIA", "TLS") else label("Hysteria2")
    }
    val fallback = if (type == ProfileProtocol.SHADOWSOCKS) "Shadowsocks" else type.displayName
    val root = try {
        LibraryJsonCodec.readJsonObject(config)
    } catch (_: JSONException) {
        return label(fallback)
    }
    if (type == ProfileProtocol.XRAY_JSON && !root.has("outbounds") && root.optString("server").isNotBlank()) {
        return label("Hysteria2", "HYSTERIA", "TLS", json = true)
    }
    val proxy = try {
        XrayConfigSanitizer.inspectOutbounds(root).primary
    } catch (_: JSONException) {
        return label(fallback)
    } catch (_: IllegalArgumentException) {
        return label(fallback)
    }
    val protocol = proxy.optString("protocol").trim().lowercase()
    val name = protocols[protocol] ?: return label(fallback)
    val stream = proxy.optJSONObject("streamSettings")
    val network = stream?.optString("network").orEmpty().trim().lowercase().ifEmpty {
        when (protocol) {
            "wireguard" -> ""
            "hysteria" -> "hysteria"
            else -> "tcp"
        }
    }
    val security = stream?.optString("security").orEmpty().trim().lowercase()
    return label(
        name,
        network.takeIf { it in transports }?.uppercase(),
        security.takeIf { it == "tls" || it == "reality" }?.uppercase(),
        json = type == ProfileProtocol.XRAY_JSON,
    )
}

// Only allowlisted display tokens enter this small, shared set of styled strings.
private data class LabelParts(val name: String, val network: String?, val security: String?, val json: Boolean)
private val styledLabels = java.util.concurrent.ConcurrentHashMap<LabelParts, AnnotatedString>()

private fun label(name: String, network: String? = null, security: String? = null, json: Boolean = false) =
    styledLabels.computeIfAbsent(LabelParts(name, network, security, json)) { it.render() }

private fun LabelParts.render() = buildAnnotatedString {
    fun part(text: String, color: Color) {
        if (length > 0) withStyle(SpanStyle(color = NullSpacePalette.TextMuted)) { append("\u00a0· ") }
        withStyle(SpanStyle(color = color)) { append(text) }
    }
    part(name, NullSpacePalette.FavoriteGold)
    network?.let { part(it, NullSpacePalette.TextSecondary) }
    security?.let { part(it, ProfileStyle.mint) }
    if (json) part("JSON", NullSpacePalette.FavoriteGold)
}
