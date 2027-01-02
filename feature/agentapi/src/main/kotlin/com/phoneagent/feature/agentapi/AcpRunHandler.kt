package com.phoneagent.feature.agentapi

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.putJsonArray

/**
 * ACP run 相关端点：
 *
 *   POST /runs                     创建 run（mode = sync / async / stream）
 *   GET  /runs/{run_id}            run 状态
 *   POST /runs/{run_id}/cancel     取消 run（202）
 *   GET  /runs/{run_id}/events     事件列表
 *   POST /runs/{run_id}            resume（最小实现未覆盖，返回 501）
 */
class AcpRunHandler(
    private val hub: TaskHub,
    private val syncTimeoutMs: Long,
) {

    fun route(req: HttpRequest): HttpResponse {
        val parts = req.path.split('/').filter { it.isNotEmpty() }
        val runId = parts.getOrNull(1)?.takeIf { parts[0] == RUNS_SEGMENT } ?: return notFound(req)
        val tail = parts.getOrNull(2)
        return when {
            tail == null && req.method == "GET" -> getRun(runId)
            tail == null && req.method == "POST" -> notImplemented(req)
            tail == "cancel" && req.method == "POST" -> cancelRun(runId)
            tail == "events" && req.method == "GET" -> listEvents(runId)
            else -> notFound(req)
        }
    }

    fun create(req: HttpRequest): HttpResponse {
        val parsed = AcpRunParser.parse(req.body)
        return when (parsed) {
            is RunRequest.Invalid -> HttpJson.error(parsed.status, parsed.code, parsed.message)
            is RunRequest.Ok -> execute(parsed)
        }
    }

    private fun execute(request: RunRequest.Ok): HttpResponse {
        val task = hub.submit(request.prompt, request.sessionId)
        return when (request.mode) {
            AcpRunParser.MODE_ASYNC ->
                HttpJson.json(HttpStatus.ACCEPTED, AcpModels.run(hub.get(task.taskId) ?: task))
            AcpRunParser.MODE_STREAM -> streamRun(task.taskId)
            // sync：阻塞到终态（超时返回当前快照，客户端可凭 run_id 继续轮询）
            else -> HttpJson.json(HttpStatus.OK, AcpModels.run(hub.awaitTerminal(task.taskId, syncTimeoutMs) ?: task))
        }
    }

    private fun streamRun(runId: String): HttpResponse =
        HttpResponse.Stream(ControlApiRouter.SSE_CONTENT_TYPE) { sink ->
            hub.stream(runId, 0L) { event ->
                AcpEvents.from(event).all { item -> sink.send(item.eventName, item.payload.toString()) }
            }
        }

    private fun getRun(runId: String): HttpResponse {
        val task = hub.get(runId) ?: return runNotFound(runId)
        return HttpJson.json(HttpStatus.OK, AcpModels.run(task))
    }

    private fun cancelRun(runId: String): HttpResponse {
        val task = hub.cancel(runId) ?: return runNotFound(runId)
        return HttpJson.json(HttpStatus.ACCEPTED, AcpModels.run(task))
    }

    private fun listEvents(runId: String): HttpResponse {
        if (hub.get(runId) == null) return runNotFound(runId)
        val events = hub.events(runId).flatMap(AcpEvents::from)
        return HttpJson.json(HttpStatus.OK, buildJsonObject {
            putJsonArray("events") { events.forEach { add(it.payload) } }
        })
    }

    private fun runNotFound(runId: String): HttpResponse =
        HttpJson.error(HttpStatus.NOT_FOUND, CODE_NOT_FOUND, "run 不存在：$runId")

    private fun notFound(req: HttpRequest): HttpResponse =
        HttpJson.error(HttpStatus.NOT_FOUND, CODE_NOT_FOUND, "未知接口：${req.method} ${req.path}")

    private fun notImplemented(req: HttpRequest): HttpResponse =
        HttpJson.error(HttpStatus.NOT_IMPLEMENTED, CODE_SERVER_ERROR, "最小实现暂不支持：${req.method} ${req.path}")

    companion object {
        const val CODE_NOT_FOUND = "not_found"
        const val CODE_SERVER_ERROR = "server_error"
        const val DEFAULT_SYNC_TIMEOUT_MS = 120_000L
        private const val RUNS_SEGMENT = "runs"
    }
}
