package com.phoneagent.feature.agentapi

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.putJsonArray

/**
 * ACP（Agent Communication Protocol 0.2.0）路由：agent 发现 + run 入口。
 *
 *   GET  /agents                列出 agent
 *   GET  /agents/{name}         agent manifest
 *   POST /runs                  创建 run（mode = sync / async / stream）
 *   GET  /runs/{run_id}         run 状态
 *   POST /runs/{run_id}/cancel  取消 run（202）
 *   GET  /runs/{run_id}/events  事件列表
 *
 * 最小实现未覆盖：resume（awaiting 暂停/恢复）、sessions 查询、text/plain 以外的输入。
 */
class AcpRouter(
    hub: TaskHub,
    syncTimeoutMs: Long = AcpRunHandler.DEFAULT_SYNC_TIMEOUT_MS,
) : HttpRouter {
    private val runs = AcpRunHandler(hub, syncTimeoutMs)

    override fun handle(req: HttpRequest): HttpResponse = when {
        req.method == "GET" && req.path == "/agents" -> listAgents(req)
        req.method == "GET" && req.path.startsWith(AGENTS_PREFIX) ->
            agentManifest(req.path.removePrefix(AGENTS_PREFIX))
        req.method == "POST" && req.path == "/runs" -> runs.create(req)
        req.path.startsWith(RUNS_PREFIX) -> runs.route(req)
        else -> notFound(req)
    }

    private fun listAgents(req: HttpRequest): HttpResponse {
        val offset = (req.query["offset"]?.toIntOrNull() ?: 0).coerceAtLeast(0)
        val limit = (req.query["limit"]?.toIntOrNull() ?: DEFAULT_AGENT_LIMIT).coerceIn(1, MAX_AGENT_LIMIT)
        val page = listOf(AcpModels.manifest()).drop(offset).take(limit)
        return HttpJson.json(HttpStatus.OK, buildJsonObject {
            putJsonArray("agents") { page.forEach { add(it) } }
        })
    }

    private fun agentManifest(name: String): HttpResponse = when (name) {
        AcpModels.AGENT_NAME -> HttpJson.json(HttpStatus.OK, AcpModels.manifest())
        else -> notFoundText("未知 agent：$name")
    }

    private fun notFound(req: HttpRequest): HttpResponse =
        notFoundText("未知接口：${req.method} ${req.path}")

    private fun notFoundText(message: String): HttpResponse =
        HttpJson.error(HttpStatus.NOT_FOUND, AcpRunHandler.CODE_NOT_FOUND, message)

    companion object {
        private const val AGENTS_PREFIX = "/agents/"
        private const val RUNS_PREFIX = "/runs/"
        private const val DEFAULT_AGENT_LIMIT = 10
        private const val MAX_AGENT_LIMIT = 100
    }
}
