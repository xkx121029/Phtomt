package com.phoneagent.core.design

import androidx.compose.ui.graphics.Color

/**
 * 原生 View 与 Compose 主题共用的原始设计令牌。
 *
 * 为什么放在 core 而不是 ui/theme：悬浮窗、光标覆盖、桌面 Widget 都是原生 View 实现，
 * 不该为了十几个颜色反向依赖 Compose 界面层。ui/theme 的 LightAppColors / DarkAppColors
 * 引用这里的同一份常量，改色只改一处，不会出现「App 换了主题、悬浮窗还是旧色」。
 *
 * 只收两端都要用的色值，不是完整色板；色板的其余字段仍留在 ui/theme/Color.kt。
 */
object DesignTokens {
    // 浅色（默认）：暖纸白底 + 玄青主色
    val Brand = Color(0xFF0E7C66)
    val OnBrand = Color(0xFFFFFFFF)
    val AccentWarm = Color(0xFFB4632A)
    val SurfaceBase = Color(0xFFF7F6F3)
    val SurfaceSunken = Color(0xFFE3E6E0)
    val OnSurfaceBase = Color(0xFF1A1D1B)
    val OnSurfaceRaised = Color(0xFF4B514C)
    val EmptyStateText = Color(0xFF838A83)

    // 深色：深墨底 + 流萤青主色
    val BrandDark = Color(0xFF5FD9B4)
    val OnBrandDark = Color(0xFF04302A)
    val SurfaceBaseDark = Color(0xFF121513)
    val SurfaceSunkenDark = Color(0xFF0C0F0D)
    val OnSurfaceBaseDark = Color(0xFFE8EAE6)
    val OnSurfaceRaisedDark = Color(0xFFB7BDB6)
    val OutlineStrongDark = Color(0xFF8B928A)
}

/**
 * 动效时长与按压缩放：原生浮层与 Compose 界面共用同一档节奏。
 *
 * 与 [com.phoneagent.ui.theme] 的 Motion 常量同源（后者直接引用本对象），
 * 避免浮层为了两个时长去依赖整个 Compose 动画包。
 */
object MotionTokens {
    /** 小元素（提示、徽章、图标过渡） */
    const val Fast = 160

    /** 标准 UI（下拉、选择、卡片过渡） */
    const val Normal = 200

    /** 大面板（弹层、抽屉、页面转场），不超过 300ms */
    const val Slow = 280

    /** 循环动效节拍（呼吸点、骨架微光、边缘光） */
    const val Pulse = 900

    /** 按压缩放比例：按下瞬间缩到 0.97，抬手回 1 */
    const val PressScale = 0.97f
}