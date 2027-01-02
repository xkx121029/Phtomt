package com.phoneagent.feature.agentapi

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.time.Instant
import java.time.format.DateTimeFormatter

/**
 * ACP（Agent Communication Protocol 0.2.0）响应模型构造。
 *
 * 字段名严格对齐官方 OpenAPI：AgentManifest / Run / Message / MessagePart / Error。
 * 最小实现只声明 text/plain 输入输出，不声明会话（sessions）与 await 能力。
 */
object AcpModels {
    const val AGENT_NAME = "phone-agent"
    const val PROTOCOL_VERSION = "0.2.0"

    private const val CONTENT_TYPE_TEXT = "text/plain"
    private const val ROLE_AGENT = "agent"

    /** GET /agents 与 GET /agents/{name} 返回的 AgentManifest */
    fun manifest(): JsonObject = buildJsonObject {
        put("name", AGENT_NAME)
        put("description", "Happy Phone Agent：用自然语言驱动 Android 设备完成手机操控任务的智能体")
        putJsonArray("input_content_types") { add(JsonPrimitive(CONTENT_TYPE_TEXT)) }
        putJsonArray("output_content_types") { add(JsonPrimitive(CONTENT_TYPE_TEXT)) }
        putJsonObject("metadata") {
            put("programming_language", "Kotlin")
            put("framework", "Happy Phone Agent")
            putJsonArray("tags") {
                add(JsonPrimitive("Android"))
                add(JsonPrimitive("Automation"))
            }
            putJsonArray("capabilities") {
                addJsonObject {
                    put("name", "手机操控")
                    put("description", "按自然语言指令读取屏幕、点击、输入并验证结果")
                }
            }
        }
    }

    /** ACP Message（role = agent）：把任务终态摘要包装成 text/plain part */
    fun agentMessage(task: ControlTask): JsonObject {
        val text = task.output ?: task.error ?: task.message
        val at = iso(task.finishedAt ?: task.createdAt)
        return buildJsonObject {
            put("role", ROLE_AGENT)
            putJsonArray("parts") {
                addJsonObject {
                    put("content_type", CONTENT_TYPE_TEXT)
                    put("content", text)
                }
            }
            put("created_at", at)
            put("completed_at", at)
        }
    }

    /** ACP Run：字段对齐 Run schema；终态时带 output，失败时带 error */
    fun run(task: ControlTask): JsonObject = buildJsonObject {
        put("agent_name", AGENT_NAME)
        if (task.sessionId.isNotBlank()) put("session_id", task.sessionId)
        put("run_id", task.taskId)
        put("status", task.status.wire)
        putJsonArray("output") {
            if (task.status.terminal) add(agentMessage(task))
        }
        if (task.status == ControlStatus.FAILED) {
            putJsonObject("error") {
                put("code", "server_error")
                put("message", task.error ?: "任务执行失败")
            }
        }
        put("created_at", iso(task.createdAt))
        task.finishedAt?.let { put("finished_at", iso(it)) }
    }

    fun iso(epochMs: Long): String = DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(epochMs))
}
