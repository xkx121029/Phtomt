// 方法过多是状态机本身的复杂度（登记 / 调度 / 推进 / 终态 / 等待 / 流式），
// 拆成多个类反而要把同一把锁和同一份状态切碎，故整文件豁免 TooManyFunctions。
@file:Suppress("TooManyFunctions")

package com.phoneagent.feature.agentapi

import java.util.UUID

/**
 * 任务协调器：协议层（HTTP / ACP）与设备后端之间的唯一状态机。
 *
 * 职责：
 * 1. 任务登记与事件日志（供 SSE / ACP 事件回放与断点续读）；
 * 2. 单任务串行调度：同一时刻只向 [AgentControlBackend] 派发一个任务，其余在 hub 内排队。
 *    队列放在 hub 侧而不是后端侧，取消排队任务才能立即作废、不落进引擎队列；
 * 3. 轮询后端快照，把引擎的 running / phase / stepCount / outcome 翻译成任务状态与事件。
 */
class TaskHub(
    private val backend: AgentControlBackend,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
) {
    private val lock = Object()
    private val tasks = LinkedHashMap<String, ControlTask>()
    private val logs = HashMap<String, MutableList<ControlEvent>>()
    private val queue = ArrayDeque<String>()
    private var activeId: String? = null
    private var seq = 0L
    private var lastOutcomeAt = 0L
    private var poller: Thread? = null

    @Volatile
    private var closed = false

    /** 提交任务：登记为 created；空闲则立即派发，否则排队等前一个任务终态 */
    fun submit(prompt: String, sessionId: String? = null): ControlTask {
        val id = idGenerator()
        var dispatched: String? = null
        val snapshot = synchronized(lock) {
            val task = ControlTask(
                taskId = id,
                prompt = prompt,
                status = ControlStatus.CREATED,
                createdAt = clock(),
                sessionId = sessionId.orEmpty(),
            )
            tasks[id] = task
            logs[id] = mutableListOf()
            replaceLocked(task, EVENT_CREATED)
            if (activeId == null) {
                activeId = id
                dispatched = id
            } else {
                queue.addLast(id)
            }
            startPollerLocked()
            tasks.getValue(id)
        }
        dispatched?.let(::dispatch)
        return snapshot
    }

    /**
     * 取消任务：
     * - 排队中的任务直接作废（不会派发给后端）；
     * - 执行中的任务先置 cancelling 并通知后端停止，等后端回执后落 cancelled。
     */
    fun cancel(taskId: String): ControlTask? {
        var notifyBackend = false
        val result = synchronized(lock) {
            val task = tasks[taskId]
            when {
                task == null -> null
                task.status.terminal -> task
                activeId != taskId -> {
                    queue.remove(taskId)
                    finishLocked(taskId, ControlStatus.CANCELLED, output = "任务在排队时被取消")
                    tasks[taskId]
                }
                else -> {
                    val cancelling = task.copy(status = ControlStatus.CANCELLING)
                    replaceLocked(cancelling, EVENT_CANCELLING)
                    notifyBackend = true
                    cancelling
                }
            }
        }
        if (notifyBackend) runCatching { backend.cancel() }
        return result
    }

    fun get(taskId: String): ControlTask? = synchronized(lock) { tasks[taskId] }

    fun list(limit: Int = DEFAULT_LIST_LIMIT): List<ControlTask> = synchronized(lock) {
        tasks.values.toList().takeLast(limit.coerceAtLeast(1))
    }

    /** 读取 seq > [afterSeq] 的事件（断点续读）；任务不存在返回空列表 */
    fun events(taskId: String, afterSeq: Long = 0L): List<ControlEvent> = synchronized(lock) {
        logs[taskId]?.filter { it.seq > afterSeq }.orEmpty()
    }

    fun activeTaskId(): String? = synchronized(lock) { activeId }

    fun backendSnapshot(): BackendSnapshot = backend.snapshot()

    /** 阻塞等待任务进入终态（或超时 / hub 关闭），返回最新快照 */
    fun awaitTerminal(taskId: String, timeoutMs: Long): ControlTask? {
        val deadline = System.currentTimeMillis() + timeoutMs
        synchronized(lock) {
            var task = tasks[taskId]
            while (task != null && !task.status.terminal && !closed) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) break
                lock.wait(remaining)
                task = tasks[taskId]
            }
            return task
        }
    }

    /**
     * 阻塞式事件流：先回放 seq > [afterSeq] 的历史事件，再等新事件，直到任务终态或 [onEvent] 返回 false。
     * 供 SSE 连接线程直接调用（每连接一个线程）。
     */
    fun stream(taskId: String, afterSeq: Long, onEvent: (ControlEvent) -> Boolean) {
        var cursor = afterSeq
        var done = false
        while (!done && !closed) {
            val (batch, terminal) = nextBatch(taskId, cursor)
            for (event in batch) {
                cursor = event.seq
                if (!onEvent(event)) done = true
            }
            if (batch.isNotEmpty() && terminal) done = true
        }
    }

    /** 停止轮询线程并唤醒所有等待者（进程退出 / 测试清理用） */
    fun close() {
        closed = true
        poller?.interrupt()
        synchronized(lock) { lock.notifyAll() }
    }

    /** 推进一次状态机（由轮询线程周期性调用；也可在测试里直接驱动） */
    fun tick() {
        val snap = backend.snapshot()
        var toDispatch: String? = null
        synchronized(lock) {
            val current = activeId
            if (current == null) {
                toDispatch = popNextLocked()
            } else {
                advanceLocked(current, snap)
            }
        }
        toDispatch?.let(::dispatch)
    }

    private fun dispatch(taskId: String) {
        val prompt = synchronized(lock) { tasks[taskId]?.prompt } ?: return
        val failure = runCatching { backend.submit(prompt) }.exceptionOrNull()
        if (failure != null) {
            synchronized(lock) {
                finishLocked(taskId, ControlStatus.FAILED, error = "后端拒绝任务：${failure.message ?: "未知错误"}")
            }
        }
    }

    private fun popNextLocked(): String? {
        val next = queue.removeFirstOrNull() ?: return null
        activeId = next
        return next
    }

    private fun advanceLocked(taskId: String, snap: BackendSnapshot) {
        val task = tasks[taskId] ?: return
        when {
            // 引擎正在跑我们派发的任务：推进状态 / 步数
            snap.running && snap.task == task.prompt -> applyProgressLocked(task, snap)
            // 引擎在跑别的任务（例如用户在手机上手动发起）：等它让出，不抢
            snap.running -> Unit
            else -> applyTerminalLocked(task, snap)
        }
    }

    private fun applyProgressLocked(task: ControlTask, snap: BackendSnapshot) {
        val firstSeen = task.status == ControlStatus.CREATED
        val updated = task.copy(
            status = if (firstSeen) ControlStatus.IN_PROGRESS else task.status,
            phase = snap.phase,
            stepCount = snap.stepCount,
            message = snap.message,
            startedAt = task.startedAt ?: clock(),
        )
        val changed = updated.phase != task.phase ||
            updated.stepCount != task.stepCount ||
            updated.message != task.message
        when {
            firstSeen -> replaceLocked(updated, EVENT_IN_PROGRESS)
            changed && !updated.status.terminal -> replaceLocked(updated, EVENT_PROGRESS)
        }
    }

    private fun applyTerminalLocked(task: ControlTask, snap: BackendSnapshot) {
        val outcome = snap.outcome
        val canConsume = task.status == ControlStatus.IN_PROGRESS || task.status == ControlStatus.CANCELLING
        if (outcome != null && canConsume && outcome.atMillis != lastOutcomeAt) {
            // 只消费「本轮任务跑起来之后产生的新终态」：上一轮残留的 outcome 不能算到新任务头上
            lastOutcomeAt = outcome.atMillis
            finishFromOutcomeLocked(task.taskId, outcome)
        } else if (task.status == ControlStatus.CANCELLING) {
            // 已请求停止且引擎已不在运行：无论有没有回执，都按已取消收尾
            finishLocked(task.taskId, ControlStatus.CANCELLED, output = task.output ?: "任务已取消")
        } else if (snap.phase == PHASE_ERROR && snap.task == task.prompt) {
            // 引擎在启动前就拒绝了（例如模型未配置）：state 落 ERROR 且没有 outcome
            finishLocked(task.taskId, ControlStatus.FAILED, error = snap.message.ifBlank { "任务启动失败" })
        }
    }

    private fun finishFromOutcomeLocked(taskId: String, outcome: BackendOutcome) {
        when (outcome.status) {
            OUTCOME_SUCCESS -> finishLocked(
                taskId,
                ControlStatus.COMPLETED,
                output = outcome.summary.ifBlank { "任务已完成" },
                steps = outcome.steps,
            )
            OUTCOME_ABORTED -> finishLocked(
                taskId,
                ControlStatus.CANCELLED,
                output = outcome.summary.ifBlank { "任务已取消" },
                steps = outcome.steps,
            )
            else -> finishLocked(
                taskId,
                ControlStatus.FAILED,
                error = outcome.summary.ifBlank { "任务失败" },
                steps = outcome.steps,
            )
        }
    }

    private fun finishLocked(
        taskId: String,
        status: ControlStatus,
        output: String? = null,
        error: String? = null,
        steps: Int? = null,
    ) {
        val task = tasks[taskId] ?: return
        if (task.status.terminal) return
        val updated = task.copy(
            status = status,
            output = output ?: task.output,
            error = error ?: task.error,
            stepCount = steps ?: task.stepCount,
            finishedAt = clock(),
        )
        val eventType = when (status) {
            ControlStatus.COMPLETED -> EVENT_COMPLETED
            ControlStatus.CANCELLED -> EVENT_CANCELLED
            else -> EVENT_FAILED
        }
        replaceLocked(updated, eventType)
        if (activeId == taskId) activeId = null
    }

    private fun replaceLocked(updated: ControlTask, eventType: String) {
        tasks[updated.taskId] = updated
        val event = ControlEvent(seq = ++seq, taskId = updated.taskId, type = eventType, at = clock(), task = updated)
        logs.getOrPut(updated.taskId) { mutableListOf() }.add(event)
        lock.notifyAll()
    }

    private fun startPollerLocked() {
        if (poller?.isAlive == true || closed) return
        poller = Thread({
            while (!closed) {
                runCatching { tick() }
                try {
                    Thread.sleep(pollIntervalMs)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, POLLER_THREAD).apply {
            isDaemon = true
            start()
        }
    }

    private fun nextBatch(taskId: String, cursor: Long): Pair<List<ControlEvent>, Boolean> {
        synchronized(lock) {
            val log = logs[taskId] ?: return emptyList<ControlEvent>() to true
            val batch = log.filter { it.seq > cursor }
            val terminal = tasks[taskId]?.status?.terminal == true
            if (batch.isEmpty() && !terminal) lock.wait(STREAM_WAIT_MS)
            return batch to terminal
        }
    }

    companion object {
        const val EVENT_CREATED = "task.created"
        const val EVENT_IN_PROGRESS = "task.in-progress"
        const val EVENT_PROGRESS = "task.progress"
        const val EVENT_CANCELLING = "task.cancelling"
        const val EVENT_COMPLETED = "task.completed"
        const val EVENT_FAILED = "task.failed"
        const val EVENT_CANCELLED = "task.cancelled"

        const val OUTCOME_SUCCESS = "success"
        const val OUTCOME_ABORTED = "aborted"

        private const val PHASE_ERROR = "error"
        private const val POLLER_THREAD = "agent-api-hub"
        private const val DEFAULT_POLL_INTERVAL_MS = 100L
        private const val DEFAULT_LIST_LIMIT = 50
        private const val STREAM_WAIT_MS = 1_000L
    }
}
