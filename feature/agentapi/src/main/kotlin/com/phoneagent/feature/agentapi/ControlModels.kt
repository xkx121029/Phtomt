package com.phoneagent.feature.agentapi

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 任务状态：控制 API 与 ACP 共用同一套词汇（与 ACP 0.2.0 的 RunStatus 同名同值）。
 */
enum class ControlStatus(val wire: String) {
    CREATED("created"),
    IN_PROGRESS("in-progress"),
    CANCELLING("cancelling"),
    CANCELLED("cancelled"),
    COMPLETED("completed"),
    FAILED("failed"),
    ;

    /** 终态：不再变化，事件流可以收尾 */
    val terminal: Boolean
        get() = this == CANCELLED || this == COMPLETED || this == FAILED
}

/**
 * 一条受控任务的快照。由 [TaskHub] 维护，控制 API 与 ACP 都从它派生各自的响应。
 */
data class ControlTask(
    val taskId: String,
    val prompt: String,
    val status: ControlStatus,
    /** 引擎阶段（idle / observing / thinking / acting / done / error） */
    val phase: String = "idle",
    val stepCount: Int = 0,
    val message: String = "",
    /** 终态摘要（成功 / 取消时的输出文本） */
    val output: String? = null,
    /** 失败原因（仅 FAILED 时有值） */
    val error: String? = null,
    val createdAt: Long,
    val startedAt: Long? = null,
    val finishedAt: Long? = null,
    /** ACP session_id；控制 API 创建且未指定时为空串 */
    val sessionId: String = "",
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("taskId", taskId)
        put("prompt", prompt)
        put("status", status.wire)
        put("phase", phase)
        put("stepCount", stepCount)
        put("message", message)
        output?.let { put("output", it) }
        error?.let { put("error", it) }
        put("createdAt", createdAt)
        startedAt?.let { put("startedAt", it) }
        finishedAt?.let { put("finishedAt", it) }
        if (sessionId.isNotEmpty()) put("sessionId", sessionId)
    }
}

/**
 * 任务事件：控制 API 的 SSE 与 ACP 事件都由它派生。
 * [type] 取 `task.created` / `task.in-progress` / `task.progress` / `task.cancelling` /
 * `task.completed` / `task.failed` / `task.cancelled`。
 */
data class ControlEvent(
    val seq: Long,
    val taskId: String,
    val type: String,
    val at: Long,
    /** 事件发生时的任务快照 */
    val task: ControlTask,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("seq", seq)
        put("taskId", taskId)
        put("type", type)
        put("at", at)
        put("task", task.toJson())
    }
}
