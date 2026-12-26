package com.mirage.vpn.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NullSpaceLoggerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun logSanitizer_redactsSecretsUrlsUuidsAndShareLinks() {
        val raw = "url=https://auth.example.com/secretToken?x=1 " +
            "q=https://sub.example.com?key=SECRET123 " +
            "link=vless://11111111-2222-3333-4444-555555555555@1.2.3.4:443?pbk=PUBKEY " +
            """{"auth":"myPass","publicKey":"key123","id":"secretId","salamander":"salSecret"} password=qwerty"""
        val clean = LogSanitizer.redact(raw)

        assertFalse(clean.contains("secretToken"))
        assertFalse(clean.contains("SECRET123"))
        assertFalse(clean.contains("11111111-2222-3333-4444-555555555555"))
        assertFalse(clean.contains("PUBKEY"))
        assertFalse(clean.contains("myPass"))
        assertFalse(clean.contains("key123"))
        assertFalse(clean.contains("secretId"))
        assertFalse(clean.contains("salSecret"))
        assertFalse(clean.contains("qwerty"))
        assertTrue(clean.contains("https://auth.example.com/<redacted>"))
        assertTrue(clean.contains("https://sub.example.com/<redacted>"))
        assertTrue(clean.contains("vless://<redacted>"))
        assertTrue(clean.contains("password=***"))
    }

    @Test
    fun formatEntry_includesTimestampLevelTagThreadParamsAndStacktrace() {
        val entry = NullSpaceLogger.formatEntry(
            level = LogLevel.ERROR,
            tag = "VPN",
            message = "Connect failed",
            params = mapOf("mtu" to 1240, "token" to "secret123"),
            throwable = IllegalStateException("boom"),
            nowMs = 1_700_000_000_123L,
            threadName = "worker-1",
        )
        assertTrue(entry.contains("[ERROR]"))
        assertTrue(entry.contains("[VPN]"))
        assertTrue(entry.contains("[worker-1]"))
        assertTrue(entry.contains("mtu=1240"))
        assertTrue(entry.contains("token=***"))
        assertFalse(entry.contains("secret123"))
        assertTrue(entry.contains("errorCode=ILLEGAL_STATE"))
        assertTrue(entry.contains("exception=IllegalStateException"))
        assertFalse(entry.contains("boom"))
        assertTrue(Regex("""\[\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}]""").containsMatchIn(entry))
    }

    @Test
    fun rotatingFileLogWriter_rotatesAndLimitsArchives() {
        val dir = tempFolder.newFolder("logs")
        val writer = RotatingFileLogWriter(dir = dir, maxFileBytes = 256L, maxArchives = 2)

        repeat(25) { idx ->
            writer.append("line-$idx-" + "x".repeat(40))
        }

        val active = dir.resolve("nullspace.log")
        val archive1 = dir.resolve("nullspace.log.1")
        val archive2 = dir.resolve("nullspace.log.2")
        val archive3 = dir.resolve("nullspace.log.3")

        assertTrue(active.exists())
        assertTrue(archive1.exists())
        assertTrue(archive2.exists())
        assertFalse(archive3.exists())

        val recent = writer.readRecentLines(maxLines = 5)
        assertEquals(5, recent.size)
        assertTrue(recent.last().startsWith("line-24-"))

        writer.clear()
        assertFalse(active.exists())
        assertFalse(archive1.exists())
    }

    @Test
    fun formatEntry_preservesShortHexSessionSidWhileSanitizerStillRedactsRealitySid() {
        val entry = NullSpaceLogger.formatEntry(
            level = LogLevel.INFO,
            tag = "VPN",
            message = "Туннель активен",
            params = mapOf("sid" to "a1b2c3"),
            nowMs = 1_700_000_000_123L,
            threadName = "main",
        )
        assertTrue(entry.contains("sid=a1b2c3"))
        assertEquals("sid=***", LogSanitizer.redact("sid=deadbeef1234"))
    }

    @Test
    fun sanitizerRedactsSyntheticSniUsernameProfileNameAnd64HexHashes() {
        val hash = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val raw = """{"sni":"SYN_SNI_01","username":"SYN_USER_02","profileName":"SYN_PROF_03","fingerprint":"$hash"} """ +
            "server=SYN_SRV_04 address=SYN_ADDR_05 host=SYN_HOST_06 networkKey=$hash"
        val clean = LogSanitizer.redact(raw)
        for (secret in listOf("SYN_SNI_01", "SYN_USER_02", "SYN_PROF_03", "SYN_SRV_04", "SYN_ADDR_05", "SYN_HOST_06", hash)) {
            assertFalse("Secret leaked into logger", clean.contains(secret))
        }
    }

    @Test
    fun sanitizerRedactsAuthorizationVariantsWithoutBacktrackingAndPreservesSafeFields() {
        val m1 = "SYN_AUTH_BEARER_11"
        val m2 = "SYN_AUTH_BASIC_22"
        val m3 = "SYN_AUTH_EQ_33"
        val m4 = "SYN_AUTH_TAB_44"
        val m5 = "SYN_AUTH_REPEAT_55"
        val m6 = "SYN_AUTH_OLD_66"

        val input = "stage=TRIAL_START attempt=2 Authorization: Bearer   $m1; " +
            "authorization: Basic\t$m2, " +
            "AUTHORIZATION=Bearer $m3; " +
            "Proxy-Authorization:\tBearer   $m4, " +
            "Authorization: Bearer $m5; " +
            "Authorization: *** $m6 | count=3"
        val clean = LogSanitizer.redact(input)

        for (secret in listOf(m1, m2, m3, m4, m5, m6)) {
            assertFalse("Authorization marker leaked", clean.contains(secret))
        }
        assertTrue(clean.contains("stage=TRIAL_START"))
        assertTrue(clean.contains("attempt=2"))
        assertTrue(clean.contains("count=3"))

        // Idempotent on repeated redaction
        assertEquals(clean, LogSanitizer.redact(clean))

        // Long string performance / no catastrophic backtracking
        val longTail = "a".repeat(20_000) + " " + "b".repeat(20_000)
        val longInput = "Authorization: Bearer   $longTail"
        val longClean = LogSanitizer.redact(longInput)
        assertFalse("Long authorization payload leaked", longClean.contains("aaaa"))
        assertFalse("Long authorization tail leaked", longClean.contains("bbbb"))
    }

    @Test
    fun formatEntry_redactsMessageParamsCauseSuppressedAndNewlinesWhilePreservingStages() {
        val msgSecret = "SYN_MSG_TOK_71"
        val paramSecret = "SYN_PARAM_TOK_72"
        val causeSecret = "SYN_CAUSE_TOK_73"
        val suppSecret = "SYN_SUPP_TOK_74"
        val newlineSecret = "SYN_NL_TOK_75"

        val cause = IllegalStateException("proxy-authorization=Basic $causeSecret")
        val suppressed = IllegalArgumentException("Authorization: Bearer   $suppSecret")
        val root = RuntimeException("outer\nAuthorization: Bearer $newlineSecret", cause).apply {
            addSuppressed(suppressed)
        }

        val entry = NullSpaceLogger.formatEntry(
            level = LogLevel.ERROR,
            tag = "VPN",
            message = "Stage failed\nAuthorization: Bearer  $msgSecret",
            params = mapOf(
                "stage" to "ADAPTIVE_SEARCH",
                "attempt" to 3,
                "hdr" to "Authorization: Bearer\n$paramSecret",
            ),
            throwable = root,
            nowMs = 1_700_000_000_123L,
            threadName = "vpn-worker",
        )

        for (secret in listOf(msgSecret, paramSecret, causeSecret, suppSecret, newlineSecret)) {
            assertFalse("Formatted entry leaked secret", entry.contains(secret))
        }
        assertTrue(entry.contains("stage=ADAPTIVE_SEARCH"))
        assertTrue(entry.contains("attempt=3"))
        assertTrue(entry.contains("[ERROR]"))
        assertTrue(entry.contains("[VPN]"))
        // First line must not be broken by newlines inside message or params
        val firstLine = entry.lineSequence().first()
        assertTrue(firstLine.contains("stage=ADAPTIVE_SEARCH"))
        assertTrue(firstLine.contains("attempt=3"))
    }

    @Test
    fun failureAndFallbackClassifiersNeverEchoRawDetailsAndAdaptiveWorkersSkipCrashHandler() {
        val rawSecret = "SYN_RAW_CFG_88"
        val failureCode = LogSanitizer.classifyFailureCode(
            IllegalStateException("failed config with $rawSecret"),
        )
        assertFalse("Classifier echoed raw detail", failureCode.contains(rawSecret))
        assertEquals("ILLEGAL_STATE", failureCode)

        val fallbackCode = LogSanitizer.classifyFallbackReason("gecko obfs unsupported for $rawSecret")
        assertFalse("Fallback classifier echoed raw detail", fallbackCode.contains(rawSecret))
        assertEquals("UNSUPPORTED_OBFS", fallbackCode)

        assertFalse(com.mirage.vpn.NullSpaceApplication.shouldInstallAppCrashHandler("com.mirage.vpn:adaptive0"))
        assertFalse(com.mirage.vpn.NullSpaceApplication.shouldInstallAppCrashHandler("com.mirage.vpn:adaptive1"))
        assertTrue(com.mirage.vpn.NullSpaceApplication.shouldInstallAppCrashHandler("com.mirage.vpn"))
        assertTrue(com.mirage.vpn.NullSpaceApplication.shouldInstallAppCrashHandler("com.mirage.vpn:vpn"))
    }

    @Test
    fun multilineAuthorizationAndDigestInNestedThrowableNeverLeakToFormatDiskOrRead() {
        val partA = "K9M4Q7"
        val partB = "X2P8V5"
        val partC = "R6T3N8"
        val partD = "W4J7Z2"
        val marker1 = "${partA}_${partB}"
        val marker2 = "${partC}_${partD}"

        val nested = IllegalStateException("HTTP 401 Authorization: Bearer\r\n\t$marker1")
        val suppressed = IllegalArgumentException(
            "Proxy-Authorization:\r\n\tDigest username=\"$partA\", realm=\"r\", nonce=\"$partB\",\r\n\tresponse=\"$marker2\"",
        )
        val outer = RuntimeException(
            "header failed authorization=\"Bearer $partC\" ; Authorization: Basic\n\t'$partD'",
            nested,
        ).apply {
            addSuppressed(suppressed)
        }

        val entry = NullSpaceLogger.formatEntry(
            level = LogLevel.ERROR,
            tag = "NET",
            message = "Probe failed stage=VERIFY code=IO_ERROR",
            params = mapOf("stage" to "VERIFY", "attempt" to 4, "code" to "IO_ERROR"),
            throwable = outer,
            nowMs = 1_700_000_123_456L,
            threadName = "probe-1",
        )
        val nextSafe = NullSpaceLogger.formatEntry(
            level = LogLevel.INFO,
            tag = "VPN",
            message = "Next event stage=WATCH attempt=5 code=OK",
            params = mapOf("stage" to "WATCH", "attempt" to 5),
            nowMs = 1_700_000_124_456L,
            threadName = "probe-1",
        )

        val dir = tempFolder.newFolder("logs-multiline")
        val writer = RotatingFileLogWriter(dir = dir, maxFileBytes = 64L * 1024L, maxArchives = 2)
        writer.append(entry)
        writer.append(nextSafe)

        val diskText = dir.resolve("nullspace.log").readText(Charsets.UTF_8)
        val readBack = writer.readRecentLines(maxLines = 400).joinToString("\n")

        for (stageOutput in listOf(entry, diskText, readBack)) {
            for (fragment in listOf(marker1, marker2, partA, partB, partC, partD)) {
                assertFalse("Synthetic auth fragment leaked", stageOutput.contains(fragment))
            }
            assertTrue("Expected stage missing", stageOutput.contains("stage=VERIFY"))
            assertTrue("Expected error code missing", stageOutput.contains("code=IO_ERROR"))
            assertTrue("Expected attempt counter missing", stageOutput.contains("attempt=4"))
        }
        assertTrue("Expected next safe event missing on disk", diskText.contains("Next event stage=WATCH"))
        assertTrue("Expected next safe event missing on read", readBack.contains("Next event stage=WATCH"))
    }

    @Test
    fun legacyPartiallyRedactedAndTruncatedWindowLinesAreProtectedWithoutRewritingFile() {
        val partA = "M7Q2K9"
        val partB = "V5P8X3"
        val partC = "N4T6R8"
        val legacyMarker = "${partA}_${partB}"
        val orphanMarker = "${partB}_${partC}"

        val dir = tempFolder.newFolder("logs-legacy-window")
        val archive1 = dir.resolve("nullspace.log.1")
        val active = dir.resolve("nullspace.log")

        // Simulate rotated legacy file where first line was cut mid-header at archive boundary
        val legacyArchiveContent = buildString {
            repeat(80) { i ->
                append("[2026-12-20 10:00:00.").append(i.toString().padStart(3, '0'))
                    .append("] [INFO ] [VPN] [w] stage=FILL count=").append(i).append('\n')
            }
            append("[2026-12-20 10:01:00.000] [ERROR] [NET] [w] HTTP 401 Authorization: ***\r\n")
            append("\t").append(legacyMarker).append("\r\n")
        }
        val legacyActiveContent = buildString {
            // Orphan continuation right at the start of active file after rotation
            append("\t").append(orphanMarker).append("\r\n")
            append("[2026-12-20 10:01:01.000] [ERROR] [VPN] [w] stage=ADOPT code=TIMEOUT attempt=2\n")
            append("[2026-12-20 10:01:02.000] [INFO ] [VPN] [w] stage=WATCH count=7\n")
        }
        archive1.writeText(legacyArchiveContent, Charsets.UTF_8)
        active.writeText(legacyActiveContent, Charsets.UTF_8)

        val writer = RotatingFileLogWriter(dir = dir, maxFileBytes = 64L * 1024L, maxArchives = 2)
        // Small maxLines forces reading only from active file starting with orphan continuation
        val recentSmall = writer.readRecentLines(maxLines = 3).joinToString("\n")
        // Larger maxLines spans across archive1 + active with legacy partial redaction
        val recentFull = writer.readRecentLines(maxLines = 20).joinToString("\n")

        for (output in listOf(recentSmall, recentFull)) {
            for (fragment in listOf(legacyMarker, orphanMarker, partA, partB, partC)) {
                assertFalse("Legacy or orphan fragment leaked on read", output.contains(fragment))
            }
            assertTrue("Expected stage missing", output.contains("stage=ADOPT"))
            assertTrue("Expected error code missing", output.contains("code=TIMEOUT"))
            assertTrue("Expected counter missing", output.contains("count=7"))
            assertTrue("Expected timestamp missing", output.contains("[2026-12-20 10:01:02.000]"))
        }

        // Original user files on disk must NOT be rewritten on read
        assertEquals(legacyArchiveContent, archive1.readText(Charsets.UTF_8))
        assertEquals(legacyActiveContent, active.readText(Charsets.UTF_8))
    }

    @Test
    fun sanitizerHandlesLongIncompleteHeadersRepeatedQuotesAndThousandsOfDelimitersLinearly() {
        val partA = "Q8N3M5"
        val partB = "Z2W6J9"
        val quotes = "\"".repeat(4_001)
        val delims = ", ".repeat(3_000)
        val longIncomplete = "Authorization: Digest username=\"$partA\", $quotes$delims$partB"

        val startNs = System.nanoTime()
        val cleaned = LogSanitizer.redact(longIncomplete)
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

        assertFalse("Fragment A leaked in long header", cleaned.contains(partA))
        assertFalse("Fragment B leaked in long header", cleaned.contains(partB))
        assertTrue("Sanitizer took too long on pathological input", elapsedMs < 2_000L)
        assertEquals(cleaned, LogSanitizer.redact(cleaned))

        val safeEvent = "[2026-12-20 10:02:00.000] [INFO ] [VPN] [w] stage=VERIFY code=OK count=3 elapsed=120ms"
        assertEquals(safeEvent, LogSanitizer.redact(safeEvent))
        assertEquals(safeEvent, LogSanitizer.redact(LogSanitizer.redact(safeEvent)))
    }

    @Test
    fun sanitizerHandlesEscapedJsonNestedDigestQuotesSpacedNamesPasswordBasicAndBearer() {
        val m = (1..17).map { "SYN_A02_M${it.toString().padStart(2, '0')}" }
        val samples = listOf(
            """Authorization: Digest username="a \"${m[0]}\"", realm="r \"${m[1]}\"", response="${m[2]}"""",
            """{\"authorization\":\"Digest username=\\\"${m[3]}\\\", response=\\\"${m[4]}\\\"\"}""",
            """{"password":"my \"${m[5]}\" pass"}""",
            """{\"password\":\"${m[6]}\"}""",
            """password="my ${m[7]} pass"""",
            """password=my ${m[8]} | stage=OK""",
            """profileName="Мой ${m[9]} сервер"""",
            """profileName=Мой ${m[10]} сервер | stage=OK""",
            """username="Ivan ${m[11]}"""",
            """{\"authorization\":\"Basic ${m[12]}\"}""",
            """{\u0022authorization\u0022:\u0022Bearer ${m[13]}\u0022}""",
            """Authorization: "Bearer ${m[14]}"""",
            """Basic ${m[15]}""",
            """Bearer ${m[16]}""",
        )

        for (sample in samples) {
            val cleaned = LogSanitizer.redact(sample)
            for (marker in m) {
                assertFalse("Marker $marker leaked in: $cleaned (from: $sample)", cleaned.contains(marker))
            }
            assertEquals("Not idempotent for: $cleaned", cleaned, LogSanitizer.redact(cleaned))
        }
        assertTrue(LogSanitizer.redact("""password=my ${m[8]} | stage=OK""").contains("stage=OK"))
        assertTrue(LogSanitizer.redact("""profileName=Мой ${m[10]} сервер | stage=OK""").contains("stage=OK"))
    }
}
