package com.phoneagent.core.ai

import com.phoneagent.core.log.AppLog
import com.phoneagent.domain.model.AgentIntent
import com.phoneagent.domain.model.IntentType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

/**
 * DSML 文本工具调用兜底解析。
 *
 * DeepSeek 系模型或部分转换网关偶尔不返回结构化 `tool_calls`，而是把工具调用按
 * `<|DSML|invoke name="..."><|DSML|parameter ...>` 这样的特殊标记当普通正文吐回来。
 * 这些标记不在 JSON 解析链路的覆盖范围内，会表现为「AI 输出无法解析为意图」。
 *
 * 这里把 DSML 转成和提示词一致的 [AgentIntent] JSON，再复用同一套宽松解码，
 * 不改提示词契约、不改执行语义。三条硬约束：
 * 1. 有 DSML 标记就只认 `invoke`：解析失败交给上层纠错重发，绝不回退去执行参数里的 JSON；
 * 2. 只执行第一个 `invoke`，与「一次只做一个设备动作」的既有约定一致；
 * 3. 未闭合的 `invoke` 视为失败，不拿半截参数执行。
 *
 * 全角变体（`＜｜ＤＳＭＬ｜`）先归一化成 ASCII 再解析，兼容不同网关的字符改写。
 */
internal class DsmlIntentParser(private val json: Json) {

    /** 正文里是否出现 DSML 标记；出现即走本兜底，不再尝试 JSON 分支。 */
    fun looksLikeDsml(content: String): Boolean = MARKER.containsMatchIn(normalize(content))

    /** 是否已经有闭合的 `invoke`；流式早停只看这个，避免半截参数被执行。 */
    fun hasClosedInvoke(content: String): Boolean = CLOSE_INVOKE.containsMatchIn(content)

    /** 解析第一个完整 `invoke`；标记存在但结构不完整时返回 null（fail-closed）。 */
    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    fun parseFirstInvoke(content: String): AgentIntent? {
        val normalized = normalize(content)
        val open = OPEN_INVOKE.find(normalized) ?: return null
        val name = attr(open.groupValues[1], NAME_ATTR) ?: return null
        if (name !in IntentType.ALL) {
            AppLog.w(TAG, "DSML 工具名不在合法意图集合内，拒绝执行：$name")
            return null
        }
        val bodyStart = open.range.last + 1
        val close = CLOSE_INVOKE.find(normalized, bodyStart) ?: run {
            AppLog.w(TAG, "DSML invoke 未闭合，按解析失败处理：$name")
            return null
        }
        val fields = mutableMapOf<String, JsonElement>("intent" to JsonPrimitive(name))
        params(normalized.substring(bodyStart, close.range.first)).forEach { (path, value) ->
            putPath(fields, path, value)
        }
        return try {
            json.decodeFromString(AgentIntent.serializer(), JsonObject(fields).toString())
        } catch (e: Exception) {
            AppLog.w(TAG, "DSML 参数无法映射为意图（$name）：${e.message}")
            null
        }
    }

    /** 参数名支持点号路径（`target.by`），按嵌套对象落位；其余按顶层字段落位。 */
    private fun putPath(fields: MutableMap<String, JsonElement>, path: String, value: JsonElement) {
        val dot = path.indexOf('.')
        if (dot <= 0 || dot == path.lastIndex) {
            fields[path] = value
            return
        }
        val head = path.substring(0, dot)
        val tail = path.substring(dot + 1)
        val nested = (fields[head] as? JsonObject)?.toMutableMap() ?: mutableMapOf()
        putPath(nested, tail, value)
        fields[head] = JsonObject(nested)
    }

    private fun params(body: String): List<Pair<String, JsonElement>> =
        PARAM.findAll(body).mapNotNull { match ->
            val attrs = match.groupValues[1]
            val name = attr(attrs, NAME_ATTR) ?: return@mapNotNull null
            val isString = attr(attrs, STRING_ATTR)?.equals("true", ignoreCase = true) == true
            name to toValue(name, match.groupValues[2].trim(), isString)
        }.toList()

    private fun toValue(name: String, raw: String, isString: Boolean): JsonElement = when {
        isString -> JsonPrimitive(unquote(raw))
        // repeat_days 允许模型写成 "周一,周二" / "mon|tue"，而字段类型是数组。
        name == "repeat_days" && runCatching { json.parseToJsonElement(raw) }.getOrNull() !is JsonArray ->
            JsonArray(splitDays(raw).map(::JsonPrimitive))
        else -> runCatching { json.parseToJsonElement(raw) }.getOrNull() ?: JsonPrimitive(unquote(raw))
    }

    /** 参数值若被 JSON 引号包住则去掉引号；解码失败时退化为去首尾引号。 */
    private fun unquote(raw: String): String {
        val text = raw.trim()
        if (text.length < 2 || !text.startsWith('"') || !text.endsWith('"')) return text
        return runCatching { json.parseToJsonElement(text).jsonPrimitive.content }
            .getOrDefault(text.substring(1, text.length - 1))
    }

    private fun splitDays(raw: String): List<String> =
        raw.trim()
            .removePrefix("[")
            .removeSuffix("]")
            .split(',', '，', '、', '|')
            .map { it.trim().trim('"') }
            .filter { it.isNotEmpty() }

    private fun attr(attrs: String, regex: Regex): String? =
        regex.find(attrs)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }

    /** 全角 ASCII（＜＞｜ＤＳＭＬ 等）统一转半角，后续正则只处理一种形态。 */
    private fun normalize(content: String): String {
        val out = StringBuilder(content.length)
        for (c in content) {
            out.append(if (c.code in FULL_WIDTH_START..FULL_WIDTH_END) (c.code - FULL_WIDTH_OFFSET).toChar() else c)
        }
        return out.toString()
    }

    private companion object {
        private const val TAG = "AiClient"
        private const val FULL_WIDTH_START = 0xFF01
        private const val FULL_WIDTH_END = 0xFF5E
        private const val FULL_WIDTH_OFFSET = 0xFEE0

        /** `<|DSML|` 标记；允许 1~N 个竖线（`<||DSML||` 也能识别）。 */
        private val MARKER = Regex("""<\s*\|+\s*DSML\s*\|+""", RegexOption.IGNORE_CASE)
        private val OPEN_INVOKE = Regex(
            """<\s*\|+\s*DSML\s*\|+\s*invoke\b([^>]*)>""",
            RegexOption.IGNORE_CASE,
        )
        private val CLOSE_INVOKE = Regex(
            """<\s*/\s*\|+\s*DSML\s*\|+\s*/?\s*invoke\s*>""",
            RegexOption.IGNORE_CASE,
        )
        private val PARAM = Regex(
            """<\s*\|+\s*DSML\s*\|+\s*parameter\b([^>]*)>(.*?)""" +
                """<\s*/\s*\|+\s*DSML\s*\|+\s*/?\s*parameter\s*>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        private val NAME_ATTR = Regex("""\bname\s*=\s*["']([^"']+)["']""")
        private val STRING_ATTR = Regex("""\bstring\s*=\s*["']([^"']*)["']""")
    }
}
