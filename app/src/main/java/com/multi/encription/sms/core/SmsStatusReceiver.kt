package com.multi.encription.sms.core

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class SmsStatusReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != SmsManager.SMS_SENT_ACTION && action != SmsManager.SMS_DELIVERED_ACTION) return
        val smsId = intent.getLongExtra(SmsManager.EXTRA_SMS_ID, -1L)
        if (smsId < 1) return
        val part = intent.getIntExtra(SmsManager.EXTRA_PART_INDEX, 0)
        val code = resultCode // Capture before returning from onReceive.
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                SmsManager(context.applicationContext).recordPartResult(smsId, part, action,
                    code == Activity.RESULT_OK,
                    if (code == Activity.RESULT_OK) null else "SMS callback failed (code: $code)")
            } catch (e: Exception) {
                Log.e("SmsStatusReceiver", "Failed to record SMS callback", e)
            } finally {
                pendingResult.finish()
            }
        }
    }
}
