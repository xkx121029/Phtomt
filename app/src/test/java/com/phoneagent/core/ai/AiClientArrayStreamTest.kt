package com.phoneagent.core.ai

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** 流式决策遇到无效首元素的数组时，不得提前执行后续有效对象。 */
class AiClientArrayStreamTest {

    @Test
    fun `首元素无效的数组不会提前执行第二个有效意图`() = runTest {
        val calls = AtomicInteger()
        val client = AiClient(
            OkHttpClient.Builder().addInterceptor { chain ->
                calls.incrementAndGet()
                val body = """
                    data: {"choices":[{"delta":{"content":"[{\"unknown\":\"first\"},"}}]}

                    data: {"choices":[{"delta":{"content":"{\"intent\":\"tap\",\"target\":{\"by\":\"text\",\"value\":\"确定\"}}]"}}]}

                    data: [DONE]
                """.trimIndent()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("text/event-stream".toMediaType()))
                    .build()
            }.build(),
            Json { ignoreUnknownKeys = true; explicitNulls = false },
        )

        val result = client.chatForAction(
            baseUrl = "https://example.com/v1",
            apiKey = "test",
            model = "test-model",
            messages = listOf(
                ChatMessageDto(
                    role = "user",
                    content = listOf(ContentPart(type = "text", text = "test")),
                ),
            ),
            screenshot = null,
            temperature = 0.1,
        )

        val decision = result.getOrThrow()
        assertEquals("不能执行数组第二个 tap；纠错后仍失败应 give_up", "give_up", decision.action.intent)
        // 第一次无法解析会纠错重发一次；第二次仍失败后 give_up，不能无限重试。
        assertEquals(2, calls.get())
    }
}
