package com.phoneagent.core.ai

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 重试策略的纯函数契约：限流、普通失败与不可重试错误必须有明确不同的预算。 */
class AiRetryPolicyTest {

    @Test
    fun `限流退避递增并在第三次尝试后停止`() {
        assertEquals(2_000L, AiRetryPolicy.backoffDelayMs(429, 1))
        assertEquals(4_000L, AiRetryPolicy.backoffDelayMs(429, 2))
        assertEquals(8_000L, AiRetryPolicy.backoffDelayMs(429, 3))
        assertNull(AiRetryPolicy.backoffDelayMs(429, 4))
    }

    @Test
    fun `普通网络或服务端错误只快速重试一次`() {
        assertEquals(800L, AiRetryPolicy.backoffDelayMs(500, 1))
        assertNull(AiRetryPolicy.backoffDelayMs(500, 2))
        assertNull(AiRetryPolicy.backoffDelayMs(-1, 2))
    }

    @Test
    fun `失败原因区分限流超时服务端错误与网络异常`() {
        assertEquals("服务端限流", AiRetryPolicy.retryReason(429, "ignored"))
        assertEquals("请求超时", AiRetryPolicy.retryReason(408, null))
        assertEquals("请求超时", AiRetryPolicy.retryReason(504, null))
        assertEquals("服务端错误（HTTP 503）", AiRetryPolicy.retryReason(503, null))
        assertEquals("请求失败（HTTP 400）", AiRetryPolicy.retryReason(400, null))
        assertEquals("socket closed", AiRetryPolicy.retryReason(-1, "socket closed"))
        assertEquals("网络连接失败", AiRetryPolicy.retryReason(-1, "  "))
    }

    @Test
    fun `HTTP错误文本保留地址与原始响应正文`() {
        val request = Request.Builder().url("https://example.com/v1/chat/completions").build()
        val response = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(401)
            .message("Unauthorized")
            .body("invalid key".toResponseBody("text/plain".toMediaType()))
            .build()

        val text = AiRetryPolicy.httpErrorText(response, "invalid key")

        assertTrue(text.contains("HTTP 401"))
        assertTrue(text.contains("https://example.com/v1/chat/completions"))
        assertTrue(text.contains("invalid key"))
    }
}
