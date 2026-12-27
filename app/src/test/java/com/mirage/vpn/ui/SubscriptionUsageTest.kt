package com.mirage.vpn.ui

import com.mirage.vpn.data.SubscriptionGroup
import org.junit.Assert.*
import org.junit.Test

class SubscriptionUsageTest {
    private val group = SubscriptionGroup("g", "Север", uploadBytes = 1, downloadBytes = 3)

    @Test fun missingLimitKeepsCountersAndDoesNotImplyUnlimited() {
        val usage = SubscriptionUsage(group)
        assertEquals(4L, usage.used)
        assertNull(usage.remaining)
        assertNull(usage.fraction)
        assertNull(usage.expires)
        assertNull(usage.updated)
    }

    @Test fun countsBothDirectionsAndKeepsTimeUnitsDistinct() {
        val usage = SubscriptionUsage(group.copy(totalBytes = 8, lastUpdatedMs = 1000, expireEpochSec = 1))
        assertEquals(4L, usage.remaining)
        assertEquals(.5f, usage.fraction)
        assertEquals(1000L, usage.expires?.toEpochMilli())
        assertEquals(usage.expires, usage.updated)
    }

    @Test fun clampsOveragesAndIgnoresInvalidProviderValues() {
        val usage = SubscriptionUsage(group.copy(totalBytes = 1, downloadBytes = Long.MAX_VALUE,
            lastUpdatedMs = -1, expireEpochSec = Long.MAX_VALUE))
        assertEquals(Long.MAX_VALUE, usage.used)
        assertEquals(0L, usage.remaining)
        assertEquals(1f, usage.fraction)
        assertNull(usage.updated)
        assertNull(usage.expires)
        assertEquals(3L, SubscriptionUsage(group.copy(uploadBytes = -10)).used)
    }
}
