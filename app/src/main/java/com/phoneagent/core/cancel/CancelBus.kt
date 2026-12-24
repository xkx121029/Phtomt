package com.phoneagent.core.cancel

import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicLong

/**
 * R5 统一取消/抢占通道：把原先分散的停止信号（触屏停止、悬浮窗停止按钮、语音喊停、
 * 取消规划、任务 worker 取消）收口到同一个进程级信号。
 *
 * 语义：
 * - [begin]：新一轮任务/规划开始时调用，清除上一轮的取消标志并开启新代次（epoch）；
 * - [cancel]：任意抢占信号调用一次即置位，并立刻通知所有在途请求（已注册的监听器会
 *   同步取消 OkHttp 调用、打断 SSE 读取），保证抢占延迟在百毫秒级；
 * - [isCancelledSince]：调用方在发起请求前记下 [currentEpoch]，请求过程中及结束后以该值
 *   判断「本轮是否被取消」——代次变化说明发生过取消，避免上一轮的取消误伤新一轮。
 *
 * 监听器只用于「立刻打断阻塞 I/O」；协程取消仍由调用方各自的 Job 取消负责，两者互不替代。
 * 不持有任何 Android 依赖，纯 JVM 可直接单测。
 */
object CancelBus {

    private val epoch = AtomicLong(0L)

    @Volatile
    private var cancelled: Boolean = false

    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    /** 开始新一轮：清除取消标志并开启新代次（上一轮在途请求持有的旧代次不再匹配） */
    fun begin() {
        cancelled = false
        epoch.incrementAndGet()
    }

    /** 发出抢占信号：置位并立即通知所有在途监听器（取消调用、停止读流） */
    fun cancel() {
        cancelled = true
        epoch.incrementAndGet()
        listeners.forEach { listener -> runCatching { listener() } }
    }

    /** 当前是否处于已取消状态 */
    fun isCancelled(): Boolean = cancelled

    /** 当前代次：发起请求前记下，用于 [isCancelledSince] */
    fun currentEpoch(): Long = epoch.get()

    /**
     * 自 [startEpoch] 以来是否发生过取消。
     * 仅当当前处于已取消状态且代次已推进（发生过 [cancel]）时返回 true。
     */
    fun isCancelledSince(startEpoch: Long): Boolean = cancelled && epoch.get() != startEpoch

    /**
     * 注册取消监听器（如取消在途 OkHttp Call）。返回句柄在请求结束后关闭以移除监听。
     * 只通知「注册之后」发生的取消；调用方注册后应再用 [isCancelledSince] 检查一次，
     * 补上「取代次 → 注册监听」之间的竞态窗口（避免上一轮残留的取消旗标误伤新请求）。
     */
    fun addOnCancelListener(listener: () -> Unit): AutoCloseable {
        listeners.add(listener)
        return AutoCloseable { listeners.remove(listener) }
    }

    /** 仅测试用：清空状态与监听器 */
    internal fun resetForTest() {
        listeners.clear()
        cancelled = false
        epoch.incrementAndGet()
    }
}
