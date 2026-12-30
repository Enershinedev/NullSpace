package com.mirage.vpn.data

import android.content.Context
import android.os.Debug
import android.util.Log
import com.mirage.vpn.BuildConfig
import java.io.File
import java.io.PrintWriter
import java.io.RandomAccessFile
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

enum class LogLevel(val label: String) {
    DEBUG("DEBUG"),
    INFO("INFO "),
    WARN("WARN "),
    ERROR("ERROR"),
}

object LogSanitizer {

    const val REDACTED_FALLBACK_LINE = "[строка скрыта: чувствительные данные]"

    private val shareLinkRegex = Regex(
        """\b(vless|vmess|trojan|ss|hy2|hysteria2|nullspace)://[^\s"']+""",
        RegexOption.IGNORE_CASE,
    )
    private val httpUrlWithPathRegex = Regex(
        """\b(https?)://([^/\s"'?#]+)([^\s"']*)""",
        RegexOption.IGNORE_CASE,
    )
    private val uuidRegex = Regex(
        """\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\b""",
    )
    private val jwtRegex = Regex("""\beyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\b""")
    private val hex64Regex = Regex("""\b[0-9a-fA-F]{64}\b""")

    private val logHeaderRegex = Regex("""^\[([^]]+)] \[(DEBUG|INFO|WARN|ERROR) *] """)
    private val tagPrefixRegex = Regex("""^\[[^]]+] """)
    private val safeStackFrameRegex = Regex("""^[ \t]+(?:at\s+[A-Za-z0-9_$.<>]+\([^)\r\n]*\)|\.\.\.\s+\d+\s+more)$""")
    private val suppressedPrefixRegex = Regex("""^[ \t]*Suppressed:\s+""")
    private val unclosedJsonSecretRegex = Regex(
        """(?i)"(?:password|pass|auth|obfs-password|privateKey|publicKey|secretKey|preSharedKey|pbk|sid|shortId|token|secret|authorization|proxy-authorization|salamander|seed|ech|echConfigList|pinSHA256|pcs|sni|serverName|username|user|server|address|host|profileName|newName|groupName|profile|rawUri|configJson|description|fingerprint|networkKey|profileKey|policyKey)"\s*:\s*"(?!(?:\*\*\*"|$))[^"]*$""",
    )
    private val residualAuthRegex = Regex("""(?i)\b(?:proxy-)?authorization\s*[=:]\s*(?!\*\*\*(?:\s|$|[,;}\]&|]))""")
    private val residualAuthSchemeRegex = Regex("""(?i)\b(?:bearer|basic)\s+(?!\*\*\*(?:\s|$|[,;}\]&|]))\S""")
    private val residualShareUriRegex = Regex("""(?i)\b(?:vless|vmess|trojan|ss|hy2|hysteria2|nullspace)://(?!<redacted>)""")
    private val residualDigestSchemeRegex = Regex(
        """(?i)\bdigest\s+(?:username|realm|nonce|uri|qop|nc|cnonce|response|opaque|algorithm)\s*=""",
    )
    private val residualDigestParamRegex = Regex(
        """(?i)\b(?:username|realm|nonce|cnonce|opaque|response)\s*=\s*(?!\*\*\*(?:\s|$|[,;}\]&|]))""",
    )
    private val unicodeEscapeRegex = Regex("""\\u([0-9a-fA-F]{4})""")
    private val kvNextKeyBoundaryRegex = Regex("""\s+[A-Za-z][A-Za-z0-9_-]*\s*[=:]""")

    private val digestParamNames = setOf(
        "username", "realm", "nonce", "uri", "qop", "nc", "cnonce",
        "response", "opaque", "algorithm", "stale", "domain", "userhash", "charset",
    )

    private val secretFieldKeys = setOf(
        "password", "pass", "auth", "obfs-password", "privatekey", "publickey",
        "pbk", "sid", "shortid", "token", "secret", "authorization",
        "proxy-authorization", "salamander", "seed", "ech", "echconfiglist",
        "pinsha256", "pcs", "id", "sni", "servername", "username", "user",
        "server", "address", "host", "profilename", "newname", "groupname",
        "profile", "rawuri", "configjson", "description", "fingerprint",
        "networkkey", "profilekey", "policykey", "secretkey", "presharedkey",
    )

    private val spaceAllowingKvKeys = setOf(
        "password", "pass", "auth", "obfs-password", "secret", "token",
        "salamander", "username", "user", "profilename", "newname",
        "groupname", "description", "profile", "servername", "sni",
        "host", "server", "address",
    )

    internal val sensitiveParamKeys = setOf(
        "profile", "profilename", "newname", "groupname", "rawuri", "configjson",
        "auth", "password", "pass", "token", "secret", "authorization",
        "proxy-authorization", "sni", "servername", "host", "server", "address",
        "username", "user", "stdout", "stderr", "description", "obfs-password",
        "privatekey", "publickey", "pbk", "shortid", "salamander", "seed",
        "ech", "echconfiglist", "pinsha256", "pcs", "fingerprint",
        "networkkey", "profilekey", "policykey", "secretkey", "presharedkey",
    )

    fun redact(input: String): String {
        if (input.isEmpty()) return input
        var out = redactPass(input)
        if ('\\' !in out) return out

        repeat(3) {
            val prev = out
            val wsDecoded = decodeUnicodeAndControlEscapes(out)
            out = if (wsDecoded != out) redactPass(wsDecoded) else out
            if (shouldDecodeQuoteEscapes(out)) {
                val quoteDecoded = decodeQuoteEscapes(out)
                if (quoteDecoded != out) {
                    out = redactPass(quoteDecoded)
                }
            }
            if (out == prev) return out
        }
        return out
    }

    private fun redactPass(input: String): String {
        var out = shareLinkRegex.replace(input) { m -> "${m.groupValues[1].lowercase()}://<redacted>" }
        out = httpUrlWithPathRegex.replace(out) { m ->
            val scheme = m.groupValues[1].lowercase()
            val rawHost = m.groupValues[2]
            val host = if ('@' in rawHost) "<redacted>@${rawHost.substringAfterLast('@')}" else rawHost
            val suffix = m.groupValues[3]
            if (suffix.isNotEmpty() && suffix != "/") "$scheme://$host/<redacted>" else "$scheme://$host$suffix"
        }
        out = uuidRegex.replace(out, "<uuid>")
        out = redactJsonSecrets(out)
        out = redactAuthorizationHeaders(out)
        out = redactStandaloneAuthSchemes(out)
        out = redactKvSecrets(out)
        out = jwtRegex.replace(out, "<jwt>")
        out = hex64Regex.replace(out, "<hash>")
        return out
    }

    private fun decodeUnicodeAndControlEscapes(input: String): String {
        var s = input
        if ("\\u" in s) {
            s = unicodeEscapeRegex.replace(s) { m ->
                val code = m.groupValues[1].toInt(16)
                when {
                    code == 0x09 -> "\t"
                    code == 0x0A -> "\n"
                    code == 0x0D -> "\r"
                    code in 0x20..0x7E -> code.toChar().toString()
                    else -> m.value
                }
            }
        }
        if ('\\' !in s) return s
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    'n' -> {
                        sb.append('\n')
                        i += 2
                        continue
                    }
                    'r' -> {
                        sb.append('\r')
                        i += 2
                        continue
                    }
                    't' -> {
                        sb.append('\t')
                        i += 2
                        continue
                    }
                    '/' -> {
                        sb.append('/')
                        i += 2
                        continue
                    }
                }
            }
            sb.append(c)
            i++
        }
        return sb.toString()
    }

    private fun shouldDecodeQuoteEscapes(s: String): Boolean =
        "\\\"" in s || "\\'" in s || "\\\\\"" in s

    private fun decodeQuoteEscapes(s: String): String {
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                val next = s[i + 1]
                if (next == '"' || next == '\'' || next == '\\') {
                    sb.append(next)
                    i += 2
                    continue
                }
            }
            sb.append(c)
            i++
        }
        return sb.toString()
    }

    private fun redactJsonSecrets(input: String): String {
        val len = input.length
        var i = 0
        var out: StringBuilder? = null
        var lastCopied = 0

        while (i < len) {
            if (input[i] != '"') {
                i++
                continue
            }
            val keyStart = i + 1
            var keyEnd = keyStart
            while (keyEnd < len && input[keyEnd] != '"' && input[keyEnd] != '\r' && input[keyEnd] != '\n') {
                if (input[keyEnd] == '\\') break
                keyEnd++
            }
            if (keyEnd >= len || input[keyEnd] != '"' || keyEnd == keyStart) {
                i++
                continue
            }
            val key = input.substring(keyStart, keyEnd).lowercase(Locale.US)
            if (key !in secretFieldKeys) {
                i = keyEnd + 1
                continue
            }
            var p = keyEnd + 1
            while (p < len && isHorizontalWs(input[p])) p++
            if (p >= len || input[p] != ':') {
                i = keyEnd + 1
                continue
            }
            p++
            while (p < len && isHorizontalWs(input[p])) p++
            if (p >= len || input[p] != '"') {
                i = keyEnd + 1
                continue
            }
            val valStart = p + 1
            var q = valStart
            while (q < len && input[q] != '\r' && input[q] != '\n') {
                if (input[q] == '\\' && q + 1 < len) {
                    q += 2
                    continue
                }
                if (input[q] == '"') break
                q++
            }
            val valIsAlreadyMasked = q - valStart == 3 &&
                input.regionMatches(valStart, "***", 0, 3, ignoreCase = false)
            if (valIsAlreadyMasked) {
                i = if (q < len && input[q] == '"') q + 1 else q
                continue
            }
            val sb = out ?: StringBuilder(len).also { out = it }
            sb.append(input, lastCopied, valStart)
            sb.append("***")
            if (q < len && input[q] == '"') {
                sb.append('"')
                q++
            }
            lastCopied = q
            i = q
        }

        val sb = out ?: return input
        sb.append(input, lastCopied, len)
        return sb.toString()
    }

    private fun redactKvSecrets(input: String): String {
        val len = input.length
        var i = 0
        var out: StringBuilder? = null
        var lastCopied = 0

        while (i < len) {
            val ch = input[i]
            if (!ch.isLetter()) {
                i++
                continue
            }
            if (i > 0 && (isWordChar(input[i - 1]) || input[i - 1] == '-')) {
                i++
                continue
            }
            var keyEnd = i
            while (keyEnd < len && (isWordChar(input[keyEnd]) || input[keyEnd] == '-')) {
                keyEnd++
            }
            val key = input.substring(i, keyEnd).lowercase(Locale.US)
            if (key == "id" || key !in secretFieldKeys) {
                i = keyEnd
                continue
            }
            var p = keyEnd
            while (p < len && isHorizontalWs(input[p])) p++
            if (p >= len || (input[p] != '=' && input[p] != ':')) {
                i = keyEnd
                continue
            }
            p++
            while (p < len && isHorizontalWs(input[p])) p++
            if (p >= len || input[p] == '\r' || input[p] == '\n') {
                i = p
                continue
            }

            val valStart = p
            val qChar = input[p]
            val valEnd: Int
            if (qChar == '"' || qChar == '\'') {
                var q = p + 1
                while (q < len && input[q] != '\r' && input[q] != '\n') {
                    if (input[q] == '\\' && q + 1 < len) {
                        q += 2
                        continue
                    }
                    if (input[q] == qChar) {
                        q++
                        break
                    }
                    q++
                }
                valEnd = q
            } else if (key in spaceAllowingKvKeys) {
                var q = p
                while (q < len && input[q] !in ",;|&}\r\n]") {
                    q++
                }
                val rawSliceEnd = q
                val nextKey = kvNextKeyBoundaryRegex.find(input.substring(valStart, rawSliceEnd))
                var candidateEnd = if (nextKey != null) valStart + nextKey.range.first else rawSliceEnd
                while (candidateEnd > valStart && isHorizontalWs(input[candidateEnd - 1])) {
                    candidateEnd--
                }
                valEnd = candidateEnd
            } else {
                var q = p
                while (q < len && !input[q].isWhitespace() && input[q] !in ",;'\"&|}]") {
                    q++
                }
                valEnd = q
            }

            if (valEnd <= valStart) {
                i = keyEnd
                continue
            }
            val alreadyMasked = valEnd - valStart == 3 &&
                input.regionMatches(valStart, "***", 0, 3, ignoreCase = false)
            if (alreadyMasked) {
                i = valEnd
                continue
            }

            val sb = out ?: StringBuilder(len).also { out = it }
            sb.append(input, lastCopied, valStart)
            sb.append("***")
            lastCopied = valEnd
            i = valEnd
        }

        val sb = out ?: return input
        sb.append(input, lastCopied, len)
        return sb.toString()
    }

    internal fun hasSuspiciousResidualSecret(text: String): Boolean =
        unclosedJsonSecretRegex.containsMatchIn(text) ||
            residualAuthRegex.containsMatchIn(text) ||
            residualAuthSchemeRegex.containsMatchIn(text) ||
            residualShareUriRegex.containsMatchIn(text) ||
            residualDigestSchemeRegex.containsMatchIn(text) ||
            residualDigestParamRegex.containsMatchIn(text)

    internal fun sanitizeReadLines(lines: List<String>): List<String> {
        if (lines.isEmpty()) return emptyList()
        val flat = ArrayList<String>(lines.size)
        for (raw in lines) {
            if (raw.isEmpty()) continue
            var start = 0
            while (start <= raw.length) {
                val nl = raw.indexOf('\n', start)
                val end = if (nl < 0) raw.length else nl
                val piece = raw.substring(start, end).trimEnd('\r')
                if (piece.isNotBlank()) {
                    flat.add(piece)
                }
                if (nl < 0) break
                start = nl + 1
            }
        }
        if (flat.isEmpty()) return emptyList()

        val hasAnyLogHeader = flat.any { logHeaderRegex.containsMatchIn(it) }
        val result = ArrayList<String>(flat.size)
        var idx = 0

        if (hasAnyLogHeader) {
            while (idx < flat.size && !logHeaderRegex.containsMatchIn(flat[idx])) {
                val orphan = flat[idx]
                if (safeStackFrameRegex.matches(orphan)) {
                    result.add(redact(orphan))
                } else {
                    result.add(REDACTED_FALLBACK_LINE)
                }
                idx++
            }
        }

        while (idx < flat.size) {
            val block = StringBuilder(flat[idx])
            idx++
            if (hasAnyLogHeader) {
                while (idx < flat.size && !logHeaderRegex.containsMatchIn(flat[idx])) {
                    block.append('\n').append(flat[idx])
                    idx++
                }
            } else {
                while (idx < flat.size && isLikelyRawContinuationLine(flat[idx])) {
                    block.append('\n').append(flat[idx])
                    idx++
                }
            }
            val cleanedBlock = redact(block.toString())
            for (line in cleanedBlock.split('\n')) {
                if (line.isBlank()) continue
                val stamp = logHeaderRegex.find(line)?.value.orEmpty()
                val body = line.drop(stamp.length)
                if (stamp.isEmpty() && isSuspiciousIndentedLine(line)) {
                    result.add(REDACTED_FALLBACK_LINE)
                } else if (hasSuspiciousResidualSecret(body)) {
                    val tagPrefix = tagPrefixRegex.find(body)?.value.orEmpty()
                    result.add("$stamp$tagPrefix$REDACTED_FALLBACK_LINE")
                } else {
                    result.add(line)
                }
            }
        }
        return result
    }

    private fun isLikelyRawContinuationLine(line: String): Boolean {
        if (line.isEmpty()) return false
        if (safeStackFrameRegex.matches(line) || suppressedPrefixRegex.containsMatchIn(line)) return false
        return line[0] == ' ' || line[0] == '\t'
    }

    private fun isSuspiciousIndentedLine(line: String): Boolean {
        if (line.isEmpty() || (line[0] != ' ' && line[0] != '\t')) return false
        if (safeStackFrameRegex.matches(line)) return false
        if (suppressedPrefixRegex.containsMatchIn(line)) return false
        return true
    }

    private fun isWordChar(c: Char): Boolean = c.isLetterOrDigit() || c == '_'

    private fun isHorizontalWs(c: Char): Boolean = c == ' ' || c == '\t'

    private fun startsWithNewEventOrStackBoundary(s: String, pos: Int): Boolean {
        if (pos >= s.length) return true
        // New timestamped log line: [YYYY-
        if (s[pos] == '[' && pos + 5 < s.length &&
            s[pos + 1].isDigit() && s[pos + 2].isDigit() && s[pos + 3].isDigit() && s[pos + 4].isDigit() &&
            s[pos + 5] == '-'
        ) {
            return true
        }
        if (s.regionMatches(pos, "Caused by:", 0, 10, ignoreCase = false)) return true
        var p = pos
        while (p < s.length && isHorizontalWs(s[p])) p++
        if (p < s.length) {
            if (s.regionMatches(p, "at ", 0, 3, ignoreCase = false)) return true
            if (s.regionMatches(p, "Suppressed:", 0, 11, ignoreCase = false)) return true
            if (s.regionMatches(p, "... ", 0, 4, ignoreCase = false)) return true
            if (s.regionMatches(p, "Caused by:", 0, 10, ignoreCase = false)) return true
        }
        return false
    }

    private fun skipLineBreak(s: String, pos: Int): Int {
        if (pos >= s.length) return pos
        return when {
            s[pos] == '\r' && pos + 1 < s.length && s[pos + 1] == '\n' -> pos + 2
            s[pos] == '\r' || s[pos] == '\n' -> pos + 1
            else -> pos
        }
    }

    private fun matchesDigestParamAt(s: String, pos: Int): Boolean {
        var p = pos
        while (p < s.length && (isHorizontalWs(s[p]) || s[p] == '\r' || s[p] == '\n')) p++
        val start = p
        while (p < s.length && (s[p].isLetter() || s[p] == '-')) p++
        if (p == start || p >= s.length) return false
        val name = s.substring(start, p).lowercase(Locale.US)
        if (name !in digestParamNames) return false
        while (p < s.length && isHorizontalWs(s[p])) p++
        return p < s.length && s[p] == '='
    }

    private fun matchAuthHeaderName(s: String, pos: Int): Int {
        if (pos > 0 && (isWordChar(s[pos - 1]) || s[pos - 1] == '-')) return -1
        if (s.regionMatches(pos, "proxy-authorization", 0, 19, ignoreCase = true)) {
            val end = pos + 19
            if (end >= s.length || !isWordChar(s[end])) return end
        }
        if (s.regionMatches(pos, "authorization", 0, 13, ignoreCase = true)) {
            val end = pos + 13
            if (end >= s.length || !isWordChar(s[end])) return end
        }
        return -1
    }

    private fun redactAuthorizationHeaders(input: String): String {
        val len = input.length
        var i = 0
        var out: StringBuilder? = null
        var lastCopied = 0

        while (i < len) {
            val c = input[i]
            if (c != 'a' && c != 'A' && c != 'p' && c != 'P') {
                i++
                continue
            }
            val nameEnd = matchAuthHeaderName(input, i)
            if (nameEnd < 0) {
                i++
                continue
            }

            // Handle JSON key form (including unclosed quote): "authorization": "secret...
            if (i > 0 && input[i - 1] == '"' && nameEnd < len && input[nameEnd] == '"') {
                var p = nameEnd + 1
                while (p < len && isHorizontalWs(input[p])) p++
                if (p < len && input[p] == ':') {
                    p++
                    while (p < len && isHorizontalWs(input[p])) p++
                    if (p < len && input[p] == '"') {
                        val valStart = p + 1
                        var q = valStart
                        while (q < len && input[q] != '\r' && input[q] != '\n') {
                            if (input[q] == '\\' && q + 1 < len) {
                                q += 2
                                continue
                            }
                            if (input[q] == '"') break
                            q++
                        }
                        val sb = out ?: StringBuilder(len).also { out = it }
                        sb.append(input, lastCopied, valStart)
                        sb.append("***")
                        if (q < len && input[q] == '"') {
                            sb.append('"')
                            q++
                        }
                        lastCopied = q
                        i = q
                        continue
                    }
                }
            }

            var p = nameEnd
            while (p < len && isHorizontalWs(input[p])) p++
            if (p >= len || (input[p] != ':' && input[p] != '=')) {
                i = nameEnd
                continue
            }
            val sep = input[p]
            val sepPos = p
            p++

            val afterSep = p
            while (p < len && isHorizontalWs(input[p])) p++

            val prefix = if (sep == ':') {
                input.substring(i, sepPos + 1) + " "
            } else {
                input.substring(i, sepPos + 1)
            }

            // Allow newline right after Authorization:/= if followed by continuation or value
            var consumedValue = false
            if (p < len && (input[p] == '\r' || input[p] == '\n')) {
                val nextLine = skipLineBreak(input, p)
                if (nextLine < len && input[nextLine] != '\r' && input[nextLine] != '\n' &&
                    !startsWithNewEventOrStackBoundary(input, nextLine)
                ) {
                    p = nextLine
                    while (p < len && isHorizontalWs(input[p])) p++
                }
            }

            // Detect scheme (Digest / Bearer / Basic / Token / ***)
            var isDigest = false
            var sawOnlyScheme = false
            val schemeStart = p
            val schemeProbePos = if (p < len && (input[p] == '"' || input[p] == '\'')) p + 1 else p
            if (schemeProbePos < len) {
                if (input.regionMatches(schemeProbePos, "digest", 0, 6, ignoreCase = true) &&
                    (schemeProbePos + 6 >= len || input[schemeProbePos + 6].isWhitespace() || input[schemeProbePos + 6] == '"' || input[schemeProbePos + 6] == '\'')
                ) {
                    isDigest = true
                    sawOnlyScheme = true
                    if (schemeProbePos == p) p += 6
                } else if (schemeProbePos == p && input.regionMatches(p, "bearer", 0, 6, ignoreCase = true) &&
                    (p + 6 >= len || input[p + 6].isWhitespace() || input[p + 6] == '"' || input[p + 6] == '\'')
                ) {
                    sawOnlyScheme = true
                    p += 6
                } else if (schemeProbePos == p && input.regionMatches(p, "basic", 0, 5, ignoreCase = true) &&
                    (p + 5 >= len || input[p + 5].isWhitespace() || input[p + 5] == '"' || input[p + 5] == '\'')
                ) {
                    sawOnlyScheme = true
                    p += 5
                } else if (schemeProbePos == p && input.regionMatches(p, "***", 0, 3, ignoreCase = false) &&
                    (p + 3 >= len || input[p + 3].isWhitespace() || input[p + 3] in ",;|}])&")
                ) {
                    sawOnlyScheme = true
                    p += 3
                }
            }
            if (p > schemeStart) {
                consumedValue = true
            }

            var inQuote: Char = '\u0000'
            var lastNonWs = p
            var sawCommaInDigest = false

            while (p < len) {
                val ch = input[p]
                if (inQuote != '\u0000') {
                    if (ch == '\\' && p + 1 < len && input[p + 1] != '\r' && input[p + 1] != '\n') {
                        p += 2
                        lastNonWs = p
                        consumedValue = true
                        sawOnlyScheme = false
                        continue
                    }
                    if (ch == inQuote) {
                        inQuote = '\u0000'
                        p++
                        lastNonWs = p
                        consumedValue = true
                        sawOnlyScheme = false
                        continue
                    }
                    if (ch == '\r' || ch == '\n') {
                        val nextLine = skipLineBreak(input, p)
                        if (nextLine < len && !startsWithNewEventOrStackBoundary(input, nextLine) &&
                            input[nextLine] != '\r' && input[nextLine] != '\n'
                        ) {
                            p = nextLine
                            continue
                        }
                        break
                    }
                    p++
                    lastNonWs = p
                    consumedValue = true
                    sawOnlyScheme = false
                    continue
                }

                when (ch) {
                    '"', '\'' -> {
                        inQuote = ch
                        p++
                        lastNonWs = p
                        consumedValue = true
                        sawOnlyScheme = false
                    }
                    ';' -> {
                        if (isDigest && matchesDigestParamAt(input, p + 1)) {
                            p++
                            lastNonWs = p
                        } else {
                            break
                        }
                    }
                    '|', '}', ']', '&' -> break
                    ',' -> {
                        if (isDigest || matchesDigestParamAt(input, p + 1)) {
                            isDigest = true
                            sawCommaInDigest = true
                            p++
                            lastNonWs = p
                        } else {
                            break
                        }
                    }
                    '\r', '\n' -> {
                        val nextLine = skipLineBreak(input, p)
                        if (nextLine >= len || input[nextLine] == '\r' || input[nextLine] == '\n' ||
                            startsWithNewEventOrStackBoundary(input, nextLine)
                        ) {
                            break
                        }
                        val indented = isHorizontalWs(input[nextLine])
                        val digestCont = isDigest && (sawCommaInDigest || matchesDigestParamAt(input, nextLine))
                        val afterSchemeOnly = sawOnlyScheme && !isNewHeaderLine(input, nextLine)
                        if (indented || digestCont || afterSchemeOnly) {
                            p = nextLine
                            while (p < len && isHorizontalWs(input[p])) p++
                            sawCommaInDigest = false
                        } else {
                            break
                        }
                    }
                    ' ', '\t' -> {
                        p++
                    }
                    else -> {
                        // Stop before a repeated Authorization header on the same line if unquoted
                        if ((ch == 'a' || ch == 'A' || ch == 'p' || ch == 'P') &&
                            consumedValue && !sawOnlyScheme && !isDigest &&
                            matchAuthHeaderName(input, p) >= 0
                        ) {
                            break
                        }
                        p++
                        lastNonWs = p
                        consumedValue = true
                        sawOnlyScheme = false
                        sawCommaInDigest = false
                    }
                }
            }

            val endPos = if (consumedValue) lastNonWs else afterSep
            val sb = out ?: StringBuilder(len).also { out = it }
            sb.append(input, lastCopied, i)
            sb.append(prefix).append("***")
            lastCopied = endPos
            i = maxOf(endPos, nameEnd)
        }

        val sb = out ?: return input
        sb.append(input, lastCopied, len)
        return sb.toString()
    }

    private fun isNewHeaderLine(s: String, pos: Int): Boolean {
        var p = pos
        while (p < s.length && isHorizontalWs(s[p])) p++
        return matchAuthHeaderName(s, p) >= 0
    }

    private fun redactStandaloneAuthSchemes(input: String): String {
        val len = input.length
        var i = 0
        var out: StringBuilder? = null
        var lastCopied = 0

        while (i < len) {
            val c = input[i]
            if (c != 'b' && c != 'B' && c != 'd' && c != 'D') {
                i++
                continue
            }
            if (i > 0 && isWordChar(input[i - 1])) {
                i++
                continue
            }
            val (schemeLen, isDigest) = when {
                input.regionMatches(i, "bearer", 0, 6, ignoreCase = true) -> 6 to false
                input.regionMatches(i, "basic", 0, 5, ignoreCase = true) -> 5 to false
                input.regionMatches(i, "digest", 0, 6, ignoreCase = true) -> 6 to true
                else -> {
                    i++
                    continue
                }
            }
            val afterScheme = i + schemeLen
            if (afterScheme >= len || !input[afterScheme].isWhitespace()) {
                i = afterScheme
                continue
            }
            var p = afterScheme
            while (p < len && isHorizontalWs(input[p])) p++
            if (p < len && (input[p] == '\r' || input[p] == '\n')) {
                val nextLine = skipLineBreak(input, p)
                if (nextLine >= len || startsWithNewEventOrStackBoundary(input, nextLine) ||
                    input[nextLine] == '\r' || input[nextLine] == '\n'
                ) {
                    i = afterScheme
                    continue
                }
                p = nextLine
                while (p < len && isHorizontalWs(input[p])) p++
            }
            if (p >= len) {
                i = afterScheme
                continue
            }
            // For standalone Digest, require a digest parameter (key=) so prose like "digest of..." is untouched
            if (isDigest && !matchesDigestParamAt(input, p)) {
                i = afterScheme
                continue
            }
            // Already masked
            if (input.regionMatches(p, "***", 0, 3, ignoreCase = false) &&
                (p + 3 >= len || input[p + 3].isWhitespace() || input[p + 3] in ",;|}])&")
            ) {
                i = p + 3
                continue
            }

            val valStart = p
            var inQuote: Char = '\u0000'
            var lastNonWs = p
            if (isDigest) {
                while (p < len) {
                    val ch = input[p]
                    if (inQuote != '\u0000') {
                        if (ch == '\\' && p + 1 < len && input[p + 1] != '\r' && input[p + 1] != '\n') {
                            p += 2
                            lastNonWs = p
                            continue
                        }
                        if (ch == inQuote) {
                            inQuote = '\u0000'
                            p++
                            lastNonWs = p
                            continue
                        }
                        if (ch == '\r' || ch == '\n') break
                        p++
                        lastNonWs = p
                        continue
                    }
                    when (ch) {
                        '"', '\'' -> {
                            inQuote = ch
                            p++
                            lastNonWs = p
                        }
                        ';' -> {
                        if (isDigest && matchesDigestParamAt(input, p + 1)) {
                            p++
                            lastNonWs = p
                        } else {
                            break
                        }
                    }
                    '|', '}', ']', '&' -> break
                        '\r', '\n' -> {
                            val nextLine = skipLineBreak(input, p)
                            if (nextLine < len && !startsWithNewEventOrStackBoundary(input, nextLine) &&
                                (isHorizontalWs(input[nextLine]) || matchesDigestParamAt(input, nextLine))
                            ) {
                                p = nextLine
                                while (p < len && isHorizontalWs(input[p])) p++
                            } else {
                                break
                            }
                        }
                        ' ', '\t' -> p++
                        else -> {
                            p++
                            lastNonWs = p
                        }
                    }
                }
            } else {
                if (input[p] == '"' || input[p] == '\'') {
                    val q = input[p]
                    p++
                    while (p < len && input[p] != '\r' && input[p] != '\n') {
                        if (input[p] == '\\' && p + 1 < len) {
                            p += 2
                            continue
                        }
                        if (input[p] == q) {
                            p++
                            break
                        }
                        p++
                    }
                    lastNonWs = p
                } else {
                    while (p < len && !input[p].isWhitespace() && input[p] !in ",;\"'}]&|") {
                        p++
                    }
                    lastNonWs = p
                }
            }

            if (lastNonWs > valStart) {
                val sb = out ?: StringBuilder(len).also { out = it }
                sb.append(input, lastCopied, afterScheme)
                sb.append(" ***")
                lastCopied = lastNonWs
                i = lastNonWs
            } else {
                i = afterScheme
            }
        }

        val sb = out ?: return input
        sb.append(input, lastCopied, len)
        return sb.toString()
    }

    fun classifyFailureCode(throwable: Throwable?): String {
        if (throwable == null) return "UNKNOWN"
        var current: Throwable? = throwable
        val visited = HashSet<Throwable>(4)
        var fallbackCode: String? = null
        var depth = 0
        while (current != null && depth < 8 && visited.add(current)) {
            val code = classifySingleThrowable(current)
            if (code != "INTERNAL_ERROR") return code
            if (fallbackCode == null) fallbackCode = code
            current = current.cause
            depth++
        }
        return fallbackCode ?: "INTERNAL_ERROR"
    }

    private fun classifySingleThrowable(throwable: Throwable): String {
        val msg = throwable.message.orEmpty().lowercase(Locale.US)
        return when {
            // Match real exception types so R8 obfuscation of simpleName never degrades classification (BUILD-01).
            throwable is com.mirage.vpn.core.ProfileConfigException || throwable is org.json.JSONException -> "CONFIG_INVALID"
            "eaddrinuse" in msg || "address already in use" in msg || "bind" in msg -> "BIND_CONFLICT"
            throwable is kotlinx.coroutines.TimeoutCancellationException ||
                throwable is java.net.SocketTimeoutException ||
                throwable is java.util.concurrent.TimeoutException ||
                "timed out" in msg -> "TIMEOUT"
            throwable is java.net.UnknownHostException -> "DNS_ERROR"
            throwable is javax.net.ssl.SSLException -> "TLS_ERROR"
            throwable is IllegalArgumentException -> "INVALID_ARGUMENT"
            throwable is SecurityException -> "SECURITY_DENIED"
            throwable is java.io.IOException -> "IO_ERROR"
            throwable is IllegalStateException -> "ILLEGAL_STATE"
            else -> "INTERNAL_ERROR"
        }
    }

    /**
     * Returns a user-safe message for UI snackbars/dialogs without leaking raw JSON,
     * URIs, passwords, or tokens from unchecked exceptions like [org.json.JSONException] (SEC-04).
     */
    fun safeUiErrorMessage(throwable: Throwable?, fallback: String): String {
        if (throwable == null) return fallback
        if (throwable is org.json.JSONException) return "Ошибка формата данных"
        if (throwable is java.io.IOException || throwable is SecurityException) return fallback
        val msg = throwable.message?.trim().orEmpty()
        if (msg.isEmpty() || msg.length > 180) return fallback
        if ('{' in msg || '}' in msg || "://" in msg || hasSuspiciousResidualSecret(msg)) return fallback
        return msg
    }

    fun safeVpnUserErrorMessage(throwable: Throwable?): String = when (classifyFailureCode(throwable)) {
        "CONFIG_INVALID" -> "Некорректная конфигурация профиля"
        "BIND_CONFLICT" -> "Конфликт локального порта SOCKS5"
        "TIMEOUT" -> "Превышено время ожидания запуска туннеля"
        "DNS_ERROR" -> "Не удалось разрешить адрес сервера"
        "TLS_ERROR" -> "Ошибка защищённого соединения (TLS)"
        "SECURITY_DENIED" -> "Нет системного разрешения VPN"
        "IO_ERROR" -> "Сетевая ошибка при запуске туннеля"
        else -> "Не удалось запустить VPN-туннель"
    }

    fun classifyFallbackReason(reason: String?): String {
        if (reason.isNullOrBlank()) return "NATIVE_PREFERRED"
        val lower = reason.lowercase(Locale.US)
        return when {
            "gecko" in lower -> "UNSUPPORTED_OBFS"
            "ech" in lower -> "UNSUPPORTED_TLS"
            "mport" in lower || "hop" in lower -> "UNSUPPORTED_PORT_HOP"
            "конверт" in lower || "convert" in lower -> "CONVERSION_FAILED"
            "xray" in lower || "config" in lower || "valid" in lower -> "XRAY_VALIDATION_FAILED"
            else -> "FALLBACK_NATIVE"
        }
    }
}

class RotatingFileLogWriter(
    private val dir: File,
    private val maxFileBytes: Long = 512L * 1024L,
    private val maxArchives: Int = 3,
) {

    private val lock = Any()
    private val activeFile = File(dir, "nullspace.log")
    private val lockFile = File(dir, ".nullspace_log.lock")

    private inline fun <T> withFileLock(block: () -> T): T = synchronized(lock) {
        if (!dir.exists()) {
            dir.mkdirs()
        }
        val raf = runCatching { RandomAccessFile(lockFile, "rw") }.getOrNull()
        if (raf == null) {
            return block()
        }
        return raf.use { file ->
            val channelLock = runCatching { file.channel.lock() }.getOrNull()
            if (channelLock != null) {
                channelLock.use { block() }
            } else {
                block()
            }
        }
    }

    fun append(entry: String) = appendBatch(listOf(entry))

    fun appendBatch(entries: List<String>) {
        if (entries.isEmpty()) return
        withFileLock {
            val sb = StringBuilder(entries.size * 96)
            for (entry in entries) {
                sb.append(entry).append('\n')
            }
            val bytesToWrite = sb.toString().toByteArray(Charsets.UTF_8)
            if (activeFile.exists() && activeFile.length() + bytesToWrite.size > maxFileBytes) {
                rotateLocked()
            }
            activeFile.appendBytes(bytesToWrite)
        }
    }

    private fun rotateLocked() {
        val oldest = File(dir, "nullspace.log.$maxArchives")
        if (oldest.exists()) {
            oldest.delete()
        }
        for (i in maxArchives - 1 downTo 1) {
            val src = File(dir, "nullspace.log.$i")
            if (src.exists()) {
                val dst = File(dir, "nullspace.log.${i + 1}")
                if (dst.exists()) dst.delete()
                src.renameTo(dst)
            }
        }
        if (activeFile.exists()) {
            val firstArchive = File(dir, "nullspace.log.1")
            if (firstArchive.exists()) firstArchive.delete()
            if (!activeFile.renameTo(firstArchive)) {
                activeFile.writeText("", Charsets.UTF_8)
            }
        }
    }

    fun readRecentLines(maxLines: Int = 400): List<String> = withFileLock {
        if (maxLines <= 0) return@withFileLock emptyList()
        val windowBytes = (maxLines * 256L).coerceIn(16_384L, 131_072L)
        val filesNewestFirst = buildList {
            if (activeFile.exists()) add(activeFile)
            for (i in 1..maxArchives) {
                val f = File(dir, "nullspace.log.$i")
                if (f.exists()) add(f)
            }
        }
        val chunksNewestFirst = ArrayList<List<String>>(filesNewestFirst.size)
        var collectedCount = 0
        for (f in filesNewestFirst) {
            val fileLines = runCatching {
                RandomAccessFile(f, "r").use { raf ->
                    val len = raf.length()
                    if (len <= 0L) return@use emptyList()
                    val startOffset = maxOf(0L, len - windowBytes)
                    val toRead = (len - startOffset).toInt()
                    val buf = ByteArray(toRead)
                    raf.seek(startOffset)
                    raf.readFully(buf)
                    val rawText = String(buf, Charsets.UTF_8)
                    val split = rawText.lines()
                    val trimmed = if (startOffset > 0L && split.size > 1) {
                        split.drop(1)
                    } else {
                        split
                    }
                    trimmed.filter { it.isNotBlank() }
                }
            }.getOrDefault(emptyList())

            if (fileLines.isNotEmpty()) {
                chunksNewestFirst.add(fileLines)
                collectedCount += fileLines.size
                if (collectedCount >= maxLines) break
            }
        }

        val result = ArrayList<String>(collectedCount)
        for (i in chunksNewestFirst.size - 1 downTo 0) {
            result.addAll(chunksNewestFirst[i])
        }
        val bounded = if (result.size > maxLines) {
            result.subList(result.size - maxLines, result.size).toList()
        } else {
            result
        }
        LogSanitizer.sanitizeReadLines(bounded)
    }

    fun clear() = withFileLock {
        if (activeFile.exists()) activeFile.delete()
        for (i in 1..maxArchives) {
            val f = File(dir, "nullspace.log.$i")
            if (f.exists()) f.delete()
        }
    }
}

object NullSpaceLogger {

    private const val MAX_FILE_BYTES = 512L * 1024L
    private const val MAX_ARCHIVES = 3
    private const val NOTIFY_THROTTLE_MS = 500L
    private val safeSessionIdRegex = Regex("^[0-9a-f]{4,6}$")

    private val lastNotifyMs = AtomicLong(0L)
    private val pendingEntries = java.util.concurrent.ConcurrentLinkedQueue<String>()
    private val flushScheduled = java.util.concurrent.atomic.AtomicBoolean(false)

    @Volatile
    private var uiLogBroadcastEnabled: Boolean = true

    fun setUiLogBroadcastEnabled(enabled: Boolean) {
        uiLogBroadcastEnabled = enabled
    }
    private val timestampFormat = ThreadLocal.withInitial {
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    }
    private val ioExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "nullspace-log").apply { isDaemon = true }
    }

    @Volatile
    private var cachedWriter: RotatingFileLogWriter? = null

    private fun writer(context: Context): RotatingFileLogWriter {
        cachedWriter?.let { return it }
        synchronized(this) {
            cachedWriter?.let { return it }
            val dir = File(context.applicationContext.filesDir, "logs")
            return RotatingFileLogWriter(dir, MAX_FILE_BYTES, MAX_ARCHIVES).also {
                cachedWriter = it
            }
        }
    }

    fun formatEntry(
        level: LogLevel,
        tag: String,
        message: String,
        params: Map<String, Any?> = emptyMap(),
        throwable: Throwable? = null,
        nowMs: Long = System.currentTimeMillis(),
        threadName: String = Thread.currentThread().name,
    ): String {
        val ts = timestampFormat.get()?.format(Date(nowMs)) ?: "1970-01-01 00:00:00.000"
        val cleanMsg = LogSanitizer.redact(message).replace('\r', ' ').replace('\n', ' ').trim()
        val paramSuffix = if (params.isNotEmpty()) {
            val joined = params.entries.joinToString(" ") { (k, v) ->
                val rawStr = v?.toString() ?: "null"
                val singleLineRaw = rawStr.replace('\r', ' ').replace('\n', ' ').trim()
                if (k == "sid" && safeSessionIdRegex.matches(singleLineRaw)) {
                    "sid=$singleLineRaw"
                } else if (k.lowercase(Locale.US) in LogSanitizer.sensitiveParamKeys) {
                    "$k=***"
                } else {
                    LogSanitizer.redact("$k=$rawStr").replace('\r', ' ').replace('\n', ' ').trim()
                }
            }
            " | $joined"
        } else {
            ""
        }
        val base = "[$ts] [${level.label}] [$tag] [$threadName] $cleanMsg$paramSuffix"
        if (throwable == null) return base

        val failureCode = LogSanitizer.classifyFailureCode(throwable)
        val exceptionName = throwable.javaClass.simpleName.ifBlank { "Throwable" }
        val causePart = throwable.cause?.let { " causeCode=${LogSanitizer.classifyFailureCode(it)}" }.orEmpty()
        val suppressedPart = if (throwable.suppressed.isNotEmpty()) {
            " suppressedCount=${throwable.suppressed.size}"
        } else {
            ""
        }
        val frames = throwable.stackTrace.take(12).joinToString("\n") { frame ->
            "\tat ${frame.className}.${frame.methodName}(${frame.fileName ?: "Unknown Source"}:${frame.lineNumber})"
        }
        val headerLine = "errorCode=$failureCode exception=$exceptionName$causePart$suppressedPart"
        return if (frames.isEmpty()) "$base\n$headerLine" else "$base\n$headerLine\n$frames"
    }

    fun log(
        context: Context,
        level: LogLevel,
        tag: String,
        message: String,
        params: Map<String, Any?> = emptyMap(),
        throwable: Throwable? = null,
    ) {
        val entry = formatEntry(
            level = level,
            tag = tag,
            message = message,
            params = params,
            throwable = throwable,
        )
        if (BuildConfig.DEBUG) {
            runCatching {
                val logTag = "NullSpace/$tag"
                when (level) {
                    LogLevel.DEBUG -> Log.d(logTag, entry)
                    LogLevel.INFO -> Log.i(logTag, entry)
                    LogLevel.WARN -> Log.w(logTag, entry)
                    LogLevel.ERROR -> Log.e(logTag, entry)
                }
            }
        }
        val appCtx = context.applicationContext
        pendingEntries.add(entry)
        if (flushScheduled.compareAndSet(false, true)) {
            runCatching {
                ioExecutor.execute {
                    var ownsFlag = true
                    try {
                        while (true) {
                            val batch = ArrayList<String>(16)
                            while (batch.size < 64) {
                                val next = pendingEntries.poll() ?: break
                                batch.add(next)
                            }
                            if (batch.isNotEmpty()) {
                                runCatching { writer(appCtx).appendBatch(batch) }
                                if (uiLogBroadcastEnabled) {
                                    val now = System.currentTimeMillis()
                                    val prev = lastNotifyMs.get()
                                    if (now - prev >= NOTIFY_THROTTLE_MS && lastNotifyMs.compareAndSet(prev, now)) {
                                        runCatching { VpnIpc.notifyLogsUpdated(appCtx) }
                                    }
                                }
                            }
                            ownsFlag = false
                            flushScheduled.set(false)
                            if (pendingEntries.isEmpty() || !flushScheduled.compareAndSet(false, true)) {
                                break
                            }
                            ownsFlag = true
                        }
                    } finally {
                        if (ownsFlag) {
                            flushScheduled.set(false)
                        }
                    }
                }
            }.onFailure {
                flushScheduled.set(false)
                val fallback = ArrayList<String>()
                while (true) {
                    val next = pendingEntries.poll() ?: break
                    fallback.add(next)
                }
                if (fallback.isNotEmpty()) {
                    runCatching { writer(appCtx).appendBatch(fallback) }
                }
            }
        }
    }

    fun d(context: Context, tag: String, msg: String, params: Map<String, Any?> = emptyMap()) =
        log(context, LogLevel.DEBUG, tag, msg, params)

    fun i(context: Context, tag: String, msg: String, params: Map<String, Any?> = emptyMap()) =
        log(context, LogLevel.INFO, tag, msg, params)

    fun w(
        context: Context,
        tag: String,
        msg: String,
        params: Map<String, Any?> = emptyMap(),
        throwable: Throwable? = null,
    ) = log(context, LogLevel.WARN, tag, msg, params, throwable)

    fun e(
        context: Context,
        tag: String,
        msg: String,
        params: Map<String, Any?> = emptyMap(),
        throwable: Throwable? = null,
    ) = log(context, LogLevel.ERROR, tag, msg, params, throwable)

    fun eSync(
        context: Context,
        tag: String,
        msg: String,
        params: Map<String, Any?> = emptyMap(),
        throwable: Throwable? = null,
    ) {
        runCatching {
            val entry = formatEntry(
                level = LogLevel.ERROR,
                tag = tag,
                message = msg,
                params = params,
                throwable = throwable,
            )
            if (BuildConfig.DEBUG) {
                runCatching { Log.e("NullSpace/$tag", entry) }
            }
            writer(context).append(entry)
        }
    }

    fun logHealthSnapshot(
        context: Context,
        stage: String,
        sid: String? = null,
    ) {
        runCatching {
            val pssMb = Debug.getPss() / 1024L
            val rt = Runtime.getRuntime()
            val heapMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
            val fdCount = runCatching { File("/proc/self/fd").list()?.size ?: -1 }.getOrDefault(-1)
            val threads = Thread.activeCount()
            val params = LinkedHashMap<String, Any?>(6)
            params["stage"] = stage
            if (!sid.isNullOrBlank()) params["sid"] = sid
            params["pssMb"] = pssMb
            params["heapMb"] = heapMb
            params["fdCount"] = fdCount
            params["threads"] = threads
            i(context, "HEALTH", "Снимок здоровья процесса", params)
        }
    }

    fun readRecentLines(context: Context, maxLines: Int = 400): List<String> {
        val appCtx = context.applicationContext
        return runCatching {
            ioExecutor.submit(Callable { writer(appCtx).readRecentLines(maxLines) }).get()
        }.getOrElse {
            runCatching { writer(appCtx).readRecentLines(maxLines) }.getOrDefault(emptyList())
        }
    }

    fun clear(context: Context) {
        val appCtx = context.applicationContext
        runCatching {
            ioExecutor.submit(Callable { writer(appCtx).clear() }).get()
        }.onFailure {
            runCatching { writer(appCtx).clear() }
        }
        runCatching { VpnIpc.notifyLogsUpdated(appCtx) }
    }
}
