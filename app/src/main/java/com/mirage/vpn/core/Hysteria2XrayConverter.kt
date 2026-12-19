package com.mirage.vpn.core

import com.mirage.vpn.parser.Hy2Config
import org.json.JSONArray
import org.json.JSONObject

object Hysteria2XrayConverter {

    fun toXrayOutboundConfig(hy2ConfigJson: String): Result<String> = runCatching {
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
            require(obfs.optString("type").equals("salamander", ignoreCase = true)) {
                "Этот obfs требует нативную Hysteria 2"
            }
            val salamanderPw = obfs.optJSONObject("salamander")?.optString("password").orEmpty()
            if (salamanderPw.isNotEmpty()) {
                udpMasks.put(
                    JSONObject()
                        .put("type", "salamander")
                        .put("settings", JSONObject().put("password", salamanderPw)),
                )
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
