package com.phoneagent.feature.agentapi

/**
 * 后端一次终态回执（由引擎显式给出，不从文案猜成败）。
 *
 * [status] 取值：`success` / `failed` / `aborted` / `not_achieved`；
 * [atMillis] 是这次终态的产生时刻，用于区分「上一轮的旧终态」与「本轮的新终态」。
 */
data class BackendOutcome(
    val status: String,
    val summary: String,
    val steps: Int,
    val atMillis: Long,
)

/**
 * 后端一次状态快照。实现方须保证线程安全、可高频轮询（[TaskHub] 默认每 100ms 读一次）。
 */
data class BackendSnapshot(
    val running: Boolean = false,
    /** 引擎当前（或最近一次）任务的完整原文，用于把快照归属到具体任务 */
    val task: String = "",
    val phase: String = "idle",
    val message: String = "",
    val stepCount: Int = 0,
    val outcome: BackendOutcome? = null,
    /**
     * 最近一次引擎状态变化被观测到的时刻（毫秒）。
     *
     * 用于判断 phase = error 的快照是不是「本次任务提交之后才产生的」——上一轮残留的
     * ERROR 状态不能拿来误判同文本的新任务。0 表示实现方未提供（不做时间校验）。
     */
    val stateChangedAt: Long = 0L,
)

/**
 * 手机控制后端：把「提交 / 取消 / 读快照」三个动作抽象出来，协议层不依赖 AgentEngine。
 * Android 侧实现见 :app 的 EngineControlBackend；单测用内存假后端。
 */
interface AgentControlBackend {
    /** 提交任务（应尽快返回，执行是异步的） */
    fun submit(prompt: String)

    /** 请求停止当前任务 */
    fun cancel()

    /** 读取当前状态快照 */
    fun snapshot(): BackendSnapshot
}
