package com.phoneagent.feature.agentapi

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Locale

/** 一条已解析的 HTTP 请求（headers 的键统一小写） */
data class HttpRequest(
    val method: String,
    val path: String,
    val query: Map<String, String>,
    val headers: Map<String, String>,
    val body: String,
) {
    fun header(name: String): String? = headers[name.lowercase(Locale.ROOT)]
}

/** HTTP 响应：JSON 或 SSE 流 */
sealed interface HttpResponse {
    data class Json(val status: Int, val body: String) : HttpResponse

    /** 流式响应（text/event-stream）：open 在连接线程上阻塞执行，直到事件推完 */
    data class Stream(val contentType: String, val open: (SseSink) -> Unit) : HttpResponse
}

/** SSE 写入端：返回 false 表示对端已断开，调用方应停止推送 */
fun interface SseSink {
    fun send(event: String, data: String): Boolean
}

/** 路由：协议层只依赖这一个函数式接口 */
fun interface HttpRouter {
    fun handle(request: HttpRequest): HttpResponse
}

/** HTTP 状态码常量（协议代码里不直接写数字字面量） */
object HttpStatus {
    const val OK = 200
    const val CREATED = 201
    const val ACCEPTED = 202
    const val BAD_REQUEST = 400
    const val UNAUTHORIZED = 401
    const val NOT_FOUND = 404
    const val PAYLOAD_TOO_LARGE = 413
    const val INTERNAL_ERROR = 500
    const val NOT_IMPLEMENTED = 501
}

/** JSON 响应与请求体解析的公共小工具 */
internal object HttpJson {
    fun json(status: Int, body: JsonObject): HttpResponse = HttpResponse.Json(status, body.toString())

    fun error(status: Int, code: String, message: String): HttpResponse =
        HttpResponse.Json(status, buildJsonObject {
            put("code", code)
            put("message", message)
        }.toString())

    fun parseObject(body: String): JsonObject? =
        runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull()
}

/** 只接受字符串型 JSON 原始值（数字 / 布尔 / null 一律视为缺失） */
internal fun primitiveText(element: JsonElement?): String? =
    (element as? JsonPrimitive)?.takeIf { it.isString }?.content
