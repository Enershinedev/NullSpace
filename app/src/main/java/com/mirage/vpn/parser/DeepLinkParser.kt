package com.mirage.vpn.parser

import java.net.URI

object DeepLinkParser {

    private val directSchemes = ShareLinkParsers.SUPPORTED_SCHEMES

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
                val key = ShareLinkParsers.percentDecode(pair.substring(0, eq)).lowercase()
                if (key == "url" || key == "config") {
                    val value = ShareLinkParsers.percentDecode(pair.substring(eq + 1)).trim()
                    if (value.isNotEmpty()) return value
                }
            }
        }
        return null
    }
}
