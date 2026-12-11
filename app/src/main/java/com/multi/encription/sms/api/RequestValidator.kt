package com.multi.encription.sms.api

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.multi.encription.sms.models.SmsRequest

/** Validate JSON types explicitly: Gson can populate Kotlin non-null fields with null. */
object RequestValidator {
    const val MAX_MESSAGE_LENGTH = 1600

    fun parseSms(body: String): SmsRequest = parseMessage(JsonParser.parseString(body))

    fun parseBulk(body: String): List<SmsRequest> {
        val root = JsonParser.parseString(body)
        require(root.isJsonObject) { "Expected a JSON object" }
        val messages = root.asJsonObject.get("messages")
        require(messages != null && messages.isJsonArray) { "messages must be an array" }
        require(messages.asJsonArray.size() in 1..100) { "Provide between 1 and 100 messages" }
        // Validate the entire batch before any SMS is dispatched.
        return messages.asJsonArray.map(::parseMessage)
    }

    private fun parseMessage(element: JsonElement): SmsRequest {
        require(element.isJsonObject) { "Each message must be a JSON object" }
        val obj = element.asJsonObject
        fun string(name: String): String {
            val value = obj.get(name)
            require(value != null && value.isJsonPrimitive && value.asJsonPrimitive.isString) {
                "$name must be a string"
            }
            return value.asString
        }
        val phone = normalizePhone(string("phone_number"))
        val message = string("message")
        validateMessage(message)
        val requestId = obj.get("request_id")?.takeUnless { it.isJsonNull }?.let {
            val value = string("request_id")
            require(value.isNotBlank() && value.length <= 128) { "request_id must contain 1 to 128 characters" }
            value
        }
        val sensitiveElement = obj.get("sensitive")
        val sensitive = if (sensitiveElement == null) false else {
            require(sensitiveElement.isJsonPrimitive && sensitiveElement.asJsonPrimitive.isBoolean) {
                "sensitive must be a boolean"
            }
            sensitiveElement.asBoolean
        }
        return SmsRequest(phone, message, requestId, sensitive)
    }

    fun normalizePhone(value: String): String {
        require(value.matches(Regex("[+0-9 ()-]+"))) { "Invalid phone number format" }
        val number = value.replace(Regex("[ ()-]"), "")
        require(number.matches(Regex("\\+?[0-9]{7,15}"))) { "Phone number must contain 7 to 15 digits with an optional leading +" }
        return number
    }

    fun validateMessage(message: String) {
        require(message.isNotBlank() && message.length <= MAX_MESSAGE_LENGTH) {
            "Message must contain 1 to $MAX_MESSAGE_LENGTH characters"
        }
    }

    fun pagination(value: String?, default: Int, min: Int, max: Int): Int {
        if (value == null) return default
        return value.toIntOrNull()?.takeIf { it in min..max }
            ?: throw IllegalArgumentException("Pagination value must be between $min and $max")
    }
}
