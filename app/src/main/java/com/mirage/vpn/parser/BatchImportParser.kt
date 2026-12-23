package com.mirage.vpn.parser

import com.mirage.vpn.data.VpnProfile

data class ParsedBatchInput(
    val subscriptionUrls: List<String>,
    val manualProfiles: List<VpnProfile>,
    val invalidLines: Int,
    val firstError: String? = null,
    val unsupportedLines: Int = 0,
)

object BatchImportSummary {
    fun format(
        addedSubs: Int = 0,
        updatedSubs: Int = 0,
        addedManual: Int = 0,
        skippedManual: Int = 0,
        unsupportedCount: Int = 0,
        invalidCount: Int = 0,
        failedUrls: Int = 0,
        reason: String? = null,
    ): String {
        val acceptedTotal = addedSubs + updatedSubs + addedManual
        val parts = buildList {
            if (addedSubs > 0) add("подписок +$addedSubs")
            if (updatedSubs > 0) add("обновлено $updatedSubs")
            if (addedManual > 0) add("ключей +$addedManual")
            if (skippedManual > 0) add("пропущено дублей: $skippedManual")
            if (unsupportedCount > 0) add("неподдерживаемых: $unsupportedCount")
            val errorsTotal = invalidCount + failedUrls
            if (errorsTotal > 0) add("ошибок: $errorsTotal")
        }
        val cleanReason = reason?.trim()?.takeIf { it.isNotEmpty() }
        if (acceptedTotal == 0 && skippedManual == 0 && parts.isEmpty()) {
            return cleanReason ?: "Изменений не внесено"
        }
        val base = if (parts.isNotEmpty()) parts.joinToString(" • ") else "Изменений не внесено"
        return if (cleanReason != null && (unsupportedCount > 0 || invalidCount > 0 || failedUrls > 0)) {
            "$base. Причина: $cleanReason"
        } else {
            base
        }
    }
}

object BatchImportParser {

    private val shareSchemes = ShareLinkParsers.SUPPORTED_SCHEMES
    private val uriSchemeRegex = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://")

    fun parse(rawInput: String): ParsedBatchInput {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) {
            return ParsedBatchInput(emptyList(), emptyList(), 0)
        }

        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            val report = SubscriptionParser.parseDetailed(trimmed)
            if (report.profiles.isNotEmpty()) {
                return ParsedBatchInput(emptyList(), report.profiles, 0)
            }
            if (report.unsupportedCount > 0 || report.invalidCount > 0) {
                return ParsedBatchInput(
                    subscriptionUrls = emptyList(),
                    manualProfiles = emptyList(),
                    invalidLines = report.invalidCount,
                    firstError = report.firstReason,
                    unsupportedLines = report.unsupportedCount,
                )
            }
        }

        val urls = LinkedHashSet<String>()
        val profiles = ArrayList<VpnProfile>()
        var invalid = 0
        var unsupported = 0
        var firstError: String? = null

        parseLinesRecursive(
            text = trimmed,
            depth = 0,
            urls = urls,
            profiles = profiles,
            onInvalid = { reason ->
                if (firstError == null && reason != null) firstError = reason
                invalid++
            },
            onUnsupported = { reason ->
                if (firstError == null && reason != null) firstError = reason
                unsupported++
            },
        )

        if (urls.isEmpty() && profiles.isEmpty() && unsupported == 0) {
            val decoded = Base64Helper.decodeLenient(trimmed)
            if (!decoded.isNullOrBlank() && decoded != trimmed) {
                val decodedTrimmed = decoded.trim()
                if (decodedTrimmed.startsWith("{") || decodedTrimmed.startsWith("[")) {
                    val report = SubscriptionParser.parseDetailed(decodedTrimmed)
                    if (report.profiles.isNotEmpty() || report.unsupportedCount > 0 || report.invalidCount > 0) {
                        return ParsedBatchInput(
                            subscriptionUrls = emptyList(),
                            manualProfiles = report.profiles,
                            invalidLines = report.invalidCount,
                            firstError = report.firstReason,
                            unsupportedLines = report.unsupportedCount,
                        )
                    }
                }
                invalid = 0
                unsupported = 0
                firstError = null
                parseLinesRecursive(
                    text = decoded,
                    depth = 1,
                    urls = urls,
                    profiles = profiles,
                    onInvalid = { reason ->
                        if (firstError == null && reason != null) firstError = reason
                        invalid++
                    },
                    onUnsupported = { reason ->
                        if (firstError == null && reason != null) firstError = reason
                        unsupported++
                    },
                )
            }
        }

        return ParsedBatchInput(
            subscriptionUrls = urls.toList(),
            manualProfiles = profiles,
            invalidLines = invalid,
            firstError = firstError,
            unsupportedLines = unsupported,
        )
    }

    private fun parseLinesRecursive(
        text: String,
        depth: Int,
        urls: MutableSet<String>,
        profiles: MutableList<VpnProfile>,
        onInvalid: (String?) -> Unit,
        onUnsupported: (String?) -> Unit,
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
                    } else if (reason == ShareLinkParsers.UNSUPPORTED_SS_PLUGIN_REASON) {
                        onUnsupported(reason)
                    } else {
                        onInvalid(reason)
                    }
                }

                line.startsWith("{") || line.startsWith("[") -> {
                    val report = SubscriptionParser.parseDetailed(line)
                    if (report.profiles.isNotEmpty()) {
                        report.profiles.forEach { p ->
                            profiles.add(p.copy(originalOrder = profiles.size))
                        }
                    } else if (report.unsupportedCount > 0) {
                        onUnsupported(report.firstReason)
                    } else {
                        onInvalid(report.firstReason)
                    }
                }

                uriSchemeRegex.containsMatchIn(line) -> {
                    onUnsupported(SubscriptionParser.UNSUPPORTED_PROTOCOL_REASON)
                }

                depth == 0 -> {
                    val decoded = Base64Helper.decodeLenient(line)
                    if (!decoded.isNullOrBlank() && decoded != line &&
                        (decoded.contains("://") || decoded.trimStart().startsWith("{") || decoded.trimStart().startsWith("["))
                    ) {
                        parseLinesRecursive(decoded, depth = 1, urls = urls, profiles = profiles, onInvalid = onInvalid, onUnsupported = onUnsupported)
                    } else {
                        onInvalid(null)
                    }
                }

                else -> onInvalid(null)
            }
        }
    }
}
