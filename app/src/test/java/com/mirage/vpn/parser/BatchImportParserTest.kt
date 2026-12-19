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
}
