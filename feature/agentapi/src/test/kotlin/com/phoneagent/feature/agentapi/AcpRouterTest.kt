@file:Suppress("MagicNumber")

package com.phoneagent.feature.agentapi

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors

class AcpRouterTest {

    private fun setup(): Triple<TestBackend, TaskHub, AgentApiRouter> {
        val backend = TestBackend()
        val hub = TaskHub(backend, pollIntervalMs = 5L)
        return Triple(backend, hub, AgentApiRouter(hub, "secret"))
    }

    private fun runBody(prompt: String, mode: String = "async"): String =
        """{"agent_name":"phone-agent","mode":"$mode","input":[{"role":"user","parts":""" +
            """[{"content_type":"text/plain","content":"$prompt"}]}]}"""

    @Test
    fun agentsDiscoveryReturnsManifest() {
        val (_, hub, router) = setup()
        try {
            val list = TestSupport.jsonOf(router.handle(TestSupport.request("GET", "/agents")))
            val agents = list.getValue("agents").jsonArray
            assertEquals(1, agents.size)
            assertEquals("phone-agent", agents[0].jsonObject.getValue("name").jsonPrimitive.content)

            val manifest = TestSupport.jsonOf(router.handle(TestSupport.request("GET", "/agents/phone-agent")))
            assertEquals("phone-agent", manifest.getValue("name").jsonPrimitive.content)
            assertEquals("text/plain", manifest.getValue("input_content_types").jsonArray[0].jsonPrimitive.content)

            val missing = router.handle(TestSupport.request("GET", "/agents/nope"))
            assertEquals(404, TestSupport.statusOf(missing))
            assertEquals("not_found", TestSupport.jsonOf(missing).getValue("code").jsonPrimitive.content)
        } finally {
            hub.close()
        }
    }

    @Test
    fun asyncRunCompletesAndExposesOutputAndEvents() {
        val (backend, hub, router) = setup()
        try {
            val created = router.handle(TestSupport.request("POST", "/runs", body = runBody("打开设置")))
            assertEquals(202, TestSupport.statusOf(created))
            val run = TestSupport.jsonOf(created)
            val runId = run.getValue("run_id").jsonPrimitive.content
            assertEquals("created", run.getValue("status").jsonPrimitive.content)
            assertEquals("phone-agent", run.getValue("agent_name").jsonPrimitive.content)
            assertTrue(TestSupport.awaitUntil { backend.submitted == listOf("打开设置") })

            backend.running("打开设置")
            assertTrue(TestSupport.awaitUntil { hub.get(runId)?.status == ControlStatus.IN_PROGRESS })
            backend.finished(TaskHub.OUTCOME_SUCCESS, "已打开设置", atMillis = 500L, steps = 2)

            assertTrue(TestSupport.awaitUntil {
                val resp = router.handle(TestSupport.request("GET", "/runs/$runId"))
                TestSupport.jsonOf(resp).getValue("status").jsonPrimitive.content == "completed"
            })
            val done = TestSupport.jsonOf(router.handle(TestSupport.request("GET", "/runs/$runId")))
            val output = done.getValue("output").jsonArray
            assertEquals(1, output.size)
            val part = output[0].jsonObject.getValue("parts").jsonArray[0].jsonObject
            assertEquals("text/plain", part.getValue("content_type").jsonPrimitive.content)
            assertEquals("已打开设置", part.getValue("content").jsonPrimitive.content)

            val events = TestSupport.jsonOf(router.handle(TestSupport.request("GET", "/runs/$runId/events")))
            val types = events.getValue("events").jsonArray.map { it.jsonObject.getValue("type").jsonPrimitive.content }
            assertEquals("run.created", types.first())
            assertTrue(types.contains("run.completed"))
            assertTrue(types.contains("message.completed"))
        } finally {
            hub.close()
        }
    }

    @Test
    fun syncRunBlocksUntilCompleted() {
        val (backend, hub, router) = setup()
        val driver = Executors.newSingleThreadExecutor()
        try {
            driver.submit {
                TestSupport.awaitUntil { backend.submitted == listOf("查天气") }
                backend.running("查天气")
                Thread.sleep(60L)
                backend.finished(TaskHub.OUTCOME_SUCCESS, "明天晴", atMillis = 700L)
            }
            val response = router.handle(TestSupport.request("POST", "/runs", body = runBody("查天气", mode = "sync")))
            assertEquals(200, TestSupport.statusOf(response))
            val run = TestSupport.jsonOf(response)
            assertEquals("completed", run.getValue("status").jsonPrimitive.content)
            assertEquals("phone-agent", run.getValue("agent_name").jsonPrimitive.content)
        } finally {
            driver.shutdownNow()
            hub.close()
        }
    }

    @Test
    fun streamRunEmitsAcpEvents() {
        val (backend, hub, router) = setup()
        val driver = Executors.newSingleThreadExecutor()
        try {
            driver.submit {
                TestSupport.awaitUntil { backend.submitted == listOf("开灯") }
                backend.running("开灯", step = 1)
                TestSupport.awaitUntil { hub.get(hub.activeTaskId().orEmpty())?.status == ControlStatus.IN_PROGRESS }
                Thread.sleep(40L)
                backend.finished(TaskHub.OUTCOME_SUCCESS, "已开灯", atMillis = 800L)
            }
            val response = router.handle(TestSupport.request("POST", "/runs", body = runBody("开灯", mode = "stream")))
            assertTrue(response is HttpResponse.Stream)
            val collected = TestSupport.collectStream(response as HttpResponse.Stream)
            val names = collected.map { it.first }
            assertEquals("run.created", names.first())
            assertTrue(names.contains("run.in-progress"))
            assertTrue(names.contains("message.created"))
            assertTrue(names.contains("message.completed"))
            assertEquals("run.completed", names.last())
        } finally {
            driver.shutdownNow()
            hub.close()
        }
    }

    @Test
    fun invalidRunRequestsReturnAcpErrors() {
        val (_, hub, router) = setup()
        try {
            val unknownAgent = router.handle(
                TestSupport.request(
                    "POST",
                    "/runs",
                    body = """{"agent_name":"other","input":[{"role":"user","parts":[{"content":"hi"}]}]}""",
                ),
            )
            assertEquals(404, TestSupport.statusOf(unknownAgent))
            assertEquals("not_found", TestSupport.jsonOf(unknownAgent).getValue("code").jsonPrimitive.content)

            val emptyInput = router.handle(
                TestSupport.request("POST", "/runs", body = """{"agent_name":"phone-agent","input":[]}"""),
            )
            assertEquals(400, TestSupport.statusOf(emptyInput))
            assertEquals("invalid_input", TestSupport.jsonOf(emptyInput).getValue("code").jsonPrimitive.content)

            val badMode = router.handle(TestSupport.request("POST", "/runs", body = runBody("任务", mode = "weird")))
            assertEquals(400, TestSupport.statusOf(badMode))
        } finally {
            hub.close()
        }
    }

    @Test
    fun cancelResumeAndUnknownRun() {
        val (backend, hub, router) = setup()
        try {
            val created = router.handle(TestSupport.request("POST", "/runs", body = runBody("任务")))
            val runId = TestSupport.jsonOf(created).getValue("run_id").jsonPrimitive.content
            assertTrue(TestSupport.awaitUntil { backend.submitted == listOf("任务") })
            backend.running("任务")
            assertTrue(TestSupport.awaitUntil { hub.get(runId)?.status == ControlStatus.IN_PROGRESS })

            val cancelled = router.handle(TestSupport.request("POST", "/runs/$runId/cancel"))
            assertEquals(202, TestSupport.statusOf(cancelled))
            assertEquals("cancelling", TestSupport.jsonOf(cancelled).getValue("status").jsonPrimitive.content)
            assertEquals(1, backend.cancelCount.get())

            val resume = router.handle(TestSupport.request("POST", "/runs/$runId"))
            assertEquals(501, TestSupport.statusOf(resume))

            val missing = router.handle(TestSupport.request("GET", "/runs/does-not-exist"))
            assertEquals(404, TestSupport.statusOf(missing))
        } finally {
            hub.close()
        }
    }
}
