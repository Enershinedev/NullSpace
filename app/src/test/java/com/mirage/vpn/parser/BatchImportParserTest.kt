package com.mirage.vpn.parser

import com.mirage.vpn.data.ProfileProtocol
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.util.Base64

class BatchImportParserTest {

    @Test
    fun parseMixedUrlsKeysAndInvalidLines_splitsCorrectly() {
        val raw = """
            # comment line
            https://sub1.example.com/feed
            vless://11111111-1111-1111-1111-111111111111@1.2.3.4:443?security=tls&sni=a.com#Node1
            invalid_garbage_line
            https://sub2.example.com/feed
            https://sub1.example.com/feed
            hy2://pass@5.6.7.8:443?sni=b.com#Node2
        """.trimIndent()

        val parsed = BatchImportParser.parse(raw)
        assertEquals(listOf("https://sub1.example.com/feed", "https://sub2.example.com/feed"), parsed.subscriptionUrls)
        assertEquals(2, parsed.manualProfiles.size)
        assertEquals(ProfileProtocol.VLESS, parsed.manualProfiles[0].protocol)
        assertEquals(ProfileProtocol.HYSTERIA2, parsed.manualProfiles[1].protocol)
        assertEquals(1, parsed.invalidLines)
    }

    @Test
    fun parseBase64Batch_extractsKeys() {
        val vless = "vless://11111111-1111-1111-1111-111111111111@1.2.3.4:443?security=none#Base64Node"
        val encoded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(vless.toByteArray(StandardCharsets.UTF_8))

        val parsed = BatchImportParser.parse(encoded)
        assertEquals(0, parsed.subscriptionUrls.size)
        assertEquals(1, parsed.manualProfiles.size)
        assertEquals("Base64Node", parsed.manualProfiles[0].name)
        assertEquals(0, parsed.invalidLines)
    }

    @Test
    fun parseMixedImportSeparatesAcceptedUnsupportedAndInvalidWithSafeReason() {
        val ssCreds = Base64.getEncoder().withoutPadding()
            .encodeToString("aes-256-gcm:secret-key-99".toByteArray(StandardCharsets.UTF_8))
        val raw = """
            vless://11111111-1111-1111-1111-111111111111@198.51.100.1:443?security=tls#ValidVless
            ss://$ssCreds@198.51.100.2:8388#ValidPlainSS
            ss://$ssCreds@198.51.100.3:8388?plugin=v2ray-plugin%3Btls#UnsupportedPluginSS
            wg://privatekey@198.51.100.4:51820#UnsupportedWg
            vless://bad@198.51.100.5:70000#BadPort
        """.trimIndent()

        val parsed = BatchImportParser.parse(raw)
        assertEquals(2, parsed.manualProfiles.size)
        assertEquals(2, parsed.unsupportedLines)
        assertEquals(1, parsed.invalidLines)
        val reason = parsed.firstError.orEmpty()
        org.junit.Assert.assertTrue(reason.contains("plugin", ignoreCase = true))
        org.junit.Assert.assertFalse(reason.contains("198.51.100"))
        org.junit.Assert.assertFalse(reason.contains("secret-key-99"))

        val summary = BatchImportSummary.format(
            addedManual = 1,
            skippedManual = 1,
            unsupportedCount = parsed.unsupportedLines,
            invalidCount = parsed.invalidLines,
            reason = parsed.firstError,
        )
        org.junit.Assert.assertTrue(summary.contains("ключей +1"))
        org.junit.Assert.assertTrue(summary.contains("пропущено дублей: 1"))
        org.junit.Assert.assertTrue(summary.contains("неподдерживаемых: 2"))
        org.junit.Assert.assertTrue(summary.contains("ошибок: 1"))
        org.junit.Assert.assertTrue(summary.contains("Причина:"))
        org.junit.Assert.assertFalse(summary.contains("secret-key-99"))
    }

    @Test
    fun parseNativeHysteria2JsonExplainsUnsupportedFormatWithoutLeakingSecrets() {
        val nativeHy2Json = """
            {
              "server": "198.51.100.42:443",
              "auth": "super-secret-hy2-token",
              "tls": { "sni": "hy2.example.test" },
              "socks5": { "listen": "127.0.0.1:1080" }
            }
        """.trimIndent()

        val parsed = BatchImportParser.parse(nativeHy2Json)
        assertEquals(0, parsed.manualProfiles.size)
        assertEquals(0, parsed.subscriptionUrls.size)
        assertEquals(1, parsed.unsupportedLines)
        assertEquals(0, parsed.invalidLines)
        val reason = parsed.firstError.orEmpty()
        org.junit.Assert.assertTrue("Expected native Hy2 explanation, got: $reason", reason.contains("Hysteria 2") && reason.contains("hy2://"))
        org.junit.Assert.assertFalse(reason.contains("198.51.100.42"))
        org.junit.Assert.assertFalse(reason.contains("super-secret-hy2-token"))
    }

    @Test
    fun d05_mixedImportRejectsDuplicateEmptyPluginAndCountsSafely() {
        val ssCreds = Base64.getEncoder().withoutPadding()
            .encodeToString("aes-256-gcm:secret-ss-03b".toByteArray(StandardCharsets.UTF_8))
        val raw = """
            ss://$ssCreds@198.51.100.1:8388?plugin=obfs-local%3Bobfs%3Dhttp&plugin=#BypassOrder1
            ss://$ssCreds@198.51.100.2:8388?plugin=&plugin=obfs-local%3Bobfs%3Dhttp#BypassOrder2
            ss://$ssCreds@198.51.100.3:8388?plugin=#AllowedEmpty
            ss://$ssCreds@198.51.100.4:8388#AllowedPlain
        """.trimIndent()

        val parsed = BatchImportParser.parse(raw)
        assertEquals(2, parsed.manualProfiles.size)
        assertEquals(2, parsed.unsupportedLines)
        assertEquals(0, parsed.invalidLines)
        val reason = parsed.firstError.orEmpty()
        org.junit.Assert.assertTrue(reason.contains("plugin", ignoreCase = true))
        org.junit.Assert.assertFalse(reason.contains("secret-ss-03b"))
    }
}
