package com.phoneagent.feature.agentapi

import com.phoneagent.domain.model.AgentState
import com.phoneagent.domain.model.TaskStatus
import com.phoneagent.engine.AgentEngine
import com.phoneagent.engine.ChatCompletion
import java.util.Locale

/**
 * 把现有 AgentEngine 适配成协议层的 [AgentControlBackend]。
 *
 * 只读引擎的公开状态流（state / lastOutcome / lastChatCompletion），不改动引擎执行行为：
 * 提交走 `start()`（引擎内部排队），取消走 `stop()`，状态由 [TaskHub] 轮询 snapshot 翻译。
 * 引擎按需惰性解析（[engineProvider]），只有真的来了 API 请求才构造整张对象图。
 */
class EngineControlBackend(private val engineProvider: () -> AgentEngine) : AgentControlBackend {

    /** 最近一次提交给引擎的提示词：用于判断「引擎正在跑的到底是不是我们的任务」 */
    @Volatile
    private var lastSubmittedPrompt: String = ""

    /**
     * 取消时引擎正在跑别的任务（例如用户在手机上手动发起的）→ 不能直接 stop() 误伤，
     * 先记下来，等引擎让出、真的开始跑我们的任务时再补停（见 [snapshot]）。
     */
    @Volatile
    private var cancelWhenRunning = false

    /** 最近一次观测到的引擎状态实例与观测时刻：state 每次写入都会换新实例，据此给错误快照定时间 */
    private var lastState: AgentState? = null
    private var stateChangedAt: Long = 0L

    override fun submit(prompt: String) {
        lastSubmittedPrompt = prompt
        cancelWhenRunning = false
        engineProvider().start(prompt)
    }

    override fun cancel() {
        val engine = engineProvider()
        val state = engine.state.value
        if (state.isRunning && state.task != lastSubmittedPrompt) {
            // 引擎在跑别的任务：不抢停，等它让出后由 snapshot 补停
            cancelWhenRunning = true
            return
        }
        engine.stop()
    }

    @Synchronized
    override fun snapshot(): BackendSnapshot {
        val engine = engineProvider()
        val state = engine.state.value
        val now = System.currentTimeMillis()
        if (state !== lastState) {
            lastState = state
            stateChangedAt = now
        }
        if (cancelWhenRunning && state.isRunning && state.task == lastSubmittedPrompt) {
            // 之前取消时引擎在跑别的任务，现在终于轮到我们这条（残留在引擎队列里的）任务了：立刻停掉
            cancelWhenRunning = false
            runCatching { engine.stop() }
        }
        val chat = engine.lastChatCompletion.value
        if (chat != null && !state.isRunning && chat.atMillis > stateChangedAt) {
            // 纯对话直答不走 ReAct 主循环（不写 state / lastOutcome），单独用完成记录收尾
            return BackendSnapshot(
                running = false,
                task = chat.task,
                phase = PHASE_DONE,
                outcome = BackendOutcome(
                    status = chatOutcomeStatus(chat),
                    summary = chatOutcomeSummary(chat),
                    steps = 0,
                    atMillis = chat.atMillis,
                ),
                stateChangedAt = stateChangedAt,
            )
        }
        val outcome = engine.lastOutcome.value
        return BackendSnapshot(
            running = state.isRunning,
            task = state.task,
            phase = state.phase.name.lowercase(Locale.ROOT),
            message = state.message,
            stepCount = state.stepCount,
            outcome = outcome?.let { value ->
                BackendOutcome(
                    status = when (value.status) {
                        TaskStatus.SUCCESS -> TaskHub.OUTCOME_SUCCESS
                        TaskStatus.ABORTED -> TaskHub.OUTCOME_ABORTED
                        TaskStatus.FAILED -> OUTCOME_FAILED
                        TaskStatus.NOT_ACHIEVED -> OUTCOME_NOT_ACHIEVED
                    },
                    summary = value.summary,
                    steps = value.steps,
                    atMillis = value.atMillis,
                )
            },
            stateChangedAt = stateChangedAt,
        )
    }

    private fun chatOutcomeStatus(chat: ChatCompletion): String = when {
        chat.aborted -> TaskHub.OUTCOME_ABORTED
        chat.answer.isNotBlank() -> TaskHub.OUTCOME_SUCCESS
        else -> OUTCOME_FAILED
    }

    private fun chatOutcomeSummary(chat: ChatCompletion): String = when {
        chat.aborted -> "已按你的要求停止任务"
        chat.answer.isNotBlank() -> chat.answer
        else -> "对话直答没有返回内容"
    }

    companion object {
        private const val PHASE_DONE = "done"
        private const val OUTCOME_FAILED = "failed"
        private const val OUTCOME_NOT_ACHIEVED = "not_achieved"
    }
}
