package com.mirage.vpn.parser

import com.mirage.vpn.core.Hysteria2XrayConverter
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.SocksCredentials
import org.json.JSONArray
import org.json.JSONObject

object XrayConfigSanitizer {

    private val lanCidrs = (NetworkValidators.IPV4_LAN_PREFIXES + NetworkValidators.IPV6_LAN_PREFIXES)
        .map { (address, prefix) -> "$address/$prefix" }

    private val reservedTags = mapOf(
        "direct" to setOf("freedom", "direct"),
        "block" to setOf("blackhole", "block"),
        "dns-out" to setOf("dns"),
    )
    private val auxiliaryProtocols = reservedTags.values.flatten().toSet() + setOf("loopback", "reverse")

    internal data class InspectedOutbounds(
        val primary: JSONObject,
        val retained: List<JSONObject>,
        val tags: Set<String>,
    )

    internal fun inspectOutbounds(sourceRoot: JSONObject, strictEntries: Boolean = false): InspectedOutbounds {
        val rawOutbounds = if (strictEntries) {
            sourceRoot.opt("outbounds") as? JSONArray
                ?: throw IllegalArgumentException("Отсутствует массив outbounds")
        } else {
            sourceRoot.optJSONArray("outbounds") ?: JSONArray()
        }
        val retained = mutableListOf<JSONObject>()
        val tags = mutableSetOf<String>()
        for (i in 0 until rawOutbounds.length()) {
            val ob = if (strictEntries) {
                rawOutbounds.opt(i) as? JSONObject
                    ?: throw IllegalArgumentException("Элемент outbounds не является объектом")
            } else {
                rawOutbounds.optJSONObject(i) ?: continue
            }
            val rawProtocol = if (strictEntries) {
                (ob.opt("protocol") as? String)?.trim()?.lowercase()
                    ?.takeIf { it.isNotEmpty() }
                    ?: throw IllegalArgumentException("Отсутствует протокол outbound")
            } else {
                ob.optString("protocol").trim().lowercase()
            }
            if (rawProtocol == "reverse") continue
            val tag = if (strictEntries && ob.has("tag") && !ob.isNull("tag")) {
                ob.opt("tag") as? String
                    ?: throw IllegalArgumentException("Повреждён тег outbound")
            } else {
                ob.optString("tag")
            }
            require(tag == tag.trim()) { "Пробелы по краям тега outbound: $tag" }
            require(tag.isEmpty() || tags.add(tag)) { "Повторяется тег outbound: $tag" }
            reservedTags[tag]?.let {
                require(rawProtocol in it) { "Тег $tag несовместим с протоколом $rawProtocol" }
            }
            if (tag == "dns-out") continue // Always regenerated below.
            retained.add(ob)
        }

        // Xray sends unmatched traffic through the first outbound, including internal DNS.
        val primary = retained.firstOrNull(::isProxy)
            ?: throw IllegalArgumentException("В конфиге отсутствует прокси-outbound")
        return InspectedOutbounds(primary = primary, retained = retained, tags = tags)
    }

    private fun isProxy(outbound: JSONObject): Boolean {
        val protocol = outbound.optString("protocol").trim().lowercase()
        return protocol.isNotEmpty() && protocol !in auxiliaryProtocols &&
            outbound.optString("tag").trim() !in reservedTags
    }

    private fun removeKeyRecursively(node: Any?, key: String) {
        when (node) {
            is JSONObject -> {
                node.remove(key)
                val keys = node.keys()
                while (keys.hasNext()) {
                    removeKeyRecursively(node.opt(keys.next()), key)
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    removeKeyRecursively(node.opt(i), key)
                }
            }
        }
    }

    fun sanitize(
        rawXrayJson: String,
        socksPort: Int?,
        settings: AppSettings,
        socksAuth: SocksCredentials? = null,
        isolateControlTargets: Boolean = false,
    ): String {
        require(rawXrayJson.isNotBlank()) { "Пустой конфиг Xray" }
        val initialRoot = JSONObject(rawXrayJson)
        val sourceRoot = if (!initialRoot.has("outbounds") && initialRoot.has("server")) {
            JSONObject(Hysteria2XrayConverter.toXrayOutboundConfig(rawXrayJson).getOrThrow())
        } else {
            initialRoot
        }

        val cleanRoot = JSONObject()
        cleanRoot.put(
            "log",
            JSONObject()
                .put("loglevel", "warning")
                .put("access", "none"),
        )

        val socksSettings = JSONObject().put("udp", true)
        if (socksAuth != null && socksAuth.username.isNotBlank()) {
            socksSettings
                .put("auth", "password")
                .put(
                    "accounts",
                    JSONArray().put(
                        JSONObject()
                            .put("user", socksAuth.username)
                            .put("pass", socksAuth.password),
                    ),
                )
        } else {
            socksSettings.put("auth", "noauth")
        }

        val socksInbound = JSONObject()
            .put("tag", "socks-in")
            .put("listen", "127.0.0.1")
            .put("port", socksPort)
            .put("protocol", "socks")
            .put("settings", socksSettings)
            .put(
                "sniffing",
                JSONObject()
                    .put("enabled", true)
                    .put("destOverride", JSONArray().put("http").put("tls").put("quic"))
                    .put("routeOnly", true),
            )
        if (socksPort != null) cleanRoot.put("inbounds", JSONArray().put(socksInbound))

        val inspected = inspectOutbounds(sourceRoot, strictEntries = false)
        val retained = inspected.retained
        val tags = inspected.tags
        retained.forEach { removeKeyRecursively(it, "allowInsecure") }

        val primary = inspected.primary
        if (primary.optString("tag").isBlank()) {
            var tag = "proxy"
            var suffix = 1
            while (tag in tags) tag = "proxy-${suffix++}"
            primary.put("tag", tag)
        }
        val freedomStrategy = if (settings.ipv6Enabled) "UseIP" else "UseIPv4"
        val directOutbound = JSONObject()
            .put("tag", "direct")
            .put("protocol", "freedom")
            .put(
                "streamSettings",
                JSONObject().put(
                    "sockopt",
                    JSONObject().put("domainStrategy", freedomStrategy),
                ),
            )
        val blockOutbound = JSONObject()
            .put("tag", "block")
            .put("protocol", "blackhole")

        val cleanedOutbounds = JSONArray().put(primary)
        var hasDirect = false
        var hasBlock = false
        // Replace any external "direct" / "block" in place so NullSpace controls freedom
        // domainStrategy and strips external settings while preserving outbound ordering.
        for (ob in retained) {
            if (ob === primary) continue
            when (ob.optString("tag").trim()) {
                "direct" -> if (!hasDirect) {
                    cleanedOutbounds.put(directOutbound)
                    hasDirect = true
                }
                "block" -> if (!hasBlock) {
                    cleanedOutbounds.put(blockOutbound)
                    hasBlock = true
                }
                else -> cleanedOutbounds.put(ob)
            }
        }
        if (!hasDirect) cleanedOutbounds.put(directOutbound)
        if (!hasBlock) cleanedOutbounds.put(blockOutbound)
        cleanedOutbounds.put(
            JSONObject()
                .put("tag", "dns-out")
                .put("protocol", "dns"),
        )
        cleanRoot.put("outbounds", cleanedOutbounds)

        val dnsServersList = NetworkValidators.sanitizeDnsList(settings.dnsServer, appendSecondaryFallback = true)
        val dnsServersJson = JSONArray()
        for (srv in dnsServersList) {
            dnsServersJson.put(srv)
        }

        cleanRoot.put(
            "dns",
            JSONObject()
                .put("servers", dnsServersJson)
                .put("queryStrategy", if (settings.ipv6Enabled) "UseIP" else "UseIPv4"),
        )

        val rules = JSONArray()
        if (isolateControlTargets) {
            rules.put(
                JSONObject()
                    .put("type", "field")
                    .put("inboundTag", JSONArray().put("socks-in"))
                    .put("network", "tcp")
                    .put("port", "443")
                    .put(
                        "domain",
                        JSONArray()
                            .put("full:www.gstatic.com")
                            .put("full:cp.cloudflare.com"),
                    )
                    .put("outboundTag", primary.getString("tag")),
            )
        }
        rules.put(
            JSONObject()
                .put("type", "field")
                .put("inboundTag", JSONArray().put("socks-in"))
                .put("port", 53)
                .put("outboundTag", "dns-out"),
        )
        if (settings.bypassLan) {
            // The DNS engine's upstream requests do not arrive on socks-in.
            val lanResolvers = dnsServersList.filter(NetworkValidators::isLanDns)
            if (lanResolvers.isNotEmpty()) {
                rules.put(
                    JSONObject()
                        .put("type", "field")
                        .put("ip", JSONArray(lanResolvers.map { "$it/32" }))
                        .put("port", 53)
                        .put("outboundTag", primary.getString("tag")),
                )
            }
        }
        if (!settings.ipv6Enabled) {
            rules.put(
                JSONObject()
                    .put("type", "field")
                    .put("ip", JSONArray().put("::/0"))
                    .put("outboundTag", "block"),
            )
        }
        if (settings.bypassLan) {
            rules.put(
                JSONObject()
                    .put("type", "field")
                    .put("ip", JSONArray(lanCidrs))
                    .put("outboundTag", "direct"),
            )
        }

        cleanRoot.put(
            "routing",
            JSONObject()
                .put("domainStrategy", "IPIfNonMatch")
                .put("rules", rules),
        )

        return cleanRoot.toString()
    }

    fun findPrimaryOutboundTag(sanitizedXrayJson: String): String {
        val outbounds = JSONObject(sanitizedXrayJson).getJSONArray("outbounds")
        val primary = (0 until outbounds.length()).mapNotNull { outbounds.optJSONObject(it) }
            .firstOrNull(::isProxy)
        return requireNotNull(primary?.optString("tag")?.takeIf { it.isNotBlank() }) {
            "Не задан тег основного прокси-outbound"
        }
    }
}
