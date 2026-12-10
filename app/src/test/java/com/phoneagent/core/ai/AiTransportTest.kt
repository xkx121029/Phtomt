@file:Suppress("MagicNumber")

package com.phoneagent.core.ai

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** 非流式传输层的失败恢复契约；全部使用内存响应，不访问网络、不消耗模型额度。 */
class AiTransportTest {

    private val json = Json { ignoreUnknownKeys = true }
    private val request = Request.Builder()
        .url("https://example.com/v1/chat/completions")
        .build()

    private fun chatResponse(content: String): String =
        """{"choices":[{"index":0,"message":{"role":"assistant","content":"$content"}}]}"""

    private fun response(request: Request, code: Int, body: String): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code == 200) "OK" else "Error")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()

    private fun transport(vararg replies: Pair<Int, String>): Pair<AiTransport, AtomicInteger> {
        val calls = AtomicInteger()
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val index = calls.getAndIncrement().coerceAtMost(replies.lastIndex)
                val (code, body) = replies[index]
                response(chain.request(), code, body)
            })
            .build()
        return AiTransport(client, json) to calls
    }

    @Test
    fun `限流后重试成功且只返回正文`() = runTest {
        val (transport, calls) = transport(
            429 to "rate limited",
            200 to chatResponse("OK"),
        )

        val content = transport.executeWithRetry(request)

        assertEquals("OK", content)
        assertEquals(2, calls.get())
    }

    @Test
    fun `损坏的200响应会重试而不是被当成空回答`() = runTest {
        val (transport, calls) = transport(
            200 to "<html>gateway error</html>",
            200 to chatResponse("recovered"),
        )

        val content = transport.executeWithRetry(request)

        assertEquals("recovered", content)
        assertEquals(2, calls.get())
    }

    @Test
    fun `鉴权与地址错误立即失败且不重试`() = runTest {
        listOf(401, 403, 404).forEach { code ->
            val (transport, calls) = transport(code to """{"error":"no"}""")

            val error = runCatching { transport.executeWithRetry(request) }.exceptionOrNull()

            assertTrue("HTTP $code 应保留失败原因：$error", error?.message?.contains("HTTP $code") == true)
            assertEquals("HTTP $code 不应重试", 1, calls.get())
        }
    }

    @Test
    fun `协程取消会取消等待而不是被重试逻辑吞掉`() = runTest {
        val firstCallStarted = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                calls.incrementAndGet()
                firstCallStarted.complete(Unit)
                response(chain.request(), 500, "server error")
            })
            .build()
        val transport = AiTransport(client, json)

        val job = launch {
            transport.executeWithRetry(request)
        }
        firstCallStarted.await()
        job.cancelAndJoin()

        assertTrue(job.isCancelled)
        assertEquals("取消后不应继续第二次请求", 1, calls.get())
    }
}
