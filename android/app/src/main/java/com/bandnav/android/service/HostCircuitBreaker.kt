package com.bandnav.android.service

/**
 * Skips a tile host for [cooldownMs] after [failureThreshold] consecutive network errors,
 * so a dead or blocked connection cannot stall map rendering on every tile.
 */
class HostCircuitBreaker(
    private val failureThreshold: Int = 2,
    private val cooldownMs: Long = 30_000L,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private val failures = HashMap<String, Int>()
    private val openUntil = HashMap<String, Long>()

    @Synchronized
    fun allows(host: String): Boolean = clock() >= (openUntil[host] ?: 0L)

    @Synchronized
    fun recordSuccess(host: String) {
        failures.remove(host)
        openUntil.remove(host)
    }

    @Synchronized
    fun recordFailure(host: String) {
        val count = (failures[host] ?: 0) + 1
        failures[host] = count
        if (count >= failureThreshold) openUntil[host] = clock() + cooldownMs
    }
}
