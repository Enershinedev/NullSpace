package com.mirage.vpn.parser

import org.json.JSONObject
import java.net.Inet6Address
import java.net.InetAddress

internal data class Hy2Endpoint(val host: String, val port: Int, val ports: String) {
    val server get() = (if (':' in host) "[$host]" else host) + ":" + ports
    val hopping get() = ',' in ports || '-' in ports

    companion object {
        fun parse(server: String, mport: String? = null): Hy2Endpoint {
            val host: String
            val suffix: String
            if (server.startsWith('[')) {
                val end = server.indexOf(']')
                require(end > 1) { "Неверные скобки IPv6 Hysteria 2" }
                host = server.substring(1, end)
                require(':' in host && '%' !in host && runCatching {
                    InetAddress.getByName(host) is Inet6Address
                }.getOrDefault(false)) { "Некорректный IPv6 Hysteria 2" }
                suffix = server.substring(end + 1)
            } else {
                host = server.substringBefore(':')
                require(host.isNotBlank() && host.none { it.isWhitespace() || it in "[]@,/?#%" }) {
                    "Некорректное имя сервера Hysteria 2"
                }
                suffix = server.substring(host.length)
            }
            require(suffix.isEmpty() || suffix.startsWith(':')) { "Ожидается : перед портом Hysteria 2" }
            val rawPorts = if (suffix.isEmpty()) "443" else suffix.drop(1)
            val ranges = (rawPorts + (mport?.let { ",$it" } ?: "")).split(',').map { item ->
                val bounds = item.split('-')
                require(bounds.size in 1..2) { "Неверный диапазон портов Hysteria 2" }
                val numbers = bounds.map { raw ->
                    val n = raw.toIntOrNull()
                    require(n != null && n in 1..65535 && raw.all { it in '0'..'9' }) {
                        "Порты Hysteria 2 должны быть числами от 1 до 65535"
                    }
                    n
                }
                require(numbers.first() <= numbers.last()) { "Обратный диапазон портов Hysteria 2" }
                numbers.first()..numbers.last()
            }
            // Collapse overlapping ranges (also handles old saved 443,443-500).
            val merged = mutableListOf<IntRange>()
            for (r in ranges.sortedBy { it.first }) {
                val last = merged.lastOrNull()
                if (last == null || last.last < r.first) merged.add(r)
                else merged[merged.lastIndex] = last.first..maxOf(last.last, r.last)
            }
            val primary = ranges.first().first
            // Keep the original first port even if mport extends below it.
            // Re-parsing a stored native server must yield the same Xray port.
            val head = merged.first { primary in it }
            val ordered = buildList {
                add(primary..head.last)
                if (head.first < primary) add(head.first until primary)
                addAll(merged.filter { it != head })
            }
            val ports = ordered.joinToString(",") {
                if (it.first == it.last) it.first.toString() else "${it.first}-${it.last}"
            }
            return Hy2Endpoint(host, primary, ports)
        }
    }
}

internal object Hy2Config {
    private val rate = Regex("([0-9]+)\\s*(bps|b|[kmgt](?:b|bps)?)")
    private val pin = Regex("[0-9a-f]{64}|[0-9a-f]{2}(?:[:-][0-9a-f]{2}){31}")

    fun normalize(root: JSONObject): Hy2Endpoint {
        val endpoint = Hy2Endpoint.parse(root.getString("server").trim(), root.opt("mport")?.toString())
        root.put("server", endpoint.server)
        root.remove("mport")
        root.optJSONObject("tls")?.let { tls ->
            if (tls.has("pinSHA256")) {
                val value = tls.getString("pinSHA256").trim().lowercase()
                require(pin.matches(value)) { "pinSHA256 должен содержать 32 байта в hex" }
                tls.put("pinSHA256", value.replace(":", "").replace("-", ""))
            }
        }
        root.optJSONObject("bandwidth")?.let { bw ->
            for (key in listOf("up", "down")) {
                if (!bw.has(key)) continue
                val match = rate.matchEntire(bw.getString(key).trim().lowercase())
                    ?: error("Неверные единицы bandwidth.$key (пример 50 mbps)")
                val (number, unit) = match.destructured
                val prefix = unit.first()
                // Shorthand units ("1G", "50M") mean bits/s; explicit byte units ("10MB", "500KB", "100B") convert x8 to bits/s.
                val isBytes = unit.endsWith("b")
                val scale = when (prefix) {
                    'k' -> 1000L
                    'm' -> 1_000_000L
                    'g' -> 1_000_000_000L
                    't' -> 1_000_000_000_000L
                    else -> 1L
                }
                val n = number.toLongOrNull()
                val bitMultiplier = if (isBytes) 8L else 1L
                val maxN = Long.MAX_VALUE / (scale * bitMultiplier)
                require(n != null && n in 1..maxN && n * scale * bitMultiplier >= 8L) {
                    "Неверное значение bandwidth.$key"
                }
                val normalizedBits = n * bitMultiplier
                bw.put(key, "$normalizedBits " + if (prefix == 'b') "bps" else "${prefix}bps")
            }
        }
        return endpoint
    }
}
