package com.phoneagent.ui.voice

import android.content.Context
import com.phoneagent.core.log.AppLog
import com.phoneagent.device.provider.ObservationBusClient
import com.phoneagent.device.vision.OnDeviceVision
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** R5 语音预取命中结果：[trigger] 为触发词，[target] 为已说出的目标片段 */
data class VoicePrefetchPlan(
    val trigger: String,
    val target: String,
)

/**
 * R5 早启动：partial 文本的「高置信前缀」判定（纯逻辑，可单测）。
 *
 * 只有出现「触发词 + 目标」两个部分才值得预取——只说「帮我」或「打开」时目标还不明确，
 * 预取没有意义；目标至少两个字符（如「微信」「天气」）才视为可信。
 */
object VoicePrefetchTrigger {

    /** 触发词按长度从长到短排列：先匹配「帮我打开」再匹配「打开」，避免残留「我打开」 */
    private val TRIGGERS = listOf(
        "帮我打开", "帮我启动", "帮我搜索", "帮我搜一下", "帮我查一下", "帮我查",
        "帮我设一个", "帮我设置", "帮我打个电话给", "帮我拨打",
        "打开", "启动", "搜索", "搜一下", "查一下", "设置", "拨打",
    )

    /** partial 太短时容易误命中（如单个字），至少 4 个字符才判定 */
    private const val MIN_PARTIAL_LEN = 4

    /** 目标至少 2 个字符，避免「打开」「设置」这类只有触发词的半句 */
    private const val MIN_TARGET_LEN = 2

    private const val TRAILING_PUNCTUATION = "，。,.!！?？ "

    fun detect(partial: String?): VoicePrefetchPlan? {
        val text = partial?.trim().orEmpty()
        val trigger = if (text.length >= MIN_PARTIAL_LEN) {
            TRIGGERS.firstOrNull { text.startsWith(it) }
        } else {
            null
        }
        val target = trigger?.let { text.removePrefix(it).trim().trimEnd { c -> c in TRAILING_PUNCTUATION } }.orEmpty()
        return if (trigger != null && target.length >= MIN_TARGET_LEN) VoicePrefetchPlan(trigger, target) else null
    }
}

/**
 * R5 语音预取执行器：partial 出现高置信前缀时提前做三件事——
 * 1. 订阅观察总线并请求一帧完整观察帧（页面快照 + 初始元素树，Provider 侧直接推送）；
 * 2. 端侧模型已下载且未加载时预加载（模型会话预热）；
 * 3. 去重：同一前缀只预取一次，新的 partial 追加更多字符时按新目标重新触发。
 *
 * 全部是尽力而为：Provider 未连接 / 模型未下载 / 无权限时静默失败，不影响正常录音与发送流程。
 */
object VoicePrefetch {

    private const val TAG = "VoicePrefetch"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()

    @Volatile
    private var lastKey: String? = null
    private var warmJob: Job? = null

    /**
     * partial 文本变化时调用。返回本次命中的预取计划（未命中或与上次重复返回 null）。
     */
    fun onPartial(context: Context, partial: String?): VoicePrefetchPlan? {
        if (partial.isNullOrBlank()) {
            // 新一轮录音开始/结束：清掉去重键与本轮预取任务
            synchronized(lock) {
                lastKey = null
                warmJob?.cancel()
                warmJob = null
            }
            return null
        }
        return VoicePrefetchTrigger.detect(partial)?.let { plan ->
            val key = "${plan.trigger}|${plan.target}"
            val app = context.applicationContext
            val launched = synchronized(lock) {
                if (key == lastKey) {
                    false
                } else {
                    lastKey = key
                    warmJob?.cancel()
                    warmJob = scope.launch { warm(app) }
                    true
                }
            }
            if (launched) {
                AppLog.i(TAG, "语音 partial 命中预取前缀：$key")
                plan
            } else {
                null
            }
        }
    }

    /** 预取动作：观察帧（页面快照/初始元素树）+ 端侧模型会话预热，失败静默 */
    private suspend fun warm(app: Context) {
        runCatching {
            if (ObservationBusClient.ensureSubscribed(app)) {
                ObservationBusClient.requestFullFrame(app)
            }
        }.onFailure { AppLog.d(TAG, "预取观察帧失败：${it.message}") }
        runCatching {
            if (!OnDeviceVision.modelLoaded && OnDeviceVision.isModelPresent(app)) {
                OnDeviceVision.loadModel(app)
            }
        }.onFailure { AppLog.d(TAG, "预取端侧模型失败：${it.message}") }
    }

    /** 仅测试用：清空去重状态与在途预取 */
    internal fun resetForTest() {
        synchronized(lock) {
            lastKey = null
            warmJob?.cancel()
            warmJob = null
        }
    }
}
