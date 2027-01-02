@file:Suppress("MagicNumber")

package com.phoneagent.feature.agentapi

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/** 可控的假后端：测试直接改 snap 模拟引擎推进（running / progress / outcome） */
internal class TestBackend : AgentControlBackend {
    @Volatile
    var snap = BackendSnapshot()

    val submitted = CopyOnWriteArrayList<String>()
    val cancelCount = AtomicInteger(0)

    /** 可选闸门：卡住 submit()，用来复现「已派发但后端还没提交完」的竞态窗口 */
    @Volatile
    var submitGate: CountDownLatch? = null

    @Volatile
    var submitEntered: CountDownLatch? = null

    override fun submit(prompt: String) {
        submitEntered?.countDown()
        submitGate?.await()
        submitted += prompt
    }

    override fun cancel() {
        cancelCount.incrementAndGet()
    }

    override fun snapshot(): BackendSnapshot = snap

    fun running(prompt: String, phase: String = "acting", step: Int = 0, message: String = "") {
        snap = BackendSnapshot(running = true, task = prompt, phase = phase, stepCount = step, message = message)
    }

    fun finished(status: String, summary: String, atMillis: Long, steps: Int = 1) {
        snap = BackendSnapshot(
            running = false,
            task = snap.task,
            phase = "done",
            outcome = BackendOutcome(status, summary, steps, atMillis),
        )
    }

    /** 引擎没被观测到 running 就直接给出终态（纯对话直答 / 极快结束的任务） */
    fun finishedWithoutRunning(prompt: String, status: String, summary: String, atMillis: Long, steps: Int = 0) {
        snap = BackendSnapshot(
            running = false,
            task = prompt,
            phase = "done",
            outcome = BackendOutcome(status, summary, steps, atMillis),
        )
    }
}

/** 测试公共工具：轮询等待、构造请求、解析响应、收集 SSE 流 */
internal object TestSupport {
    private const val POLL_MS = 5L

    fun awaitUntil(timeoutMs: Long = 3_000L, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(POLL_MS)
        }
        return condition()
    }

    fun request(
        method: String,
        path: String,
        body: String = "",
        token: String? = "secret",
        query: Map<String, String> = emptyMap(),
    ): HttpRequest {
        val headers = if (token == null) emptyMap() else mapOf("authorization" to "Bearer $token")
        return HttpRequest(method, path, query, headers, body)
    }

    fun statusOf(response: HttpResponse): Int = (response as HttpResponse.Json).status

    fun jsonOf(response: HttpResponse): JsonObject {
        val json = response as HttpResponse.Json
        return Json.parseToJsonElement(json.body).jsonObject
    }

    fun collectStream(response: HttpResponse.Stream): List<Pair<String, JsonObject>> {
        val collected = mutableListOf<Pair<String, JsonObject>>()
        response.open { event, data ->
            collected += event to Json.parseToJsonElement(data).jsonObject
            true
        }
        return collected
    }
}
