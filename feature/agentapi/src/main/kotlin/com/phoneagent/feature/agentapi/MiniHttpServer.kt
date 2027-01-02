package com.phoneagent.feature.agentapi

import java.io.BufferedInputStream
import java.io.Closeable
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 极简 HTTP/1.1 服务：零第三方依赖，默认只绑 127.0.0.1（回环）。
 *
 * 只实现本机控制所需的子集：GET/POST、Content-Length 请求体、短连接（Connection: close）、
 * JSON 响应与 SSE（text/event-stream）流式响应。不支持 chunked 请求体、keep-alive 与 TLS。
 * 每个连接一个守护线程（同步 /runs 与 SSE 都会长时间占用连接，阻塞式模型最简单可靠）。
 */
class MiniHttpServer(
    private val port: Int,
    private val router: HttpRouter,
    private val bindHost: String = LOOPBACK,
    maxBodyBytes: Int = DEFAULT_MAX_BODY_BYTES,
) : Closeable {
    private val parser = HttpRequestParser(maxBodyBytes)
    private val running = AtomicBoolean(false)
    private var server: ServerSocket? = null
    private var workers: ExecutorService? = null

    /** 实际监听端口（传 0 由系统分配时用于读回） */
    val localPort: Int get() = server?.localPort ?: -1

    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return false
        return runCatching {
            val socket = ServerSocket()
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(InetAddress.getByName(bindHost), port))
            server = socket
            workers = Executors.newCachedThreadPool { runnable ->
                Thread(runnable, WORKER_THREAD).apply { isDaemon = true }
            }
            Thread({ acceptLoop(socket) }, ACCEPT_THREAD).apply {
                isDaemon = true
                start()
            }
            true
        }.getOrElse {
            running.set(false)
            false
        }
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        runCatching { server?.close() }
        server = null
        workers?.shutdownNow()
        workers = null
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running.get()) {
            val client = runCatching { socket.accept() }.getOrNull()
            if (client == null) {
                if (!running.get()) break
                continue
            }
            val executor = workers
            if (executor == null) {
                runCatching { client.close() }
            } else {
                runCatching { executor.execute { serve(client) } }
                    .onFailure { runCatching { client.close() } }
            }
        }
    }

    private fun serve(socket: Socket) {
        try {
            socket.soTimeout = READ_TIMEOUT_MS
            socket.tcpNoDelay = true
            val output = socket.getOutputStream()
            val response = runCatching { parser.readRequest(BufferedInputStream(socket.getInputStream())) }
                .fold(
                    onSuccess = { request -> request?.let(::route) },
                    onFailure = ::protocolError,
                )
            if (response != null) runCatching { writeResponse(output, response) }
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun route(request: HttpRequest): HttpResponse =
        runCatching { router.handle(request) }.getOrElse { error ->
            HttpJson.error(HttpStatus.INTERNAL_ERROR, "server_error", error.message ?: "服务器内部错误")
        }

    private fun protocolError(error: Throwable): HttpResponse? = when (error) {
        is HttpProtocolException -> HttpJson.error(error.status, "invalid_input", error.message ?: "请求不合法")
        else -> null
    }

    private fun writeResponse(output: OutputStream, response: HttpResponse) {
        when (response) {
            is HttpResponse.Json -> writeBytes(
                output,
                response.status,
                JSON_CONTENT_TYPE,
                response.body.toByteArray(StandardCharsets.UTF_8),
            )
            is HttpResponse.Stream -> writeStream(output, response)
        }
    }

    private fun writeBytes(output: OutputStream, status: Int, contentType: String, body: ByteArray) {
        val head = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reasonPhrase(status)).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(head.toByteArray(StandardCharsets.UTF_8))
        output.write(body)
        output.flush()
    }

    private fun writeStream(output: OutputStream, response: HttpResponse.Stream) {
        val head = buildString {
            append("HTTP/1.1 ").append(HttpStatus.OK).append(" OK\r\n")
            append("Content-Type: ").append(response.contentType).append("\r\n")
            append("Cache-Control: no-cache\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(head.toByteArray(StandardCharsets.UTF_8))
        output.flush()
        val sink = SseSink { event, data ->
            val frame = buildString {
                if (event.isNotEmpty()) append("event: ").append(event).append('\n')
                append("data: ").append(data).append("\n\n")
            }
            runCatching {
                output.write(frame.toByteArray(StandardCharsets.UTF_8))
                output.flush()
            }.isSuccess
        }
        runCatching { response.open(sink) }
    }

    private fun reasonPhrase(status: Int): String = when (status) {
        HttpStatus.OK -> "OK"
        HttpStatus.CREATED -> "Created"
        HttpStatus.ACCEPTED -> "Accepted"
        HttpStatus.BAD_REQUEST -> "Bad Request"
        HttpStatus.UNAUTHORIZED -> "Unauthorized"
        HttpStatus.NOT_FOUND -> "Not Found"
        HttpStatus.PAYLOAD_TOO_LARGE -> "Payload Too Large"
        HttpStatus.NOT_IMPLEMENTED -> "Not Implemented"
        else -> "Error"
    }

    companion object {
        const val LOOPBACK = "127.0.0.1"
        const val DEFAULT_MAX_BODY_BYTES = 1_048_576
        private const val READ_TIMEOUT_MS = 15_000
        private const val WORKER_THREAD = "agent-api-http"
        private const val ACCEPT_THREAD = "agent-api-accept"
        private const val JSON_CONTENT_TYPE = "application/json; charset=utf-8"
    }
}
