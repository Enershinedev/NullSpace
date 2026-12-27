package com.mirage.vpn.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReconnectBackoffPolicyTest {

    @Test
    fun exponentialBackoffGrowsCappedAndRespectsWindowLimit() {
        val policy = ReconnectBackoffPolicy(
            baseDelayMs = 1_500L,
            maxDelayMs = 10_000L,
            multiplier = 2.0,
            jitterFraction = 0.0,
            maxAttemptsInWindow = 4,
            windowMs = 60_000L,
            random = { 0.5 },
        )
        assertTrue(policy.canAttempt(0L))
        assertEquals(1_500L, policy.recordAttempt(0L))
        assertFalse(policy.canAttempt(1_000L))
        assertTrue(policy.canAttempt(1_500L))

        assertEquals(3_000L, policy.recordAttempt(1_500L))
        assertEquals(6_000L, policy.recordAttempt(4_500L))
        assertEquals(10_000L, policy.recordAttempt(10_500L))
        // 5-я попытка внутри окна 60 с отклоняется.
        assertFalse(policy.canAttempt(25_000L))
        assertNull(policy.recordAttempt(25_000L))

        // После истечения окна попытки снова разрешены.
        assertTrue(policy.canAttempt(65_000L))
        assertNotNull(policy.recordAttempt(65_000L))
    }

    @Test
    fun jitterStaysWithinBoundedRangeAndResetClearsState() {
        val policyMin = ReconnectBackoffPolicy(baseDelayMs = 2_000L, jitterFraction = 0.2, random = { 0.0 })
        assertEquals(1_600L, policyMin.recordAttempt(0L))

        val policyMax = ReconnectBackoffPolicy(baseDelayMs = 2_000L, jitterFraction = 0.2, random = { 1.0 })
        assertEquals(2_400L, policyMax.recordAttempt(0L))

        policyMax.reset()
        assertEquals(0, policyMax.attemptsInCurrentWindow)
        assertTrue(policyMax.canAttempt(0L))
    }

    @Test
    fun newNetworkResetsDelayWhileKeepingWindowCounter() {
        val policy = ReconnectBackoffPolicy(
            baseDelayMs = 2_000L,
            jitterFraction = 0.0,
            maxAttemptsInWindow = 3,
            windowMs = 60_000L,
            random = { 0.5 },
        )
        assertEquals(2_000L, policy.recordAttempt(1_000L))
        assertEquals(4_000L, policy.recordAttempt(3_000L))
        assertFalse(policy.canAttempt(4_000L))

        policy.onNewNetwork(4_000L)
        assertTrue(policy.canAttempt(4_000L))
        assertEquals(2, policy.attemptsInCurrentWindow)
        assertEquals(2_000L, policy.recordAttempt(4_000L))
        assertFalse(policy.canAttempt(10_000L))
    }
}
