package com.phoneagent.device.vision

import android.content.Context
import com.phoneagent.domain.model.IntentType
import com.phoneagent.domain.model.ScreenSnapshot
import com.phoneagent.domain.model.UiElement
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R4 端侧 3B 意图分类器的纯逻辑与上线门槛回归（不加载真实模型）：
 * 摘要脱敏/截断、prompt 与 GBNF 枚举来自 IntentType.ALL、输出白名单校验、评测门槛。
 */
class OnDeviceIntentClassifierTest {

    @Suppress("LongParameterList")
    private fun element(
        index: Int,
        text: String? = null,
        type: String = "Text",
        clickable: Boolean = false,
        editable: Boolean = false,
        scrollable: Boolean = false,
        isPassword: Boolean = false,
        semanticId: String? = null,
    ) = UiElement(
        index = index,
        className = "android.widget.TextView",
        type = type,
        text = text,
        x = 0,
        y = 0,
        left = 0,
        top = 0,
        right = 100,
        bottom = 50,
        clickable = clickable,
        editable = editable,
        scrollable = scrollable,
        isPassword = isPassword,
        semanticId = semanticId,
    )

    private fun snapshot(pkg: String? = "com.example.app", vararg elements: UiElement) = ScreenSnapshot(
        packageName = pkg,
        screenWidth = 1080,
        screenHeight = 2400,
        elements = elements.toList(),
    )

    @Test
    fun `摘要包含包名 页面类型 元素语义与交互标记`() {
        val summary = OnDeviceIntentClassifier.buildSummary(
            snapshot(
                "com.example.shop",
                element(0, "搜索", clickable = true, semanticId = "search_box"),
                element(1, type = "EditText", editable = true),
                element(2, type = "ScrollView", scrollable = true),
            ),
            "list",
        )
        assertTrue(summary, summary.contains("com.example.shop"))
        assertTrue(summary, summary.contains("页面类型：list"))
        assertTrue(summary, summary.contains("「搜索」"))
        assertTrue(summary, summary.contains("semantic=search_box"))
        assertTrue(summary, summary.contains("[可点]"))
        assertTrue(summary, summary.contains("[可输入]"))
        assertTrue(summary, summary.contains("[可滚]"))
    }

    @Test
    fun `密码框只输出密文占位符不泄露明文`() {
        val summary = OnDeviceIntentClassifier.buildSummary(
            snapshot(
                "com.example.bank",
                element(0, "请输入支付密码", type = "EditText", editable = true, isPassword = true),
            ),
            "form",
        )
        assertTrue(summary, summary.contains("【密文】"))
        assertFalse("密码框明文绝不能进入分类输入：$summary", summary.contains("请输入支付密码"))
    }

    @Test
    fun `空元素树与空包名有兜底文案`() {
        val summary = OnDeviceIntentClassifier.buildSummary(snapshot(null), "unknown")
        assertTrue(summary, summary.contains("未知"))
        assertTrue(summary, summary.contains("无可见元素"))
    }

    @Test
    fun `摘要最多保留十二个可见元素`() {
        val many = (0 until 20).map { element(it, "控件$it", clickable = true) }
        val summary = OnDeviceIntentClassifier.buildSummary(snapshot("com.example.list", *many.toTypedArray()), "list")
        assertTrue(summary, summary.contains("控件0"))
        assertTrue(summary, summary.contains("控件11"))
        assertFalse(summary, summary.contains("控件12"))
    }

    @Test
    fun `prompt 包含全部意图清单并截断超长任务与摘要`() {
        val prompt = OnDeviceIntentClassifier.buildPrompt("打开微信", "应用：com.tencent.mm")
        IntentType.ALL.forEach { id ->
            assertTrue("意图清单缺 $id", prompt.contains(id))
        }
        assertTrue(prompt, prompt.contains("任务：打开微信"))
        assertTrue(prompt, prompt.contains("应用：com.tencent.mm"))

        val longTask = "任".repeat(260)
        val longSummary = "页".repeat(1400)
        val truncated = OnDeviceIntentClassifier.buildPrompt(longTask, longSummary)
        assertTrue(truncated, truncated.contains("任".repeat(200)))
        assertFalse("任务应截断到 200 字", truncated.contains("任".repeat(201)))
        assertTrue(truncated, truncated.contains("页".repeat(1200)))
        assertFalse("摘要应截断到 1200 字", truncated.contains("页".repeat(1201)))
    }

    @Test
    fun `grammar 枚举全部意图且长 id 在前`() {
        val grammar = OnDeviceIntentClassifier.buildGrammar()
        assertTrue(grammar.startsWith("root ::= "))
        IntentType.ALL.forEach { id ->
            assertTrue("grammar 缺 $id：$grammar", grammar.contains("\"$id\""))
        }
        val longest = IntentType.ALL.maxByOrNull { it.length }!!
        val shortest = IntentType.ALL.minByOrNull { it.length }!!
        assertTrue("长 id 应排在短 id 之前", grammar.indexOf("\"$longest\"") < grammar.indexOf("\"$shortest\""))
    }

    @Test
    fun `parseIntent 只接受白名单内意图并容错引号与多余文字`() {
        assertEquals("tap", OnDeviceIntentClassifier.parseIntent("tap"))
        assertEquals("open_app", OnDeviceIntentClassifier.parseIntent("  \"open_app\" \n"))
        assertEquals("open_app", OnDeviceIntentClassifier.parseIntent("`open_app`。"))
        assertEquals("tap", OnDeviceIntentClassifier.parseIntent("我认为是 tap"))
        assertNull(OnDeviceIntentClassifier.parseIntent(null))
        assertNull(OnDeviceIntentClassifier.parseIntent(""))
        assertNull(OnDeviceIntentClassifier.parseIntent("not_an_intent"))
        assertNotNull(OnDeviceIntentClassifier.parseIntent("scroll_to"))
    }

    @Test
    fun `parseIntent 按最长 id 匹配避免短 id 抢先`() {
        val allowed = setOf("open", "open_app", "app")
        assertEquals("open_app", OnDeviceIntentClassifier.parseIntent("意图:open_app", allowed))
    }

    @Test
    fun `evaluate 达到样本数与准确率门槛才通过`() {
        val cases = (0 until OnDeviceIntentClassifier.MIN_OFFLINE_CASES).map { i ->
            OnDeviceIntentClassifier.EvalCase("任务$i", "摘要$i", IntentType.ALL.first())
        }
        val perfect = OnDeviceIntentClassifier.evaluate(cases) { it.expectedIntent }
        assertEquals(cases.size, perfect.total)
        assertEquals(cases.size, perfect.correct)
        assertTrue(perfect.passed)

        val belowCases = OnDeviceIntentClassifier.evaluate(cases.drop(1)) { it.expectedIntent }
        assertEquals(OnDeviceIntentClassifier.MIN_OFFLINE_CASES - 1, belowCases.total)
        assertFalse("样本数不足不得上线", belowCases.passed)

        val wrong = (0 until cases.size).map { i ->
            val expected = if (i % 5 == 0) "wrong_intent" else IntentType.ALL.first()
            OnDeviceIntentClassifier.EvalCase("任务$i", "摘要$i", expected)
        }
        val lowAccuracy = OnDeviceIntentClassifier.evaluate(wrong) { it.expectedIntent }
        assertEquals(0.8, lowAccuracy.accuracy, 0.0001)
        assertFalse("准确率低于 85% 不得上线", lowAccuracy.passed)
    }

    @Test
    fun `evaluate 空样本集不通过`() {
        val report = OnDeviceIntentClassifier.evaluate(emptyList()) { null }
        assertEquals(0, report.total)
        assertFalse(report.passed)
    }

    @Test
    fun `默认关闭且未启用时分类直接返回 null`() = runBlocking {
        OnDeviceIntentClassifier.enabled = false
        val result = OnDeviceIntentClassifier.classify(
            context = mockk<Context>(),
            snapshot = snapshot("com.example.app", element(0, "设置", clickable = true)),
            pageType = "normal",
            task = "打开设置",
            timeoutMs = 10L,
        )
        assertNull(result)
    }
}
