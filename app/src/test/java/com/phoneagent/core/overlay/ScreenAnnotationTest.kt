package com.phoneagent.core.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 屏幕标注数据归一化：形状容错 + 时长夹值（0 不会导致永久停留） */
class ScreenAnnotationTest {

    @Test
    fun 形状_缺省与中文别名都归一化() {
        assertEquals(ScreenAnnotation.SHAPE_CIRCLE, ScreenAnnotation.normalizeShape(null))
        assertEquals(ScreenAnnotation.SHAPE_CIRCLE, ScreenAnnotation.normalizeShape(""))
        assertEquals(ScreenAnnotation.SHAPE_ARROW, ScreenAnnotation.normalizeShape(" 箭头 "))
        assertEquals(ScreenAnnotation.SHAPE_TEXT, ScreenAnnotation.normalizeShape("文字"))
        assertNull(ScreenAnnotation.normalizeShape("star"))
    }

    @Test
    fun 时长_缺省用默认_非正数不永久停留_超上限被夹住() {
        assertEquals(ScreenAnnotation.DEFAULT_DURATION_MS, ScreenAnnotation.normalizeDuration(null))
        assertEquals(ScreenAnnotation.DEFAULT_DURATION_MS, ScreenAnnotation.normalizeDuration(0L))
        assertEquals(ScreenAnnotation.DEFAULT_DURATION_MS, ScreenAnnotation.normalizeDuration(-5L))
        assertEquals(5000L, ScreenAnnotation.normalizeDuration(5000L))
        assertEquals(ScreenAnnotation.MAX_DURATION_MS, ScreenAnnotation.normalizeDuration(999_999L))
    }
}
