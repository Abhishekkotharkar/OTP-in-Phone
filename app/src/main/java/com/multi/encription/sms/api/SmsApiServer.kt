package com.multi.encription.sms.api

import android.content.Context
import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonSyntaxException
import com.multi.encription.sms.core.SmsManager
import com.multi.encription.sms.core.RateLimitException
import com.multi.encription.sms.database.SmsDatabase
import com.multi.encription.sms.models.*
import com.multi.encription.sms.utils.ConfigManager
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.runBlocking
import java.io.IOException

class SmsApiServer(
    private val context: Context,
    port: Int = 8080
) : NanoHTTPD(port) {
    
    private val gson = Gson()
    private val smsManager = SmsManager(context)
    private val authManager = AuthenticationManager(context)
    private val authFailureRateLimiter = AuthFailureRateLimiter()
    private val configManager = ConfigManager(context)
    private val database = SmsDatabase.getDatabase(context)
    private val smsDao = database.smsDao()
    
    companion object {
        private const val TAG = "SmsApiServer"
        private const val CONTENT_TYPE_JSON = "application/json"
    }
    
    override fun serve(session: IHTTPSession): Response {
        return try {
            val uri = session.uri
            val method = session.method
            val headers = session.headers.mapKeys { it.key.lowercase() }
            
            Log.d(TAG, "API Request: $method ${uri.substringBefore('?')}")
            
            // Handle CORS preflight requests
            if (method == Method.OPTIONS) {
                return secureResponse(newFixedLengthResponse(""))
            }
            
            // Handle Web Application Dashboard
            if ((uri == "/" || uri == "/index.html" || uri == "/dashboard") && method == Method.GET) {
                return secureResponse(newFixedLengthResponse(
                    Response.Status.OK,
                    "text/html; charset=UTF-8",
                    WebDashboard.getHtml(context, configManager.serverPort)
                ))
            }

            // Authenticate request (except for info endpoint)
            if (uri != "/api/info") {
                val clientIp = session.remoteIpAddress ?: "unknown"
                if (authFailureRateLimiter.isLimited(clientIp)) {
                    return createErrorResponse(429, "AUTH_RATE_LIMITED", "Too many authentication failures")
                }
                val authResult = authManager.authenticate(headers)
                if (!authResult.isAuthenticated) {
                    val limited = authFailureRateLimiter.recordFailure(clientIp)
                    return createErrorResponse(
                        if (limited) 429 else 401,
                        if (limited) "AUTH_RATE_LIMITED" else "AUTHENTICATION_FAILED",
                        if (limited) "Too many authentication failures" else "Authentication failed"
                    )
                }
                authFailureRateLimiter.clear(clientIp)
            }
            
            // Route requests
            when {
                uri == "/api/info" && method == Method.GET -> handleInfo()
                uri == "/api/send" && method == Method.POST -> handleSendSms(session)
                uri == "/api/send-bulk" && method == Method.POST -> handleSendBulkSms(session)
                uri == "/api/status" && method == Method.GET -> handleGetStatus(session)
                uri == "/api/history" && method == Method.GET -> handleGetHistory(session)
                uri == "/api/config" && method == Method.GET -> handleGetConfig()
                uri.startsWith("/api/") -> createErrorResponse(404, "NOT_FOUND", "Endpoint not found")
                else -> createErrorResponse(404, "NOT_FOUND", "Endpoint not found")
            }
            
        } catch (e: Exception) {
            Log.e(TAG, "Server error", e)
            createErrorResponse(500, "INTERNAL_ERROR", "Internal server error")
        }
    }
    
    private fun handleInfo(): Response {
        val response = ApiInfoResponse()
        return createJsonResponse(response)
    }
    
    private fun handleSendSms(session: IHTTPSession): Response {
        return try {
            val body = getRequestBody(session)
            val request = RequestValidator.parseSms(body)
            
            // Validate request
            if (request.phoneNumber.isBlank()) {
                return createErrorResponse(400, "INVALID_REQUEST", "Phone number is required")
            }
            if (request.message.isBlank()) {
                return createErrorResponse(400, "INVALID_REQUEST", "Message is required")
            }
            
            // Send SMS
            runBlocking {
                val result = smsManager.sendSms(
                    phoneNumber = request.phoneNumber,
                    message = request.message,
                    requestId = request.requestId,
                    sensitive = request.sensitive
                )
                
                if (result.isSuccess) {
                    val smsId = result.getOrThrow()
                    val response = SmsResponse(
                        success = true,
                        message = "SMS queued for sending",
                        smsId = smsId,
                        requestId = smsManager.getSmsById(smsId)?.requestId,
                        status = "PENDING"
                    )
                    createJsonResponse(response)
                } else {
                    val error = result.exceptionOrNull()
                    createErrorResponse(
                        if (error is RateLimitException) 429 else 400,
                        if (error is RateLimitException) "RATE_LIMIT_EXCEEDED" else "SMS_SEND_FAILED",
                        error?.message ?: "Failed to send SMS"
                    )
                }
            }
            
        } catch (e: RequestBodyException) {
            createErrorResponse(e.status, "INVALID_REQUEST", e.message ?: "Invalid body")
        } catch (e: IllegalArgumentException) {
            createErrorResponse(400, "INVALID_REQUEST", e.message ?: "Invalid request")
        } catch (e: JsonSyntaxException) {
            createErrorResponse(400, "INVALID_JSON", "Invalid JSON format")
        } catch (e: Exception) {
            Log.e(TAG, "Error sending SMS", e)
            createErrorResponse(500, "INTERNAL_ERROR", "Failed to process request")
        }
    }
    
    private fun handleSendBulkSms(session: IHTTPSession): Response {
        return try {
            val body = getRequestBody(session)
            val request = BulkSmsRequest(RequestValidator.parseBulk(body))
            
            if (request.messages.isEmpty()) {
                return createErrorResponse(400, "INVALID_REQUEST", "No messages provided")
            }
            
            if (request.messages.size > 100) {
                return createErrorResponse(400, "INVALID_REQUEST", "Maximum 100 messages per bulk request")
            }
            
            val smsParts = request.messages.sumOf { smsManager.estimateSmsParts(it.message) }
            if (!smsManager.reserveQuota(smsParts)) {
                return createErrorResponse(429, "RATE_LIMIT_EXCEEDED", "Bulk request exceeds the available SMS quota")
            }
            val results = mutableListOf<SmsResponse>()
            var successCount = 0
            var failedCount = 0
            
            runBlocking {
                request.messages.forEach { smsRequest ->
                    try {
                        if (smsRequest.phoneNumber.isBlank() || smsRequest.message.isBlank()) {
                            results.add(
                                SmsResponse(
                                    success = false,
                                    message = "Invalid phone number or message",
                                    requestId = smsRequest.requestId,
                                    errorCode = "INVALID_REQUEST"
                                )
                            )
                            failedCount++
                        } else {
                            val result = smsManager.sendSms(
                                phoneNumber = smsRequest.phoneNumber,
                                message = smsRequest.message,
                                requestId = smsRequest.requestId,
                                quotaReserved = true,
                                sensitive = smsRequest.sensitive
                            )
                            
                            if (result.isSuccess) {
                                val smsId = result.getOrThrow()
                                results.add(
                                    SmsResponse(
                                        success = true,
                                        message = "SMS queued for sending",
                                        smsId = smsId,
                                        requestId = smsManager.getSmsById(smsId)?.requestId,
                                        status = "PENDING"
                                    )
                                )
                                successCount++
                            } else {
                                val error = result.exceptionOrNull()
                                results.add(
                                    SmsResponse(
                                        success = false,
                                        message = error?.message ?: "Failed to send SMS",
                                        requestId = smsRequest.requestId,
                                        errorCode = "SMS_SEND_FAILED"
                                    )
                                )
                                failedCount++
                            }
                        }
                    } catch (e: Exception) {
                        results.add(
                            SmsResponse(
                                success = false,
                                message = "Error processing message: ${e.message}",
                                requestId = smsRequest.requestId,
                                errorCode = "PROCESSING_ERROR"
                            )
                        )
                        failedCount++
                    }
                }
            }
            
            val bulkResponse = BulkSmsResponse(
                success = successCount > 0,
                message = "Processed ${request.messages.size} messages: $successCount successful, $failedCount failed",
                results = results,
                totalCount = request.messages.size,
                successCount = successCount,
                failedCount = failedCount
            )
            
            createJsonResponse(bulkResponse)
            
        } catch (e: RequestBodyException) {
            createErrorResponse(e.status, "INVALID_REQUEST", e.message ?: "Invalid body")
        } catch (e: IllegalArgumentException) {
            createErrorResponse(400, "INVALID_REQUEST", e.message ?: "Invalid request")
        } catch (e: JsonSyntaxException) {
            createErrorResponse(400, "INVALID_JSON", "Invalid JSON format")
        } catch (e: Exception) {
            Log.e(TAG, "Error sending bulk SMS", e)
            createErrorResponse(500, "INTERNAL_ERROR", "Failed to process bulk request")
        }
    }
    
    private fun handleGetStatus(session: IHTTPSession): Response {
        return try {
            val params = session.parms
            val requestId = params["request_id"]
            val smsIdStr = params["sms_id"]
            
            if (requestId.isNullOrBlank() && smsIdStr.isNullOrBlank()) {
                return createErrorResponse(400, "INVALID_REQUEST", "Either request_id or sms_id is required")
            }
            
            runBlocking {
                val smsEntity = if (!requestId.isNullOrBlank()) {
                    smsManager.getSmsByRequestId(requestId)
                } else {
                    val smsId = smsIdStr?.toLongOrNull()
                    if (smsId == null) {
                        return@runBlocking createErrorResponse(400, "INVALID_REQUEST", "Invalid sms_id format")
                    }
                    smsManager.getSmsById(smsId)
                }
                
                if (smsEntity == null) {
                    createErrorResponse(404, "NOT_FOUND", "SMS not found")
                } else {
                    val response = SmsStatusResponse(
                        success = true,
                        smsId = smsEntity.id,
                        requestId = smsEntity.requestId,
                        phoneNumber = smsEntity.phoneNumber,
                        message = smsEntity.message,
                        status = smsEntity.status.name,
                        timestamp = smsEntity.timestamp,
                        deliveryTimestamp = smsEntity.deliveryTimestamp,
                        errorMessage = smsEntity.errorMessage
                    )
                    createJsonResponse(response)
                }
            }
            
        } catch (e: Exception) {
            Log.e(TAG, "Error getting SMS status", e)
            createErrorResponse(500, "INTERNAL_ERROR", "Failed to get status: ${e.message}")
        }
    }

    private fun handleGetHistory(session: IHTTPSession): Response {
        return try {
            val params = session.parms
            val limit = RequestValidator.pagination(params["limit"], 50, 1, 1000)
            val offset = RequestValidator.pagination(params["offset"], 0, 0, Int.MAX_VALUE)
            val status = params["status"]?.takeIf { it.isNotBlank() }?.uppercase(java.util.Locale.ROOT)
            require(status == null || com.multi.encription.sms.database.SmsStatus.entries.any { it.name == status }) { "Invalid SMS status" }
            val phoneNumber = params["phone_number"]

            if (limit > 1000) {
                return createErrorResponse(400, "INVALID_REQUEST", "Maximum limit is 1000")
            }

            runBlocking {
                val phoneFilter = phoneNumber?.takeIf { it.isNotBlank() }
                val paginatedList = smsDao.getHistory(status, phoneFilter, limit, offset)
                val totalCount = smsDao.countHistory(status, phoneFilter)

                val history = paginatedList.map { sms ->
                    SmsStatusResponse(
                        success = true,
                        smsId = sms.id,
                        requestId = sms.requestId,
                        phoneNumber = sms.phoneNumber,
                        message = sms.message,
                        status = sms.status.name,
                        timestamp = sms.timestamp,
                        deliveryTimestamp = sms.deliveryTimestamp,
                        errorMessage = sms.errorMessage
                    )
                }

                createJsonResponse(
                    mapOf(
                        "success" to true,
                        "data" to history,
                        "total_count" to totalCount,
                        "limit" to limit,
                        "offset" to offset
                    )
                )
            }

        } catch (e: IllegalArgumentException) {
            createErrorResponse(400, "INVALID_REQUEST", e.message ?: "Invalid query")
        } catch (e: Exception) {
            Log.e(TAG, "Error getting SMS history", e)
            createErrorResponse(500, "INTERNAL_ERROR", "Failed to get history: ${e.message}")
        }
    }

    private fun handleGetConfig(): Response {
        val config = mapOf(
            "server_port" to configManager.serverPort,
            "server_enabled" to configManager.isServerEnabled,
            "rate_limit_enabled" to true,
            "rate_limit_per_minute" to configManager.rateLimitPerMinute.coerceIn(1, 60),
            "rate_limit_per_hour" to configManager.rateLimitPerHour.coerceIn(1, 500),
            "notification_enabled" to configManager.isNotificationEnabled
        )
        return createJsonResponse(mapOf("success" to true, "config" to config))
    }

    private class RequestBodyException(val status: Int, message: String) : Exception(message)

    private fun getRequestBody(session: IHTTPSession): String {
        if (session.headers["content-type"]?.substringBefore(';')?.trim()?.lowercase() != CONTENT_TYPE_JSON) {
            throw RequestBodyException(415, "Content-Type must be application/json")
        }
        // NanoHTTPD does not decode chunked request bodies. Bound allocation before parsing.
        if (session.headers.containsKey("transfer-encoding")) {
            throw RequestBodyException(400, "Transfer-Encoding is unsupported; send Content-Length")
        }
        val size = session.headers["content-length"]?.toLongOrNull()
            ?: throw RequestBodyException(411, "Content-Length is required")
        if (size !in 1..262144) throw RequestBodyException(413, "Body must contain 1 to 262144 bytes")
        val bytes = ByteArray(size.toInt())
        var offset = 0
        while (offset < bytes.size) {
            val read = session.inputStream.read(bytes, offset, bytes.size - offset)
            if (read <= 0) throw RequestBodyException(400, "Incomplete request body")
            offset += read
        }
        return bytes.toString(Charsets.UTF_8)
    }

    private fun createJsonResponse(data: Any): Response {
        val json = gson.toJson(data)
        return createCorsResponse(newFixedLengthResponse(Response.Status.OK, CONTENT_TYPE_JSON, json))
    }

    private fun createErrorResponse(statusCode: Int, errorCode: String, message: String): Response {
        val status = when (statusCode) {
            400 -> Response.Status.BAD_REQUEST
            401 -> Response.Status.UNAUTHORIZED
            404 -> Response.Status.NOT_FOUND
            411 -> Response.Status.LENGTH_REQUIRED
            413 -> Response.Status.PAYLOAD_TOO_LARGE
            415 -> Response.Status.UNSUPPORTED_MEDIA_TYPE
            429 -> Response.Status.TOO_MANY_REQUESTS
            500 -> Response.Status.INTERNAL_ERROR
            else -> Response.Status.INTERNAL_ERROR
        }

        val errorResponse = ErrorResponse(
            error = message,
            errorCode = errorCode
        )

        val json = gson.toJson(errorResponse)
        return createCorsResponse(newFixedLengthResponse(status, CONTENT_TYPE_JSON, json))
    }

    private fun createCorsResponse(response: Response): Response {
        // The API is server-to-server and the dashboard is same-origin. Do not grant
        // arbitrary websites permission to read authenticated gateway responses.
        return secureResponse(response)
    }

    private fun secureResponse(response: Response): Response {
        // A rejected request may leave an unread body; never reuse that connection.
        response.closeConnection(true)
        response.addHeader("Cache-Control", "no-store")
        response.addHeader("X-Content-Type-Options", "nosniff")
        response.addHeader("X-Frame-Options", "DENY")
        response.addHeader("Referrer-Policy", "no-referrer")
        return response
    }

    fun startServer(): Boolean {
        return try {
            start()
            Log.i(TAG, "SMS API Server started on port ${configManager.serverPort}")
            true
        } catch (e: IOException) {
            Log.e(TAG, "Failed to start server", e)
            false
        }
    }

    fun stopServer() {
        stop()
        Log.i(TAG, "SMS API Server stopped")
    }
}
