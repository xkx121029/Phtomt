package com.phoneagent.domain.rules

import com.phoneagent.domain.model.AgentIntent
import com.phoneagent.domain.model.AgentIntentTarget
import com.phoneagent.domain.model.IntentType
import com.phoneagent.domain.model.ScreenSnapshot
import com.phoneagent.domain.model.UiElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * R4 端侧反射规则回归：批量已读连续点击、导航回弹重试一次、滚动无进展反向一次，
 * 以及页面变化后重试预算恢复。
 */
class LocalDecisionEngineReflexTest {

    private lateinit var engine: LocalDecisionEngine

    @Before
    fun freshEngine() {
        engine = LocalDecisionEngine()
    }

    private fun elem(
        index: Int,
        text: String? = null,
        type: String = "Button",
    ) = UiElement(
        index = index,
        className = "android.widget.Button",
        type = type,
        text = text,
        x = 50,
        y = 30,
        left = 0,
        top = 0,
        right = 100,
        bottom = 60,
        clickable = true,
    )

    private fun snapshot(vararg elements: UiElement) = ScreenSnapshot(
        packageName = "com.test.app",
        screenWidth = 1080,
        screenHeight = 2400,
        elements = elements.toList(),
    )

    private fun pageChangedSnapshot() = snapshot(
        elem(0, "普通列表页"),
        elem(1, "条目甲", type = "Text"),
    )

    @Test
    fun `批量已读按钮优先全部_页面不变最多连续点两次`() {
        val page = snapshot(
            elem(0, "标为已读"),
            elem(1, "全部标为已读"),
        )
        val first = engine.decide(page)
        assertNotNull("首次应直接点批量已读", first)
        assertEquals(IntentType.TAP, first?.intent)
        assertEquals("全部标为已读", first?.target?.value)

        val second = engine.decide(page)
        assertNotNull("页面未变允许再点一次", second)
        assertEquals("全部标为已读", second?.target?.value)

        assertNull("同一目标页面不变连续两次后交还云端", engine.decide(page))
    }

    @Test
    fun `没有全部按钮时点第一条批量已读`() {
        val page = snapshot(
            elem(0, "聊天列表", type = "Text"),
            elem(1, "标为已读"),
        )
        val intent = engine.decide(page)
        assertNotNull(intent)
        assertEquals(IntentType.TAP, intent?.intent)
        assertEquals("标为已读", intent?.target?.value)
    }

    @Test
    fun `页面变化后批量点击预算重置`() {
        val pageA = snapshot(elem(0, "标为已读"))
        val pageB = snapshot(
            elem(0, "新消息条目", type = "Text"),
            elem(1, "标为已读"),
        )
        assertNotNull(engine.decide(pageA))
        assertNotNull(engine.decide(pageA))
        assertNull(engine.decide(pageA))

        // 换到另一页（指纹不同）：重试预算清零，可以重新触发
        val next = engine.decide(pageB)
        assertNotNull("页面变化后应恢复批量点击预算", next)
        assertEquals("标为已读", next?.target?.value)
    }

    @Test
    fun `导航后页面指纹未变_端侧原样重试一次`() {
        val page = pageChangedSnapshot()
        assertNull("普通页规则未命中", engine.decide(page))

        val openApp = AgentIntent(intent = IntentType.OPEN_APP, app = "设置")
        engine.onIntentDecided(openApp)

        val retry = engine.decide(page)
        assertNotNull("页面没变应端侧重发一次导航", retry)
        assertEquals(IntentType.OPEN_APP, retry?.intent)
        assertEquals("设置", retry?.app)
        assertTrue("应注明为端侧回弹重试", retry?.reasoning?.contains("回弹") == true)

        assertNull("同一页只重试一次，之后交还云端", engine.decide(page))
    }

    @Test
    fun `导航后页面变化不触发回弹重试`() {
        val pageA = pageChangedSnapshot()
        val pageB = snapshot(
            elem(0, "设置首页"),
            elem(1, "WLAN", type = "Text"),
        )
        assertNull(engine.decide(pageA))
        engine.onIntentDecided(AgentIntent(intent = IntentType.OPEN_APP, app = "设置"))

        // decide 内部 observe 会看到换页（指纹变化）→ 不算回弹
        assertNull(engine.decide(pageB))
    }

    @Test
    fun `非导航意图页面未变不触发回弹`() {
        val page = pageChangedSnapshot()
        assertNull(engine.decide(page))
        engine.onIntentDecided(
            AgentIntent(
                intent = IntentType.TAP,
                target = AgentIntentTarget(by = "text", value = "普通按钮"),
            ),
        )
        assertNull(engine.decide(page))
    }

    @Test
    fun `滚动无进展_端侧反向滚动一次`() {
        val page = pageChangedSnapshot()
        assertNull(engine.decide(page))
        engine.onIntentDecided(AgentIntent(intent = IntentType.SWIPE, direction = "down"))

        val reverse = engine.decide(page)
        assertNotNull(reverse)
        assertEquals(IntentType.SWIPE, reverse?.intent)
        assertEquals("up", reverse?.direction)
        assertTrue(reverse?.reasoning?.contains("反向滚动") == true)

        assertNull("反向仍无进展则交还云端", engine.decide(page))
    }

    @Test
    fun `scroll_to 无进展也走反向与左右方向映射`() {
        val page = pageChangedSnapshot()
        assertNull(engine.decide(page))
        engine.onIntentDecided(AgentIntent(intent = IntentType.SCROLL_TO, direction = "left"))

        val reverse = engine.decide(page)
        assertEquals(IntentType.SWIPE, reverse?.intent)
        assertEquals("right", reverse?.direction)
    }

    @Test
    fun `滚动后页面变化不触发反向`() {
        val pageA = pageChangedSnapshot()
        val pageB = snapshot(elem(0, "更多内容"), elem(1, "下一屏", type = "Text"))
        assertNull(engine.decide(pageA))
        engine.onIntentDecided(AgentIntent(intent = IntentType.SWIPE, direction = "down"))
        assertNull(engine.decide(pageB))
    }
}
