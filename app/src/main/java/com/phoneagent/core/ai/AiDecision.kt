package com.phoneagent.core.ai

import com.phoneagent.domain.model.AgentIntent

/**
 * AI 一次决策的结果：意图 + 性能指标。
 * AI 输出的是"意图"（做什么），具体执行命令由端侧转译层依据授权模式生成。
 */
data class AiDecision(
    val action: AgentIntent,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val totalTokens: Int = 0,
    /** 本次请求耗时（毫秒） */
    val elapsedMs: Long = 0,
    /** 请求发出 → 首个流式增量（TTFT，毫秒）；非流式/未观测到为 -1 */
    val firstTokenMs: Long = -1,
    /** 模型原始输出正文（供调试日志展示完整响应） */
    val rawContent: String = "",
    /** 本次是否产出思考内容（reasoning_content 非空，用于调试页标记想了哪一步） */
    val thinking: Boolean = false,
    /** 模型输出是否解析失败并落到 give_up 兜底（与网络异常重试分开统计） */
    val parseFailed: Boolean = false,
)