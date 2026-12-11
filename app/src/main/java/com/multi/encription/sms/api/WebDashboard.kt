package com.multi.encription.sms.api

import android.content.Context
import java.io.IOException

object WebDashboard {

    fun getHtml(context: Context, port: Int): String {
        return try {
            context.assets.open("dashboard.html").bufferedReader().use { it.readText() }
                .replace("{{PORT}}", port.toString())
        } catch (e: IOException) {
            "<!DOCTYPE html><html><body><h2>Free OTP Gateway</h2><p>Dashboard unavailable.</p></body></html>"
        }
    }
}
