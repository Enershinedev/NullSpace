package com.mirage.vpn.parser

import com.mirage.vpn.data.LibraryJsonCodec
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.VpnProfile
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64

object Base64Helper {

    fun decodeLenient(input: String): String? {
        val cleaned = input.trim()
            .replace("\r", "")
            .replace("\n", "")
            .replace(" ", "")
            .replace('-', '+')
            .replace('_', '/')
        if (cleaned.isEmpty()) return null
        val mod = cleaned.length % 4
        val padded = if (mod > 0) cleaned + "=".repeat(4 - mod) else cleaned
        return runCatching {
            String(Base64.getDecoder().decode(padded), StandardCharsets.UTF_8)
        }.getOrNull()
    }
}

object ShareLinkParsers {

    val SUPPORTED_SCHEMES = listOf("vless://", "vmess://", "trojan://", "ss://", "hy2://", "hysteria2://")
    internal const val UNSUPPORTED_SS_PLUGIN_REASON = "Плагины Shadowsocks (plugin) не поддерживаются"

    @JvmOverloads
    fun parseUri(rawLine: String, index: Int, onError: (String) -> Unit = {}): VpnProfile? {
        val line = rawLine.trim()
        val lower = line.lowercase()
        return when {
            lower.startsWith("vless://") -> parseVless(line, index)
            lower.startsWith("vmess://") -> parseVmess(line, index)
            lower.startsWith("trojan://") -> parseTrojan(line, index)
            lower.startsWith("ss://") -> parseShadowsocks(line, index, onError)
            lower.startsWith("hy2://") || lower.startsWith("hysteria2://") -> runCatching {
                requireNotNull(parseHysteria2(line, index)) { "Неверная ссылка Hysteria 2" }
            }.getOrElse {
                onError(it.message ?: "Неверная ссылка Hysteria 2")
                null
            }
            else -> null
        }
    }

    internal fun stableId(seed: String, index: Int): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$seed#$index".toByteArray(StandardCharsets.UTF_8))
        return digest.toHexString(0, 8)
    }

    internal fun canonicalizeJson(node: Any?): String = when (node) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> {
            val keys = node.keys().asSequence().toList().sorted()
            buildString {
                append('{')
                keys.forEachIndexed { idx, key ->
                    if (idx > 0) append(',')
                    append(JSONObject.quote(key))
                    append(':')
                    append(canonicalizeJson(node.opt(key)))
                }
                append('}')
            }
        }
        is JSONArray -> {
            buildString {
                append('[')
                for (i in 0 until node.length()) {
                    if (i > 0) append(',')
                    append(canonicalizeJson(node.opt(i)))
                }
                append(']')
            }
        }
        is String -> JSONObject.quote(node)
        else -> node.toString()
    }

    private fun canonicalizeShareUri(rawWithoutFragment: String): String {
        val schemeIdx = rawWithoutFragment.indexOf("://")
        if (schemeIdx <= 0) return rawWithoutFragment
        val scheme = rawWithoutFragment.substring(0, schemeIdx).lowercase()
        val afterScheme = rawWithoutFragment.substring(schemeIdx + 3)
        val queryIdx = afterScheme.indexOf('?')
        val authorityAndPath = if (queryIdx >= 0) afterScheme.substring(0, queryIdx) else afterScheme
        val rawQuery = if (queryIdx >= 0) afterScheme.substring(queryIdx + 1) else null

        val sortedQuery = rawQuery?.let { q ->
            q.split('&')
                .filter { it.isNotEmpty() }
                .sorted()
                .joinToString("&")
        }

        // Legacy Shadowsocks without '@' carries case-sensitive Base64 in authority; never lowercase it (REV-05).
        if (scheme == "ss" && '@' !in authorityAndPath) {
            return buildString {
                append(scheme).append("://").append(authorityAndPath)
                if (!sortedQuery.isNullOrEmpty()) {
                    append('?').append(sortedQuery)
                }
            }
        }

        // Split path BEFORE searching for '@' so '@' inside path never corrupts host parsing (REV-05).
        val slashIdx = authorityAndPath.indexOf('/')
        val authority = if (slashIdx >= 0) authorityAndPath.substring(0, slashIdx) else authorityAndPath
        val pathPart = if (slashIdx >= 0) authorityAndPath.substring(slashIdx) else ""
        val atIdx = authority.lastIndexOf('@')
        val userPrefix = if (atIdx >= 0) authority.substring(0, atIdx + 1) else ""
        val hostPort = (if (atIdx >= 0) authority.substring(atIdx + 1) else authority).lowercase()

        return buildString {
            append(scheme).append("://").append(userPrefix).append(hostPort).append(pathPart)
            if (!sortedQuery.isNullOrEmpty()) {
                append('?').append(sortedQuery)
            }
        }
    }

    fun canonicalDedupKey(rawUri: String, configJson: String): String {
        val normalizedSeed = if (rawUri.isNotBlank()) {
            val trimmed = rawUri.trim()
            if (trimmed.lowercase().startsWith("vmess://")) {
                val decoded = Base64Helper.decodeLenient(trimmed.substringAfter("://"))
                val json = decoded?.let { runCatching { JSONObject(it) }.getOrNull() }
                if (json != null) {
                    json.remove("ps")
                    "vmess://${canonicalizeJson(json)}"
                } else {
                    trimmed.substringBefore('#')
                }
            } else {
                canonicalizeShareUri(trimmed.substringBefore('#'))
            }
        } else {
            val json = runCatching { JSONObject(configJson) }.getOrNull()
            if (json != null) {
                json.remove("remarks")
                canonicalizeJson(json)
            } else {
                configJson.trim()
            }
        }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(normalizedSeed.toByteArray(StandardCharsets.UTF_8))
        return digest.toHexString(0, 8)
    }

    fun scopedProfileId(subscriptionId: String, dedupKey: String, occurrence: Int = 0): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$subscriptionId|$dedupKey|$occurrence".toByteArray(StandardCharsets.UTF_8))
        return digest.toHexString(0, 8)
    }

    private fun parseQueryEntries(rawQuery: String?): List<Pair<String, String>> {
        if (rawQuery.isNullOrBlank()) return emptyList()
        val entries = ArrayList<Pair<String, String>>()
        for (pair in rawQuery.split("&")) {
            if (pair.isBlank()) continue
            val idx = pair.indexOf('=')
            val key = if (idx >= 0) percentDecode(pair.substring(0, idx)) else percentDecode(pair)
            val value = if (idx >= 0) percentDecode(pair.substring(idx + 1)) else ""
            if (key.isNotEmpty()) {
                entries.add(key to value)
            }
        }
        return entries
    }

    private fun parseQuery(rawQuery: String?): Map<String, String> {
        val entries = parseQueryEntries(rawQuery)
        if (entries.isEmpty()) return emptyMap()
        val map = LinkedHashMap<String, String>(entries.size)
        for ((key, value) in entries) {
            if (value.isNotEmpty() || map[key].isNullOrEmpty()) {
                map[key] = value
            }
        }
        return map
    }

    internal fun percentDecode(value: String): String =
        runCatching { URLDecoder.decode(value.replace("+", "%2B"), "UTF-8") }.getOrDefault(value)

    private val invalidEscape = Regex("%(?![0-9a-fA-F]{2})")

    private fun parseUriParts(rawUri: String): ParsedUri? {
        val schemeIdx = rawUri.indexOf("://")
        if (schemeIdx <= 0) return null
        val scheme = rawUri.substring(0, schemeIdx).lowercase()
        var rest = rawUri.substring(schemeIdx + 3)

        val fragmentIdx = rest.indexOf('#')
        val fragment = if (fragmentIdx >= 0) {
            val f = percentDecode(rest.substring(fragmentIdx + 1)).trim()
            rest = rest.substring(0, fragmentIdx)
            f
        } else {
            ""
        }
        if (invalidEscape.containsMatchIn(rest)) return null

        val queryIdx = rest.indexOf('?')
        val query = if (queryIdx >= 0) {
            val q = parseQuery(rest.substring(queryIdx + 1))
            rest = rest.substring(0, queryIdx)
            q
        } else {
            emptyMap()
        }

        val atIdx = rest.lastIndexOf('@')
        val userInfo = if (atIdx >= 0) percentDecode(rest.substring(0, atIdx)) else ""
        val hostPortRaw = if (atIdx >= 0) rest.substring(atIdx + 1) else rest
        val hostPortClean = hostPortRaw.substringBefore('/')

        if (scheme == "hy2" || scheme == "hysteria2") {
            val endpoint = Hy2Endpoint.parse(hostPortClean, query["mport"])
            return ParsedUri(scheme, userInfo, endpoint.host, endpoint.port, query, fragment, endpoint.server)
        }
        val (host, port) = splitHostPort(hostPortClean) ?: return null
        return ParsedUri(scheme, userInfo, host, port, query, fragment)
    }

    private fun validEndpoint(host: String, port: Int): Boolean =
        host.isNotBlank() && host.none { it.isWhitespace() } && port in 1..65535

    private fun splitHostPort(hostPort: String): Pair<String, Int>? {
        val trimmed = hostPort.trim()
        if (trimmed.isEmpty()) return null
        val endpoint = if (trimmed.startsWith("[")) {
            val closeIdx = trimmed.indexOf(']')
            if (closeIdx <= 1 || trimmed.getOrNull(closeIdx + 1) != ':') return null
            val host = trimmed.substring(1, closeIdx)
            val portStr = trimmed.substring(closeIdx + 1).removePrefix(":")
            val port = portStr.toIntOrNull() ?: return null
            host to port
        } else {
            val colonIdx = trimmed.lastIndexOf(':')
            if (colonIdx <= 0) return null
            val host = trimmed.substring(0, colonIdx)
            val port = trimmed.substring(colonIdx + 1).toIntOrNull() ?: return null
            host to port
        }
        return endpoint.takeIf { validEndpoint(it.first, it.second) }
    }

    private fun buildStreamSettings(query: Map<String, String>): JSONObject? {
        val network = query["type"]?.lowercase()?.ifBlank { "tcp" } ?: "tcp"
        val security = query["security"]?.lowercase()?.ifBlank { "none" } ?: "none"

        val stream = JSONObject()
            .put("network", network)
            .put("security", security)

        when (security) {
            "reality" -> {
                val reality = JSONObject()
                    .put("serverName", query["sni"].orEmpty())
                    .put("fingerprint", query["fp"]?.ifBlank { "chrome" } ?: "chrome")
                    .put("publicKey", query["pbk"].orEmpty())
                    .put("shortId", query["sid"].orEmpty())
                val spx = query["spx"]
                if (!spx.isNullOrBlank()) {
                    reality.put("spiderX", spx)
                }
                stream.put("realitySettings", reality)
            }

            "tls" -> {
                val tls = JSONObject()
                val sni = query["sni"]
                if (!sni.isNullOrBlank()) tls.put("serverName", sni)
                val fp = query["fp"]
                if (!fp.isNullOrBlank()) tls.put("fingerprint", fp)
                val alpn = query["alpn"]
                if (!alpn.isNullOrBlank()) {
                    tls.put("alpn", JSONArray(alpn.split(",").map { it.trim() }.filter { it.isNotEmpty() }))
                }
                val pcs = query["pcs"] ?: query["pinnedPeerCertSha256"]
                if (!pcs.isNullOrBlank()) {
                    tls.put("pinnedPeerCertSha256", pcs)
                }
                val vcn = query["vcn"] ?: query["verifyPeerCertByName"]
                if (!vcn.isNullOrBlank()) {
                    tls.put("verifyPeerCertByName", vcn)
                }
                val ech = query["ech"]
                if (!ech.isNullOrBlank()) {
                    tls.put("echConfigList", ech)
                }
                stream.put("tlsSettings", tls)
            }
        }

        when (network) {
            "tcp", "raw" -> {
                val headerType = query["headerType"]
                if (!headerType.isNullOrBlank() && headerType != "none") {
                    val header = JSONObject().put("type", headerType)
                    if (headerType.equals("http", ignoreCase = true)) {
                        val hostRaw = query["host"]
                        val pathRaw = query["path"]
                        if (!hostRaw.isNullOrBlank() || !pathRaw.isNullOrBlank()) {
                            val req = JSONObject()
                            if (!pathRaw.isNullOrBlank()) {
                                req.put("path", JSONArray(pathRaw.split(",").map { it.trim().ifEmpty { "/" } }))
                            }
                            if (!hostRaw.isNullOrBlank()) {
                                req.put(
                                    "headers",
                                    JSONObject().put(
                                        "Host",
                                        JSONArray(hostRaw.split(",").map { it.trim() }.filter { it.isNotEmpty() }),
                                    ),
                                )
                            }
                            header.put("request", req)
                        }
                    }
                    stream.put(
                        "tcpSettings",
                        JSONObject().put("header", header),
                    )
                }
            }

            "grpc" -> {
                val grpc = JSONObject()
                val serviceName = query["serviceName"]
                if (!serviceName.isNullOrBlank()) grpc.put("serviceName", serviceName)
                val authority = query["authority"]
                if (!authority.isNullOrBlank()) grpc.put("authority", authority)
                if (query["mode"].equals("multi", ignoreCase = true)) {
                    grpc.put("multiMode", true)
                }
                stream.put("grpcSettings", grpc)
            }

            "ws" -> {
                val ws = JSONObject()
                val path = query["path"]
                if (!path.isNullOrBlank()) ws.put("path", path)
                val host = query["host"]
                if (!host.isNullOrBlank()) {
                    ws.put("headers", JSONObject().put("Host", host))
                }
                stream.put("wsSettings", ws)
            }

            "httpupgrade" -> {
                val hu = JSONObject()
                val path = query["path"]
                if (!path.isNullOrBlank()) hu.put("path", path)
                val host = query["host"]
                if (!host.isNullOrBlank()) hu.put("host", host)
                stream.put("httpupgradeSettings", hu)
            }

            "xhttp", "splithttp" -> {
                stream.put("network", "xhttp")
                val xhttp = JSONObject()
                val path = query["path"]
                if (!path.isNullOrBlank()) xhttp.put("path", path)
                val host = query["host"]
                if (!host.isNullOrBlank()) xhttp.put("host", host)
                val mode = query["mode"]
                if (!mode.isNullOrBlank()) xhttp.put("mode", mode)
                val extraRaw = query["extra"]
                if (!extraRaw.isNullOrBlank()) {
                    val extra = runCatching { LibraryJsonCodec.readJsonObject(extraRaw) }.getOrNull() ?: return null
                    xhttp.put("extra", extra)
                }
                stream.put("xhttpSettings", xhttp)
            }
        }

        return stream
    }

    private fun wrapOutboundAsXrayConfig(outbound: JSONObject): String =
        JSONObject()
            .put("outbounds", JSONArray().put(outbound))
            .toString()

    private fun parseVless(rawUri: String, index: Int): VpnProfile? {
        val parts = parseUriParts(rawUri) ?: return null
        if (parts.userInfo.isBlank()) return null

        val user = JSONObject()
            .put("id", parts.userInfo)
            .put("encryption", parts.query["encryption"]?.ifBlank { "none" } ?: "none")
        val flow = parts.query["flow"]
        if (!flow.isNullOrBlank()) {
            user.put("flow", flow)
        }

        val vnext = JSONObject()
            .put("address", parts.host)
            .put("port", parts.port)
            .put("users", JSONArray().put(user))

        val outbound = JSONObject()
            .put("tag", "proxy")
            .put("protocol", "vless")
            .put("settings", JSONObject().put("vnext", JSONArray().put(vnext)))
            .put("streamSettings", buildStreamSettings(parts.query) ?: return null)

        val name = parts.fragment.ifBlank { "${parts.host}:${parts.port}" }
        return VpnProfile(
            id = stableId(rawUri, index),
            name = name,
            protocol = ProfileProtocol.VLESS,
            address = parts.host,
            port = parts.port,
            rawUri = rawUri,
            configJson = wrapOutboundAsXrayConfig(outbound),
        )
    }

    private fun parseVmess(rawUri: String, index: Int): VpnProfile? {
        val encoded = rawUri.substringAfter("://").trim()
        val decoded = Base64Helper.decodeLenient(encoded) ?: return null
        val json = runCatching { JSONObject(decoded) }.getOrNull() ?: return null

        val rawAdd = json.optString("add").trim()
        val host = if (rawAdd.startsWith("[") && rawAdd.endsWith("]") && rawAdd.length > 2) {
            rawAdd.substring(1, rawAdd.length - 1)
        } else {
            rawAdd
        }
        val port = json.opt("port")?.toString()?.toIntOrNull() ?: return null
        val uuid = json.optString("id")
        if (!validEndpoint(host, port) || uuid.isBlank()) return null

        val net = json.optString("net", "tcp").lowercase().ifBlank { "tcp" }
        val rawType = json.optString("type")
        val rawHost = json.optString("host").trim()
        val security = json.optString("tls", "none").ifBlank { "none" }
        val rawSni = json.optString("sni").trim()
        val effectiveSni = if (rawSni.isNotEmpty()) {
            rawSni
        } else if (security.equals("tls", ignoreCase = true) &&
            rawHost.isNotEmpty() &&
            !rawHost.contains(',') &&
            rawHost.none { it.isWhitespace() } &&
            !NetworkValidators.isValidIpv4(rawHost) &&
            ':' !in rawHost
        ) {
            rawHost
        } else {
            ""
        }
        val query = LinkedHashMap<String, String>()
        query["type"] = net
        query["security"] = security
        query["sni"] = effectiveSni
        query["fp"] = json.optString("fp")
        query["alpn"] = json.optString("alpn")
        query["path"] = json.optString("path")
        query["host"] = rawHost
        query["headerType"] = rawType
        if (net == "grpc") {
            query["serviceName"] = json.optString("serviceName").ifBlank { json.optString("path") }
            val authority = json.optString("authority").ifBlank { rawHost }
            if (authority.isNotBlank()) query["authority"] = authority
            if (rawType.equals("multi", ignoreCase = true)) {
                query["mode"] = "multi"
            }
        }
        if (net == "xhttp" || net == "splithttp") {
            val mode = json.optString("mode").ifBlank { rawType }
            if (mode.isNotBlank()) query["mode"] = mode
            val extraObj = json.opt("extra")
            when (extraObj) {
                is JSONObject -> query["extra"] = extraObj.toString()
                is String -> if (extraObj.isNotBlank()) query["extra"] = extraObj
            }
        }
        val pcs = json.optString("pcs").ifBlank { json.optString("pinnedPeerCertSha256") }
        if (pcs.isNotBlank()) query["pcs"] = pcs
        val vcn = json.optString("vcn").ifBlank { json.optString("verifyPeerCertByName") }
        if (vcn.isNotBlank()) query["vcn"] = vcn
        val ech = json.optString("ech")
        if (ech.isNotBlank()) query["ech"] = ech

        val user = JSONObject()
            .put("id", uuid)
            .put("security", json.optString("scy", "auto").ifBlank { "auto" })
        val vnext = JSONObject()
            .put("address", host)
            .put("port", port)
            .put("users", JSONArray().put(user))

        val outbound = JSONObject()
            .put("tag", "proxy")
            .put("protocol", "vmess")
            .put("settings", JSONObject().put("vnext", JSONArray().put(vnext)))
            .put("streamSettings", buildStreamSettings(query) ?: return null)

        val name = json.optString("ps").ifBlank { "$host:$port" }
        return VpnProfile(
            id = stableId(rawUri, index),
            name = name,
            protocol = ProfileProtocol.VMESS,
            address = host,
            port = port,
            rawUri = rawUri,
            configJson = wrapOutboundAsXrayConfig(outbound),
        )
    }

    private fun parseTrojan(rawUri: String, index: Int): VpnProfile? {
        val parts = parseUriParts(rawUri) ?: return null
        if (parts.userInfo.isBlank()) return null

        val query = parts.query.toMutableMap()
        if (query["security"].isNullOrBlank()) {
            query["security"] = "tls"
        }

        val server = JSONObject()
            .put("address", parts.host)
            .put("port", parts.port)
            .put("password", parts.userInfo)

        val outbound = JSONObject()
            .put("tag", "proxy")
            .put("protocol", "trojan")
            .put("settings", JSONObject().put("servers", JSONArray().put(server)))
            .put("streamSettings", buildStreamSettings(query) ?: return null)

        val name = parts.fragment.ifBlank { "${parts.host}:${parts.port}" }
        return VpnProfile(
            id = stableId(rawUri, index),
            name = name,
            protocol = ProfileProtocol.TROJAN,
            address = parts.host,
            port = parts.port,
            rawUri = rawUri,
            configJson = wrapOutboundAsXrayConfig(outbound),
        )
    }

    private fun parseShadowsocks(rawUri: String, index: Int, onError: (String) -> Unit = {}): VpnProfile? {
        var body = rawUri.substringAfter("://")
        val fragmentIdx = body.indexOf('#')
        val nameRaw = if (fragmentIdx >= 0) {
            val f = percentDecode(body.substring(fragmentIdx + 1)).trim()
            body = body.substring(0, fragmentIdx)
            f
        } else {
            ""
        }
        if (invalidEscape.containsMatchIn(body)) {
            onError("Некорректные параметры ссылки Shadowsocks")
            return null
        }
        val queryIdx = body.indexOf('?')
        if (queryIdx >= 0) {
            val rawQuery = body.substring(queryIdx + 1)
            val hasPlugin = parseQueryEntries(rawQuery).any { (key, value) ->
                key.equals("plugin", ignoreCase = true) && value.trim().isNotEmpty()
            }
            if (hasPlugin) {
                onError(UNSUPPORTED_SS_PLUGIN_REASON)
                return null
            }
            body = body.substring(0, queryIdx)
        }

        val method: String
        val password: String
        val host: String
        val port: Int

        if (body.contains("@")) {
            val userPart = body.substringBeforeLast("@")
            val hostPortPart = body.substringAfterLast("@").substringBefore("/")
            val hp = splitHostPort(hostPortPart) ?: return null
            host = hp.first
            port = hp.second

            val pctDecoded = percentDecode(userPart)
            val decodedUser = if (pctDecoded.contains(":")) {
                pctDecoded
            } else {
                Base64Helper.decodeLenient(pctDecoded) ?: return null
            }
            val colonIdx = decodedUser.indexOf(':')
            if (colonIdx <= 0) return null
            method = decodedUser.substring(0, colonIdx)
            password = decodedUser.substring(colonIdx + 1)
        } else {
            val decoded = Base64Helper.decodeLenient(body) ?: return null
            val atIdx = decoded.lastIndexOf('@')
            if (atIdx <= 0) return null
            val creds = decoded.substring(0, atIdx)
            val hp = splitHostPort(decoded.substring(atIdx + 1)) ?: return null
            val colonIdx = creds.indexOf(':')
            if (colonIdx <= 0) return null
            method = creds.substring(0, colonIdx)
            password = creds.substring(colonIdx + 1)
            host = hp.first
            port = hp.second
        }

        if (method.isBlank() || (!method.equals("none", ignoreCase = true) && password.isBlank())) {
            onError("Некорректные учётные данные Shadowsocks")
            return null
        }

        val server = JSONObject()
            .put("address", host)
            .put("port", port)
            .put("method", method)
            .put("password", password)

        val outbound = JSONObject()
            .put("tag", "proxy")
            .put("protocol", "shadowsocks")
            .put("settings", JSONObject().put("servers", JSONArray().put(server)))

        val name = nameRaw.ifBlank { "$host:$port" }
        return VpnProfile(
            id = stableId(rawUri, index),
            name = name,
            protocol = ProfileProtocol.SHADOWSOCKS,
            address = host,
            port = port,
            rawUri = rawUri,
            configJson = wrapOutboundAsXrayConfig(outbound),
        )
    }

    private fun parseHysteria2(rawUri: String, index: Int): VpnProfile? {
        val parts = parseUriParts(rawUri) ?: return null
        val root = JSONObject()
            .put("server", parts.server)
            .put("auth", parts.userInfo)
            .put("lazy", true)

        val obfsType = parts.query["obfs"]?.lowercase()
        val obfsPass = parts.query["obfs-password"]
        if (!obfsType.isNullOrBlank()) {
            require(obfsType == "salamander" || obfsType == "gecko") { "Неизвестный тип obfs Hysteria 2" }
            require(!obfsPass.isNullOrBlank()) { "Отсутствует obfs-password Hysteria 2" }
            root.put(
                "obfs",
                JSONObject()
                    .put("type", obfsType)
                    .put(obfsType, JSONObject().put("password", obfsPass)),
            )
        }

        val tls = JSONObject()
        val sni = parts.query["sni"]
        if (!sni.isNullOrBlank()) tls.put("sni", sni)
        val insecure = parts.query["insecure"] == "1" ||
            parts.query["insecure"].equals("true", ignoreCase = true)
        tls.put("insecure", insecure)
        parts.query["ech"]?.takeIf { it.isNotBlank() }?.let { tls.put("ech", it) }
        val pinSha256 = parts.query["pinSHA256"]
        if (!pinSha256.isNullOrBlank()) tls.put("pinSHA256", pinSha256)
        val alpn = parts.query["alpn"]
        if (!alpn.isNullOrBlank()) {
            val alpnArr = JSONArray(alpn.split(",").map { it.trim() }.filter { it.isNotEmpty() })
            if (alpnArr.length() > 0) tls.put("alpn", alpnArr)
        }
        root.put("tls", tls)

        val rawUp = parts.query["up"] ?: parts.query["upmbps"]
        val rawDown = parts.query["down"] ?: parts.query["downmbps"]
        val normUp = normalizeHy2Bandwidth(rawUp)
        val normDown = normalizeHy2Bandwidth(rawDown)
        if (normUp != null || normDown != null) {
            val bw = JSONObject()
            if (normUp != null) bw.put("up", normUp)
            if (normDown != null) bw.put("down", normDown)
            root.put("bandwidth", bw)
        }

        Hy2Config.normalize(root)

        val name = parts.fragment.ifBlank { "${parts.host}:${parts.port}" }
        return VpnProfile(
            id = stableId(rawUri, index),
            name = name,
            protocol = ProfileProtocol.HYSTERIA2,
            address = parts.host,
            port = parts.port,
            rawUri = rawUri,
            configJson = root.toString(),
        )
    }

    private fun normalizeHy2Bandwidth(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        return if (trimmed.all { it.isDigit() }) "$trimmed mbps" else trimmed
    }

    private data class ParsedUri(
        val scheme: String,
        val userInfo: String,
        val host: String,
        val port: Int,
        val query: Map<String, String>,
        val fragment: String,
        val server: String? = null,
    )
}
