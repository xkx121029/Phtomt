package com.phoneagent.core.overlay

import android.content.Context
import com.phoneagent.domain.model.PageMemoryHotspot
import com.phoneagent.domain.model.TaskOutcome

/**
 * 浮层能力端口（core 层）。
 *
 * 为什么需要它：设备层（无障碍动作执行、截图）需要「临时藏起所有浮层」「画一下点击轨迹」，
 * 但 device 不该在编译期依赖 overlay 的 Service 实现类——那会让设备链路只能在有 Android
 * 浮层运行时的环境里被理解和测试。这里只声明能力，实现由 overlay 在 App 启动时安装。
 *
 * 未安装时全部降级为「什么都不做」：没有浮层，就没有需要藏起或画出来的东西。
 */
interface OverlayPort {

    /**
     * 截图前临时隐藏全部浮层（悬浮窗 + 点击光标 + 页面记忆标记）。
     *
     * @return 本次确实隐藏过的窗口位掩码；原样交给 [restoreAfterCapture]，
     *   保证「没藏过的窗口不会被误弹回来」。
     */
    fun hideForCapture(): Int

    /** 截图结束后恢复 [hideForCapture] 隐藏过的窗口 */
    fun restoreAfterCapture(token: Int)

    /** 显示点击光标覆盖层；[syncClicks] 决定轨迹是并行播放还是等点击闭环 */
    fun showCursor(context: Context, syncClicks: Boolean)

    fun hideCursor()

    /** 光标飞向点击点（挂起：轨迹播放时长计入本步耗时，与直连实现一致） */
    suspend fun cursorPoint(x: Int, y: Int)

    suspend fun cursorLongPress(x: Int, y: Int, holdMs: Long)

    suspend fun cursorSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long)

    /** 启动悬浮窗（调用方已确认开关打开且已有悬浮窗权限） */
    fun startFloating(context: Context)

    /** 推送任务进度；同时写入状态总线（Widget 数据源） */
    fun updateFloating(
        status: String,
        task: String,
        reasoning: String,
        step: Int,
        total: Int,
        phase: String,
    )

    /** 推送 AI 思考（发送内容 + 流式返回） */
    fun updateThinking(sent: String?, delta: String?)

    /** 悬浮窗内交互面板（批准 / 澄清 / 指导）；参数全 null 表示收起 */
    fun interaction(type: String?, title: String?, content: String?, options: List<String>? = null)

    fun resetThinking()

    /** 页面记忆标记：把「记住的入口」画在当前页面上 */
    fun updatePageMarks(context: Context, marks: List<PageMemoryHotspot>)

    fun hidePageMarks()

    /**
     * 显示一条屏幕标注（画圈 / 箭头 / 文字），新标注覆盖旧标注。
     *
     * 复用悬浮窗覆盖层（TYPE_APPLICATION_OVERLAY）绘制，纯视觉提示：
     * 不点击、不拦截触摸、不依赖无障碍；无悬浮窗权限时返回 false（由调用方回注原因）。
     */
    fun showAnnotation(context: Context, annotation: ScreenAnnotation): Boolean

    /** 撤下当前屏幕标注（幂等；自动消失由服务自己计时） */
    fun hideAnnotation()

    /** 悬浮窗内用户操作（批准 / 澄清 / 指导 / 停止）回调；null 表示注销 */
    fun setInteractionHandler(handler: ((action: String, payload: String) -> Unit)?)

    /** 任务收尾卡（成功 / 用户停止 / 失败） */
    fun showDone(outcome: TaskOutcome)

    fun stopFloating(context: Context)

    /** 审核阶段的逐条结论（只写进浮层审核区，不弹新面板） */
    fun updateReviewText(text: String?)
}

/**
 * 端口安装点：由 PhoneAgentApp.onCreate 安装 overlay 侧实现；调用方只读 [impl]。
 *
 * 用可空实现而不是「默认空对象」：安装前后行为完全一致（没装 = 没有浮层能力），
 * 不需要一个永远存在的假实现来掩盖装配缺失。
 */
object Overlays {

    @Volatile
    var impl: OverlayPort? = null
        private set

    fun install(port: OverlayPort) {
        impl = port
    }
}