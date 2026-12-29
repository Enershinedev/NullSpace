package com.mirage.vpn.ui

import com.mirage.vpn.data.LogLevel
import com.mirage.vpn.data.LogSanitizer
import com.mirage.vpn.data.NullSpaceLogger
import com.mirage.vpn.data.RotatingFileLogWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LogExportTest {

    @Test fun redactEncodedImportLinksBeforeDisplayAndExport() {
        val raw = "[12:34] [INFO ] [UI] NULLSPACE://import?config=trojan%3A%2F%2FsampleMarker%40example.invalid"
        val displayed = logDisplayLines(listOf(raw)).single()
        assertTrue(displayed.contains("[UI]"))
        assertFalse(displayed.contains("sampleMarker"))
        assertFalse(logExportText(listOf(raw)).contains("sampleMarker"))
    }

    @Test fun redactWireGuardSecretsFromDiagnosticMessages() {
        for (key in listOf("secretKey", "preSharedKey")) {
            for (field in listOf("""{"$key":"sampleMarker"}""", "$key=sampleMarker")) {
                val lines = listOf("[12:34] [WARN ] [Core] $field")
                assertFalse(logExportText(lines).contains("sampleMarker"))
                assertFalse(logDisplayLines(lines).single().contains("sampleMarker"))
                assertTrue(key.lowercase() in LogSanitizer.sensitiveParamKeys)
            }
        }
    }

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun endToEndAuthorizationHeaderInThrowableNeverLeaksToFormatOrExport() {
        val markerA = "SYN_AUTH_MARK_7A9C"
        val markerB = "SYN_AUTH_TAIL_3F1E"
        val cause = IllegalStateException("proxy-authorization=Basic   $markerB")
        val suppressed = IllegalArgumentException("AUTHORIZATION: Bearer\t$markerA $markerB")
        val root = RuntimeException("HTTP 401 Authorization: Bearer   $markerA $markerB", cause).apply {
            addSuppressed(suppressed)
        }

        val formatted = NullSpaceLogger.formatEntry(
            level = LogLevel.ERROR,
            tag = "NET",
            message = "Request failed Authorization: Bearer  $markerA",
            params = mapOf("hdr" to "Authorization: Bearer $markerB", "stage" to "PROBE_1"),
            throwable = root,
            nowMs = 1_700_000_000_000L,
            threadName = "worker-1",
        )
        val exported = logExportText(formatted.lines())
        val copied = logExportText(listOf(formatted))

        for (stepOutput in listOf(formatted, exported, copied)) {
            assertFalse("Primary auth marker leaked", stepOutput.contains(markerA))
            assertFalse("Secondary auth marker leaked", stepOutput.contains(markerB))
            assertFalse("Partial auth marker leaked", stepOutput.contains("7A9C"))
            assertFalse("Partial tail marker leaked", stepOutput.contains("3F1E"))
        }
    }
    @Test fun preservesChronologyAndStripsFields() {
        val first = "[2026-01-02 12:34:56.000] [INFO ] Проверка"
        val last = "[2026-01-02 12:34:57.000] [WARN ] Повтор"
        assertEquals("$first\n$last", logExportText(listOf("$first | profile=private", last)))
    }

    @Test fun removesAddressesAndCredentials() {
        val data = listOf(
            "https://example.org/private/secret",
            "vless://private@example.org:443",
            "token=private",
            "Authorization: Bearer private",
            "Сбой 192.0.2.1:8080 [2001:db8::1] example.org",
            "00000000-0000-0000-0000-000000000001",
        )
        val result = logExportText(data)
        for (secret in listOf("private", "example.org", "192.0.2", "2001", "db8", "00000000")) {
            assertFalse(result.contains(secret))
        }
        assertTrue(result.contains("Сбой"))
    }

    @Test fun syntheticSecretsNeverLeakIntoExport() {
        val hash64 = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90"
        val lines = listOf(
            """[2026-12-22 12:00:00.000] [WARN ] [VPN] [t] {"password":"SYN_PASS_91","sni":"syn-sni-92.example","username":"SYN_USER_93","profileName":"SYN_NAME_94"} | extra=SYN_PARAM_95""",
            """[2026-12-22 12:00:01.000] [ERROR] [Hy2] [t] sni=syn-sni-96.net user=SYN_USER_97 url=https://syn-host-98.net/SYN_PATH_99 networkKey=$hash64""",
            """[2026-12-22 12:00:02.000] [WARN ] [VPN] [t] hy2://SYN_PASS_100@syn-server-101.org:443?sni=syn-sni-102.org""",
        )
        val exported = logExportText(lines)
        for (marker in listOf(
            "SYN_PASS_91", "syn-sni-92", "SYN_USER_93", "SYN_NAME_94", "SYN_PARAM_95",
            "syn-sni-96", "SYN_USER_97", "syn-host-98", "SYN_PATH_99", hash64,
            "SYN_PASS_100", "syn-server-101", "syn-sni-102",
        )) {
            assertFalse("Synthetic secret leaked", exported.contains(marker))
        }
    }

    @Test fun exportProtectsLegacyPartiallyRedactedLinesAndFallbackUnparseableSecrets() {
        val legacyToken = "SYN_LEGACY_TOK_401"
        val truncatedSecret = "SYN_TRUNCATED_JSON_402"
        val jwtSecret = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiJTWU5fSldUXzQwMyJ9.SYN_SIG_403_XYZ"
        val lines = listOf(
            "[2026-12-22 12:00:00.000] [WARN ] [VPN] [t] HTTP 401 Authorization: *** $legacyToken",
            """[2026-12-22 12:00:01.000] [ERROR] [Hy2] [t] truncated {"password":"$truncatedSecret""",
            "[2026-12-22 12:00:02.000] [WARN ] [NET] [t] residual $jwtSecret",
            "[2026-12-22 12:00:03.000] [INFO ] [VPN] [t] ADAPTIVE_SEARCH attempt=2 elapsed=150ms",
        )

        val exported = logExportText(lines)
        for (secret in listOf(legacyToken, truncatedSecret, jwtSecret, "SYN_SIG_403")) {
            assertFalse("Legacy or residual secret leaked", exported.contains(secret))
        }
        // Idempotent re-export
        assertEquals(exported, logExportText(exported.lines()))
        // Timestamps, error categories, and useful stages/counters are preserved
        assertTrue(exported.contains("[2026-12-22 12:00:00.000] [WARN ]"))
        assertTrue(exported.contains("[2026-12-22 12:00:01.000] [ERROR] [Hy2] [строка скрыта: чувствительные данные]"))
        assertTrue(exported.contains("[2026-12-22 12:00:03.000] [INFO ] [VPN] [t] ADAPTIVE_SEARCH attempt=2 elapsed=150ms"))
    }

    @Test
    fun fullChainFromNestedMultilineExceptionToDiskReadDisplayClipboardAndTxtExport() {
        val partA = "P9K4M2"
        val partB = "V7X3Q8"
        val partC = "R5N8T6"
        val partD = "Z3W9J4"
        val fullMarker = "${partA}-${partB}-${partC}"

        val innerCause = IllegalStateException("Proxy-Authorization: Bearer\r\n\t$fullMarker")
        val suppressed = IllegalArgumentException(
            "Authorization: Digest username=\"$partA\", nonce=\"$partB\",\r\n\tresponse=\"$partC\", opaque=\"$partD\"",
        )
        val root = RuntimeException(
            "Upstream failed\nAuthorization:\r\n\tBasic $partD; authorization=\"Bearer $partB\"",
            innerCause,
        ).apply {
            addSuppressed(suppressed)
        }

        val entry = NullSpaceLogger.formatEntry(
            level = LogLevel.ERROR,
            tag = "NET",
            message = "Probe failed stage=VERIFY code=IO_ERROR count=3",
            params = mapOf("stage" to "VERIFY", "code" to "IO_ERROR", "count" to 3),
            throwable = root,
            nowMs = 1_700_000_200_000L,
            threadName = "probe-worker",
        )
        val nextEvent = NullSpaceLogger.formatEntry(
            level = LogLevel.INFO,
            tag = "VPN",
            message = "Recovered stage=WATCH code=OK count=4",
            params = mapOf("stage" to "WATCH", "count" to 4),
            nowMs = 1_700_000_201_000L,
            threadName = "probe-worker",
        )

        val dir = tempFolder.newFolder("export-chain")
        val writer = RotatingFileLogWriter(dir = dir, maxFileBytes = 64L * 1024L, maxArchives = 2)
        writer.append(entry)
        writer.append(nextEvent)

        val diskFile = dir.resolve("nullspace.log")
        val diskText = diskFile.readText(Charsets.UTF_8)
        val readLines = writer.readRecentLines(maxLines = 400)
        val displayLines = logDisplayLines(readLines)
        val displayText = displayLines.joinToString("\n")
        val clipboardText = logExportText(displayLines)
        val txtExportText = logExportText(readLines)

        val fragments = listOf(fullMarker, partA, partB, partC, partD)
        val stages = listOf(
            "formatEntry" to entry,
            "diskFile" to diskText,
            "readRecentLines" to readLines.joinToString("\n"),
            "display" to displayText,
            "clipboard" to clipboardText,
            "txtExport" to txtExportText,
        )

        for ((stageName, output) in stages) {
            for (fragment in fragments) {
                assertFalse("Synthetic fragment leaked at $stageName", output.contains(fragment))
            }
            assertTrue("Stage missing at $stageName", output.contains("stage=VERIFY"))
            assertTrue("Error code missing at $stageName", output.contains("code=IO_ERROR"))
            assertTrue("Counter missing at $stageName", output.contains("count=3"))
            if (stageName != "formatEntry") {
                assertTrue("Next safe event missing at $stageName", output.contains("Recovered stage=WATCH"))
            }
        }
    }

    @Test
    fun displayAndExportEquallyProtectLegacyMultilineAndOrphanWindowWithoutTouchingDisk() {
        val partA = "H6K2M8"
        val partB = "T4P9V3"
        val legacyLines = listOf(
            "\t$partA-$partB",
            "[2026-12-22 12:00:00.000] [ERROR] [NET] [w] HTTP 401 Authorization: ***",
            "\t$partB-$partA",
            "[2026-12-22 12:00:01.000] [INFO ] [VPN] [w] stage=WATCH code=OK count=2",
        )

        val displayText = logDisplayLines(legacyLines).joinToString("\n")
        val exportText = logExportText(legacyLines)

        for (out in listOf(displayText, exportText)) {
            assertFalse("Fragment A leaked", out.contains(partA))
            assertFalse("Fragment B leaked", out.contains(partB))
            assertTrue("Fallback redaction notice missing", out.contains(LogSanitizer.REDACTED_FALLBACK_LINE))
            assertTrue("Next safe event missing", out.contains("[2026-12-22 12:00:01.000] [INFO ] [VPN] [w] stage=WATCH code=OK count=2"))
        }
    }

    @Test
    fun firstWriteCheckFailsIndependentlyEvenWhenExportIsAlreadySafe() {
        val partA = "C7M3Q9"
        val partB = "L5R8X2"
        val marker = "${partA}_${partB}"

        // Simulate a hypothetical broken first write that leaked into disk, while export still cleans it
        val simulatedLeakedFirstWrite =
            "[2026-12-22 12:00:00.000] [ERROR] [NET] [w] HTTP 401 Authorization: ***\r\n\t$marker"
        val exportOfLeaked = logExportText(listOf(simulatedLeakedFirstWrite))

        assertFalse("Export should still protect legacy leaked entry", exportOfLeaked.contains(partA))
        assertFalse("Export should still protect legacy leaked entry", exportOfLeaked.contains(partB))

        // Proof that checking only export would miss a first-write leak, whereas checking first write catches it
        var firstWriteCaught = false
        try {
            assertFalse("First write leaked", simulatedLeakedFirstWrite.contains(partA))
        } catch (_: AssertionError) {
            firstWriteCaught = true
        }
        assertTrue("First-write assertion must fail when raw entry contains synthetic marker", firstWriteCaught)
    }

    @Test
    fun legacyEscapedDigestPasswordSpacedNameBasicAndBearerNeverLeakToUiOrTxt() {
        val markers = listOf(
            "SYN_LEGACY_DIG_1",
            "SYN_LEGACY_DIG_2",
            "SYN_LEGACY_PWD_3",
            "SYN_LEGACY_NAME_4",
            "SYN_LEGACY_BASIC_5",
            "SYN_LEGACY_BEARER_6",
        )
        val dir = tempFolder.newFolder("legacy-a02")
        val logFile = dir.resolve("nullspace.log")
        val legacyDiskContent = listOf(
            """[2026-12-20 10:00:00.000] [ERROR] [NET] [w] {\"authorization\":\"Digest username=\\\"${markers[0]}\\\", response=\\\"${markers[1]}\\\"\"}""",
            """[2026-12-20 10:00:01.000] [WARN ] [VPN] [w] {"password":"my \"${markers[2]}\" pass"} profileName="Мой ${markers[3]} сервер"""",
            """[2026-12-20 10:00:02.000] [WARN ] [NET] [w] Basic ${markers[4]} Bearer ${markers[5]}""",
            """[2026-12-20 10:00:03.000] [INFO ] [VPN] [w] stage=WATCH code=OK count=5""",
        ).joinToString("\n")
        logFile.writeText(legacyDiskContent, Charsets.UTF_8)

        val writer = RotatingFileLogWriter(dir = dir, maxFileBytes = 64L * 1024L, maxArchives = 2)
        val readLines = writer.readRecentLines(maxLines = 400)
        val uiText = logDisplayLines(readLines).joinToString("\n")
        val txtText = logExportText(readLines)

        for (out in listOf(uiText, txtText)) {
            for (marker in markers) {
                assertFalse("Legacy marker $marker leaked: $out", out.contains(marker))
            }
            assertTrue(out.contains("stage=WATCH code=OK count=5"))
        }

        // Fresh write with escaped/quoted secrets must not leak onto disk either
        val freshEntry = NullSpaceLogger.formatEntry(
            level = LogLevel.ERROR,
            tag = "NET",
            message = """{\"password\":\"${markers[2]}\"} Authorization: Digest username="a \"${markers[0]}\"", response="${markers[1]}" profileName="Мой ${markers[3]} сервер" Basic ${markers[4]} Bearer ${markers[5]}""",
            throwable = IllegalStateException("raw secret ${markers[2]} ${markers[5]}"),
            nowMs = 1_700_000_300_000L,
            threadName = "w",
        )
        writer.append(freshEntry)
        val freshOnly = freshEntry
        for (marker in markers) {
            assertFalse("Fresh entry marker $marker leaked to disk: $freshOnly", freshOnly.contains(marker))
        }
        assertTrue(freshOnly.contains("errorCode=ILLEGAL_STATE"))
    }

    @Test
    fun levelFilterReadsOnlyTheRecordHeader() {
        val info = "[12:00] [INFO ] Received [ERROR] and [WARN ]"
        assertFalse(LogFilter.WARN_PLUS.matches(info))
        assertFalse(LogFilter.ERROR_ONLY.matches(info))
        assertTrue(LogFilter.ALL.matches("legacy line"))
        assertTrue(LogFilter.WARN_PLUS.matches("[12:00] [WARN ] Retry"))
        assertFalse(LogFilter.ERROR_ONLY.matches("[12:00] [WARN ] Retry"))
        assertTrue(LogFilter.ERROR_ONLY.matches("[12:00] [ERROR] Timeout"))
    }
}
