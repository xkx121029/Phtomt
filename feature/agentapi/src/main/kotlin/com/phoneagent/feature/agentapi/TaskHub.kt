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
 *    只在后端空闲时提交（引擎可能正被用户在手机上手动发起的任务占用，不抢跑，等它让出）。
 * 3. 轮询后端快照，把引擎的 running / phase / stepCount / outcome 翻译成任务状态与事件。
 *    轮询线程在「无活动任务且队列为空」时自行退出，下次提交再拉起，空闲时不常驻唤醒。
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

    /** 已交给 [AgentControlBackend.submit] 的任务 id：未提交的 created 任务取消时不必打扰后端 */
    private val submitted = HashSet<String>()
    private var activeId: String? = null
    private var seq = 0L
    private var lastOutcomeAt = 0L
    private var poller: Thread? = null

    @Volatile
    private var closed = false

    /** 提交任务：登记为 created；空闲且后端也空闲则立即派发，否则排队等前一个任务终态 */
    fun submit(prompt: String, sessionId: String? = null): ControlTask {
        val id = idGenerator()
        var becameActive = false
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
                becameActive = true
            } else {
                queue.addLast(id)
            }
            startPollerLocked()
            tasks.getValue(id)
        }
        // 后端空闲时当场派发（不等轮询线程首个 tick）；后端正忙则交给轮询线程等它空闲
        if (becameActive) dispatchIfIdle(id)
        return snapshot
    }

    /** 后端空闲才把 created 任务交给后端；引擎正被别的（用户手动发起的）任务占用时保持 created 等待 */
    private fun dispatchIfIdle(taskId: String) {
        // 快照读取失败按「忙」处理，留给轮询线程重试，不让异常冒到 submit 调用方
        val busy = runCatching { backend.snapshot().running }.getOrDefault(true)
        if (!busy) {
            val prompt = synchronized(lock) {
                val task = tasks[taskId]
                val ready = task != null && task.status == ControlStatus.CREATED &&
                    taskId !in submitted && activeId == taskId
                if (ready) {
                    submitted += taskId
                    task?.prompt
                } else {
                    null
                }
            }
            if (prompt != null) dispatch(taskId, prompt)
        }
    }

    /**
     * 取消任务：
     * - 排队中的任务、以及尚未提交给后端的任务直接作废（不会派发给后端）；
     * - 已提交给后端的执行中任务先置 cancelling 并通知后端停止，等后端回执后落 cancelled。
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
                task.status == ControlStatus.CREATED && taskId !in submitted -> {
                    // 还没交给后端（首个 tick 未到 / 正在等引擎空闲）：直接作废，不打扰后端
                    finishLocked(taskId, ControlStatus.CANCELLED, output = "任务已取消")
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
                if (!onEvent(event)) {
                    done = true
                    break
                }
            }
            // 终态即收尾：历史已全部回放（或 after 已追平、或任务不存在）时批次为空也要退出，
            // 否则会在「空批次 + terminal」上空转。
            if (terminal) done = true
        }
    }

    /** 停止轮询线程并唤醒所有等待者（进程退出 / 测试清理用） */
    fun close() {
        closed = true
        poller?.interrupt()
        synchronized(lock) { lock.notifyAll() }
    }

    /** 推进一次状态机（也可在测试里直接驱动） */
    fun tick() {
        tickOnce()
    }

    /** 推进一次并返回轮询线程是否应继续运行（无活动任务且队列为空 → false） */
    private fun tickOnce(): Boolean {
        val snap = backend.snapshot()
        var toDispatch: Pair<String, String>? = null
        val keepRunning = synchronized(lock) {
            if (activeId == null) popNextLocked()
            val current = activeId
            val task = current?.let { tasks[it] }
            if (current == null || task == null) {
                // 空闲：在同一把锁内登记轮询线程退出，避免与 submit 的「已存活」判定错开导致漏唤醒
                if (poller === Thread.currentThread()) poller = null
                activeId = null
                false
            } else {
                if (task.status == ControlStatus.CREATED && current !in submitted) {
                    // 后端空闲才派发；引擎正被别的（用户手动发起的）任务占用时保持 created 等待
                    if (!snap.running) {
                        submitted += current
                        toDispatch = current to task.prompt
                    }
                } else {
                    advanceLocked(current, snap)
                }
                true
            }
        }
        toDispatch?.let { (taskId, prompt) -> dispatch(taskId, prompt) }
        return keepRunning
    }

    private fun dispatch(taskId: String, prompt: String) {
        val failure = runCatching { backend.submit(prompt) }.exceptionOrNull()
        if (failure != null) {
            synchronized(lock) {
                submitted.remove(taskId)
                if (tasks[taskId]?.status == ControlStatus.CANCELLING) {
                    finishLocked(taskId, ControlStatus.CANCELLED, output = "任务已取消")
                } else {
                    finishLocked(taskId, ControlStatus.FAILED, error = "后端拒绝任务：${failure.message ?: "未知错误"}")
                }
            }
            return
        }
        // 提交期间被取消：cancel() 早先那次 backend.cancel() 落在任务启动前等于空操作，这里补一次
        val cancelledWhileSubmitting = synchronized(lock) {
            val status = tasks[taskId]?.status
            status == ControlStatus.CANCELLING || status == ControlStatus.CANCELLED
        }
        if (cancelledWhileSubmitting) runCatching { backend.cancel() }
    }

    private fun popNextLocked() {
        val next = queue.removeFirstOrNull() ?: return
        activeId = next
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
        // 未观测到 running 的任务（例如引擎走纯对话直答、或极快结束）也允许消费「任务创建之后产生的」新终态
        val canConsume = task.status == ControlStatus.IN_PROGRESS ||
            task.status == ControlStatus.CANCELLING ||
            (task.status == ControlStatus.CREATED && outcome != null && outcome.atMillis > task.createdAt)
        // 归属校验：快照里的 task 必须就是本任务，避免把别的（用户手动发起的）任务的终态算到本任务头上
        if (outcome != null && snap.task == task.prompt && canConsume && outcome.atMillis != lastOutcomeAt) {
            // 只消费「本轮任务跑起来之后产生的新终态」：上一轮残留的 outcome 不能算到新任务头上
            lastOutcomeAt = outcome.atMillis
            finishFromOutcomeLocked(task.taskId, outcome)
        } else if (task.status == ControlStatus.CANCELLING) {
            // 已请求停止且引擎已不在运行：无论有没有回执，都按已取消收尾
            finishLocked(task.taskId, ControlStatus.CANCELLED, output = task.output ?: "任务已取消")
        } else if (snap.phase == PHASE_ERROR && snap.task == task.prompt && freshState(task, snap)) {
            // 引擎在启动前就拒绝了（例如模型未配置）：state 落 ERROR 且没有 outcome；
            // 只认任务创建之后产生的错误快照，上一轮残留的 ERROR 不能误伤同文本的新任务
            finishLocked(task.taskId, ControlStatus.FAILED, error = snap.message.ifBlank { "任务启动失败" })
        }
    }

    /** 快照里的错误状态是否产生于本任务创建之后（stateChangedAt = 0 表示后端未提供时间，不做校验） */
    private fun freshState(task: ControlTask, snap: BackendSnapshot): Boolean =
        snap.stateChangedAt == 0L || snap.stateChangedAt > task.createdAt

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
        submitted.remove(taskId)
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
                val keepRunning = runCatching { tickOnce() }.getOrDefault(true)
                if (!keepRunning) break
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
