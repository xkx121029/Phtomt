package com.phoneagent.domain.rules

import com.phoneagent.domain.model.IntentType
import com.phoneagent.domain.model.ScreenSnapshot
import com.phoneagent.domain.model.UiElement
import com.phoneagent.domain.rules.LocalDecisionEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 端侧决策引擎测试：四类本地可直接处理的页面 + 防死循环回环保护。
 * 注意：JUnit4 同一测试类复用实例，引擎必须在每个用例前重建，避免连续计数状态串扰。
 */
class LocalDecisionEngineTest {

    private lateinit var engine: LocalDecisionEngine

    @Before
    fun freshEngine() {
        engine = LocalDecisionEngine()
    }

    private fun elem(
        index: Int,
        left: Int = 0, top: Int = 0, right: Int = 100, bottom: Int = 60,
        text: String? = null,
        type: String = "Button",
    ) = UiElement(
        index = index,
        className = "android.widget.Button",
        type = type,
        text = text,
        x = (left + right) / 2,
        y = (top + bottom) / 2,
        left = left, top = top, right = right, bottom = bottom,
        clickable = true,
    )

    private fun snapshot(vararg elements: UiElement) = ScreenSnapshot(
        packageName = "com.test.app",
        screenWidth = 1080,
        screenHeight = 2400,
        elements = elements.toList(),
    )

    // ---- dialog_overlay ----

    @Test
    fun 弹窗_优先点击允许按钮() {
        val s = snapshot(
            elem(0, text = "系统提醒"),
            elem(1, text = "允许", type = "Button"),
            elem(2, text = "取消", type = "Button"),
        )
        val intent = engine.decide(s)
        assertNotNull(intent)
        assertEquals(IntentType.TAP, intent?.intent)
        assertEquals("允许", intent?.target?.value)
    }

    @Test
    fun 仅关闭按钮无正向按钮_不判为弹窗_交回云端() {
        // inferPageType 判定弹窗需要正向+关闭按钮同时存在，因此该分支不经由 dialog_overlay
        val s = snapshot(
            elem(0, text = "取消", type = "Button"),
        )
        assertNull(engine.decide(s))
    }

    // ---- ad_with_countdown ----

    @Test
    fun 倒计时广告_点击跳过() {
        val s = snapshot(
            elem(0, text = "广告", type = "TextView"),
            elem(1, text = "3 秒后可跳过", type = "Button"),
        )
        val intent = engine.decide(s)
        assertNotNull(intent)
        assertEquals(IntentType.TAP, intent?.intent)
        assertTrue(intent?.target?.value?.contains("跳过") == true || intent?.target?.by == "text")
    }

    // ---- loading ----

    @Test
    fun 加载中_输出等待意图() {
        val s = snapshot(
            elem(0, text = "加载中", type = "ProgressBar"),
        )
        val intent = engine.decide(s)
        assertNotNull(intent)
        assertEquals(IntentType.WAIT, intent?.intent)
    }

    // ---- error ----

    @Test
    fun 异常页_有点击重试时点击重试() {
        val s = snapshot(
            elem(0, text = "网络异常"),
            elem(1, text = "点击重试", type = "Button"),
        )
        val intent = engine.decide(s)
        assertNotNull(intent)
        assertEquals(IntentType.TAP, intent?.intent)
        assertTrue(intent?.target?.value?.contains("重试") == true)
    }

    @Test
    fun 异常页_无重试按钮时按返回键() {
        val s = snapshot(
            elem(0, text = "连接失败", type = "TextView"),
        )
        val intent = engine.decide(s)
        assertNotNull(intent)
        assertEquals(IntentType.PRESS, intent?.intent)
        assertEquals("BACK", intent?.key)
    }

    // ---- completion ----

    @Test
    fun 完成页_元素稀疏时直接结束() {
        val s = snapshot(
            elem(0, text = "支付成功", type = "TextView"),
            elem(1, text = "完成", type = "Button"),
        )
        val intent = engine.decide(s)
        assertNotNull(intent)
        assertEquals(IntentType.FINISH, intent?.intent)
    }

    @Test
    fun 完成页_元素过多时交还云端判断() {
        val elements = (0 until 8).map { i ->
            elem(i, left = i * 100, right = i * 100 + 90, text = "项目$i", type = "TextView")
        } + elem(99, left = 0, top = 2000, right = 300, bottom = 2060, text = "提交成功", type = "TextView")
        val s = snapshot(*elements.toTypedArray())
        assertNull(engine.decide(s))
    }

    // ---- 普通页面 ----

    @Test
    fun 普通列表页_返回null交还云端() {
        val s = snapshot(
            elem(0, text = "首页", type = "Tab"),
            elem(1, text = "我的", type = "Tab"),
            elem(2, text = "消息", type = "Tab"),
            elem(3, text = "设置", type = "Tab"),
            elem(4, text = "搜索", type = "Tab"),
        )
        assertNull(engine.decide(s))
    }

    // ---- 防死循环 ----

    @Test
    fun 连续六次本地决策后_强制走云端() {
        val s = snapshot(
            elem(0, text = "系统提醒"),
            elem(1, text = "允许", type = "Button"),
            elem(2, text = "取消", type = "Button"),
        )
        // 前 5 次均返回本地意图（阈值 6 与引擎侧"连续 5 次"提醒错开一档）
        repeat(5) { assertNotNull(engine.decide(s)) }
        // 第 6 次：达到阈值，强制返回 null（走云端）
        assertNull(engine.decide(s))
    }

    @Test
    fun 一次云端决策_重置连续计数() {
        val dialog = snapshot(
            elem(0, text = "系统提醒"),
            elem(1, text = "允许", type = "Button"),
            elem(2, text = "取消", type = "Button"),
        )
        val normal = snapshot(elem(0, text = "首页", type = "Tab"))
        // 两次本地决策（计数=2）
        assertNotNull(engine.decide(dialog))
        assertNotNull(engine.decide(dialog))
        // 一次云端决策（计数清零）
        assertNull(engine.decide(normal))
        // 再连续 6 次本地：第 6 次达到阈值触发防死循环
        repeat(5) { engine.decide(dialog) }
        assertNull(engine.decide(dialog))
    }

    @Test
    fun 页面持续推进时_端侧可连续决策超过六次() {
        // 每次都是不同的弹窗（页面指纹变化）：连续计数续期，不应被 6 次上限推给云端排队
        repeat(12) { i ->
            val s = snapshot(
                elem(0, text = "系统提醒$i"),
                elem(1, text = "允许", type = "Button"),
                elem(2, text = "取消", type = "Button"),
            )
            assertNotNull("第 ${i + 1} 次页面在变，应继续端侧决策", engine.decide(s))
        }
    }

    @Test
    fun 页面变化信号可被读取() {
        val a = snapshot(elem(0, text = "页面A"))
        val b = snapshot(elem(0, text = "页面B"))
        engine.decide(a)
        assertTrue("首次观察视为页面变化", engine.pageChangedThisStep)
        engine.decide(a)
        assertFalse("同一页面再观察不应标记变化", engine.pageChangedThisStep)
        engine.decide(b)
        assertTrue("换页应标记变化", engine.pageChangedThisStep)
    }

    // ---- 空元素树：先等一拍，而不是每拍都升级到完整视觉链 ----

    @Test
    fun 空元素树先等三拍再交还云端() {
        val empty = snapshot()
        repeat(3) { i ->
            val intent = engine.decide(empty)
            assertNotNull("第 ${i + 1} 拍应本地等待", intent)
            assertEquals(IntentType.WAIT, intent!!.intent)
            assertTrue("等待时长必须为正", (intent.waitMs ?: 0L) > 0L)
        }
        // 第 4 拍起交还云端（旧行为），且不会一直等下去
        assertNull(engine.decide(empty))
        assertNull(engine.decide(empty))
    }

    @Test
    fun 读到非空元素树后空树等待预算重置() {
        val empty = snapshot()
        repeat(3) { engine.decide(empty) }
        assertNull("预算用完，交还云端", engine.decide(empty))
        // 元素树恢复（哪怕这一拍本地判不出动作）→ 下一次空树又是一串新的空树
        engine.decide(snapshot(elem(0, text = "随便一段文本", type = "Text")))
        assertEquals(IntentType.WAIT, engine.decide(empty)?.intent)
    }

    @Test
    fun 新任务重置后空树重新可等一拍() {
        val empty = snapshot()
        repeat(4) { engine.decide(empty) }
        assertNull(engine.decide(empty))
        engine.reset()
        assertEquals(IntentType.WAIT, engine.decide(empty)?.intent)
    }

    @Test
    fun 自家页面的空元素树不走本地等待() {
        // 守卫顺序不变：本应用自己的界面一律交还云端，空树也不例外
        val own = LocalDecisionEngine(selfPackage = "com.test.app")
        assertNull(own.decide(snapshot()))
    }
}
