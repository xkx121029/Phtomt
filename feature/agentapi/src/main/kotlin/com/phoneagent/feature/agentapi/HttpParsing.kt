package com.phoneagent.feature.agentapi

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale

/** 协议级错误：带 HTTP 状态码，由服务端翻译成错误响应 */
internal class HttpProtocolException(val status: Int, message: String) : RuntimeException(message)

/**
 * 极简 HTTP/1.1 请求解析器。
 *
 * 只支持本机控制所需的子集：请求行 + 头部 + Content-Length 请求体；
 * 对行长、头部总大小与请求体大小设上限，超限按协议错误拒绝（防止本机恶意进程灌内存）。
 */
internal class HttpRequestParser(private val maxBodyBytes: Int) {

    fun readRequest(input: InputStream): HttpRequest? {
        val requestLine = readLine(input) ?: return null
        val parts = requestLine.split(' ')
        if (parts.size < REQUEST_LINE_PARTS) throw HttpProtocolException(HttpStatus.BAD_REQUEST, "请求行不合法")
        val headers = readHeaders(input)
        val body = readBody(input, headers["content-length"])
        val target = parts[1]
        val qIndex = target.indexOf('?')
        val rawPath = if (qIndex >= 0) target.substring(0, qIndex) else target
        val rawQuery = if (qIndex >= 0) target.substring(qIndex + 1) else ""
        return HttpRequest(
            method = parts[0].uppercase(Locale.ROOT),
            path = decode(rawPath),
            query = parseQuery(rawQuery),
            headers = headers,
            body = body,
        )
    }

    private fun readHeaders(input: InputStream): Map<String, String> {
        val headers = LinkedHashMap<String, String>()
        var total = 0
        var line = readLine(input)
        while (!line.isNullOrEmpty()) {
            total += line.length
            if (total > MAX_HEADER_CHARS) throw HttpProtocolException(HttpStatus.BAD_REQUEST, "请求头过大")
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.substring(0, colon).trim().lowercase(Locale.ROOT)] = line.substring(colon + 1).trim()
            }
            line = readLine(input)
        }
        return headers
    }

    private fun readBody(input: InputStream, contentLength: String?): String {
        val length = parseContentLength(contentLength)
        if (length > maxBodyBytes) {
            throw HttpProtocolException(HttpStatus.PAYLOAD_TOO_LARGE, "请求体超过上限 $maxBodyBytes 字节")
        }
        val bytes = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(bytes, read, length - read)
            if (n < 0) throw HttpProtocolException(HttpStatus.BAD_REQUEST, "请求体不完整")
            read += n
        }
        return String(bytes, StandardCharsets.UTF_8)
    }

    /** Content-Length 缺省视为 0；非法值（非数字 / 负数 / 超出 Int）按协议错误拒绝，不能静默当 0 吞掉请求体 */
    private fun parseContentLength(raw: String?): Int {
        val text = raw?.trim() ?: return 0
        return text.toIntOrNull()?.takeIf { it >= 0 }
            ?: throw HttpProtocolException(HttpStatus.BAD_REQUEST, "Content-Length 不合法")
    }

    private fun readLine(input: InputStream): String? {
        val buffer = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) {
                if (buffer.size() == 0) return null
                break
            }
            if (b == '\n'.code) break
            if (b != '\r'.code) buffer.write(b)
            if (buffer.size() > MAX_LINE_CHARS) throw HttpProtocolException(HttpStatus.BAD_REQUEST, "请求行过长")
        }
        return String(buffer.toByteArray(), StandardCharsets.UTF_8)
    }

    private fun parseQuery(raw: String): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        raw.split('&').filter { it.isNotEmpty() }.forEach { pair ->
            val eq = pair.indexOf('=')
            val key = decode(if (eq >= 0) pair.substring(0, eq) else pair)
            val value = if (eq >= 0) decode(pair.substring(eq + 1)) else ""
            result[key] = value
        }
        return result
    }

    private fun decode(raw: String): String =
        runCatching { URLDecoder.decode(raw, StandardCharsets.UTF_8.name()) }.getOrDefault(raw)

    companion object {
        private const val REQUEST_LINE_PARTS = 3
        private const val MAX_LINE_CHARS = 8_192
        private const val MAX_HEADER_CHARS = 32_768
    }
}
