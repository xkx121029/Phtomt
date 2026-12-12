package com.phoneagent.overlay

import android.content.Context
import com.phoneagent.core.overlay.OverlayPort
import com.phoneagent.domain.model.PageMemoryHotspot
import com.phoneagent.domain.model.TaskOutcome

/**
 * [OverlayPort] 的原生浮层实现：把端口调用原样转给三个静态入口。
 *
 * 安装点见 PhoneAgentApp.onCreate。这里只做转发，不持有状态：
 * 可见性令牌的每一位对应一个窗口，顺序与截图路径原先的手写实现一致
 * （悬浮窗 → 光标 → 页面标记），恢复时同样逐位判断，避免把没藏过的窗口弹回来。
 */
object AndroidOverlayPort : OverlayPort {

    private const val FLAG_FLOATING = 1
    private const val FLAG_CURSOR = 1 shl 1
    private const val FLAG_MARKS = 1 shl 2

    override fun hideForCapture(): Int {
        var token = 0
        if (FloatingWindowService.setVisible(false)) token = token or FLAG_FLOATING
        if (CursorOverlayService.setVisible(false)) token = token or FLAG_CURSOR
        if (PageMarkOverlayService.setVisible(false)) token = token or FLAG_MARKS
        return token
    }

    override fun restoreAfterCapture(token: Int) {
        if (token and FLAG_FLOATING != 0) runCatching { FloatingWindowService.setVisible(true) }
        if (token and FLAG_CURSOR != 0) runCatching { CursorOverlayService.setVisible(true) }
        if (token and FLAG_MARKS != 0) runCatching { PageMarkOverlayService.setVisible(true) }
    }

    override fun showCursor(context: Context, syncClicks: Boolean) {
        CursorOverlayService.show(context, syncClicks)
    }

    override fun hideCursor() {
        CursorOverlayService.hide()
    }

    override suspend fun cursorPoint(x: Int, y: Int) {
        CursorOverlayService.point(x, y)
    }

    override suspend fun cursorLongPress(x: Int, y: Int, holdMs: Long) {
        CursorOverlayService.longPress(x, y, holdMs)
    }

    override suspend fun cursorSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) {
        CursorOverlayService.swipe(x1, y1, x2, y2, durationMs)
    }

    override fun startFloating(context: Context) {
        FloatingWindowService.start(context)
    }

    override fun updateFloating(
        status: String,
        task: String,
        reasoning: String,
        step: Int,
        total: Int,
        phase: String,
    ) {
        FloatingWindowService.update(
            status = status,
            task = task,
            reasoning = reasoning,
            step = step,
            total = total,
            phase = phase,
        )
    }

    override fun updateThinking(sent: String?, delta: String?) {
        FloatingWindowService.updateThinking(sent = sent, delta = delta)
    }

    override fun interaction(type: String?, title: String?, content: String?, options: List<String>?) {
        FloatingWindowService.interaction(type, title, content, options)
    }

    override fun resetThinking() {
        FloatingWindowService.resetThinking()
    }

    override fun updatePageMarks(context: Context, marks: List<PageMemoryHotspot>) {
        PageMarkOverlayService.update(context, marks)
    }

    override fun hidePageMarks() {
        PageMarkOverlayService.hide()
    }

    override fun setInteractionHandler(handler: ((action: String, payload: String) -> Unit)?) {
        FloatingWindowService.onInteraction = handler
    }

    override fun showDone(outcome: TaskOutcome) {
        FloatingWindowService.showDone(outcome)
    }

    override fun stopFloating(context: Context) {
        FloatingWindowService.stop(context)
    }

    override fun updateReviewText(text: String?) {
        FloatingWindowService.updateReviewText(text)
    }
}