package com.example.monitoriot

import org.junit.Assert.assertEquals
import org.junit.Test

class ReconnectPolicyTest {
    @Test
    fun retryDelayGrowsAndStopsAtThirtySeconds() {
        assertEquals(2_000L, ReconnectPolicy.delayForAttempt(0))
        assertEquals(4_000L, ReconnectPolicy.delayForAttempt(1))
        assertEquals(8_000L, ReconnectPolicy.delayForAttempt(2))
        assertEquals(16_000L, ReconnectPolicy.delayForAttempt(3))
        assertEquals(30_000L, ReconnectPolicy.delayForAttempt(4))
        assertEquals(30_000L, ReconnectPolicy.delayForAttempt(10))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNegativeAttempt() {
        ReconnectPolicy.delayForAttempt(-1)
    }
}
