package com.multi.encription.sms.api

/** One shared SMS quota for the gateway, including bulk messages. Uses monotonic time. */
class SendRateLimiter(private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private var minuteStart = now()
    private var hourStart = minuteStart
    private var minuteCount = 0
    private var hourCount = 0

    @Synchronized
    fun reserve(count: Int, perMinute: Int, perHour: Int): Boolean {
        require(count > 0)
        val time = now()
        if (time - minuteStart >= 60_000) { minuteCount = 0; minuteStart = time }
        if (time - hourStart >= 3_600_000) { hourCount = 0; hourStart = time }
        if (count > perMinute - minuteCount || count > perHour - hourCount) return false
        minuteCount += count
        hourCount += count
        return true
    }
}
