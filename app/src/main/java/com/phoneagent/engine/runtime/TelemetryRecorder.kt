package com.phoneagent.engine.runtime

import android.content.Context
import com.phoneagent.core.log.AppLog
import com.phoneagent.data.store.AiMemoryUpsert
import com.phoneagent.data.store.MemoryStore
import com.phoneagent.domain.model.AgentLog
import com.phoneagent.engine.MemoryEvent
import com.phoneagent.engine.SayEvent
import com.phoneagent.engine.TaskSession
import com.phoneagent.domain.model.AgentIntent
import com.phoneagent.domain.model.AgentState
import com.phoneagent.engine.runtime.EngineLimits.LOCAL_DECISION_SOURCE
import com.phoneagent.engine.runtime.EngineLimits.MAX_CONVERSATION
import com.phoneagent.engine.runtime.EngineLimits.MAX_EXECUTION_HISTORY
import com.phoneagent.engine.runtime.EngineLimits.MAX_LOGS
import com.phoneagent.engine.runtime.EngineLimits.MAX_TASK_SESSIONS
import com.phoneagent.engine.runtime.EngineLimits.MAX_TRACE_TEXT
import com.phoneagent.engine.runtime.EngineLimits.MAX_TRACES
import kotlinx.coroutines.flow.update
import com.phoneagent.device.vision.StepTrace

/**
 * 引擎遥测记录器（重构批次 2）：指标聚合、每步决策调试轨迹、记忆/say 事件流、
 * 任务会话归档与调试记录磁盘持久化。从 AgentEngine 原样迁入，行为不变。
 */
internal class TelemetryRecorder(
    private val appContext: Context,
    private val memory: MemoryStore,
    private val store: EngineStore,
) {
    init {
        // 日志双轨修复：把非 engine 层（core/device/feature 等）经 AppLog 写 logcat 的日志
        // 也收进应用内环形缓冲（调试页可见）。复用 UiBridge.log 同款 append 形态与 MAX_LOGS
        // 环形上限；引擎多次重建（TelemetryRecorder 多次构造）时直接覆盖 sink 取最后实例，
        // 天然避免重复挂接。TAG 以 "[tag] " 前缀并入正文，日志归属信息不丢失。
        AppLog.sink = { level, tag, msg, tr ->
            val text = buildString {
                append("[").append(tag).append("] ").append(msg)
                if (tr != null) append('\n').append(android.util.Log.getStackTraceString(tr))
            }
            val lvl = when (level) {
                android.util.Log.WARN -> AgentLog.Level.WARN
                android.util.Log.ERROR -> AgentLog.Level.ERROR
                else -> AgentLog.Level.INFO
            }
            // 走原子追加：sink 会被 OkHttp/IO 线程与引擎协程同时调用，直接读改写会丢日志
            store.appendLog(
                AgentLog(
                    timestamp = System.currentTimeMillis(),
                    level = lvl,
                    message = text,
                    detail = null,
                    taskId = store.currentTaskId,
                    taskName = store.currentTaskName,
                )
            )
        }
    }

    fun recordMetrics(decision: com.phoneagent.core.ai.AiDecision) {
        val prev = store.metrics.value
        val requestCount = prev.requestCount + 1
        val latencySum = prev.avgLatencyMs * prev.requestCount + decision.elapsedMs
        val avgLatency = if (requestCount > 0) latencySum / requestCount else 0
        val tps = if (decision.elapsedMs > 0) decision.completionTokens.toDouble() / decision.elapsedMs * 1000.0 else 0.0
        store.metrics.value = prev.copy(
            totalTokens = prev.totalTokens + decision.totalTokens,
            promptTokens = prev.promptTokens + decision.promptTokens,
            completionTokens = prev.completionTokens + decision.completionTokens,
            lastLatencyMs = decision.elapsedMs,
            avgLatencyMs = avgLatency,
            tokensPerSec = tps,
            requestCount = requestCount,
        )
    }

    /** 观测性埋点：视觉环节单次耗时聚合（端侧3B/云端/本地识别 + 定位） */
    fun recordVisionMs(elapsedMs: Long) {
        val prev = store.metrics.value
        store.metrics.value = prev.copy(
            visionCount = prev.visionCount + 1,
            visionTotalMs = prev.visionTotalMs + elapsedMs,
        )
    }

    /** 观测性埋点：执行环节单次耗时聚合（无障碍点击/输入/滑动等） */
    fun recordExecMs(elapsedMs: Long) {
        val prev = store.metrics.value
        store.metrics.value = prev.copy(
            execCount = prev.execCount + 1,
            execTotalMs = prev.execTotalMs + elapsedMs,
        )
    }

    /**
     * 观测性埋点：单步墙钟（观察 + 决策 + 执行）。
     *
     * 与 [recordExecMs] 分开：动作执行本身往往只有几百毫秒，慢的是整步（决策往返、页面加载、等待）。
     * 两条平均耗时放在一起，才能区分"动作慢"和"这一步整体慢"。
     */
    fun recordStepMs(elapsedMs: Long, overBudget: Boolean) {
        val prev = store.metrics.value
        store.metrics.value = prev.copy(
            stepCount = prev.stepCount + 1,
            stepTotalMs = prev.stepTotalMs + elapsedMs,
            overBudgetSteps = prev.overBudgetSteps + if (overBudget) 1 else 0,
        )
    }

    /** P0 仪表：记录单步耗时结构化埋点（每步一条，随调试记录持久化与导出） */
    fun recordStepTiming(timing: com.phoneagent.device.vision.StepTiming) {
        store.appendTiming(timing)
    }

    /**
     * 观测性埋点：失败按交付状态分开计数。
     *
     * 「没送达」与「送达了但没生效」对应两种完全不同的修法（换通道 / 换策略），
     * 合成一个"失败数"就再也分不出来。成功步已有 totalSteps/execCount 覆盖，不重复记。
     *
     * 「已交付未确认」也有自己的桶（[EngineMetrics.unconfirmedCount]）：它连页面都没读到，
     * 折进上面任何一桶都会让那两个数字失去意义；而看不到它，就无法判断
     * 「读不到页面」这条路径在真机上是在变好还是变坏。
     */
    fun recordDelivery(delivery: com.phoneagent.engine.execution.Delivery) {
        val prev = store.metrics.value
        val next = when (delivery) {
            com.phoneagent.engine.execution.Delivery.NOT_DELIVERED ->
                prev.copy(notDeliveredCount = prev.notDeliveredCount + 1)
            com.phoneagent.engine.execution.Delivery.DELIVERED_NO_EFFECT ->
                prev.copy(noEffectCount = prev.noEffectCount + 1)
            com.phoneagent.engine.execution.Delivery.DELIVERED_UNCONFIRMED ->
                prev.copy(unconfirmedCount = prev.unconfirmedCount + 1)
            com.phoneagent.engine.execution.Delivery.EFFECTIVE -> prev
        }
        store.metrics.value = next
    }

    fun recordStepTrace(
        step: Int,
        sent: String,
        decision: com.phoneagent.core.ai.AiDecision,
        visionSource: String,
        visionModel: String,
        visionDescription: String,
        screenshot: android.graphics.Bitmap?,
        /** 需要脱敏时由调用方给出的替代正文；null = 用模型原文 */
        receivedTextOverride: String? = null,
    ) {
        // 追加与裁剪在同一次 CAS 内完成：两步写会并发突破上限、并可能丢掉另一线程刚写入的轨迹
        store.appendTrace(
            com.phoneagent.device.vision.StepTrace(
                taskId = store.currentTaskId,
                taskName = store.currentTaskName,
                step = step,
                sentText = clampTraceText(sent),
                receivedText = clampTraceText(receivedTextOverride ?: decision.rawContent),
                promptTokens = decision.promptTokens,
                completionTokens = decision.completionTokens,
                totalTokens = decision.totalTokens,
                latencyMs = decision.elapsedMs,
                visionSource = visionSource,
                visionModel = visionModel,
                visionDescription = visionDescription,
                thinking = decision.thinking,
                // 截图入内存前缩略化（≤360px），配合 traces 数量上限，避免多步全分辨率截图长期驻留导致 OOM 闪退
                screenshot = com.phoneagent.data.store.DebugRecordsStore.thumb(screenshot),
            )
        )
    }

    /**
     * 轨迹正文限长：超长时保留头部并显式标注截断，避免长线任务里每步整页 prompt
     * 在内存与调试落盘里各存一份。
     */
    private fun clampTraceText(text: String): String =
        if (text.length <= MAX_TRACE_TEXT) text else text.take(MAX_TRACE_TEXT) + "…（已截断）"

    /**
     * 端侧（本地）决策的步骤留档。
     *
     * 为什么必须留档：Agent 页任务流以 trace 为骨架（AgentTimelineMapper.buildRuns），
     * 端侧决策走的是 `localDecision.decide()` 直通分支、不经过 cloudDecide，
     * 若不在决策处补一条 trace，这一步在界面上完全不可见——用户的体感是"AI 没动，页面自己变了"。
     *
     * 与云端留档的差异：没有发给模型的上下文、没有 token 与延迟，用 [LOCAL_DECISION_SOURCE] 标注来源。
     */
    fun recordLocalStepTrace(step: Int, intent: AgentIntent) {
        // 端侧轨迹同样会落盘：输入类意图的正文只记位数，不记原文（密码可能就在里面）
        val recorded = com.phoneagent.engine.execution.SensitiveInput.redactIntent(intent)
        store.appendTrace(
            com.phoneagent.device.vision.StepTrace(
                taskId = store.currentTaskId,
                taskName = store.currentTaskName,
                step = step,
                sentText = "",
                receivedText = recorded.toString(),
                promptTokens = 0,
                completionTokens = 0,
                totalTokens = 0,
                latencyMs = 0,
                // 复用"视觉来源"字段标注决策来源，便于在调试页区分端侧/云端
                visionSource = LOCAL_DECISION_SOURCE,
                visionModel = "",
                visionDescription = "",
                thinking = false,
            )
        )
    }

    /** 记忆写入事件入流（内存态，供 Agent 页实时插卡；环形保留最近 N 条） */
    fun emitMemoryEvent(upsert: AiMemoryUpsert, runKey: String, step: Int) {
        val event = MemoryEvent(
            id = upsert.entry.id,
            content = upsert.entry.content,
            category = upsert.entry.category,
            updated = upsert is AiMemoryUpsert.Updated,
            runKey = runKey,
            step = step,
            createdAt = System.currentTimeMillis(),
        )
        store.appendMemoryEvent(event)
        // 同步挂到本次任务会话上：新任务开始会清空 memoryEvents，旧任务的记忆卡片
        // 若不在此刻归到会话里，切回旧任务时就再也看不到了
        updateTaskSession(runKey.removePrefix("r").toLongOrNull() ?: return) { cur ->
            cur.copy(memoryEvents = cur.memoryEvents + event)
        }
    }

    /** AI 说话事件入流（内存态，供 Agent 页实时出气泡；环形保留最近 N 条） */
    fun emitSayEvent(text: String, runKey: String, step: Int) {
        val event = SayEvent(
            id = store.saySeq.incrementAndGet(),
            text = text,
            runKey = runKey,
            step = step,
            createdAt = System.currentTimeMillis(),
        )
        store.appendSayEvent(event)
    }

    // ==================== 任务会话归档（Agent 页侧边栏） ====================

    /** 任务开始：插入一条「进行中」会话，最新在前 */
    fun startTaskSession(session: TaskSession) {
        store.taskSessions.update { prev ->
            val next = listOf(session) + prev.filterNot { it.taskId == session.taskId }
            if (next.size > MAX_TASK_SESSIONS) next.take(MAX_TASK_SESSIONS) else next
        }
    }

    /**
     * 任务结束：按 taskId 就地收尾会话。
     *
     * 必须按 taskId 而非"当前任务"归属：`stop()` 取消协程后 finally 是异步执行的，
     * 用户若立刻发起新任务，旧任务的收尾会把新任务的会话误标成已结束。
     */
    fun settleTaskSession(taskId: Long, cancelled: Boolean) {
        val phase = store.state.value.phase
        val status = when {
            phase == AgentState.Phase.DONE -> TaskSession.Status.DONE
            cancelled -> TaskSession.Status.ABORTED
            else -> TaskSession.Status.FAILED
        }
        val records = store.executionHistory.value.filter { it.taskId == taskId }
        updateTaskSession(taskId) { cur ->
            cur.copy(
                endedAt = System.currentTimeMillis(),
                status = status,
                summary = store.state.value.message.orEmpty(),
                steps = maxOf(cur.steps, records.size),
                okSteps = maxOf(cur.okSteps, records.count { it.isConfirmed }),
            )
        }
        persistDebug()
    }

    /** 读取一条会话（不存在返回 null）；供任务收尾时的云端反馈取快照 */
    fun taskSession(taskId: Long): TaskSession? =
        store.taskSessions.value.firstOrNull { it.taskId == taskId }

    /** 就地改写一条会话（不存在则忽略） */
    fun updateTaskSession(taskId: Long, transform: (TaskSession) -> TaskSession) {
        // CAS 内匹配并改写：收尾（settleTaskSession）与记忆事件挂载（emitMemoryEvent）
        // 可能来自不同线程，读改写会丢掉另一方的更新
        store.taskSessions.update { current ->
            val idx = current.indexOfFirst { it.taskId == taskId }
            if (idx < 0) current else current.toMutableList().also { it[idx] = transform(it[idx]) }
        }
    }

    /** 回载/清空会话归档（由持久化层调用） */
    fun replaceTaskSessions(list: List<TaskSession>) {
        store.taskSessions.value = list.take(MAX_TASK_SESSIONS)
    }

    /** 撤销一条刚写入的记忆：删库 + 从事件流移除（卡片随之消失） */
    suspend fun dismissMemoryEvent(id: Long) {
        runCatching { memory.deleteAiMemory(id) }
        // 同样走 CAS：撤销期间可能正有新的记忆事件被追加，读改写会把它一起抹掉
        store.memoryEvents.update { cur -> cur.filterNot { it.id == id } }
        store.memoryRawCache = null
    }

    /** 把当前的日志/轨迹/执行历史/对话（含任务会话归档）持久化到磁盘（重启后 Debug 页/侧边栏回载查看） */
    fun persistDebug() {
        runCatching {
            com.phoneagent.data.store.DebugRecordsStore.save(
                appContext, store.logs.value, store.traces.value, store.executionHistory.value, store.conversation.value,
                store.taskSessions.value, store.timings.value,
            )
        }
    }

    /**
     * 回载上次的调试记录：日志/轨迹（含截图缩略图）/执行历史/对话，实现持久化。
     *
     * **允许在引擎构造完成后异步调用**（见 AgentEngine.init）：那时界面已经开始接收新日志，
     * 因此这里一律按「旧存档在前、新数据在后」合并，而不是整体覆盖——否则回载完成的一瞬间
     * 会把启动后刚产生的日志/会话冲掉。
     */
    fun loadPersistedDebug() {
        com.phoneagent.core.perf.StartupTrace.span("调试记录磁盘回载") {
            runCatching {
                val p = com.phoneagent.data.store.DebugRecordsStore.load(appContext) ?: return@runCatching
                // 回载期间界面可能已经在写入新数据：用 update 在最新值上合并，
                // 直接覆盖会把启动后刚产生的日志/轨迹冲掉
                store.logs.update { cur -> mergeCapped(p.logs, cur, MAX_LOGS) }
                store.traces.update { cur -> mergeCapped(p.traces, cur, MAX_TRACES) }
                store.timings.update { cur -> mergeCapped(p.timings, cur, MAX_TRACES) }
                store.executionHistory.update { cur -> mergeCapped(p.history, cur, MAX_EXECUTION_HISTORY) }
                store.conversation.update { cur -> mergeCapped(p.conversation, cur, MAX_CONVERSATION) }
                // 存档里还挂着「进行中」的，说明上次是没走完收尾就被杀进程了，回载时直接判为已中断，
                // 否则侧边栏会永远显示一个不会结束的任务。
                // 同一 taskId 以内存中的为准（本次启动后新产生的会话优先）。
                val restored = p.sessions.map {
                    if (it.status == TaskSession.Status.RUNNING) {
                        it.copy(status = TaskSession.Status.ABORTED, summary = it.summary.ifBlank { "应用重启，任务已中断" })
                    } else {
                        it
                    }
                }
                val merged = LinkedHashMap<Long, TaskSession>()
                restored.forEach { merged[it.taskId] = it }
                store.taskSessions.value.forEach { merged[it.taskId] = it }
                store.taskSessions.value = merged.values.sortedByDescending { it.startedAt }.take(MAX_TASK_SESSIONS)
            }
        }
    }

    /** 旧数据在前、新数据在后，超出上限时丢最早的 */
    private fun <T> mergeCapped(old: List<T>, new: List<T>, cap: Int): List<T> {
        if (old.isEmpty()) return new
        if (new.isEmpty()) return if (old.size > cap) old.takeLast(cap) else old
        val merged = old + new
        return if (merged.size > cap) merged.takeLast(cap) else merged
    }
}
