@file:Suppress("MagicNumber")

package com.phoneagent.feature.agentapi

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlApiRouterTest {

    private fun setup(): Triple<TestBackend, TaskHub, AgentApiRouter> {
        val backend = TestBackend()
        val hub = TaskHub(backend, pollIntervalMs = 5L)
        return Triple(backend, hub, AgentApiRouter(hub, "secret"))
    }

    @Test
    fun healthAndPingArePublicButApiRequiresToken() {
        val (_, hub, router) = setup()
        try {
            assertEquals(200, TestSupport.statusOf(router.handle(TestSupport.request("GET", "/health", token = null))))
            assertEquals(200, TestSupport.statusOf(router.handle(TestSupport.request("GET", "/ping", token = null))))
            assertEquals(
                401,
                TestSupport.statusOf(router.handle(TestSupport.request("GET", "/v1/status", token = null))),
            )
            assertEquals(
                401,
                TestSupport.statusOf(router.handle(TestSupport.request("GET", "/v1/status", token = "nope"))),
            )
            assertEquals(200, TestSupport.statusOf(router.handle(TestSupport.request("GET", "/v1/status"))))
        } finally {
            hub.close()
        }
    }

    @Test
    fun createQueryCancelTaskFlow() {
        val (backend, hub, router) = setup()
        try {
            val created = router.handle(TestSupport.request("POST", "/v1/tasks", body = """{"prompt":"打开设置"}"""))
            assertEquals(201, TestSupport.statusOf(created))
            val taskId = TestSupport.jsonOf(created).getValue("taskId").jsonPrimitive.content
            assertTrue(TestSupport.awaitUntil { backend.submitted == listOf("打开设置") })

            backend.running("打开设置", step = 1)
            assertTrue(TestSupport.awaitUntil { hub.get(taskId)?.status == ControlStatus.IN_PROGRESS })

            val detail = TestSupport.jsonOf(router.handle(TestSupport.request("GET", "/v1/tasks/$taskId")))
            assertEquals("in-progress", detail.getValue("status").jsonPrimitive.content)
            assertEquals(1, detail.getValue("stepCount").jsonPrimitive.content.toInt())

            val listed = TestSupport.jsonOf(router.handle(TestSupport.request("GET", "/v1/tasks")))
            assertEquals(1, listed.getValue("tasks").jsonArray.size)

            val cancel = router.handle(TestSupport.request("POST", "/v1/tasks/$taskId/cancel"))
            assertEquals(202, TestSupport.statusOf(cancel))
            assertEquals("cancelling", TestSupport.jsonOf(cancel).getValue("status").jsonPrimitive.content)
            assertEquals(1, backend.cancelCount.get())

            backend.finished(TaskHub.OUTCOME_ABORTED, "已停止", atMillis = 100L)
            assertTrue(TestSupport.awaitUntil { hub.get(taskId)?.status == ControlStatus.CANCELLED })
        } finally {
            hub.close()
        }
    }

    @Test
    fun createTaskRejectsInvalidBody() {
        val (_, hub, router) = setup()
        try {
            val missing = router.handle(TestSupport.request("POST", "/v1/tasks", body = """{}"""))
            assertEquals(400, TestSupport.statusOf(missing))
            assertEquals("invalid_input", TestSupport.jsonOf(missing).getValue("code").jsonPrimitive.content)

            val notJson = router.handle(TestSupport.request("POST", "/v1/tasks", body = "not-json"))
            assertEquals(400, TestSupport.statusOf(notJson))
        } finally {
            hub.close()
        }
    }

    @Test
    fun unknownTaskReturnsNotFound() {
        val (_, hub, router) = setup()
        try {
            val detail = router.handle(TestSupport.request("GET", "/v1/tasks/does-not-exist"))
            assertEquals(404, TestSupport.statusOf(detail))
            assertEquals("not_found", TestSupport.jsonOf(detail).getValue("code").jsonPrimitive.content)

            val cancel = router.handle(TestSupport.request("POST", "/v1/tasks/does-not-exist/cancel"))
            assertEquals(404, TestSupport.statusOf(cancel))

            val events = router.handle(TestSupport.request("GET", "/v1/tasks/does-not-exist/events"))
            assertEquals(404, TestSupport.statusOf(events))
        } finally {
            hub.close()
        }
    }

    @Test
    fun eventsEndpointStreamsSseHistory() {
        val (backend, hub, router) = setup()
        try {
            val created = router.handle(TestSupport.request("POST", "/v1/tasks", body = """{"prompt":"任务一"}"""))
            val taskId = TestSupport.jsonOf(created).getValue("taskId").jsonPrimitive.content
            backend.running("任务一")
            assertTrue(TestSupport.awaitUntil { hub.get(taskId)?.status == ControlStatus.IN_PROGRESS })
            backend.finished(TaskHub.OUTCOME_SUCCESS, "完成", atMillis = 300L)
            hub.awaitTerminal(taskId, 2_000L)

            val response = router.handle(TestSupport.request("GET", "/v1/tasks/$taskId/events"))
            assertTrue(response is HttpResponse.Stream)
            val collected = TestSupport.collectStream(response as HttpResponse.Stream)
            assertEquals(TaskHub.EVENT_CREATED, collected.first().first)
            assertEquals(TaskHub.EVENT_COMPLETED, collected.last().first)

            val resumed = router.handle(
                TestSupport.request("GET", "/v1/tasks/$taskId/events", query = mapOf("after" to "1")),
            )
            val tail = TestSupport.collectStream(resumed as HttpResponse.Stream)
            assertTrue(tail.none { it.first == TaskHub.EVENT_CREATED })
            assertTrue(tail.any { it.first == TaskHub.EVENT_COMPLETED })
        } finally {
            hub.close()
        }
    }

    @Test
    fun eventsAfterTailOfTerminalTaskClosesImmediately() {
        val (backend, hub, router) = setup()
        try {
            val created = router.handle(TestSupport.request("POST", "/v1/tasks", body = """{"prompt":"任务一"}"""))
            val taskId = TestSupport.jsonOf(created).getValue("taskId").jsonPrimitive.content
            assertTrue(TestSupport.awaitUntil { backend.submitted == listOf("任务一") })
            backend.running("任务一")
            assertTrue(TestSupport.awaitUntil { hub.get(taskId)?.status == ControlStatus.IN_PROGRESS })
            backend.finished(TaskHub.OUTCOME_SUCCESS, "完成", atMillis = 300L)
            assertTrue(TestSupport.awaitUntil { hub.get(taskId)?.status == ControlStatus.COMPLETED })
            val tailSeq = hub.events(taskId).last().seq

            val response = router.handle(
                TestSupport.request("GET", "/v1/tasks/$taskId/events", query = mapOf("after" to tailSeq.toString())),
            ) as HttpResponse.Stream
            var finished = false
            val worker = Thread {
                TestSupport.collectStream(response)
                finished = true
            }
            worker.isDaemon = true
            worker.start()
            worker.join(1_000L)
            assertTrue("after 追平终态后 SSE 应立即收尾", finished)
        } finally {
            hub.close()
        }
    }

    @Test
    fun statusEndpointReflectsBackendSnapshot() {
        val (backend, hub, router) = setup()
        try {
            backend.running("打开设置", phase = "observing", step = 3, message = "正在观察屏幕")
            val status = TestSupport.jsonOf(router.handle(TestSupport.request("GET", "/v1/status")))
            assertEquals("true", status.getValue("ok").jsonPrimitive.content)
            assertEquals("happy-phone-agent", status.getValue("service").jsonPrimitive.content)
            assertEquals("true", status.getValue("running").jsonPrimitive.content)
            assertEquals("observing", status.getValue("phase").jsonPrimitive.content)
            assertEquals(3, status.getValue("stepCount").jsonPrimitive.content.toInt())
        } finally {
            hub.close()
        }
    }
}
