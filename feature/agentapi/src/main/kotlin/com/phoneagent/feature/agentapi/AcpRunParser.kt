package com.phoneagent.feature.agentapi

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.util.UUID

/** POST /runs 的解析结果：合法请求或带 HTTP 状态码的错误 */
sealed interface RunRequest {
    data class Ok(val prompt: String, val mode: String, val sessionId: String) : RunRequest
    data class Invalid(val status: Int, val code: String, val message: String) : RunRequest
}

/**
 * ACP RunCreateRequest 的最小解析：agent_name + input（取所有 text/plain part 拼接）
 * + 可选 mode（默认 sync）/ session_id（缺省生成 UUID）。
 */
object AcpRunParser {
    const val MODE_SYNC = "sync"
    const val MODE_ASYNC = "async"
    const val MODE_STREAM = "stream"

    private val MODES = setOf(MODE_SYNC, MODE_ASYNC, MODE_STREAM)
    private const val DEFAULT_CONTENT_TYPE = "text/plain"
    private const val CODE_INVALID_INPUT = "invalid_input"
    private const val CODE_NOT_FOUND = "not_found"

    fun parse(body: String): RunRequest {
        val obj = HttpJson.parseObject(body)
            ?: return RunRequest.Invalid(HttpStatus.BAD_REQUEST, CODE_INVALID_INPUT, "请求体必须是 JSON 对象")
        return fromObject(obj)
    }

    private fun fromObject(obj: JsonObject): RunRequest {
        val agent = obj["agent_name"]?.let(::primitiveText)?.trim()
        val prompt = extractPrompt(obj["input"])
        val mode = obj["mode"]?.let(::primitiveText)?.trim().orEmpty().ifEmpty { MODE_SYNC }
        val sessionId = obj["session_id"]?.let(::primitiveText)?.trim().orEmpty()
            .ifEmpty { UUID.randomUUID().toString() }
        return when {
            agent != AcpModels.AGENT_NAME ->
                RunRequest.Invalid(HttpStatus.NOT_FOUND, CODE_NOT_FOUND, "未知 agent：${agent ?: "(缺失)"}")
            prompt.isBlank() ->
                RunRequest.Invalid(HttpStatus.BAD_REQUEST, CODE_INVALID_INPUT, "input 里没有可用的 text/plain 文本")
            mode !in MODES ->
                RunRequest.Invalid(HttpStatus.BAD_REQUEST, CODE_INVALID_INPUT, "mode 只能是 sync / async / stream")
            else -> RunRequest.Ok(prompt, mode, sessionId)
        }
    }

    private fun extractPrompt(input: JsonElement?): String {
        val messages = input as? JsonArray ?: return ""
        return messages.mapNotNull { it as? JsonObject }
            .flatMap { message -> (message["parts"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject } }
            .filter { part ->
                (part["content_type"]?.let(::primitiveText) ?: DEFAULT_CONTENT_TYPE).startsWith("text/")
            }
            .mapNotNull { part -> part["content"]?.let(::primitiveText) }
            .joinToString("\n")
            .trim()
    }
}
