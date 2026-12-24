package com.phoneagent.ui.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * R5 语音 partial 预取的「高置信前缀」判定：触发词 + 目标片段才值得提前预取。
 */
class VoicePrefetchTriggerTest {

    @Test
    fun `触发词加目标命中并切出目标`() {
        assertEquals(VoicePrefetchPlan("帮我打开", "微信"), VoicePrefetchTrigger.detect("帮我打开微信"))
        assertEquals(VoicePrefetchPlan("打开", "设置"), VoicePrefetchTrigger.detect("打开设置"))
        assertEquals(VoicePrefetchPlan("帮我打个电话给", "妈妈"), VoicePrefetchTrigger.detect("帮我打个电话给妈妈"))
        assertEquals(VoicePrefetchPlan("帮我设一个", "明天"), VoicePrefetchTrigger.detect("帮我设一个明天"))
    }

    @Test
    fun `目标末尾标点被去除`() {
        assertEquals(VoicePrefetchPlan("打开", "天气"), VoicePrefetchTrigger.detect("打开天气，"))
        assertEquals(VoicePrefetchPlan("搜索", "附近的咖啡"), VoicePrefetchTrigger.detect("搜索附近的咖啡。"))
    }

    @Test
    fun `长触发词优先_不残留我打开之类的碎片`() {
        val plan = VoicePrefetchTrigger.detect("帮我搜索附近的咖啡")
        assertEquals("帮我搜索", plan?.trigger)
        assertEquals("附近的咖啡", plan?.target)
    }

    @Test
    fun `半句没有目标时不触发`() {
        assertNull(VoicePrefetchTrigger.detect("帮我打开"))
        assertNull(VoicePrefetchTrigger.detect("打开"))
        assertNull(VoicePrefetchTrigger.detect("设置"))
        // 目标不足两个字符
        assertNull(VoicePrefetchTrigger.detect("打开 A"))
    }

    @Test
    fun `空值或非触发词开头不触发`() {
        assertNull(VoicePrefetchTrigger.detect(null))
        assertNull(VoicePrefetchTrigger.detect(""))
        assertNull(VoicePrefetchTrigger.detect("   "))
        assertNull(VoicePrefetchTrigger.detect("帮我"))
        assertNull(VoicePrefetchTrigger.detect("好的打开微信"))
        assertNull(VoicePrefetchTrigger.detect("今天天气怎么样"))
    }
}
