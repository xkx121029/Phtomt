package com.phoneagent.feature.agentapi

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * 总路由：统一鉴权 + 分发到控制 API（/v1 前缀）与 ACP（/agents、/runs、/ping）。
 *
 * 鉴权：除 GET /health 与 GET /ping（存活探针，不含任何业务数据）外，所有请求必须带
 * `Authorization: Bearer <token>` 或 `X-API-Key: <token>`；token 为空时一律拒绝（fail-closed），
 * 比较用常量时间，避免计时侧信道。
 */
class AgentApiRouter(
    hub: TaskHub,
    private val token: String,
    private val control: ControlApiRouter = ControlApiRouter(hub),
    private val acp: AcpRouter = AcpRouter(hub),
) : HttpRouter {

    override fun handle(req: HttpRequest): HttpResponse = when {
        req.method == "GET" && req.path == "/health" -> health()
        req.method == "GET" && req.path == "/ping" -> HttpResponse.Json(HttpStatus.OK, "{}")
        !authorized(req) -> HttpJson.error(HttpStatus.UNAUTHORIZED, "unauthorized", "缺少或错误的访问令牌")
        req.path.startsWith("/v1/") -> control.handle(req)
        else -> acp.handle(req)
    }

    private fun health(): HttpResponse = HttpJson.json(HttpStatus.OK, buildJsonObject {
        put("ok", true)
        put("service", ControlApiRouter.SERVICE_NAME)
        put("apiVersion", ControlApiRouter.API_VERSION)
        put("acp", AcpModels.PROTOCOL_VERSION)
    })

    private fun authorized(req: HttpRequest): Boolean {
        if (token.isEmpty()) return false
        val header = req.header("authorization")?.trim().orEmpty()
        val bearer = if (header.startsWith(BEARER_PREFIX, ignoreCase = true)) {
            header.substring(BEARER_PREFIX.length).trim()
        } else {
            null
        }
        val apiKey = req.header("x-api-key")?.trim()
        return constantTimeEquals(bearer, token) || constantTimeEquals(apiKey, token)
    }

    private fun constantTimeEquals(candidate: String?, expected: String): Boolean {
        val bytes = candidate?.toByteArray(StandardCharsets.UTF_8) ?: return false
        return MessageDigest.isEqual(bytes, expected.toByteArray(StandardCharsets.UTF_8))
    }

    companion object {
        private const val BEARER_PREFIX = "Bearer "
    }
}
