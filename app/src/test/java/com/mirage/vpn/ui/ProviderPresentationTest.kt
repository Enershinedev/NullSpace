package com.mirage.vpn.ui

import com.mirage.vpn.data.ProviderDetails
import com.mirage.vpn.data.SubscriptionGroup
import org.junit.Assert.*
import org.junit.Test
import java.time.ZonedDateTime

class ProviderPresentationTest {
    private val group = SubscriptionGroup("g", "Группа")

    @Test fun missingDirectionDoesNotProduceAQuotaBarOrFakeRemainingBytes() {
        val missing = SubscriptionUsage(group.copy(totalBytes = 100, downloadBytes = 10))
        assertFalse(missing.complete)
        assertNull(missing.remaining)
        assertNull(missing.fraction)
        val zero = SubscriptionUsage(group.copy(totalBytes = 100, uploadBytes = 0, downloadBytes = 0))
        assertTrue(zero.complete)
        assertEquals(100L, zero.remaining)
        assertEquals(0f, zero.fraction)
        assertNull(SubscriptionUsage(group.copy(totalBytes = 0)).limit)
    }

    @Test fun binaryUnitsAndOverflow() {
        assertEquals("0 Б", bytes(0))
        assertEquals("1,5 КБ", bytes(1536))
        assertEquals("1 МБ", bytes(1L shl 20))
        assertEquals("4 ГБ", bytes(4L shl 30))
        assertEquals("2 ТБ", bytes(2L shl 40))
        assertEquals("8 ЭБ", bytes(Long.MAX_VALUE))
        val usage = SubscriptionUsage(group.copy(totalBytes = 5, uploadBytes = Long.MAX_VALUE, downloadBytes = 2))
        assertTrue(usage.usedLabel.startsWith("более"))
        assertEquals(0L, usage.remaining)
        assertEquals(1f, usage.fraction)
    }

    @Test fun calendarDaysNotElapsedHoursAndRussianForms() {
        val now = ZonedDateTime.parse("2026-03-28T23:59:00+01:00[Europe/Berlin]")
        assertEquals("Подписка истекла", expiryLabel(now.toInstant(), now))
        assertEquals("Подписка истекла", expiryLabel(now.minusSeconds(1).toInstant(), now))
        assertEquals("Истекает сегодня", expiryLabel(now.plusSeconds(5).toInstant(), now))
        assertEquals("Остался 1 день", expiryLabel(now.plusMinutes(1).toInstant(), now))
        val forms = mapOf(2 to "Осталось 2 дня", 5 to "Осталось 5 дней", 11 to "Осталось 11 дней",
            14 to "Осталось 14 дней", 21 to "Остался 21 день", 22 to "Осталось 22 дня", 111 to "Осталось 111 дней")
        for ((days, expected) in forms) assertEquals(expected, expiryLabel(now.plusDays(days.toLong()).toInstant(), now))
        assertEquals("Истекает сегодня", expiryLabel(now.plusMinutes(1).toInstant(), now.withZoneSameInstant(java.time.ZoneOffset.UTC)))
    }

    @Test fun noDuplicateOrUntrustedButtons() {
        val link = "https://example.org/help"
        assertEquals(listOf("Поддержка" to link),
            ProviderDetails(supportUrl = link, announcementUrl = link, webPageUrl = "file:///test").actions())
        assertTrue(ProviderDetails().actions().isEmpty())
    }
}
