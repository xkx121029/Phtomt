@file:Suppress("MagicNumber")

package com.phoneagent.feature.agentapi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskHubTest {

    private fun newHub(backend: TestBackend): TaskHub = TaskHub(backend, pollIntervalMs = 5L)

    @Test
    fun submitDispatchesAndCompletesWithEvents() {
        val backend = TestBackend()
        val hub = newHub(backend)
        try {
            val created = hub.submit("打开设置")
            assertEquals(ControlStatus.CREATED, created.status)
            assertTrue(TestSupport.awaitUntil { backend.submitted == listOf("打开设置") })

            backend.running("打开设置", phase = "acting", step = 1, message = "点击设置")
            assertTrue(TestSupport.awaitUntil { hub.get(created.taskId)?.status == ControlStatus.IN_PROGRESS })
            assertTrue(TestSupport.awaitUntil { hub.get(created.taskId)?.stepCount == 1 })

            backend.running("打开设置", phase = "acting", step = 2, message = "进入显示")
            assertTrue(TestSupport.awaitUntil { hub.get(created.taskId)?.stepCount == 2 })

            backend.finished(TaskHub.OUTCOME_SUCCESS, "已打开设置", atMillis = 1_000L, steps = 2)
            val done = hub.awaitTerminal(created.taskId, 2_000L)
            assertNotNull(done)
            assertEquals(ControlStatus.COMPLETED, done?.status)
            assertEquals("已打开设置", done?.output)
            assertEquals(2, done?.stepCount)

            val types = hub.events(created.taskId).map { it.type }
            assertEquals(TaskHub.EVENT_CREATED, types.first())
            assertTrue(types.contains(TaskHub.EVENT_IN_PROGRESS))
            assertTrue(types.contains(TaskHub.EVENT_PROGRESS))
            assertEquals(TaskHub.EVENT_COMPLETED, types.last())
        } finally {
            hub.close()
        }
    }

    @Test
    fun queuedTaskWaitsUntilActiveFinishes() {
        val backend = TestBackend()
        val hub = newHub(backend)
        try {
            val first = hub.submit("任务一")
            assertTrue(TestSupport.awaitUntil { backend.submitted == listOf("任务一") })
            val second = hub.submit("任务二")
            assertEquals(ControlStatus.CREATED, second.status)
            Thread.sleep(40L)
            assertEquals(listOf("任务一"), backend.submitted.toList())

            backend.running("任务一")
            assertTrue(TestSupport.awaitUntil { hub.get(first.taskId)?.status == ControlStatus.IN_PROGRESS })
            backend.finished(TaskHub.OUTCOME_SUCCESS, "完成一", atMillis = 100L)
            assertTrue(TestSupport.awaitUntil { hub.get(first.taskId)?.status == ControlStatus.COMPLETED })
            assertTrue(TestSupport.awaitUntil { backend.submitted == listOf("任务一", "任务二") })

            backend.running("任务二")
            assertTrue(TestSupport.awaitUntil { hub.get(second.taskId)?.status == ControlStatus.IN_PROGRESS })
        } finally {
            hub.close()
        }
    }

    @Test
    fun cancelQueuedTaskNeverReachesBackend() {
        val backend = TestBackend()
        val hub = newHub(backend)
        try {
            val first = hub.submit("任务一")
            assertTrue(TestSupport.awaitUntil { backend.submitted.size == 1 })
            val second = hub.submit("任务二")
            val cancelled = hub.cancel(second.taskId)
            assertEquals(ControlStatus.CANCELLED, cancelled?.status)
            assertFalse(backend.submitted.contains("任务二"))
            assertEquals(TaskHub.EVENT_CANCELLED, hub.events(second.taskId).last().type)

            backend.running("任务一")
            assertTrue(TestSupport.awaitUntil { hub.get(first.taskId)?.status == ControlStatus.IN_PROGRESS })
            backend.finished(TaskHub.OUTCOME_SUCCESS, "完成一", atMillis = 100L)
            assertTrue(TestSupport.awaitUntil { hub.get(first.taskId)?.status == ControlStatus.COMPLETED })
            Thread.sleep(60L)
            assertEquals(listOf("任务一"), backend.submitted.toList())
        } finally {
            hub.close()
        }
    }

    @Test
    fun cancelActiveTaskNotifiesBackendAndEndsCancelled() {
        val backend = TestBackend()
        val hub = newHub(backend)
        try {
            val task = hub.submit("任务一")
            backend.running("任务一")
            assertTrue(TestSupport.awaitUntil { hub.get(task.taskId)?.status == ControlStatus.IN_PROGRESS })

            val cancelling = hub.cancel(task.taskId)
            assertEquals(ControlStatus.CANCELLING, cancelling?.status)
            assertEquals(1, backend.cancelCount.get())

            backend.finished(TaskHub.OUTCOME_ABORTED, "已按你的要求停止任务", atMillis = 200L)
            val done = hub.awaitTerminal(task.taskId, 2_000L)
            assertEquals(ControlStatus.CANCELLED, done?.status)
            assertEquals(TaskHub.EVENT_CANCELLED, hub.events(task.taskId).last().type)
        } finally {
            hub.close()
        }
    }

    @Test
    fun staleOutcomeIsNotReusedForNextTask() {
        val backend = TestBackend()
        val hub = newHub(backend)
        try {
            val first = hub.submit("任务一")
            backend.running("任务一")
            assertTrue(TestSupport.awaitUntil { hub.get(first.taskId)?.status == ControlStatus.IN_PROGRESS })
            backend.finished(TaskHub.OUTCOME_SUCCESS, "完成一", atMillis = 500L)
            assertEquals(ControlStatus.COMPLETED, hub.awaitTerminal(first.taskId, 2_000L)?.status)

            val second = hub.submit("任务二")
            // 后端仍挂着上一轮 outcome（running=false、task 仍是任务一）：不能被当成本轮终态
            Thread.sleep(80L)
            assertEquals(ControlStatus.CREATED, hub.get(second.taskId)?.status)
            backend.running("任务二")
            assertTrue(TestSupport.awaitUntil { hub.get(second.taskId)?.status == ControlStatus.IN_PROGRESS })
        } finally {
            hub.close()
        }
    }

    @Test
    fun engineConfigErrorFailsTask() {
        val backend = TestBackend()
        val hub = newHub(backend)
        try {
            val task = hub.submit("打开微信")
            backend.snap = BackendSnapshot(running = false, task = "打开微信", phase = "error", message = "未配置模型")
            val done = hub.awaitTerminal(task.taskId, 2_000L)
            assertEquals(ControlStatus.FAILED, done?.status)
            assertEquals("未配置模型", done?.error)
        } finally {
            hub.close()
        }
    }

    @Test
    fun failedOutcomeMapsToFailed() {
        val backend = TestBackend()
        val hub = newHub(backend)
        try {
            val task = hub.submit("打开微信")
            backend.running("打开微信")
            assertTrue(TestSupport.awaitUntil { hub.get(task.taskId)?.status == ControlStatus.IN_PROGRESS })
            backend.finished("failed", "无障碍服务断开", atMillis = 900L)
            val done = hub.awaitTerminal(task.taskId, 2_000L)
            assertEquals(ControlStatus.FAILED, done?.status)
            assertEquals("无障碍服务断开", done?.error)
        } finally {
            hub.close()
        }
    }

    @Test
    fun streamReplaysHistoryUntilTerminal() {
        val backend = TestBackend()
        val hub = newHub(backend)
        try {
            val task = hub.submit("任务一")
            backend.running("任务一")
            assertTrue(TestSupport.awaitUntil { hub.get(task.taskId)?.status == ControlStatus.IN_PROGRESS })
            backend.finished(TaskHub.OUTCOME_SUCCESS, "完成", atMillis = 300L)
            hub.awaitTerminal(task.taskId, 2_000L)

            val seen = mutableListOf<String>()
            hub.stream(task.taskId, 0L) { event ->
                seen += event.type
                true
            }
            assertEquals(TaskHub.EVENT_CREATED, seen.first())
            assertEquals(TaskHub.EVENT_COMPLETED, seen.last())

            val tail = mutableListOf<String>()
            hub.stream(task.taskId, 1L) { event ->
                tail += event.type
                true
            }
            assertFalse(tail.contains(TaskHub.EVENT_CREATED))
            assertTrue(tail.contains(TaskHub.EVENT_COMPLETED))
        } finally {
            hub.close()
        }
    }
}
