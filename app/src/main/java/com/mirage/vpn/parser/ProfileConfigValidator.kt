package com.mirage.vpn.parser

import com.mirage.vpn.core.Hysteria2XrayConverter
import com.mirage.vpn.data.LibraryJsonCodec
import com.mirage.vpn.data.ProfileProtocol
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure structural validator for profile configurations during backup export/import.
 * Reuses the same outbound selection rules as [XrayConfigSanitizer] and [Hy2Config.normalize]
 * without mutating the caller's strings or launching any engine/network/process.
 */
internal object ProfileConfigValidator {

    private const val CAT_CORRUPT = "повреждена конфигурация подключения"
    private const val CAT_MISSING = "отсутствует обязательный узел конфигурации"
    private const val CAT_PORT = "недопустимый порт конфигурации"
    private const val CAT_PROTOCOL = "несовместимый протокол конфигурации"
    private const val CAT_OUTBOUND_REF = "отсутствует целевое исходящее подключение"

    fun validate(
        protocol: ProfileProtocol,
        configJson: String,
        label: String,
    ) {
        val root = runCatching { LibraryJsonCodec.readJsonObject(configJson) }.getOrNull()
            ?: fail(label, CAT_CORRUPT)

        when (protocol) {
            ProfileProtocol.HYSTERIA2 -> validateHysteria2(root, label)
            ProfileProtocol.VLESS -> validateTypedXray(root, "vless", label)
            ProfileProtocol.VMESS -> validateTypedXray(root, "vmess", label)
            ProfileProtocol.TROJAN -> validateTypedXray(root, "trojan", label)
            ProfileProtocol.SHADOWSOCKS -> validateTypedXray(root, "shadowsocks", label)
            ProfileProtocol.XRAY_JSON -> validateXrayJson(root, configJson, label)
        }
    }

    private fun validateHysteria2(root: JSONObject, label: String) {
        if (!root.has("server")) {
            if (root.has("outbounds")) fail(label, CAT_PROTOCOL)
            fail(label, CAT_MISSING)
        }
        val server = root.opt("server") as? String
        if (server == null || server.isBlank()) fail(label, CAT_CORRUPT)

        if (root.has("mport") && !root.isNull("mport")) {
            val mport = root.opt("mport")
            if (mport !is String && mport !is Int && mport !is Long) fail(label, CAT_CORRUPT)
        }
        if (root.has("auth") && !root.isNull("auth") && root.opt("auth") !is String) {
            fail(label, CAT_CORRUPT)
        }
        if (root.has("lazy") && !root.isNull("lazy") && root.opt("lazy") !is Boolean) {
            fail(label, CAT_CORRUPT)
        }
        if (root.has("tls") && !root.isNull("tls")) {
            val tls = root.opt("tls") as? JSONObject ?: fail(label, CAT_CORRUPT)
            if (tls.has("sni") && !tls.isNull("sni") && tls.opt("sni") !is String) fail(label, CAT_CORRUPT)
            if (tls.has("insecure") && !tls.isNull("insecure") && tls.opt("insecure") !is Boolean) fail(label, CAT_CORRUPT)
            if (tls.has("ech") && !tls.isNull("ech") && tls.opt("ech") !is String) fail(label, CAT_CORRUPT)
            if (tls.has("pinSHA256") && !tls.isNull("pinSHA256") && tls.opt("pinSHA256") !is String) fail(label, CAT_CORRUPT)
            if (tls.has("alpn") && !tls.isNull("alpn")) {
                val alpn = tls.opt("alpn") as? JSONArray ?: fail(label, CAT_CORRUPT)
                for (i in 0 until alpn.length()) {
                    val item = alpn.opt(i) as? String
                    if (item == null || item.isBlank()) fail(label, CAT_CORRUPT)
                }
            }
        }
        if (root.has("obfs") && !root.isNull("obfs")) {
            val obfs = root.opt("obfs") as? JSONObject ?: fail(label, CAT_CORRUPT)
            val type = (obfs.opt("type") as? String)?.trim()?.lowercase()
            if (type.isNullOrEmpty()) fail(label, CAT_CORRUPT)
            if (type == "salamander" || type == "gecko") {
                val sub = obfs.opt(type) as? JSONObject ?: fail(label, CAT_MISSING)
                val pw = sub.opt("password") as? String
                if (pw == null || pw.isBlank()) fail(label, CAT_MISSING)
            }
        }
        if (root.has("bandwidth") && !root.isNull("bandwidth")) {
            val bw = root.opt("bandwidth") as? JSONObject ?: fail(label, CAT_CORRUPT)
            for (key in listOf("up", "down")) {
                if (bw.has(key) && !bw.isNull(key) && bw.opt(key) !is String) fail(label, CAT_CORRUPT)
            }
        }
        if (root.has("quic") && !root.isNull("quic") && root.opt("quic") !is JSONObject) {
            fail(label, CAT_CORRUPT)
        }

        try {
            Hy2Config.normalize(root)
        } catch (e: Exception) {
            val msg = e.message.orEmpty().lowercase()
            if ("порт" in msg) fail(label, CAT_PORT)
            fail(label, CAT_CORRUPT)
        }
    }

    private fun validateTypedXray(root: JSONObject, expectedProtocol: String, label: String) {
        if (!root.has("outbounds")) {
            if (root.has("server")) fail(label, CAT_PROTOCOL)
            fail(label, CAT_MISSING)
        }
        val inspected = inspectXrayOutbounds(root, label)
        val primaryProtocol = inspected.primary.getString("protocol").trim().lowercase()
        if (primaryProtocol != expectedProtocol) fail(label, CAT_PROTOCOL)
        validateKnownOutboundSettings(inspected.primary, primaryProtocol, label)
    }

    private fun validateXrayJson(root: JSONObject, rawConfigJson: String, label: String) {
        if (!root.has("outbounds") && root.has("server")) {
            validateHysteria2(root, label)
            if (Hysteria2XrayConverter.toXrayOutboundConfig(rawConfigJson).isFailure) {
                fail(label, CAT_PROTOCOL)
            }
            return
        }
        if (!root.has("outbounds")) fail(label, CAT_MISSING)
        val inspected = inspectXrayOutbounds(root, label)
        val primaryProtocol = inspected.primary.getString("protocol").trim().lowercase()
        when (primaryProtocol) {
            "vless", "vmess", "trojan", "shadowsocks", "hysteria", "socks", "http", "wireguard" -> {
                validateKnownOutboundSettings(inspected.primary, primaryProtocol, label)
            }
        }
    }

    private fun inspectXrayOutbounds(root: JSONObject, label: String): XrayConfigSanitizer.InspectedOutbounds {
        val rawOutbounds = root.opt("outbounds")
        if (rawOutbounds !is JSONArray) fail(label, CAT_CORRUPT)
        if (rawOutbounds.length() == 0) fail(label, CAT_MISSING)

        val inspected = try {
            XrayConfigSanitizer.inspectOutbounds(root, strictEntries = true)
        } catch (e: Exception) {
            val msg = e.message.orEmpty().lowercase()
            if ("отсутствует" in msg) fail(label, CAT_MISSING)
            fail(label, CAT_CORRUPT)
        }

        // Direct and block are always present after XrayConfigSanitizer.sanitize.
        val availableTags = inspected.tags + setOf("direct", "block")

        for (ob in inspected.retained) {
            if (ob.has("settings") && !ob.isNull("settings") && ob.opt("settings") !is JSONObject) {
                fail(label, CAT_CORRUPT)
            }
            if (ob.has("streamSettings") && !ob.isNull("streamSettings")) {
                val stream = ob.opt("streamSettings") as? JSONObject ?: fail(label, CAT_CORRUPT)
                if (stream.has("sockopt") && !stream.isNull("sockopt")) {
                    val sockopt = stream.opt("sockopt") as? JSONObject ?: fail(label, CAT_CORRUPT)
                    if (sockopt.has("dialerProxy") && !sockopt.isNull("dialerProxy")) {
                        val ref = sockopt.opt("dialerProxy") as? String ?: fail(label, CAT_CORRUPT)
                        if (ref.isNotBlank() && ref !in availableTags) fail(label, CAT_OUTBOUND_REF)
                    }
                }
            }
            if (ob.has("proxySettings") && !ob.isNull("proxySettings")) {
                val proxySettings = ob.opt("proxySettings") as? JSONObject ?: fail(label, CAT_CORRUPT)
                if (proxySettings.has("tag") && !proxySettings.isNull("tag")) {
                    val ref = proxySettings.opt("tag") as? String ?: fail(label, CAT_CORRUPT)
                    if (ref.isNotBlank() && ref !in availableTags) fail(label, CAT_OUTBOUND_REF)
                }
            }
        }
        return inspected
    }

    private fun validateKnownOutboundSettings(outbound: JSONObject, protocol: String, label: String) {
        val settings = outbound.opt("settings") as? JSONObject
            ?: if (outbound.has("settings")) fail(label, CAT_CORRUPT) else fail(label, CAT_MISSING)

        when (protocol) {
            "vless", "vmess" -> {
                if (settings.has("vnext")) {
                    val vnext = nonEmptyObjectArray(settings, "vnext", label)
                    for (entry in vnext) {
                        requireNonBlankString(entry, "address", label)
                        requirePort(entry, "port", label)
                        val users = nonEmptyObjectArray(entry, "users", label)
                        for (user in users) {
                            requireNonBlankString(user, "id", label)
                        }
                    }
                } else if (settings.has("address")) {
                    requireNonBlankString(settings, "address", label)
                    requirePort(settings, "port", label)
                    requireNonBlankString(settings, "id", label)
                } else {
                    fail(label, CAT_MISSING)
                }
            }

            "trojan" -> {
                if (settings.has("servers")) {
                    val servers = nonEmptyObjectArray(settings, "servers", label)
                    for (entry in servers) {
                        requireNonBlankString(entry, "address", label)
                        requirePort(entry, "port", label)
                        requireNonBlankString(entry, "password", label)
                    }
                } else if (settings.has("address")) {
                    requireNonBlankString(settings, "address", label)
                    requirePort(settings, "port", label)
                    requireNonBlankString(settings, "password", label)
                } else {
                    fail(label, CAT_MISSING)
                }
            }

            "shadowsocks" -> {
                if (settings.has("servers")) {
                    val servers = nonEmptyObjectArray(settings, "servers", label)
                    for (entry in servers) {
                        requireNonBlankString(entry, "address", label)
                        requirePort(entry, "port", label)
                        val method = requireNonBlankString(entry, "method", label)
                        requireShadowsocksPassword(entry, method, label)
                    }
                } else if (settings.has("address")) {
                    requireNonBlankString(settings, "address", label)
                    requirePort(settings, "port", label)
                    val method = requireNonBlankString(settings, "method", label)
                    requireShadowsocksPassword(settings, method, label)
                } else {
                    fail(label, CAT_MISSING)
                }
            }

            "hysteria" -> {
                requireNonBlankString(settings, "address", label)
                requirePort(settings, "port", label)
            }

            "socks", "http" -> {
                val servers = nonEmptyObjectArray(settings, "servers", label)
                for (entry in servers) {
                    requireNonBlankString(entry, "address", label)
                    requirePort(entry, "port", label)
                }
            }

            "wireguard" -> {
                val peers = nonEmptyObjectArray(settings, "peers", label)
                for (peer in peers) {
                    requireNonBlankString(peer, "endpoint", label)
                    requireNonBlankString(peer, "publicKey", label)
                }
            }
        }
    }

    private fun requireShadowsocksPassword(obj: JSONObject, method: String, label: String) {
        if (!obj.has("password")) fail(label, CAT_MISSING)
        val password = obj.opt("password") as? String ?: fail(label, CAT_CORRUPT)
        if (!method.equals("none", ignoreCase = true) && password.isBlank()) {
            fail(label, CAT_MISSING)
        }
    }

    private fun nonEmptyObjectArray(parent: JSONObject, key: String, label: String): List<JSONObject> {
        if (!parent.has(key)) fail(label, CAT_MISSING)
        val arr = parent.opt(key) as? JSONArray ?: fail(label, CAT_CORRUPT)
        if (arr.length() == 0) fail(label, CAT_MISSING)
        return List(arr.length()) { idx ->
            arr.opt(idx) as? JSONObject ?: fail(label, CAT_CORRUPT)
        }
    }

    private fun requireNonBlankString(obj: JSONObject, key: String, label: String): String {
        if (!obj.has(key)) fail(label, CAT_MISSING)
        val value = obj.opt(key) as? String ?: fail(label, CAT_CORRUPT)
        if (value.isBlank()) fail(label, CAT_MISSING)
        return value
    }

    private fun requirePort(obj: JSONObject, key: String, label: String): Int {
        if (!obj.has(key)) fail(label, CAT_PORT)
        val raw = obj.opt(key)
        val port = when (raw) {
            is Int -> raw
            is Long -> if (raw in 1L..65535L) raw.toInt() else -1
            else -> -1
        }
        if (port !in 1..65535) fail(label, CAT_PORT)
        return port
    }

    private fun fail(label: String, category: String): Nothing =
        throw IllegalArgumentException("$label: $category")
}
