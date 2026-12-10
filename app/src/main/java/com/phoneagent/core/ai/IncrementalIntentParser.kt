package com.phoneagent.core.ai

/**
 * 流式决策 JSON 的增量扫描器（Eta 对标结论之二）。
 *
 * 原来的决策链路是「把整个正文收完再解析」：模型吐完最后一个 `}` 之后，
 * 还要等服务端把流关闭（有时还要等结尾的 usage 帧）才能开始解析，白等一段网络尾巴。
 * 这里逐帧扫描正文，一旦第一个顶层 `{...}` 闭合就交给调用方尝试解析；
 * 解析成功即可停止消费，省掉流尾巴。顶层意图数组则等待整个 `[...]` 闭合，
 * 不能把数组里的第一个对象误当成单对象提前返回；数组闭合后扫描器锁存，
 * 即使首个意图解析失败，也不会继续跳到第二个元素。
 *
 * 只做「找出已闭合的顶层 JSON 值」这件纯解析工作，不认识业务字段，
 * 因此不会改变提示词契约，也不影响解析失败时的纠错重发路径。
 *
 * 状态跨帧保留：字符串里的括号、转义字符、嵌套对象/数组都能正确跳过。
 */
internal class IncrementalIntentParser {

    /** 已扫描到的正文位置（正文是只增的 StringBuilder，位置单调递增） */
    private var pos = 0

    /** 当前正在收的顶层对象/数组起点；-1 表示还没遇到 `{` 或 `[` */
    private var start = -1
    private var depth = 0
    private var inString = false
    private var escaping = false

    /** 顶层数组已闭合：不再继续扫描后续对象，防止调用方绕过“只解析第一个意图”。 */
    private var arrayClosed = false

    /** 每次流尝试开始时调用：正文被清空，扫描状态必须一起归零 */
    fun reset() {
        pos = 0
        start = -1
        depth = 0
        inString = false
        escaping = false
        arrayClosed = false
    }

    /**
     * 从 [text] 的当前扫描位置继续往后找，返回下一个已闭合的顶层 JSON 对象或数组。
     * 没有闭合值时返回 null（调用方下一帧再来）。数组闭合一次后固定返回 null。
     */
    // 分派逻辑集中在一处，扁平化拆分会破坏原有可读性，此处按规则豁免
    @Suppress(
        "CyclomaticComplexMethod",
        "LoopWithTooManyJumpStatements",
        "LongMethod",
        "NestedBlockDepth",
        "ReturnCount",
    )
    fun nextObject(text: CharSequence): String? {
        if (arrayClosed) return null
        while (pos < text.length) {
            val c = text[pos]
            pos++
            if (start < 0) {
                startTopLevelValue(text, c)
                continue
            }
            if (escaping) {
                escaping = false
                continue
            }
            if (c == '\\') {
                escaping = true
                continue
            }
            if (c == '"') {
                inString = !inString
                continue
            }
            if (inString) continue
            when (c) {
                '{', '[' -> depth++
                '}', ']' -> {
                    depth--
                    if (depth == 0) {
                        val value = text.subSequence(start, pos).toString()
                        val isArray = text[start] == '['
                        start = -1
                        if (isArray) arrayClosed = true
                        return value
                    }
                }
            }
        }
        return null
    }

    /** 遇到顶层 `{`/`[` 时初始化深度；数组前的普通说明括号不进入数组模式。 */
    private fun startTopLevelValue(text: CharSequence, c: Char) {
        when (c) {
            '[' -> {
                // 只有正文开头的 [ 才直接按顶层数组进入；解释文字里的 [备注] 不锁死扫描。
                if (text.subSequence(0, pos - 1).toString().isBlank()) {
                    start = pos - 1
                    depth = 1
                    inString = false
                    escaping = false
                }
            }

            '{' -> {
                // 兼容 ```json 或解释文字后的数组：首个对象前紧邻的 [ 才是数组起点。
                var bracket = pos - 2
                while (bracket >= 0 && text[bracket].isWhitespace()) bracket--
                if (bracket >= 0 && text[bracket] == '[') {
                    start = bracket
                    depth = 2 // 数组一层 + 当前对象一层
                } else {
                    start = pos - 1
                    depth = 1
                }
                inString = false
                escaping = false
            }
        }
    }
}
