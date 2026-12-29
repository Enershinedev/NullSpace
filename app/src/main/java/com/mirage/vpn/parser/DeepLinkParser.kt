package com.mirage.vpn.parser

import java.net.URI

internal data class DeepLinkPreview(
    val rawUri: String,
    val payload: String,
    val scheme: String,
    val targetSummary: String,
)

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

    internal fun parseForConfirmation(rawUri: String?): DeepLinkPreview? {
        val trimmed = rawUri?.trim().orEmpty()
        val payload = extractImportPayload(trimmed) ?: return null
        val scheme = trimmed.substringBefore("://", missingDelimiterValue = "link").take(16).lowercase()
        val payloadScheme = payload.substringBefore("://", missingDelimiterValue = "").take(16).lowercase()
        val targetSummary = when {
            payloadScheme == "https" || payloadScheme == "http" -> {
                val host = runCatching { URI(payload).host }.getOrNull()?.takeIf { it.isNotBlank() }
                if (host != null) "Подписка ($payloadScheme://$host)" else "Подписка ($payloadScheme)"
            }
            payloadScheme == "vmess" -> "Профиль VMESS"
            payloadScheme.isNotEmpty() -> {
                val afterScheme = payload.substringAfter("://")
                if ('@' !in afterScheme) {
                    "Профиль ${payloadScheme.uppercase()}"
                } else {
                    val hostPart = afterScheme.substringAfterLast('@')
                        .substringBefore('/')
                        .substringBefore('?')
                        .substringBefore('#')
                        .trim()
                    val safeHost = when {
                        hostPart.startsWith('[') -> hostPart.substringBefore(']') + "]"
                        ':' in hostPart -> hostPart.substringBeforeLast(':')
                        else -> hostPart
                    }.takeIf { it.isNotBlank() && it.length <= 80 }
                    if (safeHost != null) "Профиль ${payloadScheme.uppercase()} ($safeHost)" else "Профиль ${payloadScheme.uppercase()}"
                }
            }
            else -> "Конфигурация"
        }
        return DeepLinkPreview(
            rawUri = trimmed,
            payload = payload,
            scheme = scheme,
            targetSummary = targetSummary,
        )
    }
}
