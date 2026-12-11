package com.multi.encription.sms.api

import android.content.Context
import android.util.Log
import com.multi.encription.sms.utils.ConfigManager
import java.security.MessageDigest

class AuthenticationManager(context: Context) {
    
    private val configManager = ConfigManager(context)
    
    companion object {
        private const val TAG = "AuthenticationManager"
        private const val HEADER_API_KEY = "X-API-Key"
        private const val HEADER_AUTHORIZATION = "Authorization"
        private const val BEARER_PREFIX = "Bearer "
    }
    
    data class AuthResult(
        val isAuthenticated: Boolean,
        val errorMessage: String? = null
    )
    
    fun authenticate(headers: Map<String, String>): AuthResult {
        try {
            // Credentials in URLs can leak through logs, browser history and referrers.
            val apiKey = extractApiKey(headers)
            if (apiKey.isNullOrBlank()) {
                return AuthResult(false, "Missing API key")
            }
            
            // Validate API key
            if (!isValidApiKey(apiKey)) {
                return AuthResult(false, "Invalid API key")
            }
            
            return AuthResult(true)
            
        } catch (e: Exception) {
            Log.e(TAG, "Authentication error", e)
            return AuthResult(false, "Authentication failed")
        }
    }
    
    fun extractApiKey(headers: Map<String, String>): String? {
        val apiKey = headers.entries.firstOrNull { it.key.equals(HEADER_API_KEY, ignoreCase = true) }
            ?.value?.trim()?.takeIf { it.isNotEmpty() }
        if (apiKey != null) return apiKey.takeIf { it.length <= 256 }

        val authorization = headers.entries.firstOrNull { it.key.equals(HEADER_AUTHORIZATION, ignoreCase = true) }
            ?.value?.trim() ?: return null
        if (!authorization.startsWith(BEARER_PREFIX, ignoreCase = true)) return null
        return authorization.substring(BEARER_PREFIX.length).trim().takeIf { it.isNotEmpty() && it.length <= 256 }
    }
    
    private fun isValidApiKey(apiKey: String): Boolean {
        val validApiKey = configManager.apiKey
        if (apiKey.length !in 32..256 || validApiKey.length !in 32..256) return false
        return MessageDigest.isEqual(apiKey.toByteArray(Charsets.UTF_8), validApiKey.toByteArray(Charsets.UTF_8))
    }
    
}
