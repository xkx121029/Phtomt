package com.phoneagent.core.ai

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R3 前缀缓存：Claude 原生协议把系统提示以带 cache_control 的数组块下发，其余字段保持不变。
 */
class AnthropicSystemCacheTest {

    private val adapter = ChatProtocols.of(ApiProtocol.ANTHROPIC)!!

    private fun msg(role: String, text: String) = ChatMessageDto(
        role = role,
        content = listOf(ContentPart(type = "text", text = text)),
    )

    @Test
    fun `system 以数组块下发并标记 ephemeral 缓存断点`() {
        val body = adapter.body(
            model = "claude-test",
            messages = listOf(msg("system", "你是手机智能体"), msg("user", "打开设置")),
            temperature = 0.4,
            maxTokens = 4096,
            stream = true,
        )
        assertTrue(body, body.contains("\"system\":[{\"type\":\"text\",\"text\":"))
        assertTrue(body, body.contains("\"cache_control\":{\"type\":\"ephemeral\"}"))
        assertTrue(body, body.contains("\"max_tokens\":4096"))
        assertTrue(body, body.contains("\"stream\":true"))
        assertTrue(body, body.contains("\"role\":\"user\""))
    }

    @Test
    fun `多条 system 合并为单个缓存块`() {
        val body = adapter.body(
            model = "claude-test",
            messages = listOf(msg("system", "第一段"), msg("system", "第二段"), msg("user", "你好")),
            temperature = 0.4,
            maxTokens = 1024,
            stream = false,
        )
        assertTrue(body, body.contains("第一段\\n\\n第二段"))
        assertTrue(body, body.contains("\"cache_control\""))
    }

    @Test
    fun `没有 system 消息时不出现缓存字段`() {
        val body = adapter.body(
            model = "claude-test",
            messages = listOf(msg("user", "你好")),
            temperature = 0.4,
            maxTokens = 1024,
            stream = false,
        )
        assertFalse(body, body.contains("cache_control"))
        assertFalse(body, body.contains("\"system\""))
    }
}
