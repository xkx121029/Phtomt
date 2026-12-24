package com.phoneagent.core.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * R3 流式早解析前移：字段已齐时从「尚未闭合」的正文里拼出合法小 JSON，字段未齐/N 形态异常时返回 null。
 */
class PartialIntentParserTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `tap 的 target 闭合后即可早停_不等尾部 reasoning`() {
        val partial = PartialIntentParser.tryBuild(
            """{"intent":"tap","target":{"by":"text","value":"设置"},"reasoning":"因为还""",
        )
        assertNotNull(partial)
        val obj = json.parseToJsonElement(partial!!).jsonObject
        assertEquals("tap", obj["intent"]?.jsonPrimitive?.content)
        assertEquals("设置", obj["target"]!!.jsonObject["value"]?.jsonPrimitive?.content)
    }

    @Test
    fun `input 需要 target 与 text 都收齐才早停`() {
        val targetOnly = """{"intent":"input","target":{"by":"id","value":"q"},"text":"你好"""
        assertNull("text 字符串未闭合时不能早停", PartialIntentParser.tryBuild(targetOnly))

        val both = """{"intent":"input","target":{"by":"id","value":"q"},"text":"你好","reasoning":"x"""
        val partial = PartialIntentParser.tryBuild(both)
        assertNotNull(partial)
        val obj = json.parseToJsonElement(partial!!).jsonObject
        assertEquals("你好", obj["text"]?.jsonPrimitive?.content)
    }

    @Test
    fun `wait_ms 纯数字必须遇到分隔符才算收齐`() {
        assertNull("数字在流中间截断不能当作完整值", PartialIntentParser.tryBuild("""{"intent":"wait","wait_ms":12"""))
        val partial = PartialIntentParser.tryBuild("""{"intent":"wait","wait_ms":1200,"reasoning":"x""")
        assertNotNull(partial)
        assertEquals("1200", json.parseToJsonElement(partial!!).jsonObject["wait_ms"]?.jsonPrimitive?.content)
    }

    @Test
    fun `open 支持 uri 或 app 加 page 两种形态`() {
        assertNotNull(PartialIntentParser.tryBuild("""{"intent":"open","uri":"weixin://","x":1"""))
        assertNull(PartialIntentParser.tryBuild("""{"intent":"open","app":"设置"""))
        val partial = PartialIntentParser.tryBuild("""{"intent":"open","app":"设置","page":"wifi","reasoning":"x""")
        assertNotNull(partial)
        val obj = json.parseToJsonElement(partial!!).jsonObject
        assertEquals("设置", obj["app"]?.jsonPrimitive?.content)
        assertEquals("wifi", obj["page"]?.jsonPrimitive?.content)
    }

    @Test
    fun `swipe 与 press 只需方向或按键字段`() {
        assertNotNull(PartialIntentParser.tryBuild("""{"intent":"swipe","direction":"up","reasoning":"x"""))
        assertNotNull(PartialIntentParser.tryBuild("""{"intent":"press","key":"BACK","reasoning":"x"""))
        assertNull(PartialIntentParser.tryBuild("""{"intent":"swipe","reasoning":"x"""))
    }

    @Test
    fun `write_doc 与 shell 字段含逗号引号时扫描不误判`() {
        val shell = """{"intent":"shell","command":"echo \"a,b\"","reasoning":"x"""
        val partial = PartialIntentParser.tryBuild(shell)
        assertNotNull(partial)
        assertEquals("echo \"a,b\"", json.parseToJsonElement(partial!!).jsonObject["command"]?.jsonPrimitive?.content)

        val doc = """{"intent":"write_doc","text":"第一行\n第二行","summary":"摘要","reasoning":"x"""
        val docPartial = PartialIntentParser.tryBuild(doc)
        assertNotNull(docPartial)
        assertEquals("摘要", json.parseToJsonElement(docPartial!!).jsonObject["summary"]?.jsonPrimitive?.content)
        // 只收齐 text 还缺 summary：继续等
        assertNull(PartialIntentParser.tryBuild("""{"intent":"write_doc","text":"正文","reasoning":"x"""))
    }

    @Test
    fun `跳过 markdown 围栏_前置解释文字不参与早停`() {
        val fenced = "```json\n{\"intent\":\"a11y\",\"endpoint\":\"click\",\"args\":{\"id\":1},\"reasoning\":\"x\""
        assertNotNull(PartialIntentParser.tryBuild(fenced))
        val proseFirst = """好的：{"intent":"tap","target":{"by":"id","value":"a"}"""
        assertNull("对象前有解释文字交给整段闭合路径", PartialIntentParser.tryBuild(proseFirst))
    }

    @Test
    fun `无参意图 intent 一闭合即可早停_不等 reasoning`() {
        val partial = PartialIntentParser.tryBuild("""{"intent":"back","reasoning":"因为还""")
        assertNotNull(partial)
        assertEquals("back", json.parseToJsonElement(partial!!).jsonObject["intent"]?.jsonPrimitive?.content)
        assertNotNull(PartialIntentParser.tryBuild("""{"intent":"home","reasoning":"x"""))
        assertNotNull(PartialIntentParser.tryBuild("""{"intent":"browse_read","reasoning":"x"""))
    }

    @Test
    fun `有载荷的意图必须等载荷字段收齐`() {
        assertNull("finish 缺 summary 不能早停", PartialIntentParser.tryBuild("""{"intent":"finish","reasoning":"x"""))
        assertNotNull(PartialIntentParser.tryBuild("""{"intent":"finish","summary":"已完成","reasoning":"x"""))
        assertNull("give_up 缺 reason 不能早停", PartialIntentParser.tryBuild("""{"intent":"give_up","reasoning":"x"""))
        assertNotNull(PartialIntentParser.tryBuild("""{"intent":"give_up","reason":"无法继续","reasoning":"x"""))
        assertNull("say 缺 text 不能早停", PartialIntentParser.tryBuild("""{"intent":"say","reasoning":"x"""))
        assertNotNull(PartialIntentParser.tryBuild("""{"intent":"say","text":"好的","reasoning":"x"""))
        assertNull("web_search 缺 text 不能早停", PartialIntentParser.tryBuild("""{"intent":"web_search","reasoning":"x"""))
        assertNotNull(PartialIntentParser.tryBuild("""{"intent":"web_search","text":"天气","reasoning":"x"""))
    }

    @Test
    fun `set_alarm 与 wait_for 支持二选一形态`() {
        assertNull(PartialIntentParser.tryBuild("""{"intent":"set_alarm","reasoning":"x"""))
        assertNotNull(PartialIntentParser.tryBuild("""{"intent":"set_alarm","when":"明早7点","reasoning":"x"""))
        assertNotNull(PartialIntentParser.tryBuild("""{"intent":"set_alarm","hour":7,"minute":30,"reasoning":"x"""))
        assertNull(PartialIntentParser.tryBuild("""{"intent":"wait_for","reasoning":"x"""))
        assertNotNull(PartialIntentParser.tryBuild("""{"intent":"wait_for","text":"加载完成","reasoning":"x"""))
        assertNotNull(PartialIntentParser.tryBuild("""{"intent":"wait_for","app":"微信","reasoning":"x"""))
    }

    @Test
    fun `系统直连族 op 收齐即可早停`() {
        assertNull(PartialIntentParser.tryBuild("""{"intent":"device_control","reasoning":"x"""))
        assertNotNull(PartialIntentParser.tryBuild("""{"intent":"device_control","op":"flashlight_on","reasoning":"x"""))
        assertNotNull(PartialIntentParser.tryBuild("""{"intent":"clipboard","op":"get","reasoning":"x"""))
        assertNotNull(PartialIntentParser.tryBuild("""{"intent":"file_read","op":"read","path":"/sdcard/a.txt","reasoning":"x"""))
    }

    @Test
    fun `全部合法意图都已纳入早停覆盖`() {
        val missing = com.phoneagent.domain.model.IntentType.ALL.filterNot { PartialIntentParser.covers(it) }
        assertEquals("以下意图未登记早停规则：$missing", emptyList<String>(), missing)
    }

    @Test
    fun `未知意图不参与早停`() {
        assertNull(PartialIntentParser.tryBuild("""{"intent":"unknown_x","target":{"by":"id","value":"a"}"""))
    }

    @Test
    fun `未闭合的嵌套值不会产出半截 JSON`() {
        assertNull(PartialIntentParser.tryBuild("""{"intent":"tap","target":{"by":"text","value":"设置"""))
        assertNull(PartialIntentParser.tryBuild("""{"intent":"tap","target"""))
        assertNull(PartialIntentParser.tryBuild(""))
    }
}
