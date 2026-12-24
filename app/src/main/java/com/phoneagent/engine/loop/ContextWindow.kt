package com.phoneagent.engine.loop

import com.phoneagent.core.ai.ChatMessageDto

/**
 * 决策上下文窗口（P1 性能）：把「全量历史」收成「稳定前缀 + 最近 K 步执行反馈」。
 *
 * 历史里到底有什么（以 [AgentEngine] 与 [ExecutionPhase] 的写入点为准）：
 * - 开头的连续 system 消息（稳定前缀）；
 * - 每步执行后追加的反馈：user「执行了 X（原因）」+ assistant「动作结果 + 动作后页面变化」，
 *   以及失败回注、结构化纠错提示、看图追问结论、超预算提醒等。
 * 每步的页面上下文（当前页元素树 / 文档 / 记忆）只在当轮 user 消息里现拼现发，不进入历史。
 *
 * 全量保留的问题：反馈消息只增不减，长线任务里 prompt 随步数线性膨胀，每一步都在为前面
 * 所有步骤重复付 prefill、TTFT 与上传带宽；而「防忘事」实际靠的是当轮 user 消息里的
 * 「本任务已执行的操作」时间线（[StepTexts.opsTimeline]）、任务记忆与页面记忆，它们本就为
 * 「历史被压缩后仍能感知进度」而建。
 *
 * 口径（只做纯裁剪，不改写任何消息内容，不碰提示词契约）：
 * - 开头的连续 system 消息是稳定前缀，原样保留（利于 provider 前缀缓存）；
 * - 一步的起点 = 一条正文以「执行了 」开头的 user 消息（[ExecutionPhase] 的固定回注格式）；
 * - 历史步数不超过 [keepSteps] 时原样返回（追加式历史对前缀缓存最友好）；
 * - 超过时只保留最近 [keepSteps] 步，更早的整步丢弃；当前轮由调用方追加在最后。
 *
 * 找不到步起点标记（结构不符合预期）时同样原样返回，宁可多花 token 也不误删上下文。
 */
internal object ContextWindow {

    /** 一步执行反馈的起点标记：ExecutionPhase 每步执行后回注的 user 消息固定以它开头 */
    private const val STEP_BOUNDARY_PREFIX = "执行了 "

    /**
     * 窗口裁剪结果。
     *
     * @property messages 送模型的最终消息列表（前缀 + 保留步骤 + 当前轮）
     * @property totalSteps 历史里识别出的执行反馈步数（不含当前轮）
     * @property keptSteps 实际保留的历史步数
     * @property droppedMessages 被丢弃的旧消息条数（0 表示未裁剪）
     * @property charsBefore 裁剪前（含当前轮）的文本总字符数
     * @property charsAfter 裁剪后的文本总字符数
     */
    data class Result(
        val messages: List<ChatMessageDto>,
        val totalSteps: Int,
        val keptSteps: Int,
        val droppedMessages: Int,
        val charsBefore: Int,
        val charsAfter: Int,
    )

    /**
     * 按执行步裁剪历史并追加当前决策消息。
     *
     * @param history 本任务累积的对话历史（system 前缀 + 历次执行反馈）
     * @param current 本轮决策的 user 消息（尚未进入 history）
     * @param keepSteps 保留的最近执行反馈步数；<= 0 时不做裁剪
     */
    fun build(history: List<ChatMessageDto>, current: ChatMessageDto, keepSteps: Int): Result {
        val before = textChars(history) + textChars(listOf(current))
        if (keepSteps <= 0) {
            val out = history + current
            return Result(out, countSteps(history), countSteps(history), 0, before, before)
        }
        val prefixCount = history.indexOfFirst { it.role != "system" }
            .let { if (it < 0) history.size else it }
        val prefix = history.subList(0, prefixCount)
        val body = history.subList(prefixCount, history.size)
        val starts = body.indices.filter { isStepBoundary(body[it]) }
        // 无步起点标记（非标准历史）或未超窗口：原样返回
        if (starts.isEmpty() || starts.size <= keepSteps) {
            val out = history + current
            return Result(out, starts.size, starts.size, 0, before, before)
        }
        val keepFrom = starts[starts.size - keepSteps]
        val out = ArrayList<ChatMessageDto>(prefix.size + (body.size - keepFrom) + 1)
        out.addAll(prefix)
        out.addAll(body.subList(keepFrom, body.size))
        out.add(current)
        return Result(
            messages = out,
            totalSteps = starts.size,
            keptSteps = keepSteps,
            droppedMessages = keepFrom,
            charsBefore = before,
            charsAfter = textChars(out),
        )
    }

    /** 历史里的执行反馈步数（按「执行了 」起点计数，不含当前轮） */
    fun countSteps(history: List<ChatMessageDto>): Int = history.count { isStepBoundary(it) }

    /** 一条消息是否为「执行反馈步起点」：role=user 且正文以「执行了 」开头 */
    private fun isStepBoundary(m: ChatMessageDto): Boolean =
        m.role == "user" && m.content.any { it.type == "text" && it.text.orEmpty().startsWith(STEP_BOUNDARY_PREFIX) }

    /** 只统计文本片段：图片走单独的 image_url，不占这里的字符预算 */
    private fun textChars(list: List<ChatMessageDto>): Int =
        list.sumOf { m -> m.content.sumOf { it.text?.length ?: 0 } }
}
