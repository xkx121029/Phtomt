package com.phoneagent.domain.model

import kotlinx.serialization.Serializable

/**
 * 页面记忆热点：任务执行中记忆下来的可点击控件。
 * 坐标用 ratio（0~1 相对屏幕比例）而非像素：旋转/换分辨率后标记仍落在原控件附近。
 *
 * 放在 domain 而不是 data.store：它是 overlay 标记层、引擎记忆采集、持久化三方共用的纯模型，
 * 下沉到 domain 后谁都不必为了一个类型去依赖别人的存储实现。
 */
@Serializable
data class PageMemoryHotspot(
    val label: String,
    val semanticId: String = "",
    val ratioX: Float,
    val ratioY: Float,
)