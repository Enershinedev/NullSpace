package com.mirage.vpn.parser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DeepLinkParserTest {

    @Test
    fun extractImportPayload_handlesDirectSchemesAndNullSpaceQuery() {
        assertEquals(
            "vless://uuid@example.com:443?type=tcp#DE",
            DeepLinkParser.extractImportPayload("  vless://uuid@example.com:443?type=tcp#DE  "),
        )
        assertEquals(
            "hy2://pass@example.com:443#Hy2",
            DeepLinkParser.extractImportPayload("hy2://pass@example.com:443#Hy2"),
        )
        assertEquals(
            "https://sub.example.com/feed?token=a+b",
            DeepLinkParser.extractImportPayload("nullspace://import?url=https%3A%2F%2Fsub.example.com%2Ffeed%3Ftoken%3Da%2Bb"),
        )
    }

    @Test
    fun extractImportPayload_returnsNullForUnsupportedOrBlank() {
        assertNull(DeepLinkParser.extractImportPayload(null))
        assertNull(DeepLinkParser.extractImportPayload("   "))
        assertNull(DeepLinkParser.extractImportPayload("https://example.com"))
        assertNull(DeepLinkParser.extractImportPayload("nullspace://open"))
    }
}
