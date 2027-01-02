package com.phoneagent.feature.agentapi

import com.phoneagent.domain.model.TaskStatus
import com.phoneagent.engine.AgentEngine
import java.util.Locale

/**
 * 把现有 AgentEngine 适配成协议层的 [AgentControlBackend]。
 *
 * 只读引擎的公开状态流（state / lastOutcome），不改动引擎任何行为：
 * 提交走 `start()`（引擎内部排队），取消走 `stop()`，状态由 [TaskHub] 轮询 snapshot 翻译。
 * 引擎按需惰性解析（[engineProvider]），只有真的来了 API 请求才构造整张对象图。
 */
class EngineControlBackend(private val engineProvider: () -> AgentEngine) : AgentControlBackend {

    override fun submit(prompt: String) {
        engineProvider().start(prompt)
    }

    override fun cancel() {
        engineProvider().stop()
    }

    override fun snapshot(): BackendSnapshot {
        val engine = engineProvider()
        val state = engine.state.value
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
                        TaskStatus.FAILED -> "failed"
                        TaskStatus.NOT_ACHIEVED -> "not_achieved"
                    },
                    summary = value.summary,
                    steps = value.steps,
                    atMillis = value.atMillis,
                )
            },
        )
    }
}
