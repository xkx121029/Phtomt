package com.phoneagent.engine.execution

import com.phoneagent.domain.model.ActionType

/**
 * R2 自适应 settle 的页面分级配置（纯逻辑，可单测）。
 *
 * 观察总线可用时，动作下发后不再固定 `delay(400)`，而是等待「静默窗口」（一段时间内
 * 没有任何新的观察帧）即视为界面稳定；窗口与超时按页面类型取不同初值：
 * - 普通页：120ms 静默 / 3000ms 超时；
 * - 输入法弹出：80ms / 1500ms（键盘动画短促，早点收手）；
 * - 列表/聊天流：180ms / 3200ms（连续内容变化更频繁，窗口放宽避免截到中间态）；
 * - 浏览器/WebView 首屏：150ms / 4500ms（首屏加载慢，超时给足）。
 *
 * 这里的阈值是初始经验值，P0 trace 基线采集后按实测分布调整（见方案第 5 节）。
 * 总线不可用时仍回退 [VerifyRules.stepSettleMs] 的固定等待。
 */
internal object SettlePolicy {

    const val DEFAULT_QUIET_MS = 120L
    const val DEFAULT_TIMEOUT_MS = 3_000L
    const val IME_QUIET_MS = 80L
    const val IME_TIMEOUT_MS = 1_500L
    const val LIST_QUIET_MS = 180L
    const val LIST_TIMEOUT_MS = 3_200L
    const val WEBVIEW_QUIET_MS = 150L
    const val WEBVIEW_TIMEOUT_MS = 4_500L

    /** 静默窗口与总超时（毫秒） */
    data class Profile(val quietMs: Long, val timeoutMs: Long)

    /** 不触碰界面的动作：保持既有极短固定等待，不必走观察总线 */
    private val NO_SETTLE_TYPES = setOf(ActionType.SAY, ActionType.REMEMBER, ActionType.DEVICE_QUERY, ActionType.ANNOTATE)

    /** 输入法类包名/事件特征（小写子串匹配） */
    private val IME_HINTS = listOf("inputmethod", "gboard", "sogou", "iflytek", "baidu.input", ".ime")

    /** 高频内容变化/列表类包名特征 */
    private val LIST_HINTS = listOf("com.tencent.mm", "com.tencent.mobileqq", "com.ss.android")

    /** 浏览器 / WebView 容器包名特征 */
    private val WEBVIEW_HINTS = listOf("chrome", "browser", "webview", "mtt", "emmx")

    /** 该动作是否需要等待页面稳定（false = 说一句/记一条/查设备，不碰界面） */
    fun needsBus(actionType: String): Boolean = actionType !in NO_SETTLE_TYPES

    /**
     * 按动作类型与最近观察帧推断页面分级。
     * 仅做只读特征匹配，识别不到时回退通用阈值。
     */
    fun profile(actionType: String, packageName: String?, eventType: String?): Profile {
        val pkg = packageName.orEmpty().lowercase()
        val evt = eventType.orEmpty().lowercase()
        return when {
            IME_HINTS.any { pkg.contains(it) } || evt == "view_focused" ->
                Profile(IME_QUIET_MS, IME_TIMEOUT_MS)
            WEBVIEW_HINTS.any { pkg.contains(it) } ||
                actionType == ActionType.OPEN ||
                actionType == ActionType.LAUNCH ->
                Profile(WEBVIEW_QUIET_MS, WEBVIEW_TIMEOUT_MS)
            LIST_HINTS.any { pkg.contains(it) } || evt == "view_scrolled" ->
                Profile(LIST_QUIET_MS, LIST_TIMEOUT_MS)
            else -> Profile(DEFAULT_QUIET_MS, DEFAULT_TIMEOUT_MS)
        }
    }
}
