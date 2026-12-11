package com.multi.encription.sms

import com.multi.encription.sms.api.SmsApiServer
import com.multi.encription.sms.core.SmsManager
import com.multi.encription.sms.database.SmsDatabase
import com.multi.encription.sms.database.SmsEntity
import com.multi.encription.sms.database.SmsStatus
import com.multi.encription.sms.utils.ConfigManager
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class GatewayApiTest {
    private lateinit var server: SmsApiServer
    private val key = "sms_test_only_secret_0123456789abcdef"

    @Before fun setup() {
        ConfigManager(RuntimeEnvironment.getApplication()).apiKey = key
        server = SmsApiServer(RuntimeEnvironment.getApplication())
    }

    private fun request(path: String, body: String? = null, auth: Boolean = true,
                        params: Map<String, String> = emptyMap(), extraHeaders: Map<String, String> = emptyMap()): NanoHTTPD.Response {
        val headers = mutableMapOf<String, String>()
        if (auth) headers["x-api-key"] = key
        if (body != null) {
            headers["content-type"] = "application/json"
            headers["content-length"] = body.toByteArray().size.toString()
        }
        headers.putAll(extraHeaders)
        val input = (body ?: "").byteInputStream()
        val session = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(NanoHTTPD.IHTTPSession::class.java)) { _, method, _ ->
            when (method.name) {
                "getUri" -> path
                "getMethod" -> if (body == null) NanoHTTPD.Method.GET else NanoHTTPD.Method.POST
                "getHeaders" -> headers
                "getParms" -> params
                "getInputStream" -> input
                else -> null
            }
        } as NanoHTTPD.IHTTPSession
        return server.serve(session)
    }

    @Test fun publicDashboardNeverContainsSecret() {
        val response = request("/", auth = false)
        assertEquals(200, response.status.requestStatus)
        val html = response.data.bufferedReader().readText()
        assertFalse(html.contains(key))
        assertFalse(html.contains("{{API_KEY}}"))
        assertTrue(html.contains("apiKeyInput"))
    }

    @Test fun privateEndpointsRequireAuthentication() {
        listOf("/api/history", "/api/status", "/api/config").forEach {
            assertEquals(401, request(it, auth = false).status.requestStatus)
        }
        assertEquals(200, request("/api/info", auth = false).status.requestStatus)
    }

    @Test fun apiKeysInQueryParametersAreRejected() {
        assertEquals(401, request("/api/history", auth = false,
            params = mapOf("api_key" to key, "apiKey" to key, "key" to key)).status.requestStatus)
    }

    @Test fun invalidInputsReturnClientErrors() {
        listOf("null", "{}", "[]", "{broken").forEach {
            assertEquals(it, 400, request("/api/send", it).status.requestStatus)
        }
        assertEquals(400, request("/api/send-bulk", """{"messages":[null]}""").status.requestStatus)
        assertEquals(400, request("/api/history", params = mapOf("offset" to "-1")).status.requestStatus)
        assertEquals(400, request("/api/history", params = mapOf("limit" to "abc")).status.requestStatus)
    }

    @Test fun oversizedAndUnsupportedBodiesRejectedBeforeReading() {
        assertEquals(413, request("/api/send", "{}", extraHeaders = mapOf("content-length" to "262145")).status.requestStatus)
        assertEquals(415, request("/api/send", "{}", extraHeaders = mapOf("content-type" to "text/plain")).status.requestStatus)
        assertEquals(400, request("/api/send", "{}", extraHeaders = mapOf("transfer-encoding" to "chunked")).status.requestStatus)
    }

    @Test fun historyPollingDoesNotConsumeSendQuota() {
        repeat(15) { assertEquals(200, request("/api/config").status.requestStatus) }
    }

    @Test fun duplicateAndOutOfOrderCallbacksAreSafe() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val dao = SmsDatabase.getDatabase(context).smsDao()
        val id = dao.insertSms(SmsEntity(phoneNumber = "+12025550123", message = "test", partCount = 2))
        val manager = SmsManager(context)
        manager.recordPartResult(id, 0, SmsManager.SMS_DELIVERED_ACTION, true, null)
        manager.recordPartResult(id, 0, SmsManager.SMS_DELIVERED_ACTION, true, null)
        assertEquals(SmsStatus.PENDING, dao.getSmsById(id)?.status)
        manager.recordPartResult(id, 1, SmsManager.SMS_DELIVERED_ACTION, true, null)
        manager.recordPartResult(id, 0, SmsManager.SMS_SENT_ACTION, true, null)
        assertEquals(SmsStatus.DELIVERED, dao.getSmsById(id)?.status)
        assertEquals(3, dao.getPartEvents(id).size)
        dao.deleteSmsById(id)
        assertTrue(dao.getPartEvents(id).isEmpty())
    }
}
