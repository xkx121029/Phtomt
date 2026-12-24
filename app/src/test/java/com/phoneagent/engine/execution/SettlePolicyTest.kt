package com.phoneagent.engine.execution

import com.phoneagent.domain.model.ActionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R2 自适应 settle 分级策略回归：页面类型 → 静默窗口/超时，不碰界面的动作不走总线。
 */
class SettlePolicyTest {

    @Test
    fun `不碰界面的动作不需要观察总线`() {
        assertFalse(SettlePolicy.needsBus(ActionType.SAY))
        assertFalse(SettlePolicy.needsBus(ActionType.REMEMBER))
        assertFalse(SettlePolicy.needsBus(ActionType.DEVICE_QUERY))
    }

    @Test
    fun `会改变界面的动作需要观察总线`() {
        assertTrue(SettlePolicy.needsBus(ActionType.CLICK))
        assertTrue(SettlePolicy.needsBus(ActionType.TAP))
        assertTrue(SettlePolicy.needsBus(ActionType.TYPE_TEXT))
        assertTrue(SettlePolicy.needsBus(ActionType.SWIPE))
        assertTrue(SettlePolicy.needsBus(ActionType.OPEN))
        assertTrue(SettlePolicy.needsBus("unknown_type"))
    }

    @Test
    fun `普通页面回退默认阈值`() {
        val profile = SettlePolicy.profile(ActionType.CLICK, "com.example.shop", "view_clicked")
        assertEquals(SettlePolicy.Profile(SettlePolicy.DEFAULT_QUIET_MS, SettlePolicy.DEFAULT_TIMEOUT_MS), profile)
    }

    @Test
    fun `输入法包名与聚焦事件走输入法档位`() {
        val byPkg = SettlePolicy.profile(ActionType.TYPE_TEXT, "com.sohu.inputmethod.sogou", "view_text_changed")
        assertEquals(SettlePolicy.Profile(SettlePolicy.IME_QUIET_MS, SettlePolicy.IME_TIMEOUT_MS), byPkg)

        val byEvent = SettlePolicy.profile(ActionType.CLICK, null, "view_focused")
        assertEquals(SettlePolicy.Profile(SettlePolicy.IME_QUIET_MS, SettlePolicy.IME_TIMEOUT_MS), byEvent)
    }

    @Test
    fun `浏览器包名与打开动作走 WebView 档位`() {
        val byPkg = SettlePolicy.profile(ActionType.CLICK, "com.android.chrome", "view_clicked")
        assertEquals(SettlePolicy.Profile(SettlePolicy.WEBVIEW_QUIET_MS, SettlePolicy.WEBVIEW_TIMEOUT_MS), byPkg)

        val byOpen = SettlePolicy.profile(ActionType.OPEN, "com.example.app", null)
        assertEquals(SettlePolicy.Profile(SettlePolicy.WEBVIEW_QUIET_MS, SettlePolicy.WEBVIEW_TIMEOUT_MS), byOpen)

        val byLaunch = SettlePolicy.profile(ActionType.LAUNCH, null, null)
        assertEquals(SettlePolicy.Profile(SettlePolicy.WEBVIEW_QUIET_MS, SettlePolicy.WEBVIEW_TIMEOUT_MS), byLaunch)
    }

    @Test
    fun `聊天列表包名与滚动事件走列表档位`() {
        val byPkg = SettlePolicy.profile(ActionType.SWIPE, "com.tencent.mm", "view_clicked")
        assertEquals(SettlePolicy.Profile(SettlePolicy.LIST_QUIET_MS, SettlePolicy.LIST_TIMEOUT_MS), byPkg)

        val byEvent = SettlePolicy.profile(ActionType.SWIPE, "com.example.app", "view_scrolled")
        assertEquals(SettlePolicy.Profile(SettlePolicy.LIST_QUIET_MS, SettlePolicy.LIST_TIMEOUT_MS), byEvent)
    }

    @Test
    fun `输入法优先级高于 WebView 与列表`() {
        val profile = SettlePolicy.profile(ActionType.OPEN, "com.sohu.inputmethod.sogou", "view_scrolled")
        assertEquals(SettlePolicy.Profile(SettlePolicy.IME_QUIET_MS, SettlePolicy.IME_TIMEOUT_MS), profile)
    }

    @Test
    fun `包名大小写与空值容错`() {
        val upper = SettlePolicy.profile(ActionType.CLICK, "COM.ANDROID.CHROME", null)
        assertEquals(SettlePolicy.Profile(SettlePolicy.WEBVIEW_QUIET_MS, SettlePolicy.WEBVIEW_TIMEOUT_MS), upper)

        val absent = SettlePolicy.profile(ActionType.CLICK, null, null)
        assertEquals(SettlePolicy.Profile(SettlePolicy.DEFAULT_QUIET_MS, SettlePolicy.DEFAULT_TIMEOUT_MS), absent)
    }
}
