package com.mirage.vpn.core

import com.mirage.vpn.parser.Hy2Config
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets

object Hysteria2XrayConverter {
    internal const val GECKO_DEFAULT_MIN_PACKET_SIZE = 512
    internal const val GECKO_DEFAULT_MAX_PACKET_SIZE = 1200
    internal const val GECKO_DEFAULT_PACKET_SIZE = "512-1200"

    /**
     * Checks whether a native Hy2 JSON config satisfies strict E5 constraints for Xray Hy2 Gecko:
     * single port, obfs.type == "gecko" with >= 4 UTF-8 byte password and default packet sizes (512/1200),
     * no insecure, no pinSHA256, no ECH, no custom ALPN, and no custom QUIC parameters.
     */
    internal fun isEligibleForGeckoXray(root: JSONObject): Boolean {
        val copy = runCatching { JSONObject(root.toString()) }.getOrNull() ?: return false
        val endpoint = runCatching { Hy2Config.normalize(copy) }.getOrNull() ?: return false
        if (endpoint.hopping) return false
        if (copy.has("quic")) return false

        val tlsIn = copy.optJSONObject("tls")
        if (tlsIn != null) {
            if (tlsIn.optBoolean("insecure", false)) return false
            if (tlsIn.optString("pinSHA256").trim().isNotEmpty()) return false
            if (tlsIn.optString("ech").isNotEmpty()) return false
            val alpn = tlsIn.optJSONArray("alpn")
            if (alpn != null && alpn.length() > 0) return false
        }

        val obfs = copy.optJSONObject("obfs") ?: return false
        if (!obfs.optString("type").equals("gecko", ignoreCase = true)) return false
        val gecko = obfs.optJSONObject("gecko") ?: return false
        val password = gecko.optString("password")
        if (password.toByteArray(StandardCharsets.UTF_8).size < 4) return false

        if (gecko.has("minPacketSize") && gecko.optInt("minPacketSize", -1) != GECKO_DEFAULT_MIN_PACKET_SIZE) {
            return false
        }
        if (gecko.has("maxPacketSize") && gecko.optInt("maxPacketSize", -1) != GECKO_DEFAULT_MAX_PACKET_SIZE) {
            return false
        }
        return true
    }

    /**
     * Checks whether a native Hy2 JSON config is eligible for E5b (`HY2_NO_PARROT`):
     * no obfs or Salamander only (no Gecko, no ECH), and `quic.disableChromeParrot` is not already set.
     */
    internal fun isEligibleForHy2NoParrot(root: JSONObject): Boolean {
        val copy = runCatching { JSONObject(root.toString()) }.getOrNull() ?: return false
        runCatching { Hy2Config.normalize(copy) }.getOrNull() ?: return false
        val tlsIn = copy.optJSONObject("tls")
        if (tlsIn?.optString("ech").orEmpty().isNotEmpty()) return false
        val obfs = copy.optJSONObject("obfs")
        if (obfs != null && !obfs.optString("type").equals("salamander", ignoreCase = true)) {
            return false
        }
        val quic = copy.optJSONObject("quic")
        if (quic != null && quic.has("disableChromeParrot")) return false
        return true
    }

    fun toXrayOutboundConfig(
        hy2ConfigJson: String,
        allowGecko: Boolean = false,
        disableChromeParrot: Boolean = false,
    ): Result<String> = runCatching {
        val root = JSONObject(hy2ConfigJson)
        val endpoint = Hy2Config.normalize(root)

        val outboundSettings = JSONObject()
            .put("version", 2)
            .put("address", endpoint.host)
            .put("port", endpoint.port)

        val tlsIn = root.optJSONObject("tls")
        require(tlsIn?.optString("ech").isNullOrEmpty()) { "Для ECH Hysteria 2 требуется нативное ядро" }
        val tlsSettings = JSONObject()
        val sni = tlsIn?.optString("sni").orEmpty().trim()
        if (sni.isNotEmpty()) {
            tlsSettings.put("serverName", sni)
        }
        val insecure = tlsIn?.optBoolean("insecure", false) == true
        val pinSha256 = tlsIn?.optString("pinSHA256").orEmpty().trim()
        if (insecure && pinSha256.isEmpty()) {
            throw IllegalArgumentException("Hysteria 2 с insecure=1 без pinSHA256 требует нативный бинарник (Xray v26 удалил allowInsecure)")
        }
        if (pinSha256.isNotEmpty()) {
            tlsSettings.put("pinnedPeerCertSha256", pinSha256)
        }
        val alpnIn = tlsIn?.optJSONArray("alpn")
        val alpnOut = if (alpnIn != null && alpnIn.length() > 0) {
            alpnIn
        } else {
            JSONArray().put("h3")
        }
        tlsSettings.put("alpn", alpnOut)

        val hysteriaSettings = JSONObject()
            .put("version", 2)
            .put("auth", root.optString("auth"))

        val udpMasks = JSONArray()
        val obfs = root.optJSONObject("obfs")
        if (obfs != null) {
            val obfsType = obfs.optString("type")
            when {
                obfsType.equals("salamander", ignoreCase = true) -> {
                    val salamanderPw = obfs.optJSONObject("salamander")?.optString("password").orEmpty()
                    if (salamanderPw.isNotEmpty()) {
                        udpMasks.put(
                            JSONObject()
                                .put("type", "salamander")
                                .put("settings", JSONObject().put("password", salamanderPw)),
                        )
                    }
                }
                obfsType.equals("gecko", ignoreCase = true) && allowGecko -> {
                    require(isEligibleForGeckoXray(root)) {
                        "Профиль Gecko не соответствует ограничениям Xray Hy2 (E5)"
                    }
                    val geckoPw = obfs.optJSONObject("gecko")?.optString("password").orEmpty()
                    udpMasks.put(
                        JSONObject()
                            .put("type", "salamander")
                            .put(
                                "settings",
                                JSONObject()
                                    .put("password", geckoPw)
                                    .put("packetSize", GECKO_DEFAULT_PACKET_SIZE),
                            ),
                    )
                }
                else -> {
                    throw IllegalArgumentException("Этот obfs требует нативную Hysteria 2")
                }
            }
        }
        if (endpoint.hopping) {
            udpMasks.put(
                JSONObject()
                    .put("type", "udphop")
                    .put(
                        "settings",
                        JSONObject()
                            .put("mode", "intervalRemote")
                            .put("remotePorts", endpoint.ports)
                            .put("interval", 30),
                    ),
            )
        }

        val bw = root.optJSONObject("bandwidth")
        val up = bw?.optString("up").orEmpty().trim()
        val down = bw?.optString("down").orEmpty().trim()
        val quicParams = JSONObject().apply {
            if (up.isNotEmpty() || down.isNotEmpty()) {
                put("congestion", "brutal")
                if (up.isNotEmpty()) put("brutalUp", up)
                if (down.isNotEmpty()) put("brutalDown", down)
            } else {
                put("congestion", "bbr")
            }
            put("initStreamReceiveWindow", 4_194_304)
            put("maxStreamReceiveWindow", 8_388_608)
            put("initConnectionReceiveWindow", 10_485_760)
            put("maxConnectionReceiveWindow", 20_971_520)
            put("maxIdleTimeout", 60)
            put("keepAlivePeriod", 10)
            put("disablePathMTUDiscovery", true)
            if (disableChromeParrot) {
                put("disableChromeParrot", true)
            }
        }

        val streamSettings = JSONObject()
            .put("network", "hysteria")
            .put("security", "tls")
            .put("tlsSettings", tlsSettings)
            .put("hysteriaSettings", hysteriaSettings)

        val finalmask = JSONObject().put("quicParams", quicParams)
        if (udpMasks.length() > 0) {
            finalmask.put("udp", udpMasks)
        }
        streamSettings.put("finalmask", finalmask)

        val outbound = JSONObject()
            .put("tag", "proxy")
            .put("protocol", "hysteria")
            .put("settings", outboundSettings)
            .put("streamSettings", streamSettings)

        JSONObject()
            .put("outbounds", JSONArray().put(outbound))
            .toString()
    }
}
