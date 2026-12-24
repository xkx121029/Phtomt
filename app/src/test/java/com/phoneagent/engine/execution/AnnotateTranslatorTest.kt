package com.phoneagent.engine.execution

import com.phoneagent.domain.model.ActionType
import com.phoneagent.domain.model.AgentIntent
import com.phoneagent.domain.model.AgentIntentTarget
import com.phoneagent.domain.model.IntentType
import com.phoneagent.domain.model.ScreenSnapshot
import com.phoneagent.domain.model.UiElement
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 「屏幕标注」（annotate）转译回归用例：
 * 目标控件定位口径与点击一致，形状/文字/时长带到动作上；缺参/非法形状给出可行动的中文原因。
 */
class AnnotateTranslatorTest {

    private lateinit var capabilityManager: CapabilityManager
    private lateinit var translator: IntentTranslator

    @Before
    fun setUp() {
        capabilityManager = mockk()
        val appNameResolver = mockk<AppNameResolver>()
        translator = IntentTranslator(capabilityManager, appNameResolver, IntentResolver())
        every { capabilityManager.currentMode() } returns CapabilityManager.Mode.ACCESSIBILITY
    }

    private fun element() = UiElement(
        index = 3,
        className = "android.widget.Button",
        type = "Button",
        text = "确认",
        x = 540,
        y = 1200,
        left = 440, top = 1150, right = 640, bottom = 1250,
        clickable = true,
    )

    private fun snapshot() = ScreenSnapshot(
        packageName = "com.test.app",
        screenWidth = 1080,
        screenHeight = 2400,
        elements = listOf(element()),
    )

    @Test
    fun annotate_画圈_定位控件并带默认形状() {
        val intent = AgentIntent(
            intent = IntentType.ANNOTATE,
            target = AgentIntentTarget(by = "text", value = "确认"),
        )
        val result = translator.translate(intent, snapshot())
        assertTrue("期望转译成功：$result", result is IntentTranslator.TranslationResult.Command)
        val action = (result as IntentTranslator.TranslationResult.Command).action
        assertEquals(ActionType.ANNOTATE, action.type)
        assertEquals("circle", action.shape)
        assertEquals(3, action.elementIndex)
        assertEquals(540, action.x)
        assertEquals(1200, action.y)
        assertEquals("确认", action.target?.value)
    }

    @Test
    fun annotate_箭头和文字_参数透传() {
        val intent = AgentIntent(
            intent = IntentType.ANNOTATE,
            target = AgentIntentTarget(by = "text", value = "确认"),
            shape = "arrow",
            text = "点这里",
            durationMs = 5000L,
        )
        val result = translator.translate(intent, snapshot())
        val action = (result as IntentTranslator.TranslationResult.Command).action
        assertEquals("arrow", action.shape)
        assertEquals("点这里", action.text)
        assertEquals(5000L, action.durationMs)
    }

    @Test
    fun annotate_形状非法_明确失败() {
        val intent = AgentIntent(
            intent = IntentType.ANNOTATE,
            target = AgentIntentTarget(by = "text", value = "确认"),
            shape = "star",
        )
        val result = translator.translate(intent, snapshot())
        assertTrue(result is IntentTranslator.TranslationResult.Failed)
        assertTrue((result as IntentTranslator.TranslationResult.Failed).reason.contains("circle"))
    }

    @Test
    fun annotate_文字形状缺文字_按缺参返回() {
        val intent = AgentIntent(
            intent = IntentType.ANNOTATE,
            target = AgentIntentTarget(by = "text", value = "确认"),
            shape = "text",
        )
        val result = translator.translate(intent, snapshot())
        assertTrue(result is IntentTranslator.TranslationResult.MissingParam)
        assertEquals("text", (result as IntentTranslator.TranslationResult.MissingParam).field)
    }

    @Test
    fun annotate_缺目标_按缺参返回() {
        val intent = AgentIntent(intent = IntentType.ANNOTATE, shape = "circle")
        val result = translator.translate(intent, snapshot())
        assertTrue(result is IntentTranslator.TranslationResult.MissingParam)
        assertEquals("target", (result as IntentTranslator.TranslationResult.MissingParam).field)
    }

    @Test
    fun annotate_只读模式_纯浮层提示仍放行() {
        every { capabilityManager.currentMode() } returns CapabilityManager.Mode.READONLY
        val intent = AgentIntent(
            intent = IntentType.ANNOTATE,
            target = AgentIntentTarget(by = "text", value = "确认"),
            shape = "circle",
        )
        val result = translator.translate(intent, snapshot())
        assertTrue("只读模式下标注也应放行：$result", result is IntentTranslator.TranslationResult.Command)
    }
}
