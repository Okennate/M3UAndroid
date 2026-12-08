package com.m3u.data.service.internal

import java.util.concurrent.ConcurrentHashMap

/**
 * Decides when a channel thumbnail is worth capturing again.
 *
 * Capturing a thumbnail opens the live stream and decodes a frame, which costs network, CPU and
 * battery, so it must not run for every channel every time it scrolls into view:
 *  - a thumbnail younger than [maxAgeMs] is reused as is;
 *  - a stream that just failed is not retried for [retryAfterFailureMs].
 */
internal class ThumbnailRefreshPolicy(
    private val maxAgeMs: Long = DEFAULT_MAX_AGE_MS,
    private val retryAfterFailureMs: Long = DEFAULT_RETRY_AFTER_FAILURE_MS,
    private val maxTrackedFailures: Int = MAX_TRACKED_FAILURES,
) {
    private val failedAt = ConcurrentHashMap<String, Long>()

    fun isFresh(lastModifiedMs: Long, nowMs: Long): Boolean =
        lastModifiedMs > 0L && nowMs - lastModifiedMs in 0 until maxAgeMs

    fun isBackedOff(url: String, nowMs: Long): Boolean {
        val failed = failedAt[url] ?: return false
        if (nowMs - failed !in 0 until retryAfterFailureMs) {
            failedAt.remove(url)
            return false
        }
        return true
    }

    fun recordFailure(url: String, nowMs: Long) {
        if (failedAt.size >= maxTrackedFailures) failedAt.clear()
        failedAt[url] = nowMs
    }

    fun recordSuccess(url: String) {
        failedAt.remove(url)
    }

    companion object {
        const val DEFAULT_MAX_AGE_MS = 6L * 60 * 60 * 1000
        const val DEFAULT_RETRY_AFTER_FAILURE_MS = 10L * 60 * 1000
        const val MAX_TRACKED_FAILURES = 2_000
    }
}
