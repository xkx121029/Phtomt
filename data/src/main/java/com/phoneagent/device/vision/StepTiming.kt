package com.phoneagent.device.vision

/**
 * 单步性能埋点（P0 仪表）：每步一条结构化记录，落 [com.phoneagent.data.store.DebugRecordsStore] 并随调试记录导出。
 *
 * 字段口径对应 docs/happy-phone-agent-realtime-refactor.md 第 2/5 节：
 * 把一个回合拆成观察 / 决策 / 转译 / 执行 / 稳定等待几段，供 P50/P90 统计与改造项排序。
 * 所有耗时为毫秒；无法测得的项保持 0（首 token 未知为 -1）。
 */
data class StepTiming(
    val taskId: Long = -1,
    val taskName: String? = null,
    val step: Int = 0,
    /** 观察阶段总耗时（读屏 + 标注 + 截图） */
    val observeMs: Long = 0,
    /** 读屏耗时 */
    val captureMs: Long = 0,
    /** 标注 / 语义回填 / 截图决策耗时 */
    val preprocessMs: Long = 0,
    /** 决策阶段总耗时（端侧或云端） */
    val decisionMs: Long = 0,
    /** 请求发出 → 首个可用结构字段；未知（端侧决策 / 超时 / 非流式）为 -1 */
    val firstTokenMs: Long = -1,
    /** 转译耗时（意图 → 动作） */
    val translateMs: Long = 0,
    /** 执行耗时（含验证与重试） */
    val executeMs: Long = 0,
    /** 动作后稳定等待耗时 */
    val settleMs: Long = 0,
    /** 单步总耗时 */
    val totalMs: Long = 0,
    /** 本步被回退重试的次数（StepOutcome.Retry 路径为 1） */
    val retryCount: Int = 0,
    /** 本步意图是否来自端侧决策 */
    val localDecision: Boolean = false,
    /** 视觉来源标签（端侧3B / 云端 / 本地OCR / 主模型直读 / 无） */
    val visionSource: String = "",
    /** 重试/失败归因（空 = 无；"decision_exception" = 网络/决策异常走 Retry 不计步） */
    val retryReason: String = "",
    /** 模型输出无法解析为标准意图并落到 give_up 兜底（与网络异常重试区分统计） */
    val parseFailed: Boolean = false,
    /** 动作后静默窗口等待超时（观察总线 unstable=true） */
    val settleUnstable: Boolean = false,
)
