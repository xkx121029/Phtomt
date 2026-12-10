package com.phoneagent.core.ai

import com.phoneagent.domain.model.AgentIntent
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** DSML 文本工具调用兜底：只认第一个 invoke，结构不完整时 fail-closed。 */
class DsmlIntentParseTest {

    private val json = Json { ignoreUnknownKeys = true }
    private val parser = AiIntentParser(json)

    private fun dsml(body: String) = "<|DSML|tool_calls>\n$body\n</|DSML|tool_calls>"

    private fun invoke(name: String, vararg params: String) = buildString {
        append("<|DSML|invoke name=\"$name\">")
        params.forEach { append(it) }
        append("</|DSML|invoke>")
    }

    private fun param(name: String, value: String, string: Boolean = true) =
        "<|DSML|parameter name=\"$name\" string=\"$string\">$value</|DSML|parameter>"

    @Test
    fun `基础工具调用映射为同等意图`() {
        val raw = dsml(
            invoke(
                "tap",
                param("target.by", "text"),
                param("target.value", "搜索"),
            ),
        )

        val intent = parser.parseAgentIntentOrNull(raw)

        assertEquals("tap", intent?.intent)
        assertEquals("text", intent?.target?.by)
        assertEquals("搜索", intent?.target?.value)
    }

    @Test
    fun `数字与布尔参数按类型落位`() {
        val raw = dsml(
            invoke(
                "device_control",
                param("op", "volume"),
                param("args.level", "30", string = false),
                param("needs_confirmation", "false", string = false),
            ),
        )

        val intent = parser.parseAgentIntentOrNull(raw)

        assertEquals("device_control", intent?.intent)
        assertEquals("volume", intent?.op)
        assertEquals("30", intent?.args?.get("level"))
        assertFalse(intent!!.needsConfirmation)
    }

    @Test
    fun `全角DSML标记同样识别`() {
        val raw = "＜｜ＤＳＭＬ｜invoke name=\"back\"＞＜／｜ＤＳＭＬ｜invoke＞"

        assertEquals("back", parser.parseAgentIntentOrNull(raw)?.intent)
    }

    @Test
    fun `多个invoke只执行第一个`() {
        val raw = dsml(
            invoke("back") +
                invoke("tap", param("target.by", "text"), param("target.value", "确定")),
        )

        assertEquals("back", parser.parseAgentIntentOrNull(raw)?.intent)
    }

    @Test
    fun `未闭合的invoke不会被半截执行`() {
        val raw = "<|DSML|tool_calls>\n<|DSML|invoke name=\"tap\">" +
            param("target.by", "text") + param("target.value", "搜索")

        assertNull(parser.parseAgentIntentOrNull(raw))
    }

    @Test
    fun `有DSML标记时不回退执行参数里的JSON`() {
        val raw = "<|DSML|tool_calls>\n<|DSML|invoke name=\"unknown_tool\">" +
            param("payload", """{"intent":"tap","target":{"by":"text","value":"删除"}}""", string = false) +
            "</|DSML|invoke>\n</|DSML|tool_calls>"

        assertNull("未知工具不能借参数里的 JSON 执行动作", parser.parseAgentIntentOrNull(raw))
    }

    @Test
    fun `普通文本不会误判为DSML`() {
        assertNull(parser.parseAgentIntentOrNull("这里只是在讨论 DSML 的写法，没有任何动作"))
        assertFalse(DsmlIntentParser(json).looksLikeDsml("普通解释文字"))
    }

    @Test
    fun `decodeFromString 与解析器结果一致`() {
        val raw = dsml(invoke("say", param("summary", "好的")))
        val intent: AgentIntent? = parser.parseAgentIntentOrNull(raw)
        assertEquals("say", intent?.intent)
        assertEquals("好的", intent?.summary)
    }

    @Test
    fun `流式未闭合时早停不产出结果_闭合后才产出`() {
        val open = "<|DSML|tool_calls>\n<|DSML|invoke name=\"tap\">" +
            param("target.by", "text")

        assertNull("invoke 未闭合时不应早停执行", parser.parseClosedDsmlOrNull(open))
        assertTrue(parser.maybeDsml(open))

        val closed = open + param("target.value", "确定") + "</|DSML|invoke>"
        val intent = parser.parseClosedDsmlOrNull(closed)
        assertEquals("tap", intent?.intent)
        assertEquals("确定", intent?.target?.value)
    }

    @Test
    fun `普通JSON帧不会被DSML预判命中`() {
        assertFalse(parser.maybeDsml("""{"intent":"tap","target":{"by":"text","value":"确定"}}"""))
    }
}
