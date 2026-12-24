package com.phoneagent.device.vision

import com.phoneagent.domain.model.IntentType
import com.phoneagent.domain.model.UiElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 端侧 3B 视觉决策纯逻辑回归：prompt / grammar / 解析 / 坐标 / 置信度 / 控件清单 / 离线评测门槛。 */
class OnDeviceVisionDeciderTest {

    private fun element(
        text: String? = null,
        semanticId: String? = null,
        clickable: Boolean = true,
    ) = UiElement(
        index = 1,
        className = "android.widget.Button",
        type = "Button",
        text = text,
        semanticId = semanticId,
        x = 100, y = 200, left = 50, top = 180, right = 150, bottom = 220,
        clickable = clickable,
    )

    @Test
    fun `prompt 含任务_控件清单_图片占位符与输出格式`() {
        val p = OnDeviceVisionDecider.buildPrompt("打开设置", "- Button「设置」semantic=btn_setting[可点]")
        assertTrue(p.contains("<|im_start|>system"))
        assertTrue(p.contains("打开设置"))
        assertTrue(p.contains("Button「设置」"))
        assertTrue(p.contains(OnDeviceVisionDecider.IMAGE_PLACEHOLDER))
        assertTrue(p.contains("\"intent\""))
        assertTrue(p.contains("\"target\""))
        assertTrue(p.contains("\"confidence\""))
    }

    @Test
    fun `grammar 约束意图枚举与 target 结构`() {
        val g = OnDeviceVisionDecider.buildGrammar()
        assertTrue(g.startsWith("root ::="))
        assertTrue(g.contains("\"\\\"tap\\\"\""))
        assertTrue(g.contains("\"\\\"coordinate\\\"\""))
        assertTrue(g.contains("confidence ::="))
        assertTrue(g.contains("target ::= \"null\""))
    }

    @Test
    fun `解析 tap 带文本目标`() {
        val raw = """{"intent":"tap","target":{"by":"text","value":"允许"},"reasoning":"点击允许","confidence":0.9}"""
        val intent = OnDeviceVisionDecider.parseDecision(raw)
        assertNotNull(intent)
        assertEquals(IntentType.TAP, intent!!.intent)
        assertEquals("text", intent.target?.by)
        assertEquals("允许", intent.target?.value)
        assertTrue(intent.reasoning.orEmpty().contains("端侧3B视觉决策"))
        assertEquals(0.9, intent.confidence!!, 0.0001)
    }

    @Test
    fun `解析 tap 带归一化坐标目标`() {
        val raw = """{"intent":"tap","target":{"by":"coordinate","value":"0.5,0.3"},"reasoning":"","confidence":0.8}"""
        val intent = OnDeviceVisionDecider.parseDecision(raw)
        assertNotNull(intent)
        assertEquals("coordinate", intent!!.target?.by)
        assertEquals("0.5,0.3", intent.target?.value)
    }

    @Test
    fun `解析回退意图 target 为 null 合法`() {
        val raw = """{"intent":"back","target":null,"reasoning":"返回","confidence":0.75}"""
        val intent = OnDeviceVisionDecider.parseDecision(raw)
        assertNotNull(intent)
        assertEquals(IntentType.BACK, intent!!.intent)
        assertNull(intent.target)
    }

    @Test
    fun `解析容忍输出前后带解释文字`() {
        val raw = "好的，决策如下：\n{\"intent\":\"home\",\"target\":null,\"reasoning\":\"回桌面\",\"confidence\":0.7}\n以上。"
        val intent = OnDeviceVisionDecider.parseDecision(raw)
        assertEquals(IntentType.HOME, intent?.intent)
    }

    @Test
    fun `解析 swipe 方向并校验`() {
        val raw = """{"intent":"swipe","target":null,"direction":"down","reasoning":"下翻","confidence":0.8}"""
        val intent = OnDeviceVisionDecider.parseDecision(raw)
        assertNotNull(intent)
        assertEquals(IntentType.SWIPE, intent!!.intent)
        assertEquals("down", intent.direction)
        assertNull(intent.target)

        assertNull("swipe 缺 direction 应拒绝",
            OnDeviceVisionDecider.parseDecision(
                """{"intent":"swipe","target":null,"direction":"upward","reasoning":"","confidence":0.9}""",
            ))
    }

    @Test
    fun `解析 scroll_to 带目标控件`() {
        val raw = """{"intent":"scroll_to","target":{"by":"text","value":"设置"},"direction":null,"reasoning":"找设置","confidence":0.85}"""
        val intent = OnDeviceVisionDecider.parseDecision(raw)
        assertNotNull(intent)
        assertEquals(IntentType.SCROLL_TO, intent!!.intent)
        assertEquals("设置", intent.target?.value)
        assertNull(intent.direction)
    }

    @Test
    fun `非法意图被拒绝`() {
        val raw = """{"intent":"shell","target":null,"reasoning":"","confidence":0.99}"""
        assertNull(OnDeviceVisionDecider.parseDecision(raw))
    }

    @Test
    fun `低置信度被拒绝`() {
        val raw = """{"intent":"tap","target":{"by":"text","value":"允许"},"reasoning":"","confidence":0.3}"""
        assertNull(OnDeviceVisionDecider.parseDecision(raw))
    }

    @Test
    fun `tap 缺 target 被拒绝`() {
        val raw = """{"intent":"tap","target":null,"reasoning":"","confidence":0.9}"""
        assertNull(OnDeviceVisionDecider.parseDecision(raw))
    }

    @Test
    fun `tap 坐标越界被拒绝`() {
        val raw = """{"intent":"tap","target":{"by":"coordinate","value":"1.2,0.3"},"reasoning":"","confidence":0.9}"""
        assertNull(OnDeviceVisionDecider.parseDecision(raw))
    }

    @Test
    fun `tap 非法 by 被拒绝`() {
        val raw = """{"intent":"tap","target":{"by":"bogus","value":"x"},"reasoning":"","confidence":0.9}"""
        assertNull(OnDeviceVisionDecider.parseDecision(raw))
    }

    @Test
    fun `空输入或非法 JSON 返回 null`() {
        assertNull(OnDeviceVisionDecider.parseDecision(null))
        assertNull(OnDeviceVisionDecider.parseDecision(""))
        assertNull(OnDeviceVisionDecider.parseDecision("not json at all"))
        assertNull(OnDeviceVisionDecider.parseDecision("{\"intent\":"))
    }

    @Test
    fun `控件清单提取可交互元素并带语义 id`() {
        val text = OnDeviceVisionDecider.buildControlsText(
            listOf(
                element(text = "允许", semanticId = "btn_allow", clickable = true),
                element(text = "装饰文字", clickable = false),
            ),
        )
        assertTrue(text.contains("Button「允许」"))
        assertTrue(text.contains("semantic=btn_allow"))
        assertTrue(text.contains("[可点]"))
        assertFalse(text.contains("装饰文字"))
    }

    @Test
    fun `空控件清单给出占位说明`() {
        assertTrue(OnDeviceVisionDecider.buildControlsText(emptyList()).contains("无可见控件"))
    }

    @Test
    fun `离线评测达标与未达标门槛`() {
        val cases = List(OnDeviceVisionDecider.MIN_OFFLINE_CASES) { i ->
            OnDeviceVisionDecider.EvalCase("任务$i", "", IntentType.TAP)
        }
        val good = OnDeviceVisionDecider.evaluate(cases) {
            """{"intent":"tap","target":{"by":"text","value":"x"},"reasoning":"","confidence":0.9}"""
        }
        assertEquals(cases.size, good.total)
        assertEquals(1.0, good.accuracy, 0.0001)
        assertTrue(good.passed)

        val bad = OnDeviceVisionDecider.evaluate(cases) { null }
        assertEquals(0.0, bad.accuracy, 0.0001)
        assertFalse(bad.passed)

        val tooFew = OnDeviceVisionDecider.evaluate(cases.take(3)) {
            """{"intent":"tap","target":{"by":"text","value":"x"},"reasoning":"","confidence":0.9}"""
        }
        assertFalse("样本数不足不应通过", tooFew.passed)
    }

    @Test
    fun `默认关闭且常量门槛合理`() {
        assertFalse(OnDeviceVisionDecider.enabled)
        assertTrue(OnDeviceVisionDecider.MIN_OFFLINE_CASES >= 20)
        assertTrue(OnDeviceVisionDecider.MIN_OFFLINE_ACCURACY in 0.7..1.0)
        assertTrue(OnDeviceVisionDecider.MIN_CONFIDENCE in 0.3..0.9)
    }
}
