package com.phoneagent.core.ai

import com.phoneagent.domain.model.IntentType

/**
 * 流式早解析的前移触发器（R3）：不等整个 JSON 对象闭合，只要顶层已完整出现的字段
 * 足够构造一条可执行意图（`intent` + 该意图的必需字段，如 tap 的 `target`、input 的 `target`+`text`），
 * 就拼出一个合法的小 JSON 交给解析器并提前停止消费流。
 *
 * 设计取舍：
 * - 覆盖全部合法意图：有必填字段的按 [REQUIRED_FIELDS] 收敛（字段未齐继续等），
 *   无参意图（back/home/refresh 等）放进 [NO_ARG_INTENTS]，`intent` 一闭合就早停；
 * - 只扫描顶层对象的完整字段：字符串转义、嵌套对象/数组括号都按 JSON 词法跳过；
 * - 顶层是数组或对象前有解释文字时返回 null，交回既有「整段闭合」路径，不改变数组只取首个的约定。
 *
 * 纯 Kotlin 无 Android 依赖，可直接单测。
 */
internal object PartialIntentParser {

    /**
     * 各意图早停前必须已收齐的顶层字段。
     *
     * 覆盖口径：凡是「缺了某个字段就无法执行 / 执行了也不是模型本意」的意图，都必须把该字段列进来；
     * 无参意图（back/home/refresh 等）放进 [NO_ARG_INTENTS]，`intent` 字段一闭合即可早停。
     * 新增意图时若两边都没登记，[tryBuild] 会保守地返回 null（等整段闭合），不会误执行半截意图。
     */
    private val REQUIRED_FIELDS: Map<String, List<String>> = mapOf(
        IntentType.TAP to listOf("target"),
        IntentType.LONG_PRESS to listOf("target"),
        IntentType.INPUT to listOf("target", "text"),
        IntentType.SCROLL_TO to listOf("target"),
        IntentType.SWIPE to listOf("direction"),
        IntentType.PRESS to listOf("key"),
        IntentType.OPEN_APP to listOf("app"),
        IntentType.WAIT to listOf("wait_ms"),
        IntentType.WRITE_DOC to listOf("text", "summary"),
        IntentType.BROWSE_CLICK to listOf("target"),
        IntentType.BROWSE_INPUT to listOf("target", "text"),
        IntentType.BROWSE_SCROLL to listOf("direction"),
        IntentType.BROWSE_WAIT to listOf("target"),
        IntentType.WEB_SEARCH to listOf("text"),
        IntentType.BROWSE_OPEN to listOf("uri"),
        IntentType.SHELL to listOf("command"),
        IntentType.A11Y to listOf("endpoint", "args"),
        // 有载荷的沟通/收尾/取数意图：载荷字段没到就早停会丢掉模型本意
        IntentType.FINISH to listOf("summary"),
        IntentType.GIVE_UP to listOf("reason"),
        IntentType.SAY to listOf("text"),
        IntentType.SHOW_AGENT to listOf("text"),
        IntentType.SEE to listOf("text"),
        IntentType.REMEMBER to listOf("text"),
        IntentType.FETCH to listOf("uri"),
        IntentType.SET_TIMER to listOf("duration_seconds"),
        IntentType.DEVICE_QUERY to listOf("kind"),
        IntentType.ANNOTATE to listOf("target"),
        // 系统直连族：op 是分派键，缺了就无法落到具体实现
        IntentType.DEVICE_INFO to listOf("op"),
        IntentType.DEVICE_CONTROL to listOf("op"),
        IntentType.SYSTEM_SETTINGS to listOf("op"),
        IntentType.CLIPBOARD to listOf("op"),
        IntentType.ALARM_MANAGE to listOf("op"),
        IntentType.CALENDAR_OP to listOf("op"),
        IntentType.VIRTUAL_DISPLAY to listOf("op"),
        IntentType.MEMORY_WRITE to listOf("op"),
        IntentType.FILE_READ to listOf("op"),
        IntentType.FILE_WRITE to listOf("op"),
        IntentType.APP_MANAGE to listOf("op"),
        IntentType.TERMINAL_OP to listOf("op"),
        IntentType.PERSONAL_READ to listOf("op"),
    )

    /**
     * 无必填参数的意图：`intent` 字段一闭合即可早停，不必等 reasoning/expected 等展示字段。
     * 这些意图缺省参数时端侧有明确默认行为（如 back 走系统返回、browse_read 读当前页）。
     */
    private val NO_ARG_INTENTS: Set<String> = setOf(
        IntentType.BACK, IntentType.HOME, IntentType.REFRESH, IntentType.SEARCH, IntentType.SEND,
        IntentType.CONFIRM, IntentType.CLOSE, IntentType.SHARE, IntentType.COLLECT, IntentType.COPY,
        IntentType.DELETE, IntentType.DOWNLOAD, IntentType.ADD, IntentType.SWITCH, IntentType.CLEAR_INPUT,
        IntentType.BROWSE_READ, IntentType.BROWSE_BACK, IntentType.BROWSE_INFO, IntentType.BROWSE_RELOAD,
        IntentType.NOTIF_READ, IntentType.NOTIF_CLEAR, IntentType.MEMORY_GET, IntentType.ASSISTANT,
    )

    /** 该意图是否已纳入早停覆盖（有必填字段 / 无参 / 特殊形态三选一）；供覆盖度单测守住新增意图 */
    internal fun covers(intent: String): Boolean =
        intent in REQUIRED_FIELDS || intent in NO_ARG_INTENTS ||
            intent == IntentType.OPEN || intent == IntentType.SET_ALARM || intent == IntentType.WAIT_FOR

    /**
     * 尝试从尚未闭合的流式正文中提取「字段已齐」的局部 JSON 对象文本。
     * 返回 null 表示还没到早停时机（或正文形态不适合早停）。
     */
    // 字段扫描是一串前置守卫，早退比套嵌套 if 更清楚，此处按规则豁免
    @Suppress("ReturnCount")
    fun tryBuild(text: CharSequence): String? {
        val start = skipLeadingNoise(text) ?: return null
        val fields = collectCompleteFields(text, start) ?: return null
        if (fields.isEmpty()) return null
        val byKey = fields.associateBy { it.key }
        val intentRaw = byKey["intent"]?.rawValue ?: return null
        val intent = decodeJsonString(intentRaw) ?: return null
        if (intent.isEmpty()) return null
        val complete = when {
            // open 有两种合法形态：uri，或 app + page
            intent == IntentType.OPEN -> "uri" in byKey || ("app" in byKey && "page" in byKey)
            // set_alarm：hour+minute 或口语时间 when 二选一
            intent == IntentType.SET_ALARM -> ("hour" in byKey && "minute" in byKey) || "when" in byKey
            // wait_for：等文字出现或等应用进前台，二选一
            intent == IntentType.WAIT_FOR -> "text" in byKey || "app" in byKey
            intent in NO_ARG_INTENTS -> true
            else -> REQUIRED_FIELDS[intent]?.all { it in byKey } ?: false
        }
        if (!complete) return null
        return fields.joinToString(separator = ",", prefix = "{", postfix = "}") { "${it.rawKey}:${it.rawValue}" }
    }

    private class Field(val rawKey: String, val key: String, val rawValue: String)

    /** 跳过前导空白与可选 ```json 围栏；对象之前有其它解释文字时不参与早停 */
    @Suppress("ReturnCount")
    private fun skipLeadingNoise(text: CharSequence): Int? {
        var i = 0
        while (i < text.length && text[i].isWhitespace()) i++
        if (i >= text.length) return null
        if (text[i] == '`') {
            while (i < text.length && text[i] != '\n') i++
            if (i >= text.length) return null
            i++
            while (i < text.length && text[i].isWhitespace()) i++
        }
        return i.takeIf { it < text.length && text[it] == '{' }
    }

    // 顶层字段扫描是紧凑的状态循环，拆开反而看不清边界推进，此处按规则豁免
    @Suppress("ReturnCount", "LoopWithTooManyJumpStatements", "CyclomaticComplexMethod")
    private fun collectCompleteFields(text: CharSequence, objectStart: Int): List<Field>? {
        var i = objectStart + 1
        val out = ArrayList<Field>()
        while (i < text.length) {
            i = skipWs(text, i)
            if (i >= text.length) return out
            when (text[i]) {
                ',' -> { i++; continue }
                '}' -> return out
                '"' -> Unit
                else -> return out // 形态异常：停止早停，等完整闭合路径处理
            }
            val keyEnd = scanString(text, i) ?: return out
            val rawKey = text.subSequence(i, keyEnd + 1).toString()
            val key = decodeJsonString(rawKey) ?: return out
            i = skipWs(text, keyEnd + 1)
            if (i >= text.length || text[i] != ':') return out
            i = skipWs(text, i + 1)
            if (i >= text.length) return out
            val valueEnd = scanValue(text, i) ?: return out
            out += Field(rawKey, key, text.subSequence(i, valueEnd).toString())
            i = valueEnd
        }
        return out
    }

    private fun skipWs(text: CharSequence, from: Int): Int {
        var i = from
        while (i < text.length && text[i].isWhitespace()) i++
        return i
    }

    /** 从开引号位置扫描到闭引号，返回闭引号下标；未闭合返回 null */
    // 逐字符状态机：转义与闭引号各有一条 continue/return，保留单层循环更易核对边界
    @Suppress("ReturnCount", "LoopWithTooManyJumpStatements")
    private fun scanString(text: CharSequence, start: Int): Int? {
        if (start >= text.length || text[start] != '"') return null
        var i = start + 1
        var escaping = false
        while (i < text.length) {
            val c = text[i]
            if (escaping) { escaping = false; i++; continue }
            if (c == '\\') { escaping = true; i++; continue }
            if (c == '"') return i
            i++
        }
        return null
    }

    /** 扫描一个完整 JSON 值，返回结束位置（exclusive）；未完整返回 null */
    @Suppress("ReturnCount", "ComplexCondition")
    private fun scanValue(text: CharSequence, start: Int): Int? {
        val c = text[start]
        if (c == '"') {
            val end = scanString(text, start) ?: return null
            return end + 1
        }
        if (c == '{' || c == '[') {
            val end = scanBracket(text, start) ?: return null
            return end + 1
        }
        // 原始值（数字/布尔/null）：必须遇到分隔符才算结束——流可能在数字中间截断（12 → 120）
        var i = start
        while (i < text.length) {
            val ch = text[i]
            if (ch.isWhitespace() || ch == ',' || ch == '}' || ch == ']') {
                return i.takeIf { it > start }
            }
            i++
        }
        return null
    }

    /** 括号配对扫描（跳过字符串与转义），返回匹配的闭括号下标；未闭合返回 null */
    // 逐字符状态机：字符串内的转义与括号深度需要多条 continue 分支，此处按规则豁免
    @Suppress("LoopWithTooManyJumpStatements")
    private fun scanBracket(text: CharSequence, start: Int): Int? {
        val open = text[start]
        val close = if (open == '{') '}' else ']'
        var depth = 0
        var inString = false
        var escaping = false
        var i = start
        while (i < text.length) {
            val c = text[i]
            if (inString) {
                if (escaping) {
                    escaping = false
                } else if (c == '\\') {
                    escaping = true
                } else if (c == '"') {
                    inString = false
                }
                i++
                continue
            }
            when (c) {
                '"' -> inString = true
                open -> depth++
                close -> {
                    depth--
                    if (depth == 0) return i
                }
            }
            i++
        }
        return null
    }

    /** 解码 JSON 字符串字面量（含引号）；非法形态返回 null */
    // JSON 转义解码是逐字符状态机：分支数、嵌套与 unicode 偏移常量都是格式本身决定的，此处按规则豁免
    @Suppress("ReturnCount", "CyclomaticComplexMethod", "NestedBlockDepth", "MagicNumber")
    private fun decodeJsonString(raw: String): String? {
        if (raw.length < 2 || raw.first() != '"' || raw.last() != '"') return null
        val inner = raw.substring(1, raw.length - 1)
        if ('\\' !in inner) return inner
        val sb = StringBuilder(inner.length)
        var i = 0
        while (i < inner.length) {
            val c = inner[i]
            if (c != '\\' || i + 1 >= inner.length) {
                sb.append(c)
                i++
                continue
            }
            when (val n = inner[i + 1]) {
                '"' -> sb.append('"')
                '\\' -> sb.append('\\')
                '/' -> sb.append('/')
                'n' -> sb.append('\n')
                'r' -> sb.append('\r')
                't' -> sb.append('\t')
                'b' -> sb.append('\b')
                'f' -> sb.append('\u000C')
                'u' -> if (i + 5 < inner.length) {
                    inner.substring(i + 2, i + 6).toIntOrNull(16)?.let { sb.append(it.toChar()) }
                    i += 4
                }
                else -> sb.append(n)
            }
            i += 2
        }
        return sb.toString()
    }
}
