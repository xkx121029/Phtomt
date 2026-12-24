package com.phoneagent.device.vision

import android.content.Context
import com.phoneagent.core.log.AppLog
import com.phoneagent.domain.model.AgentIntent
import com.phoneagent.domain.model.IntentType
import com.phoneagent.domain.model.ScreenSnapshot
import com.phoneagent.domain.rules.effectiveLabel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/**
 * R4 端侧 3B 意图分类器：把「观察帧文本摘要 + 意图 id 清单」交给端侧 3B，
 * 通过 GBNF 约束解码把输出限制为 65 类意图 id 之一（见 [IntentType.ALL]），
 * 作为 [com.phoneagent.domain.rules.LocalDecisionEngine] 规则的「模型化」补充。
 *
 * 上线门槛（P3 硬门槛）：[enabled] 默认关闭；须先用 [evaluate] 在离线评测集上达到
 * [MIN_OFFLINE_ACCURACY] 且样本数 ≥ [MIN_OFFLINE_CASES] 才允许打开。分类器超时/异常/输出非法
 * 一律返回 null，由调用方退回规则/云端路径，不影响正常决策。
 */
object OnDeviceIntentClassifier {

    private const val TAG = "IntentClassifier"

    /** 是否启用（离线评测达标前保持 false；打开后仅在本地规则未命中时作为补充） */
    @Volatile
    var enabled: Boolean = false

    /** 离线评测硬门槛：样本数下限与准确率门槛 */
    const val MIN_OFFLINE_CASES = 20
    const val MIN_OFFLINE_ACCURACY = 0.85

    /** 单次分类等待上限：超时即退回规则（原生侧另有 15s 兜底看门狗，防止阻塞线程永久占用） */
    const val DEFAULT_TIMEOUT_MS = 3_000L

    private const val MAX_TOKENS = 16
    private const val MAX_SUMMARY_CHARS = 1_200
    private const val MAX_ELEMENTS = 12
    private const val MAX_LABEL_CHARS = 40
    private const val MAX_TASK_CHARS = 200
    private const val MAX_RAW_LOG_CHARS = 60
    private const val CLASSIFIER_CONFIDENCE = 0.6

    /** 分类请求放到独立 IO 作用域：超时只放弃等待，不打断阻塞中的 JNI 调用 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 同一时刻只允许一个在途分类，避免超时后旧请求堆积占满 CPU */
    private val inFlight = AtomicBoolean(false)

    /**
     * 构造观察帧文本摘要（纯逻辑，可单测）：包名 + 页面类型 + 少量有信息量的元素。
     * 只用于分类器输入，不进入任何提示词快照（[com.phoneagent.engine.prompt.PromptCatalog] 仍是唯一提示词源）。
     */
    fun buildSummary(snapshot: ScreenSnapshot, pageType: String): String = buildString {
        append("应用：").append(snapshot.packageName ?: "未知").append('\n')
        append("页面类型：").append(pageType).append('\n')
        val interactive = snapshot.elements.filter {
            it.clickable || it.editable || it.scrollable || it.effectiveLabel() != null
        }
        val picked = (if (interactive.isNotEmpty()) interactive else snapshot.elements).take(MAX_ELEMENTS)
        if (picked.isEmpty()) {
            append("无可见元素")
            return@buildString
        }
        append("元素：\n")
        picked.forEach { e -> appendElementLine(e) }
    }.trimEnd()

    /** 单个元素的摘要行：类型 + 标签（密码框脱敏）+ 语义 id + 交互标记 */
    private fun StringBuilder.appendElementLine(e: com.phoneagent.domain.model.UiElement) {
        val label = if (e.isPassword) "【密文】" else e.effectiveLabel().orEmpty().take(MAX_LABEL_CHARS)
        append("- ").append(e.type)
        if (label.isNotBlank()) append("「").append(label).append("」")
        e.semanticId?.takeIf { it.isNotBlank() }?.let { append(" semantic=").append(it) }
        val flags = listOfNotNull(
            "可点".takeIf { e.clickable },
            "可输入".takeIf { e.editable },
            "可滚".takeIf { e.scrollable },
        )
        if (flags.isNotEmpty()) append("[").append(flags.joinToString("/")).append("]")
        append('\n')
    }

    /**
     * 构造分类 prompt（纯逻辑，可单测）：ChatML 格式 + 任务 + 摘要 + 意图 id 清单。
     * 意图 id 清单来自 [IntentType.ALL]，不手抄；长度受限避免拖慢 CPU 预填充。
     */
    fun buildPrompt(
        task: String,
        summary: String,
        intents: List<String> = IntentType.ALL.sortedByDescending { it.length },
    ): String = buildString {
        append("<|im_start|>system\n")
        append("你是手机界面操作的意图分类器。根据当前页面摘要与任务，从给定意图 id 中选择最匹配的一个，")
        append("只输出该意图 id 本身，不要解释、不要引号或其它文字。\n")
        append("可选意图：").append(intents.joinToString(","))
        append("<|im_end|>\n")
        append("<|im_start|>user\n")
        append("任务：").append(task.take(MAX_TASK_CHARS)).append('\n')
        append("页面摘要：\n").append(summary.take(MAX_SUMMARY_CHARS))
        append("\n<|im_end|>\n")
        append("<|im_start|>assistant\n")
    }

    /** 构造 GBNF 文法：root 为意图 id 的枚举（长 id 在前，避免前缀歧义的优先级问题） */
    fun buildGrammar(intents: List<String> = IntentType.ALL.sortedByDescending { it.length }): String {
        val alternatives = intents.joinToString(" | ") { "\"$it\"" }
        return "root ::= $alternatives"
    }

    /** 把模型输出规整为合法意图 id；不在白名单内返回 null */
    fun parseIntent(raw: String?, allowed: Set<String> = IntentType.ALL): String? {
        val cleaned = raw.orEmpty().trim().trim('"', '\'', '`', ' ', '\n', '\r', '。', '.')
        return when {
            cleaned.isEmpty() -> null
            cleaned in allowed -> cleaned
            // 容错：输出带少量多余文字时按最长匹配找白名单里的 id
            else -> allowed.sortedByDescending { it.length }.firstOrNull { cleaned.contains(it) }
        }
    }

    /**
     * 尝试用端侧 3B 分类意图。未启用 / 模型不可用 / 超时 / 输出非法统一返回 null（调用方退回规则或云端）。
     */
    // 多道前置守卫（开关/模型/并发/超时/非法输出）各自早退，语义比层层嵌套更清楚，此处按规则豁免
    @Suppress("ReturnCount")
    suspend fun classify(
        context: Context,
        snapshot: ScreenSnapshot,
        pageType: String,
        task: String,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): AgentIntent? {
        if (!enabled) return null
        if (!NativeVisionEngine.nativeAvailable || !NativeVisionEngine.isModelPresent(context)) return null
        if (!inFlight.compareAndSet(false, true)) return null
        val app = context.applicationContext
        val prompt = buildPrompt(task, buildSummary(snapshot, pageType))
        val grammar = buildGrammar()
        val deferred = scope.async {
            try {
                NativeVisionEngine.classifyIntent(app, prompt, grammar, MAX_TOKENS)
            } finally {
                inFlight.set(false)
            }
        }
        val raw = withTimeoutOrNull(timeoutMs) { deferred.await() }
        if (raw == null) {
            AppLog.w(TAG, "端侧意图分类超时或不可用，退回规则/云端")
            return null
        }
        val id = parseIntent(raw) ?: run {
            AppLog.w(TAG, "端侧意图分类输出非法：${raw.take(MAX_RAW_LOG_CHARS)}")
            return null
        }
        return AgentIntent(
            intent = id,
            reasoning = "端侧3B意图分类",
            confidence = CLASSIFIER_CONFIDENCE,
        )
    }

    // ==================== 离线评测（上线硬门槛） ====================

    /** 离线评测样本：任务 + 页面摘要 + 期望意图 id */
    data class EvalCase(val task: String, val pageSummary: String, val expectedIntent: String)

    /** 离线评测报告：命中数、准确率与是否达到上线门槛 */
    data class EvalReport(
        val total: Int,
        val correct: Int,
        val accuracy: Double,
        val passed: Boolean,
    )

    /**
     * 计算离线评测结果并要求 [MIN_OFFLINE_CASES] 条样本与 ≥ [MIN_OFFLINE_ACCURACY] 准确率。
     * [predict] 由真实模型推理（真机）或测试替身提供，评测逻辑本身纯函数可单测。
     */
    fun evaluate(cases: List<EvalCase>, predict: (EvalCase) -> String?): EvalReport {
        if (cases.isEmpty()) return EvalReport(0, 0, 0.0, false)
        val correct = cases.count { case ->
            parseIntent(predict(case)) == case.expectedIntent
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
