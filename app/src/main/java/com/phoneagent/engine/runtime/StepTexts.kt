package com.phoneagent.engine.runtime

import com.phoneagent.data.store.TaskMemoryEntry
import com.phoneagent.domain.model.ActionType
import com.phoneagent.domain.model.AgentAction
import com.phoneagent.domain.model.StepRecord
import com.phoneagent.engine.PromptLang
import com.phoneagent.engine.execution.VerifyRules

/**
 * 每轮决策上下文里的「文本拼装」纯函数（无 Android / 无协程依赖，可单测）。
 *
 * 这些文本直接进入提示词，改一个字都可能改变模型行为，因此从 AgentEngine 的
 * 三千行主类里下沉出来：拼装规则集中一处、可被单测钉住，主类只负责取数。
 */
internal object StepTexts {

    /**
     * 上一步执行结果文本（✅/⚠️/❌），供决策 Prompt 使用。
     *
     * 三种结论各有自己的句子，**不共用一句「未生效」**：
     * - ✅ 已确认成功：拿到了页面级证据；
     * - ⚠️ 已交付但未确认（读不到页面）：动作发出去了，我们没看见页面，不能下结论；
     * - ❌ 已交付但未见生效：页面读得到，就是没有预期变化；
     * - ❌ 未生效：压根没交付（通道不可用 / 路径已判定不通）。
     *
     * 必须跟随提示词语言：英文提示词的三态段写作 verified / delivered but unconfirmed /
     * delivered but no visible change，若这里仍回中文，模型得自己做一次中英映射，等于人为制造歧义。
     */
    // 结论 × 语言两轴分档，逐条直写最贴近文案表；拆成小函数只会让"哪句对哪档"分散到几处
    @Suppress("CyclomaticComplexMethod")
    fun lastStepResult(history: List<StepRecord>, lang: PromptLang): String {
        val last = history.lastOrNull() ?: return ""
        val action = last.action?.run { "${type}${reason?.let { "($it)" } ?: ""}" } ?: "-"
        // detail 是执行层给出的「为什么成/不成」（如「回读 40%，期望 50%」）。
        // 只回注 type(reason) 时模型看不到失败原因，下一轮只能瞎试；这里原样带上。
        val detail = last.detail.trim()
        val fact = if (detail.isEmpty()) action else "$action；结果：$detail"
        val cn = lang == PromptLang.CN
        return when {
            last.isConfirmed -> if (cn) "✅ 已确认成功: $fact" else "✅ verified: $fact"
            last.verificationResult == VerifyRules.STATUS_NO_EFFECT ->
                if (cn) "❌ 已交付但未见生效（页面已读到，没有出现预期变化）: $fact"
                else "❌ delivered but no visible change: $fact"
            last.verificationResult == VerifyRules.STATUS_FAILED ->
                if (cn) "❌ 未生效: $fact" else "❌ failed: $fact"
            else -> if (cn) "⚠️ 已交付但未确认（读不到页面，既没确认也没否定）: $fact"
            else "⚠️ delivered but unconfirmed (page unreadable): $fact"
        }
    }

    /**
     * 本任务已执行操作的时间线（一行一步），注入每轮决策上下文。
     *
     * 对话历史已全量发送，这段是给模型一份**结构化、可扫读**的操作台账：
     * 前面点过什么、填过什么、哪条路已经证明走不通，一眼能看到，不必在长对话里翻找。
     *
     * 口径：
     * - 只取本任务（[taskId]）的记录；同一步因重试落了多条时取最后一条（最终结论）；
     * - 跳过 wait：纯等待不是决策，写进时间线只会挤占篇幅；
     * - 不做步数与长度截断：宁可长一点，也不能让模型看不到早期操作。
     */
    fun opsTimeline(
        history: List<StepRecord>,
        taskId: Long,
        lang: PromptLang,
    ): String {
        val perStep = history
            .filter { it.taskId == taskId }
            .filter { (ActionType.ALIAS[it.action?.type] ?: it.action?.type) != ActionType.WAIT }
            .groupBy { it.step }
            .map { it.value.last() }
        if (perStep.isEmpty()) return ""
        val cn = lang == PromptLang.CN
        val sb = StringBuilder()
        sb.append(
            if (cn) {
                "\n\n## 本任务已执行的操作（按执行顺序，最新在最后；不要重复已成功的步骤，也不要重复已验证无效的做法）"
            } else {
                "\n\n## Operations already performed in this task " +
                    "(in order, newest last; do not repeat succeeded steps or methods already proven ineffective)"
            },
        )
        perStep.forEach { r ->
            sb.append('\n').append(r.step).append(". ")
                .append(actionBrief(r.action, cn)).append(' ').append(statusMark(r))
        }
        return sb.toString()
    }

    /** 一步动作的紧凑描述：动作类型 + 作用对象/载荷，供时间线使用（不是给用户看的长文案） */
    private fun actionBrief(action: AgentAction?, cn: Boolean): String {
        if (action == null) return "-"
        val type = action.type
        val payload = when (type) {
            ActionType.TYPE_TEXT -> action.text
            ActionType.LAUNCH, ActionType.OPEN ->
                action.app ?: action.packageName ?: action.uri ?: action.target?.value
            ActionType.SHELL -> action.command
            ActionType.SWIPE, ActionType.SWIPE_UP, ActionType.SWIPE_DOWN, ActionType.SWIPE_LEFT,
            ActionType.SWIPE_RIGHT -> action.direction
            ActionType.KEY, ActionType.BACK, ActionType.HOME, ActionType.RECENTS -> action.keycode
            in TARGET_BRIEF_TYPES -> action.target?.value ?: action.text ?: action.args?.get("target")
            in PAYLOAD_BRIEF_TYPES -> action.summary ?: action.text
            else -> action.target?.value ?: action.text ?: action.summary
        }
        // 只把换行压成空格保证「一行一步」，内容本身不截断
        val clean = payload?.trim()?.replace('\n', ' ')
        if (clean.isNullOrEmpty()) return type
        return if (cn) "$type「$clean」" else "$type \"$clean\""
    }

    /** 一句结论符号：只回符号不回细节，细节在前面的「上一步结果」里 */
    private fun statusMark(r: StepRecord): String = when {
        r.isConfirmed -> "✅"
        r.verificationResult == VerifyRules.STATUS_NO_EFFECT -> "❌"
        r.verificationResult == VerifyRules.STATUS_FAILED -> "❌"
        else -> "⚠️"
    }

    /** 时间线里取「作用对象」的动作：屏幕上点了/滑到的是哪个控件 */
    private val TARGET_BRIEF_TYPES = setOf(
        ActionType.CLICK, ActionType.TAP, ActionType.LONG_CLICK, ActionType.LONG_PRESS,
        ActionType.SCROLL_TO, ActionType.A11Y_CALL,
    )

    /** 时间线里取「载荷摘要」的动作：本身不操作界面，结论比作用对象更有信息量 */
    private val PAYLOAD_BRIEF_TYPES = setOf(
        ActionType.SAY, ActionType.REMEMBER, ActionType.WRITE_DOC, ActionType.DEVICE_QUERY,
        ActionType.MCP_CALL,
    )

    /** 渲染任务记忆，注入每轮决策上下文（目标与用户要求是固定部分，进度是滚动的） */
    fun taskMemory(mem: TaskMemoryEntry?, completedSteps: Int, totalPlannedSteps: Int): String {
        if (mem == null) return ""
        val sb = StringBuilder()
        sb.append("\n## 任务记忆（本次任务的既定目标与用户要求，全程不可偏离）")
        sb.append("\n目标：${mem.goal}")
        if (mem.requirements.isNotEmpty()) {
            sb.append("\n用户要求：")
            mem.requirements.forEachIndexed { i, r -> sb.append("\n${i + 1}. $r") }
        }
        if (completedSteps > 0) {
            val total = if (totalPlannedSteps > 0) "/$totalPlannedSteps" else ""
            val stage = if (totalPlannedSteps > 0) {
                val totalStages = (totalPlannedSteps + EngineLimits.STAGE_SIZE - 1) / EngineLimits.STAGE_SIZE
                val cur = ((completedSteps + EngineLimits.STAGE_SIZE - 1) / EngineLimits.STAGE_SIZE)
                    .coerceIn(1, totalStages)
                " 阶段 $cur/$totalStages。"
            } else ""
            sb.append("\n## 执行进度（概览即可，勿重复执行已完成步骤）")
            sb.append("\n已完成 ${completedSteps}${total} 步。${stage}")
            if (mem.methods.isNotEmpty()) {
                sb.append("\n已验证有效的做法：")
                mem.methods.forEachIndexed { i, m -> sb.append("\n${i + 1}. $m") }
            }
        }
        return sb.toString()
    }
}
