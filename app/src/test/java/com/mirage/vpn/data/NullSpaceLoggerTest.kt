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
        assertTrue(entry.contains("IllegalStateException: boom"))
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
            assertFalse("Secret leaked into logger: $secret", clean.contains(secret))
        }
    }
}
