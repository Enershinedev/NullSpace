package com.mirage.vpn.ui

import com.mirage.vpn.data.LogLevel
import com.mirage.vpn.data.NullSpaceLogger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogExportTest {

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
}
