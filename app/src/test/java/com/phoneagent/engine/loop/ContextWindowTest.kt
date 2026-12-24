package com.phoneagent.engine.loop

import com.phoneagent.core.ai.ChatMessageDto
import com.phoneagent.core.ai.ContentPart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 决策上下文窗口单测。
 *
 * 历史结构与真实写入一致（见 ExecutionPhase）：system 前缀 + 每步 user「执行了 X」+ assistant 动作结果。
 * 锁三件事：不超窗口时一字不改（前缀缓存友好）、超窗口时只丢整步不丢半步、
 * 找不到步起点标记时宁可原样返回也不误删。
 */
class ContextWindowTest {

    private fun text(role: String, body: String) =
        ChatMessageDto(role = role, content = listOf(ContentPart(type = "text", text = body)))

    private fun system() = text("system", "你是手机智能体")

    /** 一步执行反馈：user「执行了 」回注 + assistant 动作结果（带动作后页面变化） */
    private fun stepFeedback(step: Int, bulk: Int = 200): List<ChatMessageDto> = listOf(
        text("user", "执行了 CLICK（第 $step 步）"),
        text("assistant", "CLICK\n动作后页面变化：" + "变".repeat(bulk)),
    )

    private fun history(steps: Int): List<ChatMessageDto> {
        val out = mutableListOf(system())
        for (i in 1..steps) out.addAll(stepFeedback(i))
        return out
    }

    private fun current() = text("user", "## 当前页面\n当前轮页面内容")

    @Test
    fun `未超窗口_原样返回并追加当前轮`() {
        val hist = history(3)
        val cur = current()
        val result = ContextWindow.build(hist, cur, keepSteps = 8)

        assertEquals(hist.size + 1, result.messages.size)
        assertEquals(0, result.droppedMessages)
        assertEquals(3, result.totalSteps)
        assertEquals(3, result.keptSteps)
        assertSame(cur, result.messages.last())
        assertEquals(result.charsBefore, result.charsAfter)
        // 原样返回时消息对象不被复制（省掉一次全量重建）
        for (i in hist.indices) assertSame(hist[i], result.messages[i])
    }

    @Test
    fun `刚好等于窗口_不裁剪`() {
        val result = ContextWindow.build(history(8), current(), keepSteps = 8)
        assertEquals(0, result.droppedMessages)
        assertEquals(8, result.keptSteps)
    }

    @Test
    fun `超过窗口_只丢最旧的整步`() {
        val hist = history(10)
        val result = ContextWindow.build(hist, current(), keepSteps = 8)

        assertEquals(10, result.totalSteps)
        assertEquals(8, result.keptSteps)
        // 最旧 2 步 × 每步 2 条 = 4 条
        assertEquals(4, result.droppedMessages)
        // 1 条 system 前缀 + 8 步 × 2 条 + 当前轮
        assertEquals(1 + 16 + 1, result.messages.size)
        assertEquals("system", result.messages.first().role)
        // 保留部分必须从第 3 步的「执行了」起点开始，不能从半截的 assistant 结果开始
        val firstKept = result.messages[1].content.first().text.orEmpty()
        assertTrue("保留步骤应从步起点开始：$firstKept", firstKept.startsWith("执行了 "))
        assertTrue(firstKept.contains("第 3 步"))
        assertTrue("裁剪后字符数应显著小于裁剪前", result.charsAfter < result.charsBefore)
        // 当前轮始终在最后
        assertEquals("## 当前页面\n当前轮页面内容", result.messages.last().content.first().text)
    }

    @Test
    fun `多段系统前缀全部保留且不被当作步起点`() {
        val hist = mutableListOf(
            system(),
            text("system", "能力清单"),
            text("system", "执行通道说明"),
        )
        for (i in 1..5) hist.addAll(stepFeedback(i))
        val result = ContextWindow.build(hist, current(), keepSteps = 2)

        // 前缀 3 条 + 最近 2 步 × 2 条 + 当前轮
        assertEquals(3 + 4 + 1, result.messages.size)
        assertEquals("能力清单", result.messages[1].content.first().text)
        assertEquals("执行通道说明", result.messages[2].content.first().text)
        assertEquals(5, result.totalSteps)
        assertTrue(result.messages[3].content.first().text.orEmpty().contains("第 4 步"))
    }

    @Test
    fun `步骤中间夹带的提示消息跟随所属步骤保留或丢弃`() {
        val hist = mutableListOf(system())
        for (i in 1..4) {
            hist.addAll(stepFeedback(i))
            // 失败回注等提示跟在动作结果之后
            hist.add(text("assistant", "注意：第 $i 步的失败提示"))
            hist.add(text("user", "⚠️ 第 $i 步的纠正提示"))
        }
        val result = ContextWindow.build(hist, current(), keepSteps = 1)

        // 只留第 4 步：执行了 + 结果 + 2 条提示
        assertEquals(1 + 4 + 1, result.messages.size)
        assertTrue(result.messages[1].content.first().text.orEmpty().contains("第 4 步"))
        assertTrue(result.messages[4].content.first().text.orEmpty().contains("第 4 步的纠正提示"))
    }

    @Test
    fun `无步起点标记_原样返回`() {
        val hist = listOf(system(), text("user", "普通对话"), text("assistant", "回答"))
        val result = ContextWindow.build(hist, current(), keepSteps = 1)

        assertEquals(0, result.droppedMessages)
        assertEquals(0, result.totalSteps)
        assertEquals(hist.size + 1, result.messages.size)
    }

    @Test
    fun `非user角色以执行了开头不算步起点`() {
        val hist = listOf(
            system(),
            text("assistant", "执行了 只是引用"),
            text("user", "执行了 CLICK（第 1 步）"),
        )
        assertEquals(1, ContextWindow.countSteps(hist))
    }

    @Test
    fun `keepSteps非正数_关闭裁剪`() {
        val hist = history(12)
        val result = ContextWindow.build(hist, current(), keepSteps = 0)

        assertEquals(0, result.droppedMessages)
        assertEquals(hist.size + 1, result.messages.size)
    }

    @Test
    fun `全是系统消息_原样返回`() {
        val hist = listOf(system(), text("system", "补充"))
        val result = ContextWindow.build(hist, current(), keepSteps = 2)

        assertEquals(0, result.droppedMessages)
        assertEquals(3, result.messages.size)
    }

    @Test
    fun `窗口与审核看门狗常量保持合理约束`() {
        val limits = com.phoneagent.engine.runtime.EngineLimits
        // 窗口太小会丢短程回溯，太大则起不到压缩作用
        assertTrue(limits.HISTORY_KEEP_STEPS in 4..16)
        // 审核看门狗必须显著小于主决策看门狗，否则「收紧」没有意义
        assertTrue(limits.WATCHDOG_REVIEW_MS in 1..(limits.WATCHDOG_DECIDE_MS / 2))
    }
}
