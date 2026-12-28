package com.mirage.vpn.ui

import com.mirage.vpn.data.ConnectionPresentation
import com.mirage.vpn.data.Tone
import org.junit.Assert.assertEquals
import org.junit.Test

class OrbitPresentationTest {
    @Test fun highRefreshDisplaysPreserveSpeedWithoutRedrawingTheWholeOrbitAtEveryVsync() {
        for (hz in listOf(60, 90, 120)) {
            val clock = OrbitClock()
            var last = 0L
            var redraws = 0
            for (frame in 1..hz) {
                val now = frame * 1_000_000_000L / hz
                if (clock.advance(now - last, 46f, 1f)) {
                    redraws++
                    last = now
                }
            }
            assertEquals(30, redraws)
            assertEquals(28f, clock.angle, .001f)
        }
    }

    @Test fun waitingMotionRespectsDurationScaleAndLongPausesAreClamped() {
        val clock = OrbitClock()
        assertEquals(false, clock.advance(16_666_667L, 112f, 0f))
        assertEquals(-18f, clock.angle)
        assertEquals(true, clock.advance(16_666_667L, 112f, 2f))
        assertEquals(-18f + 112f / 120, clock.angle, .001f)
        val before = clock.angle
        clock.advance(5_000_000_000L, 46f, 1f)
        assertEquals(before + 4.6f, clock.angle, .001f)
    }

    @Test fun onlyConfirmedConnectionsUseCruisingSpeed() {
        assertEquals(setOf(ConnectionPresentation.CONNECTED, ConnectionPresentation.RESTORED),
            ConnectionPresentation.entries.filter { it.orbitSpeed == 46f }.toSet())
        for (status in ConnectionPresentation.entries) {
            when {
                status.tone == Tone.FAILURE -> assertEquals(12f, status.orbitSpeed)
                status == ConnectionPresentation.STOPPING -> assertEquals(26f, status.orbitSpeed)
                status.tone == Tone.WAIT -> assertEquals(112f, status.orbitSpeed)
            }
        }
    }

    @Test fun timerKeepsItsWidthAcrossHourBoundariesWithoutWrappingAtMidnight() {
        assertEquals("00:00:00", orbitDuration(-1000))
        assertEquals("00:59:59", orbitDuration(3_599_999))
        assertEquals("01:00:00", orbitDuration(3_600_000))
        assertEquals("24:01:02", orbitDuration(86_462_000))
        assertEquals("100:00:00", orbitDuration(360_000_000))
    }

    @Test fun subscriptionCountsUseRussianPluralForms() {
        assertEquals("0 профилей · 0 подписок", subscriptionSummary(0, 0))
        assertEquals("1 профиль · 1 подписка", subscriptionSummary(1, 1))
        assertEquals("24 профиля · 3 подписки", subscriptionSummary(24, 3))
        assertEquals("111 профилей · 14 подписок", subscriptionSummary(111, 14))
        assertEquals("121 профиль · 22 подписки", subscriptionSummary(121, 22))
    }
}
