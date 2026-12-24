package com.phoneagent.core.overlay

/**
 * 一条屏幕标注：在目标控件对应的矩形区域上画圈 / 箭头 / 文字。
 *
 * 纯数据、无 Android 依赖：执行层只负责把控件 bounds 换算成 0~1 的屏幕比例，
 * 绘制细节由 overlay 层的覆盖层服务实现。
 * 坐标用比例存储，横竖屏旋转或窗口尺寸变化后标注仍落在原控件附近。
 */
data class ScreenAnnotation(
    /** 形状：circle（画圈）/ arrow（箭头指向）/ text（文字标注） */
    val shape: String,
    /** 目标控件矩形（相对屏幕宽高的 0~1 比例） */
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    /** 标注文字：shape=text 时必填；circle/arrow 时作为旁注，可为空 */
    val text: String? = null,
    /** 显示时长（毫秒）：0 或负数按默认时长处理，不会永久停留在屏幕上 */
    val durationMs: Long = DEFAULT_DURATION_MS,
) {
    companion object {
        const val SHAPE_CIRCLE = "circle"
        const val SHAPE_ARROW = "arrow"
        const val SHAPE_TEXT = "text"

        /** 默认显示时长：3 秒足够看清，又不会长时间挡住屏幕 */
        const val DEFAULT_DURATION_MS = 3_000L

        /** 显示时长上限：最长 30 秒，避免标注长时间驻留 */
        const val MAX_DURATION_MS = 30_000L

        /** 归一化形状：识别不了返回 null（由调用方给出中文原因） */
        fun normalizeShape(raw: String?): String? = when (raw?.trim()?.lowercase()) {
            null, "" -> SHAPE_CIRCLE
            SHAPE_CIRCLE, "圈", "圆", "圆环" -> SHAPE_CIRCLE
            SHAPE_ARROW, "箭头" -> SHAPE_ARROW
            SHAPE_TEXT, "文字", "文本" -> SHAPE_TEXT
            else -> null
        }

        /** 归一化显示时长：缺省/非正数用默认值，超上限夹到上限 */
        fun normalizeDuration(raw: Long?): Long =
            (raw?.takeIf { it > 0L } ?: DEFAULT_DURATION_MS).coerceAtMost(MAX_DURATION_MS)
    }
}
