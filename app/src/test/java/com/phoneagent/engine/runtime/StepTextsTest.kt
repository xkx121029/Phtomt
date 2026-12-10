package com.phoneagent.engine.runtime

import com.phoneagent.data.store.TaskMemoryEntry
import com.phoneagent.domain.model.AgentAction
import com.phoneagent.domain.model.StepRecord
import com.phoneagent.engine.PromptLang
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 决策上下文文本回归。
 *
 * 这些字符串直接进入提示词：三态文案必须跟随语言（中文 ✅/⚠️/❌ 与英文 verified /
 * sent but unverified / failed 一一对应），任务记忆的进度与阶段切分也必须稳定。
 * 本轮把拼装逻辑从 AgentEngine 下沉到 [StepTexts]，用本测试钉住原口径。
 */
class StepTextsTest {

    private fun record(
        type: String = "tap",
        confirmed: Boolean = false,
        verification: String = "",
    ) = StepRecord(
        step = 1,
        action = AgentAction(type = type, reason = "点一下"),
        isConfirmed = confirmed,
        verificationResult = verification,
    )

    @Test
    fun `空历史返回空串`() {
        assertEquals("", StepTexts.lastStepResult(emptyList(), PromptLang.CN))
    }

    @Test
    fun `中文三态`() {
        assertTrue(StepTexts.lastStepResult(listOf(record(confirmed = true)), PromptLang.CN).startsWith("✅ 已确认成功"))
        assertTrue(StepTexts.lastStepResult(listOf(record(verification = "failed")), PromptLang.CN).startsWith("❌ 未生效"))
        assertTrue(StepTexts.lastStepResult(listOf(record()), PromptLang.CN).startsWith("⚠️ 已交付但未确认"))
    }

    @Test
    fun `未确认与未见生效是两句不同的话`() {
        // 「读不到页面」与「看到了没变化」对模型意味着完全不同的下一步：
        // 一个该等页面可读、一个该换入口。文案若是同一句，模型只能自己猜。
        val unconfirmed = StepTexts.lastStepResult(listOf(record(verification = "unverified")), PromptLang.CN)
        val noEffect = StepTexts.lastStepResult(listOf(record(verification = "no_effect")), PromptLang.CN)
        assertTrue("未确认必须点名「读不到页面」：$unconfirmed", unconfirmed.contains("读不到页面"))
        assertTrue("未见生效必须点名「页面已读到」：$noEffect", noEffect.contains("页面已读到"))
        assertTrue("未确认不应被写成未生效：$unconfirmed", !unconfirmed.contains("未见生效"))
        assertTrue("未见生效不应被写成未确认：$noEffect", !noEffect.contains("未确认"))
    }

    @Test
    fun `英文三态跟随提示词语言`() {
        assertTrue(StepTexts.lastStepResult(listOf(record(confirmed = true)), PromptLang.EN).startsWith("✅ verified"))
        assertTrue(
            StepTexts.lastStepResult(listOf(record(verification = "failed")), PromptLang.EN)
                .startsWith("❌ failed"),
        )
        assertTrue(StepTexts.lastStepResult(listOf(record()), PromptLang.EN).startsWith("⚠️ delivered but unconfirmed"))
    }

    @Test
    fun `动作带 reason 时拼进文案`() {
        val text = StepTexts.lastStepResult(listOf(record(type = "click")), PromptLang.CN)
        assertTrue(text.contains("click(点一下)"))
    }

    @Test
    fun `任务记忆包含目标与用户要求`() {
        val mem = TaskMemoryEntry(
            taskId = 1L,
            taskName = "下单",
            goal = "帮我买一杯咖啡",
            requirements = listOf("少糖", "到店取"),
        )
        val text = StepTexts.taskMemory(mem, completedSteps = 0, totalPlannedSteps = 0)
        assertTrue(text.contains("目标：帮我买一杯咖啡"))
        assertTrue(text.contains("1. 少糖"))
        assertTrue(text.contains("2. 到店取"))
        // 尚未执行时不应出现进度段
        assertTrue(!text.contains("执行进度"))
    }

    @Test
    fun `任务记忆按阶段粒度报进度`() {
        val mem = TaskMemoryEntry(
            taskId = 1L,
            taskName = "下单",
            goal = "买咖啡",
            methods = listOf("搜索咖啡店"),
        )
        // 12 步规划 / STAGE_SIZE=6 → 两个阶段；已完成 7 步 → 第 2 阶段
        val text = StepTexts.taskMemory(mem, completedSteps = 7, totalPlannedSteps = 12)
        assertTrue(text.contains("已完成 7/12 步"))
        assertTrue(text.contains("阶段 2/2"))
        assertTrue(text.contains("1. 搜索咖啡店"))
    }

    @Test
    fun `无任务记忆时返回空串`() {
        assertEquals("", StepTexts.taskMemory(null, completedSteps = 3, totalPlannedSteps = 5))
    }

    // ==================== 已执行操作时间线 ====================

    private fun tapRecord(step: Int, label: String, taskId: Long = 7L, confirmed: Boolean = true) = StepRecord(
        step = step,
        taskId = taskId,
        action = AgentAction(type = "tap", target = com.phoneagent.domain.model.ActionTarget(value = label)),
        isConfirmed = confirmed,
    )

    @Test
    fun `时间线按步号逐行输出操作与结果`() {
        val text = StepTexts.opsTimeline(
            listOf(tapRecord(1, "搜索"), tapRecord(2, "确定", confirmed = false)),
            taskId = 7L,
            lang = PromptLang.CN,
        )
        assertTrue(text.contains("本任务已执行的操作"))
        assertTrue(text.contains("1. tap「搜索」 ✅"))
        assertTrue(text.contains("2. tap「确定」 ⚠️"))
    }

    @Test
    fun `时间线只纳入本任务的记录`() {
        val text = StepTexts.opsTimeline(
            listOf(tapRecord(1, "上一次任务的按钮", taskId = 1L), tapRecord(2, "本次按钮", taskId = 7L)),
            taskId = 7L,
            lang = PromptLang.CN,
        )
        assertTrue(text.contains("本次按钮"))
        assertTrue(!text.contains("上一次任务的按钮"))
    }

    @Test
    fun `同一步多条记录只保留最终结论`() {
        val text = StepTexts.opsTimeline(
            listOf(
                tapRecord(3, "重试目标", confirmed = false),
                tapRecord(3, "重试目标", confirmed = true),
            ),
            taskId = 7L,
            lang = PromptLang.CN,
        )
        assertEquals(1, text.lines().count { it.startsWith("3. ") })
        assertTrue(text.contains("3. tap「重试目标」 ✅"))
    }

    @Test
    fun `时间线跳过 wait 且不截断步数`() {
        val records = (1..30).map { tapRecord(it, "步骤$it") } +
            StepRecord(step = 31, taskId = 7L, action = AgentAction(type = "wait"), isConfirmed = true)
        val text = StepTexts.opsTimeline(records, taskId = 7L, lang = PromptLang.CN)
        assertTrue(!text.contains("wait"))
        // 不做步数上限：最早的与最新的都要在
        assertTrue(text.contains("1. tap「步骤1」"))
        assertTrue(text.contains("30. tap「步骤30」"))
        assertEquals(30, text.lines().count { it.isNotBlank() } - 1)
    }

    @Test
    fun `时间线不截断动作载荷`() {
        val longText = "一段很长的输入内容".repeat(20)
        val text = StepTexts.opsTimeline(listOf(tapRecord(1, longText)), taskId = 7L, lang = PromptLang.CN)
        assertTrue("载荷不应被截断：$text", text.contains(longText))
    }

    @Test
    fun `英文时间线跟随提示词语言`() {
        val text = StepTexts.opsTimeline(listOf(tapRecord(1, "Search")), taskId = 7L, lang = PromptLang.EN)
        assertTrue(text.contains("Operations already performed in this task"))
        assertTrue(text.contains("1. tap \"Search\" ✅"))
    }
}
