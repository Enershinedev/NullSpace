package com.mirage.vpn.parser

object NetworkValidators {

    const val DEFAULT_DNS_STRING = "1.1.1.1, 8.8.8.8"
    val DEFAULT_DNS_SERVERS = listOf("1.1.1.1", "8.8.8.8")
    val FALLBACK_DNS_SERVERS = listOf("1.0.0.1", "8.8.4.4")

    val IPV4_LAN_PREFIXES = listOf(
        "0.0.0.0" to 8,
        "10.0.0.0" to 8,
        "100.64.0.0" to 10,
        "127.0.0.0" to 8,
        "169.254.0.0" to 16,
        "172.16.0.0" to 12,
        "192.168.0.0" to 16,
        "224.0.0.0" to 4,
        "240.0.0.0" to 4,
    )

    val IPV6_LAN_PREFIXES = listOf(
        "fc00::" to 7,
        "fe80::" to 10,
        "ff00::" to 8,
    )

    private val dnsSplitRegex = Regex("[,;\\s]+")

    fun isValidIpv4(value: String): Boolean {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return false
        val parts = trimmed.split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return false
            if (part.length > 1 && part.startsWith('0')) return false
            val num = part.toIntOrNull() ?: return@all false
            num in 0..255
        }
    }

    fun parseDnsList(raw: String): List<String> =
        raw.trim()
            .split(dnsSplitRegex)
            .map { it.trim() }
            .filter { isValidIpv4(it) }
            .distinct()

    fun isValidDnsList(raw: String): Boolean {
        val tokens = raw.trim().split(dnsSplitRegex).map { it.trim() }.filter { it.isNotEmpty() }
        return tokens.isNotEmpty() && tokens.all {
            isValidIpv4(it) && it.substringBefore('.').toInt() !in setOf(0, 127) &&
                it.substringBefore('.').toInt() < 224
        }
    }

    fun sanitizeDnsList(raw: String, appendSecondaryFallback: Boolean = false): List<String> {
        val parsed = if (isValidDnsList(raw)) parseDnsList(raw) else emptyList()
        return when {
            parsed.isEmpty() -> {
                if (appendSecondaryFallback) DEFAULT_DNS_SERVERS + FALLBACK_DNS_SERVERS else DEFAULT_DNS_SERVERS
            }
            appendSecondaryFallback && parsed == DEFAULT_DNS_SERVERS -> {
                DEFAULT_DNS_SERVERS + FALLBACK_DNS_SERVERS
            }
            else -> parsed
        }
    }

    fun sanitizeDns(raw: String): String = sanitizeDnsList(raw).first()

    fun computeIpv4PublicRoutesExcludingLan(
        excludedCidrs: List<Pair<String, Int>> = IPV4_LAN_PREFIXES,
    ) = publicRoutes(4, excludedCidrs)

    // Positive routes on all versions, including API 29–32 without excludeRoute.
    fun publicRoutes(bytes: Int, excluded: List<Pair<String, Int>>): List<Pair<String, Int>> {
        val prefixes = excluded.map { (address, length) ->
            val network = java.net.InetAddress.getByName(address).address
            require(network.size == bytes && length in 0..bytes * 8)
            network to length
        }
        val routes = mutableListOf<Pair<String, Int>>()
        fun split(base: ByteArray, depth: Int, remaining: List<Pair<ByteArray, Int>>) {
            if (remaining.any { it.second == depth }) return
            if (remaining.isEmpty()) {
                routes += java.net.InetAddress.getByAddress(base).hostAddress!! to depth
                return
            }
            val index = depth / 8
            val bit = 128 shr (depth % 8)
            val (left, right) = remaining.partition { it.first[index].toInt() and bit == 0 }
            split(base, depth + 1, left)
            val upper = base.copyOf()
            upper[index] = (upper[index].toInt() or bit).toByte()
            split(upper, depth + 1, right)
        }
        split(ByteArray(bytes), 0, prefixes)
        return routes
    }
}
