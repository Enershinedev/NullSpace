package com.mirage.vpn.parser

import java.net.URI
import java.net.URLDecoder

object DeepLinkParser {

    private val directSchemes = listOf("vless://", "vmess://", "trojan://", "ss://", "hy2://", "hysteria2://")

    fun extractImportPayload(rawUri: String?): String? {
        val trimmed = rawUri?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val lower = trimmed.lowercase()

        if (directSchemes.any { lower.startsWith(it) }) {
            return trimmed
        }

        if (lower.startsWith("nullspace://")) {
            val parsed = runCatching { URI(trimmed) }.getOrNull() ?: return null
            val rawQuery = parsed.rawQuery ?: return null
            for (pair in rawQuery.split('&')) {
                val eq = pair.indexOf('=')
                if (eq <= 0) continue
                val key = decodePercentPreservingPlus(pair.substring(0, eq)).lowercase()
                if (key == "url" || key == "config") {
                    val value = decodePercentPreservingPlus(pair.substring(eq + 1)).trim()
                    if (value.isNotEmpty()) return value
                }
            }
        }
        return null
    }

    private fun decodePercentPreservingPlus(input: String): String =
        runCatching {
            URLDecoder.decode(input.replace("+", "%2B"), "UTF-8")
        }.getOrDefault(input)
}
