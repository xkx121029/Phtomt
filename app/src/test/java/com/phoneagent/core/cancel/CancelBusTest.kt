package com.phoneagent.core.cancel

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * R5 统一取消通道回归：代次语义（旧取消不误伤新任务）、监听器即时打断与反注册。
 */
class CancelBusTest {

    @Before
    fun setUp() {
        CancelBus.resetForTest()
    }

    @After
    fun tearDown() {
        CancelBus.resetForTest()
    }

    @Test
    fun `初始与 begin 后均处于未取消状态`() {
        assertFalse(CancelBus.isCancelled())
        CancelBus.cancel()
        CancelBus.begin()
        assertFalse("begin 应清除上一轮的取消标志", CancelBus.isCancelled())
    }

    @Test
    fun `cancel 置位并推进代次_本轮请求可感知`() {
        val epoch = CancelBus.currentEpoch()
        CancelBus.cancel()
        assertTrue(CancelBus.isCancelled())
        assertTrue("取消后同一代次的请求应判定为已取消", CancelBus.isCancelledSince(epoch))
        assertFalse("取消之前更早代次之外的新代次不算", CancelBus.isCancelledSince(CancelBus.currentEpoch()))
    }

    @Test
    fun `上一轮的取消不误伤 begin 之后的新任务`() {
        val oldEpoch = CancelBus.currentEpoch()
        CancelBus.cancel()
        CancelBus.begin()
        assertFalse(CancelBus.isCancelled())
        assertFalse("新任务不应被旧取消旗标误伤", CancelBus.isCancelledSince(oldEpoch))
        assertFalse(CancelBus.isCancelledSince(CancelBus.currentEpoch()))
    }

    @Test
    fun `cancel 立即通知所有监听器_单个监听器异常不影响其它`() {
        val calls = mutableListOf<String>()
        CancelBus.addOnCancelListener { calls += "a" }
        CancelBus.addOnCancelListener { throw IllegalStateException("模拟取消回调异常") }
        CancelBus.addOnCancelListener { calls += "b" }

        CancelBus.cancel()

        assertEquals(listOf("a", "b"), calls)
    }

    @Test
    fun `监听器关闭后不再收到取消通知`() {
        var calls = 0
        val handle = CancelBus.addOnCancelListener { calls++ }
        CancelBus.cancel()
        assertEquals(1, calls)

        handle.close()
        CancelBus.begin()
        CancelBus.cancel()
        assertEquals("关闭后的监听器不应再次触发", 1, calls)
    }

    @Test
    fun `已取消状态下注册的监听器不会立刻回调`() {
        // 调用方约定：注册后再用 isCancelledSince 补竞态窗口，避免旧取消旗标误杀新请求
        CancelBus.cancel()
        var calls = 0
        CancelBus.addOnCancelListener { calls++ }
        assertEquals(0, calls)
    }

    @Test
    fun `同一监听器重复注册只生效一次_关闭即移除`() {
        var calls = 0
        val listener: () -> Unit = { calls++ }
        val first = CancelBus.addOnCancelListener(listener)
        CancelBus.addOnCancelListener(listener)
        CancelBus.cancel()
        assertEquals(1, calls)

        first.close()
        CancelBus.begin()
        CancelBus.cancel()
        assertEquals(1, calls)
    }
}
