@file:Suppress("MagicNumber")

package com.phoneagent.feature.agentapi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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

    @Test
    fun streamReturnsImmediatelyWhenAfterAlreadyAtTailOfTerminalTask() {
        val backend = TestBackend()
        val hub = newHub(backend)
        try {
            val task = hub.submit("任务一")
            backend.running("任务一")
            assertTrue(TestSupport.awaitUntil { hub.get(task.taskId)?.status == ControlStatus.IN_PROGRESS })
            backend.finished(TaskHub.OUTCOME_SUCCESS, "完成", atMillis = 300L)
            assertTrue(TestSupport.awaitUntil { hub.get(task.taskId)?.status == ControlStatus.COMPLETED })
            val tailSeq = hub.events(task.taskId).last().seq

            var returned = false
            val streamThread = Thread {
                hub.stream(task.taskId, tailSeq) { true }
                returned = true
            }
            streamThread.isDaemon = true
            streamThread.start()
            streamThread.join(1_000L)
            assertFalse("终态任务 + after 已追平时 stream 不应空转", streamThread.isAlive)
            assertTrue(returned)

            val unknownReturned = arrayOf(false)
            val unknownThread = Thread {
                hub.stream("no-such-task", 0L) { true }
                unknownReturned[0] = true
            }
            unknownThread.isDaemon = true
            unknownThread.start()
            unknownThread.join(1_000L)
            assertFalse("未知任务 id 的 stream 不应空转", unknownThread.isAlive)
            assertTrue(unknownReturned[0])
        } finally {
            hub.close()
        }
    }

    @Test
    fun taskFinishingWithoutObservedRunningStillConsumesFreshOutcome() {
        val backend = TestBackend()
        val hub = newHub(backend)
        try {
            val task = hub.submit("你好")
            assertTrue(TestSupport.awaitUntil { backend.submitted == listOf("你好") })
            // 引擎走纯对话直答：从未 running，直接给出终态（时间晚于任务创建）
            backend.finishedWithoutRunning("你好", TaskHub.OUTCOME_SUCCESS, "你好呀", atMillis = task.createdAt + 100L)
            val done = hub.awaitTerminal(task.taskId, 2_000L)
            assertEquals(ControlStatus.COMPLETED, done?.status)
            assertEquals("你好呀", done?.output)

            // 队列不被堵死：后续任务能正常派发并推进
            val next = hub.submit("打开设置")
            assertTrue(TestSupport.awaitUntil { backend.submitted == listOf("你好", "打开设置") })
            backend.running("打开设置")
            assertTrue(TestSupport.awaitUntil { hub.get(next.taskId)?.status == ControlStatus.IN_PROGRESS })
        } finally {
            hub.close()
        }
    }

    @Test
    fun staleOutcomeWithSamePromptIsNotReusedForNewTask() {
        val backend = TestBackend()
        val hub = newHub(backend)
        try {
            val first = hub.submit("重复任务")
            assertTrue(TestSupport.awaitUntil { backend.submitted == listOf("重复任务") })
            backend.running("重复任务")
            assertTrue(TestSupport.awaitUntil { hub.get(first.taskId)?.status == ControlStatus.IN_PROGRESS })
            backend.finished(TaskHub.OUTCOME_SUCCESS, "完成一", atMillis = 500L)
            assertTrue(TestSupport.awaitUntil { hub.get(first.taskId)?.status == ControlStatus.COMPLETED })

            val second = hub.submit("重复任务")
            assertTrue(TestSupport.awaitUntil { backend.submitted.size == 2 })
            // 后端仍挂着上一轮 outcome（task 文本与本轮相同、running=false）：不能算到新任务头上
            Thread.sleep(80L)
            assertEquals(ControlStatus.CREATED, hub.get(second.taskId)?.status)
            backend.running("重复任务")
            assertTrue(TestSupport.awaitUntil { hub.get(second.taskId)?.status == ControlStatus.IN_PROGRESS })
        } finally {
            hub.close()
        }
    }

    @Test
    fun dispatchesOnlyWhenBackendIdleAndCancelBeforeDispatchDoesNotTouchBackend() {
        val backend = TestBackend()
        val hub = newHub(backend)
        try {
            // 引擎正被用户手动发起的任务占用：API 任务保持 created，不提交给后端
            backend.running("用户手动任务")
            val task = hub.submit("任务一")
            Thread.sleep(60L)
            assertEquals(ControlStatus.CREATED, hub.get(task.taskId)?.status)
            assertTrue(backend.submitted.isEmpty())

            // 尚未提交给后端的任务取消：直接作废，不调用 backend.cancel()（不能误停引擎里的无关任务）
            val cancelled = hub.cancel(task.taskId)
            assertEquals(ControlStatus.CANCELLED, cancelled?.status)
            assertEquals(0, backend.cancelCount.get())
            assertTrue(backend.submitted.isEmpty())
        } finally {
            hub.close()
        }
    }

    @Test
    fun waitsForEngineToFinishOtherTaskThenDispatches() {
        val backend = TestBackend()
        val hub = newHub(backend)
        try {
            backend.running("用户手动任务")
            val task = hub.submit("任务一")
            Thread.sleep(60L)
            assertTrue(backend.submitted.isEmpty())

            backend.finished(TaskHub.OUTCOME_SUCCESS, "手动任务完成", atMillis = task.createdAt + 50L)
            assertTrue(TestSupport.awaitUntil { backend.submitted == listOf("任务一") })
            // 上一轮（别的任务）的终态不能算到本任务头上，任务保持 created 直到自己跑起来
            Thread.sleep(40L)
            assertEquals(ControlStatus.CREATED, hub.get(task.taskId)?.status)
            backend.running("任务一")
            assertTrue(TestSupport.awaitUntil { hub.get(task.taskId)?.status == ControlStatus.IN_PROGRESS })
            backend.finished(TaskHub.OUTCOME_SUCCESS, "完成一", atMillis = task.createdAt + 150L)
            assertTrue(TestSupport.awaitUntil { hub.get(task.taskId)?.status == ControlStatus.COMPLETED })
        } finally {
            hub.close()
        }
    }

    @Test
    fun cancelDuringSubmitStillStopsTaskAndEndsCancelled() {
        val backend = TestBackend()
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        backend.submitEntered = entered
        backend.submitGate = gate
        val hub = newHub(backend)
        val submitter = Thread { hub.submit("任务一") }
        try {
            submitter.start()
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val taskId = hub.activeTaskId() ?: error("任务应在活动槽位上")
            val cancelling = hub.cancel(taskId)
            assertEquals(ControlStatus.CANCELLING, cancelling?.status)
            gate.countDown()
            submitter.join(2_000L)
            assertTrue(backend.submitted.contains("任务一"))
            // 提交期间被取消：dispatch 在 submit 返回后必须补一次 backend.cancel()（此前那次落在启动前等于空操作）
            assertTrue(TestSupport.awaitUntil { backend.cancelCount.get() == 2 })
            val done = hub.awaitTerminal(taskId, 2_000L)
            assertEquals(ControlStatus.CANCELLED, done?.status)
        } finally {
            gate.countDown()
            hub.close()
        }
    }

    @Test
    fun staleErrorSnapshotDoesNotFailNewTaskWithSamePrompt() {
        val backend = TestBackend()
        val hub = newHub(backend)
        try {
            val first = hub.submit("打开微信")
            assertTrue(TestSupport.awaitUntil { backend.submitted == listOf("打开微信") })
            backend.snap = BackendSnapshot(
                running = false,
                task = "打开微信",
                phase = "error",
                message = "未配置模型",
                stateChangedAt = first.createdAt + 20L,
            )
            val failed = hub.awaitTerminal(first.taskId, 2_000L)
            assertEquals(ControlStatus.FAILED, failed?.status)
            assertEquals("未配置模型", failed?.error)

            // 同文本的新任务：引擎还没写出新的错误状态，上一轮残留的 ERROR 不能立刻把它判死
            Thread.sleep(40L)
            val second = hub.submit("打开微信")
            assertTrue(TestSupport.awaitUntil { backend.submitted.size == 2 })
            Thread.sleep(80L)
            assertEquals(ControlStatus.CREATED, hub.get(second.taskId)?.status)
            backend.running("打开微信")
            assertTrue(TestSupport.awaitUntil { hub.get(second.taskId)?.status == ControlStatus.IN_PROGRESS })
        } finally {
            hub.close()
        }
    }
}
