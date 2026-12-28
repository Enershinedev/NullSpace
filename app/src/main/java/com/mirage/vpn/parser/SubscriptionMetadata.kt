package com.mirage.vpn.parser

import com.mirage.vpn.data.ProviderDetails
import com.mirage.vpn.data.SubscriptionInfo
import java.net.URI
import java.util.Base64

internal object SubscriptionMetadata {
    const val MAX_ANNOUNCEMENT = 4096
    private const val MAX_FIELD = 16384
    private val fields = setOf(
        "subscription-userinfo", "profile-title", "content-disposition", "profile-update-interval",
        "announce", "announce-url", "support-url", "profile-web-page-url",
    )

    // Hiddify also accepts metadata in comments in the first ten lines of the URI list.
    fun comments(lines: List<String>): Map<String, String> = buildMap {
        for (line in lines.take(10)) {
            val text = line.trimStart()
            if (text.length > MAX_FIELD || !(text.startsWith('#') || text.startsWith("//"))) continue
            val key = text.drop(if (text.startsWith('#')) 1 else 2).substringBefore(':').trim().lowercase()
            if (key in fields) put(key, text.substringAfter(':', "").trim())
        }
    }

    fun parse(url: String, headers: Map<String, String>, nowMs: Long = System.currentTimeMillis()): SubscriptionInfo {
        val values = headers.entries.filter { it.key.lowercase() in fields && it.value.length <= MAX_FIELD }
            .associate { it.key.lowercase() to it.value.trim() }
        val usage = values["subscription-userinfo"].orEmpty().split(';').associate {
            it.substringBefore('=').trim().lowercase() to it.substringAfter('=', "").trim()
        }
        fun counter(key: String) = usage[key]?.takeIf { it.all { c -> c in '0'..'9' } }?.toLongOrNull()
        val title = title(values["profile-title"]).ifEmpty { filename(values["content-disposition"]) }
        return SubscriptionInfo(
            url = url,
            title = title,
            uploadBytes = counter("upload"),
            downloadBytes = counter("download"),
            totalBytes = counter("total") ?: 0L,
            expireEpochSec = counter("expire")?.takeIf { it in 1..253402300799L } ?: 0L,
            updateIntervalHours = values["profile-update-interval"]?.toIntOrNull()?.takeIf { it > 0 } ?: 0,
            lastUpdatedMs = nowMs,
            provider = ProviderDetails(
                announcement = decode(values["announce"], MAX_ANNOUNCEMENT),
                announcementUrl = safeLink(values["announce-url"]),
                supportUrl = safeLink(values["support-url"]),
                webPageUrl = safeLink(values["profile-web-page-url"]),
            ),
        )
    }

    fun withComments(info: SubscriptionInfo, comments: Map<String, String>): SubscriptionInfo {
        if (comments.isEmpty()) return info
        val fallback = parse(info.url, comments, info.lastUpdatedMs)
        val http = info.provider
        val body = fallback.provider
        val hasUsage = info.uploadBytes != null || info.downloadBytes != null ||
            info.totalBytes > 0 || info.expireEpochSec > 0
        return info.copy(
            title = info.title.ifEmpty { fallback.title },
            uploadBytes = if (hasUsage) info.uploadBytes else fallback.uploadBytes,
            downloadBytes = if (hasUsage) info.downloadBytes else fallback.downloadBytes,
            totalBytes = if (hasUsage) info.totalBytes else fallback.totalBytes,
            expireEpochSec = if (hasUsage) info.expireEpochSec else fallback.expireEpochSec,
            updateIntervalHours = info.updateIntervalHours.takeIf { it > 0 } ?: fallback.updateIntervalHours,
            provider = ProviderDetails(
                announcement = http.announcement.ifEmpty { body.announcement },
                announcementUrl = http.announcementUrl ?: body.announcementUrl,
                supportUrl = http.supportUrl ?: body.supportUrl,
                webPageUrl = http.webPageUrl ?: body.webPageUrl,
            ),
        )
    }

    fun safeLink(raw: String?): String? {
        val value = raw?.takeIf { it.length in 1..2048 } ?: return null
        if (value.any { it.isWhitespace() || it.isISOControl() || it == '\\' || bidi(it) }) return null
        val uri = runCatching { URI(value) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", true) || uri.host.isNullOrBlank() || uri.rawUserInfo != null ||
            uri.port != -1 && uri.port !in 1..65535 || uri.rawAuthority.endsWith(':')
        ) return null
        return "https:" + value.substringAfter(':')
    }

    fun title(raw: String?): String = decode(raw, 256, percentEncoded = true).replace('\n', ' ')

    private val filenameParam = Regex("""(?i);\s*filename(\*?)\s*=\s*(?:"([^"]*)"|([^;]*))""")

    private fun filename(header: String?): String {
        if (header == null) return ""
        var plain = ""
        for (match in filenameParam.findAll(header)) {
            val value = (match.groups[2] ?: match.groups[3])?.value?.trim().orEmpty()
            if (match.groupValues[1].isEmpty()) {
                plain = value
            } else if (value.startsWith("UTF-8'", true)) {
                val encoded = value.substringAfter("'").substringAfter("'", "")
                val name = clean(ShareLinkParsers.percentDecode(encoded), 256)
                if (name.isNotBlank()) return name.substringAfterLast('/').substringAfterLast('\\').replace('\n', ' ')
            }
        }
        return clean(utf8Header(plain), 256).substringAfterLast('/').substringAfterLast('\\').replace('\n', ' ')
    }

    // SOCKS exposes wire octets as Latin-1. Only repair a lossless, valid UTF-8 sequence.
    private fun utf8Header(value: String): String {
        if (value.all { it.code < 128 } || value.any { it.code > 255 }) return value
        return runCatching { value.toByteArray(Charsets.ISO_8859_1).decodeToString(throwOnInvalidSequence = true) }
            .getOrDefault(value)
    }

    private fun decode(raw: String?, max: Int, percentEncoded: Boolean = false): String {
        val value = raw?.takeIf { it.length <= MAX_FIELD }?.trim().orEmpty()
        if (value.isEmpty()) return ""
        val explicit = value.startsWith("base64:", ignoreCase = true)
        val candidate = if (explicit) value.substringAfter(':').trim() else value
        // Bare ASCII words are ambiguous. Require padding or strong evidence in decoded UTF-8.
        if (explicit || (candidate.length >= 8 && candidate.none { it.isWhitespace() })) {
            val encoded = candidate.replace('-', '+').replace('_', '/')
            val decoded = runCatching {
                val bytes = Base64.getDecoder().decode(encoded)
                if (Base64.getEncoder().withoutPadding().encodeToString(bytes) != encoded.trimEnd('=')) return@runCatching null
                bytes.decodeToString(throwOnInvalidSequence = true)
            }.getOrNull()
            if (decoded != null && decoded.none { it.isISOControl() && it !in "\r\n\t" } &&
                (explicit || encoded.endsWith('=') || decoded.any { it.code > 127 || it.isWhitespace() })
            ) return clean(decoded, max)
            if (explicit) return ""
        }
        val plain = utf8Header(value)
        return clean(if (percentEncoded) ShareLinkParsers.percentDecode(plain) else plain, max)
    }

    private fun bidi(c: Char) = c in '\u202A'..'\u202E' || c in '\u2066'..'\u2069'

    fun clean(value: String, max: Int): String {
        if (value.length > max || '\uFFFD' in value) return ""
        return value.replace("\r\n", "\n").replace('\r', '\n')
            .filterNot { bidi(it) || (it.isISOControl() && it != '\n' && it != '\t') }.trim()
    }
}
