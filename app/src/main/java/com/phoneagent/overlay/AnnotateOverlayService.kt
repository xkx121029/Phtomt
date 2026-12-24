// 本文件里的数字多为像素/比例/毫秒阈值，语义已在紧邻上下文标注，整文件豁免 MagicNumber
@file:Suppress("MagicNumber")
package com.phoneagent.overlay

import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import android.view.WindowManager
import androidx.compose.ui.graphics.toArgb
import com.phoneagent.core.design.DesignTokens
import com.phoneagent.core.overlay.ScreenAnnotation
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * 屏幕标注覆盖层：在目标控件位置画圈 / 箭头 / 文字，给用户做视觉提示。
 *
 * 复用现有悬浮窗覆盖层机制（与 [CursorOverlayService] / [PageMarkOverlayService] 同构）：
 * TYPE_APPLICATION_OVERLAY 全屏透明窗口 + 不拦截触摸 + 不抢焦点，窗口参数统一走
 * [com.phoneagent.core.window.OverlayWindowSpec.passiveFullScreen]，坐标从物理屏顶开始。
 * 不依赖 FloatingWindowService 是否开启、也不依赖无障碍服务；只要求已授予悬浮窗权限。
 *
 * 不透明度沿用 [com.phoneagent.core.window.OverlayWindowSpec.PASSIVE_ALPHA]（0.4），
 * 与光标 / 页面标记共用「叠加后仍低于系统穿透阈值 0.8」的口径；调用方（AndroidOverlayPort）
 * 在标注显示期间让页面标记层让位，保证同时在场不超过三层。
 *
 * 自动消失由服务自己计时（默认 3 秒，上限 30 秒），新标注覆盖旧标注并重新计时。
 * 无悬浮窗权限时 [show] 返回 false，由调用方把中文原因回注给 AI，绝不影响任务执行。
 */
class AnnotateOverlayService : Service() {

    private var windowManager: WindowManager? = null
    private var annotateView: AnnotationView? = null
    private var params: WindowManager.LayoutParams? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    /** 当前这条标注的自动收场任务（新标注覆盖 / 手动撤下时取消） */
    private var dismissTask: Runnable? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        showOverlay()
        applyPending()
        // 不用 STICKY：服务被杀后没有任务支撑的标注不该被系统重建挂回屏幕
        return START_NOT_STICKY
    }

    private fun showOverlay() {
        if (annotateView != null) return
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val view = AnnotationView(this)
        // 不拦截触摸（标注只是提示，触摸必须穿透到下面的真实控件）、不抢焦点、坐标系从物理屏顶开始；
        // 不透明度与「组合覆盖层不得超过 0.8」的口径统一收口在 OverlayWindowSpec
        params = com.phoneagent.core.window.OverlayWindowSpec.passiveFullScreen(clearInsets = true)
        try {
            windowManager?.addView(view, params)
            annotateView = view
        } catch (_: WindowManager.BadTokenException) {
            // 没有悬浮窗权限时静默失败
        } catch (_: Exception) {
        }
    }

    private fun applyPending() {
        val mark = pending
        if (mark == null) {
            // 没有待显示的标注（hide 与启动请求抢跑）：直接收场
            stopSelf()
            return
        }
        val view = annotateView
        if (view == null) {
            // 覆盖层没建起来（权限被收紧 / addView 失败）：清掉待显示状态并收场，
            // 否则调用方会一直认为标注在显示，让位层永远回不来
            pending = null
            val cb = onDismiss
            onDismiss = null
            stopSelf()
            cb?.invoke()
            return
        }
        dismissTask?.let { mainHandler.removeCallbacks(it) }
        view.animate()?.cancel()
        view.annotation = mark
        view.visibility = View.VISIBLE
        // 入场走浮层动效令牌：自下而上 + 淡入
        OverlayMotion.enter(view, fromBottom = 4f)
        scheduleDismiss(mark)
    }

    private fun scheduleDismiss(mark: ScreenAnnotation) {
        val task = Runnable { dismissAnimated(mark) }
        dismissTask = task
        mainHandler.postDelayed(task, ScreenAnnotation.normalizeDuration(mark.durationMs))
    }

    /** 到点淡出：动画结束后撤窗并通知调用方（如恢复页面标记层） */
    private fun dismissAnimated(mark: ScreenAnnotation) {
        if (pending !== mark) return
        dismissTask = null
        val view = annotateView
        if (view == null) {
            finishDismiss(mark)
            return
        }
        OverlayMotion.exit(view, toTop = 4f) { finishDismiss(mark) }
    }

    private fun finishDismiss(mark: ScreenAnnotation) {
        if (pending !== mark) return
        removeOverlay()
        pending = null
        stopSelf()
        val cb = onDismiss
        onDismiss = null
        cb?.invoke()
    }

    /** 立即撤下（hide 路径用，不播放退场动画） */
    private fun dismissNow() {
        dismissTask?.let { mainHandler.removeCallbacks(it) }
        dismissTask = null
        removeOverlay()
        pending = null
        stopSelf()
        val cb = onDismiss
        onDismiss = null
        cb?.invoke()
    }

    private fun removeOverlay() {
        annotateView?.animate()?.cancel()
        annotateView?.let { runCatching { windowManager?.removeView(it) } }
        annotateView = null
        params = null
    }

    override fun onDestroy() {
        dismissTask?.let { mainHandler.removeCallbacks(it) }
        dismissTask = null
        removeOverlay()
        if (instance === this) instance = null
        val cb = onDismiss
        onDismiss = null
        pending = null
        cb?.invoke()
        super.onDestroy()
    }

    companion object {
        @Volatile
        var instance: AnnotateOverlayService? = null
            private set

        /** 待绘制的标注：服务还没起时先记下，挂载后直接刷到 View（新标注覆盖旧标注） */
        @Volatile
        private var pending: ScreenAnnotation? = null

        /** 标注真正撤下时回调（用于恢复被让位的页面标记层） */
        @Volatile
        private var onDismiss: (() -> Unit)? = null

        /**
         * 显示一条标注。
         *
         * @return false 表示没有悬浮窗权限或后台启动服务被拒（调用方据此回注原因）；
         *         true 表示已受理，稍后在屏幕上显示
         */
        fun show(context: Context, annotation: ScreenAnnotation, onDismiss: (() -> Unit)? = null): Boolean {
            if (!android.provider.Settings.canDrawOverlays(context)) return false
            pending = annotation
            AnnotateOverlayService.onDismiss = onDismiss
            val service = instance
            if (service != null) {
                service.mainHandler.post { service.applyPending() }
                return true
            }
            val started = runCatching {
                context.startService(Intent(context, AnnotateOverlayService::class.java))
            }.isSuccess
            if (!started) {
                pending = null
                AnnotateOverlayService.onDismiss = null
            }
            return started
        }

        /** 当前是否有标注正在显示或待显示（用于判断让位层是否该恢复） */
        fun isShowing(): Boolean = pending != null

        /** 撤下当前标注（幂等，无标注时什么也不做） */
        fun hide() {
            pending = null
            val service = instance ?: return
            service.mainHandler.post {
                if (instance === service && pending == null) service.dismissNow()
            }
        }

        /** 截图前隐藏 / 截图后恢复：标注只给用户看，不该被截进画面污染 AI 读屏 */
        fun setVisible(visible: Boolean): Boolean {
            val service = instance ?: return false
            service.mainHandler.post {
                val view = service.annotateView ?: return@post
                view.visibility = if (visible) View.VISIBLE else View.INVISIBLE
            }
            return true
        }
    }
}

/**
 * 标注绘制视图：按比例坐标把目标控件矩形换算成像素，再画圈 / 箭头 / 文字。
 *
 * 所有颜色统一取 [DesignTokens]（暖橙强调色 + 深色标签底 + 白字），不手抄十六进制，
 * 深浅色主题下保持一致；字号跟随系统字体缩放。
 */
private class AnnotationView(context: Context) : View(context) {

    var annotation: ScreenAnnotation? = null
        set(value) {
            field = value
            invalidate()
        }

    private val density = resources.displayMetrics.density
    // 字号跟随系统字体缩放；不再使用已废弃的 scaledDensity getter
    private val scaledDensity = resources.configuration.fontScale * density

    /** 标注强调色：取共享色板的暖橙（与品牌玄青区分，笔迹在任意底图上都醒目） */
    private val accentColor = DesignTokens.AccentWarm.toArgb()

    /** 标签底色与文字：深底白字，在深浅两种页面上都能读清 */
    private val labelBgColor = DesignTokens.OnSurfaceBase.toArgb()
    private val labelTextColor = DesignTokens.OnBrand.toArgb()

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = accentColor
        strokeWidth = 3.5f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = labelBgColor
    }

    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = labelTextColor
        textSize = 14f * scaledDensity
        typeface = Typeface.DEFAULT_BOLD
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val mark = annotation ?: return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        // 比例坐标可能来自不同尺寸的快照：归一化后再换算到当前覆盖层像素
        val l = min(mark.left, mark.right).coerceIn(0f, 1f) * w
        val r = maxOf(mark.left, mark.right).coerceIn(0f, 1f) * w
        val t = min(mark.top, mark.bottom).coerceIn(0f, 1f) * h
        val b = maxOf(mark.top, mark.bottom).coerceIn(0f, 1f) * h
        val target = RectF(l, t, r, b)
        val text = mark.text?.trim().orEmpty()

        when (mark.shape) {
            ScreenAnnotation.SHAPE_ARROW -> {
                drawArrow(canvas, target, w, h)
                if (text.isNotEmpty()) drawLabel(canvas, text, target, w, h)
            }
            ScreenAnnotation.SHAPE_TEXT -> {
                if (text.isNotEmpty()) drawLabel(canvas, text, target, w, h)
            }
            else -> {
                val pad = 10f * density
                val ring = RectF(target.left - pad, target.top - pad, target.right + pad, target.bottom + pad)
                canvas.drawOval(ring, strokePaint)
                if (text.isNotEmpty()) drawLabel(canvas, text, ring, w, h)
            }
        }
    }

    /** 箭头：从目标控件外侧指向控件边缘，优先选周围空间最大的一侧，箭尖不压住控件 */
    private fun drawArrow(canvas: Canvas, target: RectF, w: Float, h: Float) {
        val margin = 14f * density
        val preferLen = 96f * density
        val minLen = 24f * density
        val headLen = 14f * density
        val cx = target.centerX()
        val cy = target.centerY()

        // 四个方向候选：(可用空间, 箭尖落点, 朝外单位向量)
        val candidates = listOf(
            Triple(target.top - margin, PointF(cx, target.top), PointF(0f, -1f)),
            Triple(h - target.bottom - margin, PointF(cx, target.bottom), PointF(0f, 1f)),
            Triple(target.left - margin, PointF(target.left, cy), PointF(-1f, 0f)),
            Triple(w - target.right - margin, PointF(target.right, cy), PointF(1f, 0f)),
        )
        val (space, head, outward) = candidates.maxByOrNull { it.first } ?: return
        val len = space.coerceIn(0f, preferLen).coerceAtLeast(minLen)
        val tail = PointF(
            (head.x + outward.x * len).coerceIn(margin, (w - margin).coerceAtLeast(margin)),
            (head.y + outward.y * len).coerceIn(margin, (h - margin).coerceAtLeast(margin)),
        )
        val dx = head.x - tail.x
        val dy = head.y - tail.y
        if (dx == 0f && dy == 0f) return
        canvas.drawLine(tail.x, tail.y, head.x, head.y, strokePaint)
        // 箭翼：从箭尖朝尾巴方向两侧张开约 30°
        val back = atan2((tail.y - head.y).toDouble(), (tail.x - head.x).toDouble())
        val spread = Math.toRadians(30.0)
        for (delta in doubleArrayOf(-spread, spread)) {
            val ax = head.x + (cos(back + delta) * headLen).toFloat()
            val ay = head.y + (sin(back + delta) * headLen).toFloat()
            canvas.drawLine(head.x, head.y, ax, ay, strokePaint)
        }
    }

    /** 文字标签：圆角胶囊底 + 白字，优先放目标上方，放不下依次落到下方 / 目标内，并限制在屏内 */
    private fun drawLabel(canvas: Canvas, text: String, anchor: RectF, w: Float, h: Float) {
        val padH = 10f * density
        val padV = 6f * density
        val margin = 12f * density
        val gap = 8f * density
        val fm = textPaint.fontMetrics
        val textH = fm.descent - fm.ascent

        val maxTextW = (w - margin * 2 - padH * 2).coerceAtLeast(24f * density)
        val shown = if (textPaint.measureText(text) <= maxTextW) {
            text
        } else {
            // 文本过长时按可用宽度省略尾部，避免标签被屏幕边缘裁掉
            TextUtils.ellipsize(text, textPaint, maxTextW, TextUtils.TruncateAt.END).toString()
        }
        val textW = textPaint.measureText(shown).coerceAtMost(maxTextW)
        val pillW = min(textW + padH * 2, w - margin * 2)
        val pillH = textH + padV * 2

        var top = anchor.top - gap - pillH
        if (top < margin) top = anchor.bottom + gap
        if (top + pillH > h - margin) {
            top = (anchor.centerY() - pillH / 2).coerceIn(margin, (h - margin - pillH).coerceAtLeast(margin))
        }
        val left = (anchor.centerX() - pillW / 2).coerceIn(margin, (w - margin - pillW).coerceAtLeast(margin))
        val pill = RectF(left, top, left + pillW, top + pillH)
        canvas.drawRoundRect(pill, pillH / 2, pillH / 2, labelBgPaint)
        val baseline = top + padV - fm.ascent
        canvas.drawText(shown, left + padH, baseline, textPaint)
    }
}
