package com.bandnav.android.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HostCircuitBreakerTest {
    private var now = 0L
    private val breaker = HostCircuitBreaker(failureThreshold = 2, cooldownMs = 100L, clock = { now })

    @Test
    fun opensPerHostAfterThresholdAndRetriesAfterCooldown() {
        breaker.recordFailure("a")
        assertTrue(breaker.allows("a"))
        breaker.recordFailure("a")
        assertFalse(breaker.allows("a"))
        assertTrue(breaker.allows("b"))
        now = 100L
        assertTrue(breaker.allows("a"))
    }

    @Test
    fun successClearsTheFailureCount() {
        breaker.recordFailure("a")
        breaker.recordSuccess("a")
        breaker.recordFailure("a")
        assertTrue(breaker.allows("a"))
    }
}
