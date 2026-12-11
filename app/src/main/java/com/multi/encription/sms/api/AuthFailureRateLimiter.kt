package com.multi.encription.sms.api

/** Limits repeated invalid gateway API keys per source IP without throttling valid polling. */
class AuthFailureRateLimiter(
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    private val maxFailures: Int = 20,
    private val windowMillis: Long = 60_000
) {
    private data class Bucket(var startedAt: Long, var failures: Int)
    private val buckets = mutableMapOf<String, Bucket>()

    @Synchronized
    fun isLimited(key: String): Boolean {
        val bucket = buckets[key] ?: return false
        if (now() - bucket.startedAt >= windowMillis) {
            buckets.remove(key)
            return false
        }
        return bucket.failures >= maxFailures
    }

    @Synchronized
    fun recordFailure(key: String): Boolean {
        val time = now()
        val bucket = buckets[key]?.takeIf { time - it.startedAt < windowMillis }
            ?: Bucket(time, 0).also { buckets[key] = it }
        bucket.failures++
        if (buckets.size > 2048) {
            buckets.entries.removeAll { time - it.value.startedAt >= windowMillis }
            if (buckets.size > 2048) {
                buckets.entries.sortedBy { it.value.startedAt }
                    .take(buckets.size - 2048)
                    .map { it.key }
                    .forEach { buckets.remove(it) }
            }
        }
        return bucket.failures >= maxFailures
    }

    @Synchronized
    fun clear(key: String) {
        buckets.remove(key)
    }
}
