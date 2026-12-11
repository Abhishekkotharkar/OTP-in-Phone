package com.multi.encription.sms.core

import com.multi.encription.sms.database.SmsStatus

object SmsStatusPolicy {
    fun aggregate(current: SmsStatus, parts: Int, sent: Int, delivered: Int, failed: Boolean): SmsStatus = when {
        current == SmsStatus.FAILED || failed -> SmsStatus.FAILED
        current == SmsStatus.DELIVERED || delivered >= parts -> SmsStatus.DELIVERED
        current == SmsStatus.SENT || sent >= parts -> SmsStatus.SENT
        else -> SmsStatus.PENDING
    }
}
