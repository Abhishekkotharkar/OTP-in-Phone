package com.multi.encription.sms

import com.multi.encription.sms.api.RequestValidator
import com.multi.encription.sms.api.AuthFailureRateLimiter
import com.multi.encription.sms.api.SendRateLimiter
import com.multi.encription.sms.core.SmsStatusPolicy
import com.multi.encription.sms.database.SmsStatus
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.Callable

class GatewayValidationTest {
    @Test fun invalidAuthenticationAttemptsAreRateLimitedAndExpire() {
        var time = 0L
        val limiter = AuthFailureRateLimiter(now = { time }, maxFailures = 2, windowMillis = 60_000)
        assertFalse(limiter.isLimited("192.0.2.1"))
        assertFalse(limiter.recordFailure("192.0.2.1"))
        assertTrue(limiter.recordFailure("192.0.2.1"))
        assertTrue(limiter.isLimited("192.0.2.1"))
        assertFalse(limiter.isLimited("192.0.2.2"))
        time = 60_000
        assertFalse(limiter.isLimited("192.0.2.1"))
    }

    @Test fun acceptsValidSmsAndNormalizesPhone() {
        val request = RequestValidator.parseSms("""{"phone_number":"+1 (202) 555-0123","message":"Hello"}""")
        assertEquals("+12025550123", request.phoneNumber)
        assertEquals("Hello", request.message)
    }

    @Test fun rejectsMissingNullAndWrongTypes() {
        listOf("null", "[]", "{}", """{"phone_number":null,"message":"hello"}""",
            """{"phone_number":1234567890,"message":"hello"}""",
            """{"phone_number":"+12025550123","message":true}""",
            """{"phone_number":"+12025550123","message":" "}""").forEach {
            assertThrows(IllegalArgumentException::class.java) { RequestValidator.parseSms(it) }
        }
    }

    @Test fun rejectsBadPhoneNumbersAndLongMessages() {
        listOf("+++++++", "abc1234567890", "123+4567890", "123", "+1234567890123456").forEach {
            assertThrows(IllegalArgumentException::class.java) { RequestValidator.normalizePhone(it) }
        }
        assertThrows(IllegalArgumentException::class.java) { RequestValidator.validateMessage("a".repeat(1601)) }
    }

    @Test fun bulkRejectsInvalidMembersBeforeDispatch() {
        listOf("null", "{}", """{"messages":[]}""", """{"messages":[null]}""",
            """{"messages":[{"phone_number":"+12025550123","message":"Hello"},{}]}""").forEach {
            assertThrows(IllegalArgumentException::class.java) { RequestValidator.parseBulk(it) }
        }
    }

    @Test fun rejectsInvalidPagination() {
        listOf("-1", "garbage", "2147483648").forEach {
            assertThrows(IllegalArgumentException::class.java) { RequestValidator.pagination(it, 0, 0, Int.MAX_VALUE) }
        }
    }

    @Test fun quotaCountsMessagesAndResetsWindows() {
        var time = 0L
        val limiter = SendRateLimiter { time }
        assertTrue(limiter.reserve(10, 10, 15))
        assertFalse(limiter.reserve(1, 10, 15))
        time = 60_000
        assertFalse(limiter.reserve(6, 10, 15))
        assertTrue(limiter.reserve(5, 10, 15))
        time = 3_600_000
        assertTrue(limiter.reserve(10, 10, 15))
    }

    @Test fun concurrentRequestsCannotExceedQuota() {
        val limiter = SendRateLimiter { 0 }
        val pool = Executors.newFixedThreadPool(8)
        try {
            val results = pool.invokeAll((1..100).map { Callable { limiter.reserve(1, 10, 100) } })
            assertEquals(10, results.count { it.get() })
        } finally { pool.shutdownNow() }
    }

    @Test fun multipartNeedsEveryPartAndDoesNotRegress() {
        assertEquals(SmsStatus.PENDING, SmsStatusPolicy.aggregate(SmsStatus.PENDING, 2, 1, 1, false))
        assertEquals(SmsStatus.SENT, SmsStatusPolicy.aggregate(SmsStatus.PENDING, 2, 2, 1, false))
        assertEquals(SmsStatus.DELIVERED, SmsStatusPolicy.aggregate(SmsStatus.SENT, 2, 2, 2, false))
        assertEquals(SmsStatus.DELIVERED, SmsStatusPolicy.aggregate(SmsStatus.DELIVERED, 2, 2, 0, false))
        assertEquals(SmsStatus.FAILED, SmsStatusPolicy.aggregate(SmsStatus.FAILED, 2, 2, 2, false))
        assertEquals(SmsStatus.FAILED, SmsStatusPolicy.aggregate(SmsStatus.SENT, 2, 2, 0, true))
    }
}
