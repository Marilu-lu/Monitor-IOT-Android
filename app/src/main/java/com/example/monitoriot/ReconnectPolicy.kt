package com.example.monitoriot

import kotlin.math.min

/** Capped exponential delay for reconnect attempts. */
object ReconnectPolicy {
    const val INITIAL_DELAY_MS = 2_000L
    const val MAX_DELAY_MS = 30_000L

    fun delayForAttempt(attempt: Int): Long {
        require(attempt >= 0) { "attempt must not be negative" }
        val exponent = min(attempt, 4)
        return min(INITIAL_DELAY_MS * (1L shl exponent), MAX_DELAY_MS)
    }
}
