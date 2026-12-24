package com.phoneagent.device.vision

import android.content.Context
import android.graphics.Bitmap
import com.phoneagent.core.log.AppLog
import com.phoneagent.domain.model.AgentIntent
import com.phoneagent.domain.model.AgentIntentTarget
import com.phoneagent.domain.model.IntentType
import com.phoneagent.domain.rules.effectiveLabel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 端侧 3B 视觉决策：把「任务 + 截图 + 控件清单」交给端侧 Qwen2.5-VL-3B，
 * 通过 GBNF 约束解码输出**带 target 的标准意图 JSON**，作为 [com.phoneagent.domain.rules.LocalDecisionEngine]
 * 规则未命中时的端侧模型化补充，与 [OnDeviceIntentClassifier]（纯文本、无 target）互补。
 *
 * 与分类器的区别：
 * - 分类器只吃页面文本摘要，输出意图 id（无坐标/目标），适合 back/home/wait 等无参动作；
 * - 本决策器吃真实截图 + 控件清单，能输出 tap+target（含 text/id/coordinate/hint），覆盖「点某个控件」。
 *
 * 上线门槛（延续 P3 门禁）：[enabled] 默认 false，须先用 [evaluate] 在真机离线评测集上达到
 * [MIN_OFFLINE_CASES] 条样本与 [MIN_OFFLINE_ACCURACY] 准确率才建议打开。
 * 未启用 / 模型不可用 / 超时 / 输出非法一律返回 null，由调用方回退云端，绝不污染主链路。
 *
 * 安全边界：
 * - [ALLOWED_INTENTS] 只收低风险意图（点击/返回/桌面/等待/关闭/完成），不碰支付/删除/发送等不可逆动作；
 * - 输出必过 [parseDecision]：意图白名单 + 置信度阈值 + coordinate 0~1 校验；
 * - 决策结果在 DecisionPhase 中仍走动作模式门控/技能跳过/死循环护栏全链路，不绕过任何安全机制。
 */
object OnDeviceVisionDecider {

    private const val TAG = "VisionDecider"

    /** 是否启用（离线评测达标前保持 false；打开后仅在本地规则未命中时作为补充） */
    @Volatile
    var enabled: Boolean = false

    /** 离线评测硬门槛：样本数下限与准确率门槛 */
    const val MIN_OFFLINE_CASES = 20
    const val MIN_OFFLINE_ACCURACY = 0.80

    /** 单次决策等待上限：超时即退回云端（原生侧另有 30s 兜底看门狗，防止阻塞线程永久占着 CPU） */
    const val DEFAULT_TIMEOUT_MS = 8_000L

    /** 采纳输出的最低置信度；低于此值视为模型不确定，退回云端 */
    const val MIN_CONFIDENCE = 0.55

    private const val MAX_TOKENS = 128
    private const val TIMEOUT_S = 30
    private const val MAX_TASK_CHARS = 200
    private const val MAX_CONTROLS_CHARS = 1_400
    private const val MAX_REASONING_CHARS = 40
    private const val MAX_RAW_LOG_CHARS = 80

    /** 原生侧图片占位符（nativeDetectDecision 会替换为 mtmd 默认媒体标记） */
    const val IMAGE_PLACEHOLDER = "__HPA_IMAGE__"

    /** 允许端侧视觉决策输出的最小意图集合（低风险、语义明确、无需复杂参数） */
    val ALLOWED_INTENTS: Set<String> = setOf(
        IntentType.TAP,
        IntentType.SWIPE,
        IntentType.SCROLL_TO,
        IntentType.BACK,
        IntentType.HOME,
        IntentType.WAIT,
        IntentType.CLOSE,
        IntentType.FINISH,
    )

    /** 目标定位方式白名单（与 AgentIntentTarget.by / IntentResolver 一致） */
    private val ALLOWED_BY = setOf("text", "id", "coordinate", "hint")

    /** 决策请求放到独立 IO 作用域：超时只放弃等待，不打断阻塞中的 JNI 调用 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 同一时刻只允许一个在途决策，避免超时后旧请求堆积占满 CPU */
    private val inFlight = AtomicBoolean(false)

    /**
     * 构造控件清单文本（纯逻辑，可单测）：把语义快照里的可交互元素压成紧凑清单，
     * 供模型把 target 与真实控件对上号。只用于决策输入，不进入提示词快照。
     */
    fun buildControlsText(
        elements: List<com.phoneagent.domain.model.UiElement>,
        maxChars: Int = MAX_CONTROLS_CHARS,
    ): String = buildString {
        // 只保留真正可交互的控件（clickable/editable/scrollable）；纯展示文本不作为点击候选
        val interactive = elements.filter { it.clickable || it.editable || it.scrollable }
        val picked = (if (interactive.isNotEmpty()) interactive else elements).take(16)
        if (picked.isEmpty()) {
            append("（无可见控件）")
            return@buildString
        }
        picked.forEach { e ->
            val label = if (e.isPassword) "【密文】" else effectiveLabel(e).orEmpty().take(40)
            val id = e.semanticId?.takeIf { it.isNotBlank() }
            append("- ").append(e.type)
            if (label.isNotBlank()) append("「").append(label).append("」")
            if (id != null) append(" semantic=").append(id)
            val flags = listOfNotNull(
                "可点".takeIf { e.clickable },
                "可输入".takeIf { e.editable },
                "可滚".takeIf { e.scrollable },
            )
            if (flags.isNotEmpty()) append("[").append(flags.joinToString("/")).append("]")
            append('\n')
            if (length >= maxChars) return@buildString
        }
    }.trimEnd()

    private fun effectiveLabel(e: com.phoneagent.domain.model.UiElement): String? =
        e.effectiveLabel()

    /**
     * 构造视觉决策 prompt（纯逻辑，可单测）：ChatML + 任务 + 控件清单 + 截图占位符 + 输出格式约定。
     * 图片占位符 [IMAGE_PLACEHOLDER] 由原生层替换为 mtmd 默认 media marker。
     */
    fun buildPrompt(task: String, controlsText: String): String = buildString {
        append("<|im_start|>system\n")
        append("你是手机界面操作决策助手。根据截图、用户任务和控件清单，选出**下一步唯一操作**以推进任务，")
        append("只输出一个 JSON 对象，不要解释、不要代码块。\n")
        append("intent 只能是：").append(ALLOWED_INTENTS.sorted().joinToString(",")).append("。\n")
        append("输出格式：{\"intent\":\"...\",\"target\":{\"by\":\"text|id|coordinate|hint\",\"value\":\"...\"},\"direction\":\"up|down|left|right\",\"reasoning\":\"简短中文\",\"confidence\":0.0~1.0}\n")
        append("规则：\n")
        append("1) 需要点击具体控件时 intent=tap，target.by 优先 text（控件文字）或 id（semantic），")
        append("只有清单与截图都定位不到时才用 coordinate，value 为 \"x,y\" 归一化中心坐标(0~1)。\n")
        append("2) 滚动翻页时 intent=swipe 并填 direction；查找并停在目标控件时 intent=scroll_to，target 同 tap。\n")
        append("3) back/home/wait/close/finish 不需 target 与 direction，target/direction 填 null；wait 用于加载中。\n")
        append("4) 涉及支付、删除、发送验证码等不可逆操作时不要输出，至少置信度给低值。\n")
        append("5) 不确定或不需要操作时，输出 wait 并给低置信度。\n")
        append("<|im_end|>\n")
        append("<|im_start|>user\n")
        append("任务：").append(task.take(MAX_TASK_CHARS)).append('\n')
        append("控件清单：\n").append(controlsText.take(MAX_CONTROLS_CHARS)).append('\n')
        append("截图：").append(IMAGE_PLACEHOLDER)
        append("\n<|im_end|>\n")
        append("<|im_start|>assistant\n")
    }

    /**
     * 构造 GBNF 文法（纯逻辑，可单测）：把输出约束为固定意图 JSON，
     * 语法遵循 llama.cpp GBNF（与 nativeClassify / 官方 grammar-json.gbnf 口径一致）。
     */
    fun buildGrammar(): String = buildString {
        append("root ::= \"{\" ws \"\\\"intent\\\":\" ws intent \",\" ws \"\\\"target\\\":\" ws target ")
        append("\",\" ws \"\\\"direction\\\":\" ws direction ")
        append("\",\" ws \"\\\"reasoning\\\":\" ws string \",\" ws \"\\\"confidence\\\":\" ws confidence ws \"}\"\n")
        append("ws ::= [ \\t\\n]*\n")
        append("intent ::= ").append(ALLOWED_INTENTS.sorted().joinToString(" | ") { "\"\\\"$it\\\"\"" }).append('\n')
        append("target ::= \"null\" | \"{\" ws \"\\\"by\\\":\" ws by \",\" ws \"\\\"value\\\":\" ws string ws \"}\"\n")
        append("by ::= \"\\\"text\\\"\" | \"\\\"id\\\"\" | \"\\\"coordinate\\\"\" | \"\\\"hint\\\"\"\n")
        append("direction ::= \"\\\"up\\\"\" | \"\\\"down\\\"\" | \"\\\"left\\\"\" | \"\\\"right\\\"\" | \"null\"\n")
        append("string ::= \"\\\"\" [^\"\\\\]* \"\\\"\"\n")
        append("confidence ::= \"0.\" [0-9]+ | \"1.0\"\n")
    }

    /**
     * 把模型原始输出解析为标准 [AgentIntent]（纯逻辑，可单测）。
     * 容错：沿用 extractJsonObject 思路，允许输出前后带解释文字；
     * 严格：意图白名单、置信度阈值、tap/scroll_to 必须有合法 target、swipe 必须有合法 direction、coordinate 0~1 校验。
     * 任一不合法返回 null（调用方回退云端）。
     */
    fun parseDecision(raw: String?, minConfidence: Double = MIN_CONFIDENCE): AgentIntent? {
        val obj = extractJsonObject(raw) ?: return null
        val intent = obj["intent"]?.jsonPrimitive?.contentOrNull ?: return null
        if (intent !in ALLOWED_INTENTS) return null
        val confidence = obj["confidence"]?.jsonPrimitive?.doubleOrNull ?: return null
        if (!confidence.isFinite() || confidence < minConfidence || confidence > 1.0) return null

        val targetEl = obj["target"]
        // 需要定位目标的意图：tap / scroll_to 必须有合法 target；其余意图忽略 target（null / 对象 / 省略都接受）
        val target = if (intent == IntentType.TAP || intent == IntentType.SCROLL_TO) {
            val t = (targetEl as? kotlinx.serialization.json.JsonObject)?.takeIf { it.isNotEmpty() } ?: return null
            val by = t["by"]?.jsonPrimitive?.contentOrNull ?: return null
            val value = t["value"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (by !in ALLOWED_BY || value.isEmpty()) return null
            if (by == "coordinate" && !isValidCoordinate(value)) return null
            AgentIntentTarget(by = by, value = value)
        } else {
            null
        }
        // 只有 swipe 需要方向；其余意图忽略 direction（null / 省略都接受）
        val direction = if (intent == IntentType.SWIPE) {
            obj["direction"]?.jsonPrimitive?.contentOrNull?.lowercase()
                ?.takeIf { it in setOf("up", "down", "left", "right") } ?: return null
        } else {
            null
        }
        val reasoning = obj["reasoning"]?.jsonPrimitive?.contentOrNull
            ?.take(MAX_REASONING_CHARS)?.takeIf { it.isNotBlank() }
        return AgentIntent(
            intent = intent,
            target = target,
            direction = direction,
            reasoning = "端侧3B视觉决策${if (reasoning != null) "：$reasoning" else ""}",
            confidence = confidence,
        )
    }

    /** coordinate 值形如 "0.5,0.3"，两个分量都在 0~1 */
    private fun isValidCoordinate(value: String): Boolean {
        val parts = value.split(',')
        if (parts.size != 2) return false
        val x = parts[0].trim().toDoubleOrNull() ?: return false
        val y = parts[1].trim().toDoubleOrNull() ?: return false
        return x in 0.0..1.0 && y in 0.0..1.0
    }

    /** 从可能带解释文字的输出中提取第一个合法 JSON 对象 */
    private fun extractJsonObject(raw: String?): kotlinx.serialization.json.JsonObject? {
        if (raw.isNullOrBlank()) return null
        val s = raw.trim()
        val start = s.indexOf('{')
        if (start < 0) return null
        var depth = 0
        var inStr = false
        var escaped = false
        for (i in start until s.length) {
            val c = s[i]
            if (inStr) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inStr = false
                }
                continue
            }
            when (c) {
                '"' -> inStr = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) {
                        return runCatching {
                            kotlinx.serialization.json.Json.parseToJsonElement(s.substring(start, i + 1))
                        }.getOrNull() as? kotlinx.serialization.json.JsonObject
                    }
                }
            }
        }
        return null
    }

    /**
     * 尝试用端侧 3B 视觉做决策。未启用 / 无截图 / 模型不可用 / 超时 / 输出非法统一返回 null。
     */
    // 多道前置守卫（开关/截图/模型/并发/超时/非法输出）各自早退，语义比层层嵌套更清楚，此处按规则豁免
    @Suppress("ReturnCount")
    suspend fun decide(
        context: Context,
        task: String,
        bitmap: Bitmap?,
        controlsText: String,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): AgentIntent? {
        if (!enabled) return null
        if (bitmap == null) return null
        if (!NativeVisionEngine.nativeAvailable || !NativeVisionEngine.isModelPresent(context)) return null
        if (!inFlight.compareAndSet(false, true)) return null
        val app = context.applicationContext
        val prompt = buildPrompt(task, controlsText)
        val grammar = buildGrammar()
        val deferred = scope.async {
            try {
                NativeVisionEngine.detectDecision(app, bitmap, prompt, grammar, MAX_TOKENS, TIMEOUT_S)
            } finally {
                inFlight.set(false)
            }
        }
        val raw = withTimeoutOrNull(timeoutMs) { deferred.await() }
        if (raw == null) {
            AppLog.w(TAG, "端侧视觉决策超时或不可用，回退云端")
            return null
        }
        return parseDecision(raw) ?: run {
            AppLog.w(TAG, "端侧视觉决策输出非法：${raw.take(MAX_RAW_LOG_CHARS)}")
            null
        }
    }

    // ==================== 离线评测（上线硬门槛） ====================

    /** 离线评测样本：任务 + 控件清单 + 期望意图 id */
    data class EvalCase(val task: String, val controlsText: String, val expectedIntent: String)

    /** 离线评测报告：命中数、准确率与是否达到上线门槛 */
    data class EvalReport(
        val total: Int,
        val correct: Int,
        val accuracy: Double,
        val passed: Boolean,
    )

    /**
     * 计算离线评测结果并要求 [MIN_OFFLINE_CASES] 条样本与 ≥ [MIN_OFFLINE_ACCURACY] 准确率。
     * [predict] 由真机模型推理或测试替身提供，评测逻辑本身纯函数可单测。
     */
    fun evaluate(cases: List<EvalCase>, predict: (EvalCase) -> String?): EvalReport {
        if (cases.isEmpty()) return EvalReport(0, 0, 0.0, false)
        val correct = cases.count { case ->
            parseDecision(predict(case))?.intent == case.expectedIntent
        }
        val accuracy = correct.toDouble() / cases.size
        return EvalReport(
            total = cases.size,
            correct = correct,
            accuracy = accuracy,
            passed = cases.size >= MIN_OFFLINE_CASES && accuracy >= MIN_OFFLINE_ACCURACY,
        )
    }
}
