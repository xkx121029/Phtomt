package com.phoneagent.engine.runtime

import com.phoneagent.engine.PromptLang
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 漫游会话状态回归：不依赖 Android，只验证「随时插指令 / 回合计数 / 停止后不残留 / 提示词语义」。
 *
 * 主循环本身的「不停止」语义由 TaskRunner(maxSteps=0) 与 ExecutionPhase 的漫游分支保证，
 * 这里锁住这两者共同依赖的那份会话状态。
 */
class RoamControllerTest {

    @Test
    fun `指令按提交顺序取出且取后清空`() {
        val roam = RoamController()
        roam.begin()
        assertTrue(roam.submit("先看看微信"))
        assertTrue(roam.submit("再查一下天气"))
        assertFalse(roam.submit("   "))

        assertEquals(listOf("先看看微信", "再查一下天气"), roam.drain())
        assertTrue(roam.drain().isEmpty())
    }

    @Test
    fun `回合计数累加且结束漫游后拒绝新指令`() {
        val roam = RoamController()
        roam.begin()
        assertEquals(1, roam.markTurn())
        assertEquals(2, roam.markTurn())
        assertEquals(2, roam.turnCount)

        roam.end()
        assertFalse(roam.active)
        assertFalse(roam.submit("这条应被丢弃"))
        assertTrue(roam.drain().isEmpty())

        // 重新开启必须清空上一轮残留
        roam.begin()
        assertEquals(0, roam.turnCount)
        assertTrue(roam.drain().isEmpty())
    }

    @Test
    fun `漫游提示词明确要求持续运行且随时提问`() {
        val cn = RoamController().systemPrompt(PromptLang.CN)
        assertTrue(cn.contains("直到用户明确说结束"))
        assertTrue(cn.contains("继续找下一件值得做的事"))
        assertTrue(cn.contains("随时补充指令或提问"))
        assertTrue(cn.contains("主动提一个用户可能感兴趣的问题"))

        val en = RoamController().systemPrompt(PromptLang.EN)
        assertTrue(en.contains("until the user explicitly ends it"))
        assertTrue(en.contains("may ask at any time"))
    }

    @Test
    fun `回合推进语区分产出与受阻且都要求不要结束`() {
        val roam = RoamController()
        val done = roam.nextTurnPrompt(PromptLang.CN, "已发消息", blocked = false)
        assertTrue(done.contains("继续漫游"))
        assertTrue(done.contains("不要结束会话"))

        val blocked = roam.nextTurnPrompt(PromptLang.CN, "页面打不开", blocked = true)
        assertTrue(blocked.contains("换一条路径"))
        assertTrue(blocked.contains("不要结束会话"))
    }
}
