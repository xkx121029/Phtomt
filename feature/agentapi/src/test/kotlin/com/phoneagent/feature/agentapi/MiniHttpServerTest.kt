@file:Suppress("MagicNumber")

package com.phoneagent.feature.agentapi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URI
import java.nio.charset.StandardCharsets

class MiniHttpServerTest {

    private fun open(url: String): HttpURLConnection = URI(url).toURL().openConnection() as HttpURLConnection

    @Test
    fun servesJsonAndEchoesPostBody() {
        val router = HttpRouter { req ->
            when (req.path) {
                "/health" -> HttpResponse.Json(HttpStatus.OK, """{"ok":true}""")
                "/echo" -> HttpResponse.Json(
                    HttpStatus.OK,
                    """{"body":"${req.body}","token":"${req.header("x-api-key")}"}""",
                )
                else -> HttpJson.error(HttpStatus.NOT_FOUND, "not_found", "nope")
            }
        }
        val server = MiniHttpServer(0, router)
        assertTrue(server.start())
        try {
            val base = "http://127.0.0.1:${server.localPort}"
            val health = open("$base/health")
            assertEquals(200, health.responseCode)
            assertEquals("""{"ok":true}""", health.inputStream.bufferedReader().readText())

            val post = open("$base/echo")
            post.requestMethod = "POST"
            post.doOutput = true
            post.setRequestProperty("X-Api-Key", "k1")
            post.outputStream.use { it.write("""{"prompt":"打开设置"}""".toByteArray(StandardCharsets.UTF_8)) }
            assertEquals(200, post.responseCode)
            val echoed = post.inputStream.bufferedReader().readText()
            assertTrue(echoed.contains("打开设置"))
            assertTrue(echoed.contains("k1"))
        } finally {
            server.close()
        }
    }

    @Test
    fun streamsSseEvents() {
        val router = HttpRouter { _ ->
            HttpResponse.Stream(ControlApiRouter.SSE_CONTENT_TYPE) { sink ->
                sink.send("task.created", """{"seq":1}""")
                sink.send("task.completed", """{"seq":2}""")
            }
        }
        val server = MiniHttpServer(0, router)
        assertTrue(server.start())
        try {
            val conn = open("http://127.0.0.1:${server.localPort}/events")
            assertEquals(200, conn.responseCode)
            assertTrue(conn.contentType.startsWith("text/event-stream"))
            val text = conn.inputStream.bufferedReader().readText()
            assertTrue(text.contains("event: task.created"))
            assertTrue(text.contains("""data: {"seq":2}"""))
        } finally {
            server.close()
        }
    }

    @Test
    fun rejectsInvalidContentLength() {
        val parser = HttpRequestParser(1024)
        val raw = "POST /x HTTP/1.1\r\nHost: a\r\nContent-Length: abc\r\n\r\n{}"
        val error = runCatching { parser.readRequest(raw.byteInputStream()) }.exceptionOrNull()
        assertTrue(error is HttpProtocolException)
        assertEquals(HttpStatus.BAD_REQUEST, (error as HttpProtocolException).status)

        val negative = "POST /x HTTP/1.1\r\nHost: a\r\nContent-Length: -5\r\n\r\n"
        val negativeError = runCatching { parser.readRequest(negative.byteInputStream()) }.exceptionOrNull()
        assertTrue(negativeError is HttpProtocolException)
        assertEquals(HttpStatus.BAD_REQUEST, (negativeError as HttpProtocolException).status)
    }
}
