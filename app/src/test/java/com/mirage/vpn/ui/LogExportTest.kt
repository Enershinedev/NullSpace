package com.mirage.vpn.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogExportTest {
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
}
