package com.saine.pixeltune.data.lyrics.provider

import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/**
 * Per-host cooldown tracker honoring HTTP 429/503 Retry-After headers with randomized jitter
 * (up to +30%, matching LRCLIB API guidelines and Morphe's LRCLIBProvider).
 */
class RateLimitTracker(
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val random: Random = Random.Default
) {
    private val hostCooldownUntilMs = ConcurrentHashMap<String, Long>()
    private val hostLastCallMs = ConcurrentHashMap<String, Long>()

    fun isRateLimited(hostKey: String): Boolean {
        val until = hostCooldownUntilMs[hostKey] ?: return false
        return clockMs() < until
    }

    fun remainingCooldownMs(hostKey: String): Long {
        val until = hostCooldownUntilMs[hostKey] ?: return 0L
        return (until - clockMs()).coerceAtLeast(0L)
    }

    /**
     * Records a rate-limit response and stores the jittered cooldown deadline.
     *
     * @param retryAfterHeader Raw HTTP Retry-After header value (seconds).
     * @param defaultWaitMs Fallback delay if the header is missing or unparseable.
     * @return Applied wait duration in milliseconds.
     */
    fun recordRateLimit(
        hostKey: String,
        retryAfterHeader: String?,
        defaultWaitMs: Long = 60_000L
    ): Long {
        val baseWaitMs = retryAfterHeader?.trim()?.toLongOrNull()
            ?.takeIf { it > 0L }
            ?.let { it * 1_000L }
            ?: defaultWaitMs
        val maxJitter = (baseWaitMs * 3L / 10L).coerceAtLeast(1L)
        val jitterMs = random.nextLong(0L, maxJitter + 1L)
        val totalWaitMs = baseWaitMs + jitterMs
        hostCooldownUntilMs[hostKey] = clockMs() + totalWaitMs
        return totalWaitMs
    }

    /**
     * Returns the milliseconds to delay before sending the next request to [hostKey]
     * to respect [minIntervalMs] spacing. Updates the recorded timestamp optimistically.
     */
    fun reserveDelayMs(hostKey: String, minIntervalMs: Long): Long {
        if (minIntervalMs <= 0L) return 0L
        var delayMs = 0L
        hostLastCallMs.compute(hostKey) { _, previous ->
            val now = clockMs()
            val nextAllowed = if (previous == null) now else maxOf(now, previous + minIntervalMs)
            delayMs = (nextAllowed - now).coerceAtLeast(0L)
            nextAllowed
        }
        return delayMs
    }

    fun clear() {
        hostCooldownUntilMs.clear()
        hostLastCallMs.clear()
    }
}
