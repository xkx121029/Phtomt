package com.phoneagent.data.store

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P0 仪表落盘形态的向下兼容回归：旧存档没有 timings 字段，旧 timing 没有 R2/R3 新增的归因字段，
 * 解码时必须走默认值而不是抛异常导致整份调试记录回载失败。
 */
class DebugRecordsStoreTimingCompatTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test
    fun `旧存档没有 timings 字段时解码为空列表`() {
        val legacy = """{"logs":[],"traces":[],"history":[],"conversation":[],"sessions":[]}"""
        val bundle = json.decodeFromString(DebugRecordsStore.Bundle.serializer(), legacy)
        assertTrue(bundle.timings.isEmpty())
        assertTrue(bundle.sessions.isEmpty())
    }

    @Test
    fun `旧 timing 缺少新增归因字段时使用默认值`() {
        val legacyTiming = """
            {"timings":[{"taskId":1,"step":2,"observeMs":80,"decisionMs":900,"firstTokenMs":300,
            "totalMs":1500,"visionSource":"云端"}]}
        """.trimIndent()
        val bundle = json.decodeFromString(DebugRecordsStore.Bundle.serializer(), legacyTiming)
        assertEquals(1, bundle.timings.size)
        val t = bundle.timings.single()
        org.junit.Assert.assertNull(t.taskName)
        assertEquals(80L, t.observeMs)
        assertEquals(900L, t.decisionMs)
        assertEquals(300L, t.firstTokenMs)
        assertEquals("", t.retryReason)
        assertFalse(t.parseFailed)
        assertFalse(t.settleUnstable)
        assertEquals(0, t.retryCount)
    }

    @Test
    fun `新归因字段可往返编码解码`() {
        val lean = DebugRecordsStore.LeanTiming(
            taskId = 7, step = 3, firstTokenMs = 220, retryCount = 1, localDecision = true,
            retryReason = "decision_exception", parseFailed = true, settleUnstable = true,
        )
        val text = json.encodeToString(DebugRecordsStore.LeanTiming.serializer(), lean)
        val back = json.decodeFromString(DebugRecordsStore.LeanTiming.serializer(), text)
        assertEquals("decision_exception", back.retryReason)
        assertTrue(back.parseFailed)
        assertTrue(back.settleUnstable)
        assertTrue("新字段应写入 JSON：$text", text.contains("settleUnstable"))
    }
}
