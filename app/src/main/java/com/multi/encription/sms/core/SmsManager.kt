package com.multi.encription.sms.core

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.telephony.SmsManager as AndroidSmsManager
import android.telephony.SubscriptionManager
import android.util.Log
import com.multi.encription.sms.database.SmsDatabase
import com.multi.encription.sms.database.SmsEntity
import com.multi.encription.sms.database.SmsStatus
import java.util.UUID
import androidx.room.withTransaction
import com.multi.encription.sms.database.SmsPartEvent
import com.multi.encription.sms.api.RequestValidator
import com.multi.encription.sms.api.SendRateLimiter
import com.multi.encription.sms.utils.ConfigManager

class RateLimitException : IllegalStateException("SMS rate limit exceeded")

class SmsManager(private val context: Context) {
    
    private val database = SmsDatabase.getDatabase(context)
    private val smsDao = database.smsDao()
    
    companion object {
        private const val TAG = "SmsManager"
        const val SMS_SENT_ACTION = "SMS_SENT"
        const val SMS_DELIVERED_ACTION = "SMS_DELIVERED"
        const val EXTRA_SMS_ID = "sms_id"
        const val EXTRA_REQUEST_ID = "request_id"
        const val EXTRA_PART_INDEX = "part_index"
        private val rateLimiter = SendRateLimiter()
    }

    private fun getSmsManager(): AndroidSmsManager {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(AndroidSmsManager::class.java)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                val subId = SubscriptionManager.getDefaultSmsSubscriptionId()
                if (subId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                    @Suppress("DEPRECATION")
                    AndroidSmsManager.getSmsManagerForSubscriptionId(subId)
                } else {
                    @Suppress("DEPRECATION")
                    AndroidSmsManager.getDefault()
                }
            } else {
                @Suppress("DEPRECATION")
                AndroidSmsManager.getDefault()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error getting specialized SmsManager, falling back to default", e)
            @Suppress("DEPRECATION")
            AndroidSmsManager.getDefault()
        }
    }
    
    suspend fun sendSms(
        phoneNumber: String,
        message: String,
        requestId: String? = null,
        quotaReserved: Boolean = false,
        sensitive: Boolean = false
    ): Result<Long> {
        return try {
            val normalizedPhone = RequestValidator.normalizePhone(phoneNumber)
            RequestValidator.validateMessage(message)
            val manager = getSmsManager()
            val parts = manager.divideMessage(message)
            require(parts.isNotEmpty()) { "Unable to split SMS message" }
            if (!quotaReserved && !reserveQuota(parts.size)) return Result.failure(RateLimitException())

            // Create SMS entity
            val smsEntity = SmsEntity(
                phoneNumber = normalizedPhone,
                message = if (sensitive) "[Sensitive message hidden]" else message,
                status = SmsStatus.PENDING,
                apiKey = null, // Never persist credentials alongside message history.
                partCount = parts.size,
                requestId = requestId ?: UUID.randomUUID().toString()
            )
            
            // Insert into database
            val smsId = smsDao.insertSms(smsEntity)
            
            // Send SMS
            try {
                sendSmsInternal(manager, smsId, normalizedPhone, parts)
            } catch (e: Exception) {
                updateSmsStatus(smsId, SmsStatus.FAILED, e.message ?: "SMS dispatch failed")
                return Result.failure(e)
            }
            
            Log.d(TAG, "SMS queued for sending: ID=$smsId")
            Result.success(smsId)
            
        } catch (e: Exception) {
            Log.e(TAG, "Failed to send SMS", e)
            Result.failure(e)
        }
    }
    
    fun reserveQuota(count: Int): Boolean {
        val config = ConfigManager(context)
        // Keep a hard ceiling even if a local preference is changed. The phone's
        // carrier plan is a finite resource and API traffic must always be bounded.
        val perMinute = config.rateLimitPerMinute.coerceIn(1, 60)
        val perHour = config.rateLimitPerHour.coerceIn(1, 500)
        return rateLimiter.reserve(count, perMinute, perHour)
    }

    fun estimateSmsParts(message: String): Int = getSmsManager().divideMessage(message).size.coerceAtLeast(1)

    private fun sendSmsInternal(manager: AndroidSmsManager, smsId: Long, phone: String, parts: ArrayList<String>) {
        check(com.multi.encription.sms.utils.PermissionHelper.hasSmsPermissions(context)) { "SMS permission is required" }
        val sent = ArrayList(parts.indices.map { createStatusIntent(smsId, it, SMS_SENT_ACTION) })
        val delivered = ArrayList(parts.indices.map { createStatusIntent(smsId, it, SMS_DELIVERED_ACTION) })
        if (parts.size == 1) {
            manager.sendTextMessage(phone, null, parts[0], sent[0], delivered[0])
        } else {
            manager.sendMultipartTextMessage(phone, null, parts, sent, delivered)
        }
    }

    private fun createStatusIntent(smsId: Long, part: Int, actionName: String): PendingIntent {
        val intent = Intent(context, SmsStatusReceiver::class.java).apply {
            action = actionName
            data = android.net.Uri.parse("sms-gateway://status/$smsId/$part/$actionName")
            putExtra(EXTRA_SMS_ID, smsId)
            putExtra(EXTRA_PART_INDEX, part)
        }
        return PendingIntent.getBroadcast(context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    suspend fun recordPartResult(smsId: Long, part: Int, kind: String, succeeded: Boolean, error: String?) {
        database.withTransaction {
            val sms = smsDao.getSmsById(smsId) ?: return@withTransaction
            if (part !in 0 until sms.partCount) return@withTransaction
            smsDao.insertPartEvent(SmsPartEvent(smsId, part, kind, succeeded))
            val events = smsDao.getPartEvents(smsId)
            val status = SmsStatusPolicy.aggregate(sms.status, sms.partCount,
                events.count { it.kind == SMS_SENT_ACTION && it.succeeded },
                events.count { it.kind == SMS_DELIVERED_ACTION && it.succeeded },
                events.any { !it.succeeded })
            smsDao.updateSms(sms.copy(status = status,
                errorMessage = if (status == SmsStatus.FAILED) sms.errorMessage ?: error ?: "SMS failed" else null,
                deliveryTimestamp = if (status == SmsStatus.DELIVERED) sms.deliveryTimestamp ?: System.currentTimeMillis() else sms.deliveryTimestamp))
        }
    }

    suspend fun updateSmsStatus(smsId: Long, status: SmsStatus, errorMessage: String? = null) {
        try {
            database.withTransaction {
            val sms = smsDao.getSmsById(smsId)
            if (sms != null) {
                val updatedSms = sms.copy(
                    status = status,
                    errorMessage = errorMessage,
                    deliveryTimestamp = if (status == SmsStatus.DELIVERED) System.currentTimeMillis() else sms.deliveryTimestamp
                )
                smsDao.updateSms(updatedSms)
                Log.d(TAG, "Updated SMS status: ID=$smsId, Status=$status")
            }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to update SMS status", e)
        }
    }
    
    suspend fun getSmsById(smsId: Long): SmsEntity? {
        return smsDao.getSmsById(smsId)
    }
    
    suspend fun getSmsByRequestId(requestId: String): SmsEntity? {
        return smsDao.getSmsByRequestId(requestId)
    }
    
}
