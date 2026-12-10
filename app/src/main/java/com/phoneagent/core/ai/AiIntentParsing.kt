// 本文件里的数字多为设备指令码、位数与毫秒阈值，语义已在紧邻上下文标注，整文件豁免 MagicNumber
@file:Suppress("MagicNumber", "MatchingDeclarationName")
package com.phoneagent.core.ai

import com.phoneagent.core.log.AppLog
import com.phoneagent.domain.model.AgentIntent
import com.phoneagent.domain.rules.EngineRules
import kotlinx.serialization.json.Json

/**
 * 模型输出 → [AgentIntent]：五级兜底（直接解析 / 平衡花括号 / JSON 数组 / 本地修复 / 放弃）。
 *
 * 兜底顺序本身就是可靠性策略：本地修复只要几十微秒，比重发一次（再付首 token + 生成）便宜两个数量级，
 * 所以先修再谈重发。
 */
internal class AiIntentParser(private val json: Json) {

    private val dsml = DsmlIntentParser(json)

    /**
     * 从模型输出中解析 AgentIntent，带多级兜底解析 + 日志。
     * 兜底全部失败时构造 give_up（换为「放弃」，避免误报完成）；
     * 需要在失败时做「纠错重发」的调用方改用 [parseAgentIntentOrNull]。
     */
    internal fun parseAgentIntent(content: String): AgentIntent =
        parseAgentIntentOrNull(content) ?: AgentIntent(
            intent = "give_up",
            reason = "AI 输出无法解析为意图",
            reasoning = "解析失败",
        )

    /** 同 [parseAgentIntent]，但兜底全部失败时返回 null 而非 give_up（供纠错重发判定） */
    // 分派函数多处早退以保证可读性，此处按规则豁免
    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    internal fun parseAgentIntentOrNull(content: String, allowRepair: Boolean = true): AgentIntent? {
        // Step 0a：正文出现 DSML 工具调用标记时只认 DSML。
        // 必须放在所有 JSON 步骤之前：DSML 参数值里本身就可能夹带 JSON，
        // 先跑 JSON 分支会把参数正文当成动作执行，绕过工具名白名单。
        if (dsml.looksLikeDsml(content)) {
            val intent = dsml.parseFirstInvoke(content)
            if (intent != null) {
                DecisionStreamStats.onLocalRepair()
                AppLog.i("AiClient", "DSML 工具调用解析成功：${intent.intent}")
                return intent
            }
            AppLog.w("AiClient", "DSML 工具调用结构不完整或工具名非法，按解析失败处理")
            return null
        }
        // Step 0b：顶层就是数组时必须先按数组解析。否则 Step 1 的反向对象提取会命中
        // 数组最后一个对象，与「只执行数组第一个意图」的既有约定相反。
        if (startsWithJsonArray(content)) {
            // 顶层意图数组解析失败时返回 null，由调用方纠错重发；
            // 不能继续走反向对象提取，否则会静默执行数组最后一个动作。
            return parseFirstArrayIntent(content)
        }
        // Step 1：提取 JSON（支持 ```json 代码块包裹）后直接解析
        try {
            return json.decodeFromString(AgentIntent.serializer(), EngineRules.extractJsonObject(content))
        } catch (e: Exception) {
            AppLog.w("AiClient", "Step1 parse failed: ${e.message}, content: ${content.take(200)}")
        }
        // Step 2：平衡花括号提取第一个完整 JSON 对象（支持嵌套）
        @Suppress("TooGenericExceptionCaught")
        val balanced = extractBalancedJson(content)
        if (balanced != null) {
            try {
                return json.decodeFromString(AgentIntent.serializer(), balanced)
            } catch (e: Exception) {
                AppLog.w("AiClient", "Step2 balanced parse failed: ${e.message}, balanced: ${balanced.take(200)}")
            }
        }
        // Step 3：对象解析失败后，再兼容正文中夹带的 JSON 数组（意图合并的历史输出）
        parseFirstArrayIntent(content)?.let { return it }
        // Step 4：本地修复后再解析一次（补闭合括号 / 去尾逗号 / 去围栏 / 转义裸换行）。
        // 修复是纯端侧几十微秒的操作，比纠错重发便宜两个数量级（重发要再付一次首 token + 生成）；
        // 修不好才交给调用方纠错重发或 give_up 兜底。
        if (allowRepair) {
            @Suppress("TooGenericExceptionCaught")
            val repaired = IntentJsonRepair.repair(content)
            if (repaired != null && repaired != content) {
                try {
                    val parsed = json.decodeFromString(AgentIntent.serializer(), repaired)
                    DecisionStreamStats.onLocalRepair()
                    AppLog.i("AiClient", "本地修复后解析成功，省掉一次纠错重发")
                    return parsed
                } catch (e: Exception) {
                    AppLog.w("AiClient", "Step4 本地修复后仍解析失败：${e.message}")
                }
            }
        }
        // Step 5：全部失败 → 返回 null，由调用方决定纠错重发或 give_up 兜底
        AppLog.e("AiClient", "All parse steps failed. Raw content: ${content.take(300)}")
        return null
    }

    /**
     * 流式每帧的廉价预判：只找 `invoke` 关键字，命中后才做完整归一化与正则解析。
     * 避免普通 JSON 帧每帧都复制整段正文。
     */
    internal fun maybeDsml(content: CharSequence): Boolean =
        content.indexOf("invoke", ignoreCase = true) >= 0

    /**
     * 流式早停专用：正文出现**完整闭合**的 DSML invoke 时才尝试解析。
     *
     * 与 [parseAgentIntentOrNull] 的区别是不在未闭合时返回「失败」——
     * 流尚未结束属于正常状态，调用方应继续等待下一帧。
     */
    internal fun parseClosedDsmlOrNull(content: String): AgentIntent? {
        if (!dsml.looksLikeDsml(content) || !dsml.hasClosedInvoke(content)) return null
        return dsml.parseFirstInvoke(content)
    }

    /**
     * 判断正文（允许解释文字与代码围栏）的首个 JSON 结构是不是数组。
     * 不能只看 `[` 与 `{` 的首次位置：对象里的 args 数组也可能先于对象解析出现，
     * 但那种输入应走对象解析，不能被误判为多意图数组。
     */
    private fun startsWithJsonArray(content: String): Boolean = intentArrayStart(content) != null

    /**
     * 找到第一个“对象是数组首元素”的 `[`。解释文字里的 `[1]`、`[备注]` 不算；
     * 不要求数组闭合，因为截断的意图数组也不能回退去执行最后一个完整对象。
     */
    private fun intentArrayStart(content: String): Int? {
        val firstBrace = content.indexOf('{')
        val beforeObject = if (firstBrace >= 0) content.substring(0, firstBrace).trimEnd() else ""
        return if (beforeObject.endsWith('[')) {
            content.lastIndexOf('[', firstBrace).takeIf { it >= 0 }
        } else {
            null
        }
    }

    /** 解析正文中的意图数组；沿用既有约定，只取第一个元素，后续动作不会静默执行。 */
    @Suppress("TooGenericExceptionCaught")
    private fun parseFirstArrayIntent(content: String): AgentIntent? {
        val start = intentArrayStart(content) ?: content.indexOf('[')
        val array = if (start >= 0) extractBalancedJsonArray(content, start) else null
        return if (array == null) {
            null
        } else {
            try {
                val arr = json.decodeFromString(
                    kotlinx.serialization.builtins.ListSerializer(AgentIntent.serializer()),
                    array,
                )
                arr.firstOrNull()
            } catch (e: Exception) {
                AppLog.w("AiClient", "Array parse failed: ${e.message}")
                null
            }
        }
    }

    /** 提取第一个完整数组，正确跳过字符串与嵌套括号，不使用全文最后一个 `]`。 */
    @Suppress("LoopWithTooManyJumpStatements", "CyclomaticComplexMethod", "ReturnCount")
    private fun extractBalancedJsonArray(content: String, start: Int): String? {
        if (start < 0 || start >= content.length || content[start] != '[') return null
        var depth = 0
        var inString = false
        var escape = false
        for (i in start until content.length) {
            val c = content[i]
            if (escape) { escape = false; continue }
            if (c == '\\') { escape = true; continue }
            if (c == '"') { inString = !inString; continue }
            if (inString) continue
            when (c) {
                '[' -> depth++
                ']' -> {
                    depth--
                    if (depth == 0) return content.substring(start, i + 1)
                }
            }
        }
        return null
    }

    /** 平衡花括号提取第一个完整 JSON 对象（支持嵌套） */
    @Suppress("LoopWithTooManyJumpStatements", "ReturnCount")
    private fun extractBalancedJson(content: String): String? {
        val start = content.indexOf('{')
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escape = false
        for (i in start until content.length) {
            val c = content[i]
            if (escape) { escape = false; continue }
            if (c == '\\') { escape = true; continue }
            if (c == '"') { inString = !inString; continue }
            if (inString) continue
            when (c) {
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return content.substring(start, i + 1) }
            }
        }
        return null
    }
}
