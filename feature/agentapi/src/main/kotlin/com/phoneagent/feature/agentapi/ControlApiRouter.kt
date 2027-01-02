package com.phoneagent.feature.agentapi

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * 本机控制 API（/v1 前缀）：给脚本 / Tasker / 桌面桥接用的最小 HTTP 接口。
 *
 *   GET  /v1/status                当前引擎与活动任务状态
 *   POST /v1/tasks                 提交任务 {"prompt": "..."}（可选 sessionId）
 *   GET  /v1/tasks?limit=N         最近任务列表
 *   GET  /v1/tasks/{id}            任务详情
 *   POST /v1/tasks/{id}/cancel     取消任务
 *   GET  /v1/tasks/{id}/events     任务事件（SSE；?after=<seq> 断点续读）
 */
class ControlApiRouter(private val hub: TaskHub) : HttpRouter {

    override fun handle(req: HttpRequest): HttpResponse = when {
        req.method == "GET" && req.path == "/v1/status" -> status()
        req.method == "POST" && req.path == "/v1/tasks" -> createTask(req)
        req.method == "GET" && req.path == "/v1/tasks" -> listTasks(req)
        else -> handleTaskRoute(req)
    }

    private fun handleTaskRoute(req: HttpRequest): HttpResponse {
        val parts = req.path.split('/').filter { it.isNotEmpty() }
        val taskId = parts.getOrNull(2)?.takeIf { parts.size >= 3 && parts[0] == "v1" && parts[1] == "tasks" }
            ?: return notFound(req)
        val tail = parts.getOrNull(3)
        return when {
            tail == null && req.method == "GET" -> detail(taskId)
            tail == "cancel" && req.method == "POST" -> cancel(taskId)
            tail == "events" && req.method == "GET" -> events(taskId, req)
            else -> notFound(req)
        }
    }

    private fun createTask(req: HttpRequest): HttpResponse {
        val body = HttpJson.parseObject(req.body)
        val prompt = body?.get("prompt")?.let(::primitiveText)?.trim().orEmpty()
        if (prompt.isEmpty()) {
            return HttpJson.error(HttpStatus.BAD_REQUEST, CODE_INVALID_INPUT, "缺少 prompt（非空字符串）")
        }
        val sessionId = body?.get("sessionId")?.let(::primitiveText)?.takeIf { it.isNotBlank() }
        return HttpJson.json(HttpStatus.CREATED, hub.submit(prompt, sessionId).toJson())
    }

    private fun listTasks(req: HttpRequest): HttpResponse {
        val limit = req.query["limit"]?.toIntOrNull()?.coerceIn(1, MAX_LIST_LIMIT) ?: DEFAULT_LIST_LIMIT
        val body = buildJsonObject {
            putJsonArray("tasks") { hub.list(limit).forEach { add(it.toJson()) } }
        }
        return HttpJson.json(HttpStatus.OK, body)
    }

    private fun detail(taskId: String): HttpResponse {
        val task = hub.get(taskId) ?: return taskNotFound(taskId)
        return HttpJson.json(HttpStatus.OK, task.toJson())
    }

    private fun cancel(taskId: String): HttpResponse {
        val task = hub.cancel(taskId) ?: return taskNotFound(taskId)
        return HttpJson.json(HttpStatus.ACCEPTED, task.toJson())
    }

    private fun events(taskId: String, req: HttpRequest): HttpResponse {
        if (hub.get(taskId) == null) return taskNotFound(taskId)
        val afterSeq = req.query["after"]?.toLongOrNull() ?: 0L
        return HttpResponse.Stream(SSE_CONTENT_TYPE) { sink ->
            hub.stream(taskId, afterSeq) { event -> sink.send(event.type, event.toJson().toString()) }
        }
    }

    private fun status(): HttpResponse {
        val snap = hub.backendSnapshot()
        val body = buildJsonObject {
            put("ok", true)
            put("service", SERVICE_NAME)
            put("apiVersion", API_VERSION)
            put("activeTaskId", hub.activeTaskId())
            put("running", snap.running)
            put("phase", snap.phase)
            put("stepCount", snap.stepCount)
            put("message", snap.message)
        }
        return HttpJson.json(HttpStatus.OK, body)
    }

    private fun taskNotFound(taskId: String): HttpResponse =
        HttpJson.error(HttpStatus.NOT_FOUND, CODE_NOT_FOUND, "任务不存在：$taskId")

    private fun notFound(req: HttpRequest): HttpResponse =
        HttpJson.error(HttpStatus.NOT_FOUND, CODE_NOT_FOUND, "未知接口：${req.method} ${req.path}")

    companion object {
        const val SERVICE_NAME = "happy-phone-agent"
        const val API_VERSION = "v1"
        const val SSE_CONTENT_TYPE = "text/event-stream; charset=utf-8"
        const val CODE_NOT_FOUND = "not_found"
        const val CODE_INVALID_INPUT = "invalid_input"
        private const val MAX_LIST_LIMIT = 200
        private const val DEFAULT_LIST_LIMIT = 50
    }
}
