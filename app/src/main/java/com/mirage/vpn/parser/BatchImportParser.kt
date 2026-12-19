package com.mirage.vpn.parser

import com.mirage.vpn.data.VpnProfile

data class ParsedBatchInput(
    val subscriptionUrls: List<String>,
    val manualProfiles: List<VpnProfile>,
    val invalidLines: Int,
    val firstError: String? = null,
)

object BatchImportParser {

    private val shareSchemes = listOf("vless://", "vmess://", "trojan://", "ss://", "hy2://", "hysteria2://")

    fun parse(rawInput: String): ParsedBatchInput {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) {
            return ParsedBatchInput(emptyList(), emptyList(), 0)
        }

        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            val jsonProfiles = SubscriptionParser.parse(trimmed)
            if (jsonProfiles.isNotEmpty()) {
                return ParsedBatchInput(emptyList(), jsonProfiles, 0)
            }
        }

        val urls = LinkedHashSet<String>()
        val profiles = ArrayList<VpnProfile>()
        var invalid = 0
        var firstError: String? = null

        parseLinesRecursive(trimmed, depth = 0, urls = urls, profiles = profiles) { reason ->
            if (firstError == null) firstError = reason
            invalid++
        }

        if (urls.isEmpty() && profiles.isEmpty()) {
            val decoded = Base64Helper.decodeLenient(trimmed)
            if (!decoded.isNullOrBlank() && decoded != trimmed) {
                invalid = 0
                parseLinesRecursive(decoded, depth = 1, urls = urls, profiles = profiles) { reason ->
                    if (firstError == null) firstError = reason
                    invalid++
                }
            }
        }

        return ParsedBatchInput(
            subscriptionUrls = urls.toList(),
            manualProfiles = profiles,
            invalidLines = invalid,
            firstError = firstError,
        )
    }

    private fun parseLinesRecursive(
        text: String,
        depth: Int,
        urls: MutableSet<String>,
        profiles: MutableList<VpnProfile>,
        onInvalid: (String?) -> Unit,
    ) {
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        for ((idx, line) in lines.withIndex()) {
            if (line.startsWith("#") || line.startsWith("//")) continue
            val lower = line.lowercase()
            when {
                lower.startsWith("http://") || lower.startsWith("https://") -> {
                    urls.add(line)
                }

                shareSchemes.any { lower.startsWith(it) } -> {
                    var reason: String? = null
                    val parsed = ShareLinkParsers.parseUri(line, idx) { reason = it }
                    if (parsed != null) {
                        val key = ShareLinkParsers.canonicalDedupKey(parsed.rawUri, parsed.configJson)
                        profiles.add(parsed.copy(dedupKey = key, originalOrder = profiles.size))
                    } else {
                        onInvalid(reason)
                    }
                }

                line.startsWith("{") || line.startsWith("[") -> {
                    val parsedJson = SubscriptionParser.parse(line)
                    if (parsedJson.isNotEmpty()) {
                        parsedJson.forEach { p ->
                            profiles.add(p.copy(originalOrder = profiles.size))
                        }
                    } else {
                        onInvalid(null)
                    }
                }

                depth == 0 -> {
                    val decoded = Base64Helper.decodeLenient(line)
                    if (!decoded.isNullOrBlank() && decoded != line &&
                        (decoded.contains("://") || decoded.trimStart().startsWith("{") || decoded.trimStart().startsWith("["))
                    ) {
                        parseLinesRecursive(decoded, depth = 1, urls = urls, profiles = profiles, onInvalid = onInvalid)
                    } else {
                        onInvalid(null)
                    }
                }

                else -> onInvalid(null)
            }
        }
    }
}
