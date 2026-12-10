package com.phoneagent.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 工具卡片原子层的口径测试（纯 JVM，不渲染 Compose）。
 *
 * 钉住耗时口径：未完成（null / 0 / 负值）不给数字，避免运行中每帧跳数。
 */
class ToolAtomsTest {

    @Test
    fun `耗时只在跑完后给出`() {
        assertNull(toolTimingText(null))
        assertNull(toolTimingText(0))
        assertNull(toolTimingText(-1))
        assertEquals("450 毫秒", toolTimingText(450))
        assertEquals("2.0 秒", toolTimingText(2000))
        assertEquals("1 分 5 秒", toolTimingText(65_000))
    }
}
