package com.phoneagent.provider

import android.os.RemoteCallbackList
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/**
 * 观察总线（R1）：Provider 进程内的常驻无障碍事件监听。
 *
 * Provider 本身就是独立进程，无障碍服务实例生命周期由系统管理；这里只做「事件 → 轻量观察帧」的
 * 转换与限流，不持有截图、不读节点树（节点树仍由主应用按需经既有 [A11yBridge] 抓取）。
 *
 * 帧字段（JSON）：
 * - seq：自增序号
 * - deviceTimeMs：SystemClock.uptimeMillis()（事件时间基准）
 * - stableForMs：距最后一次有效变化的时间（用于 R2 静默窗口与模型时间感）
 * - eventType / packageName：来源信息，供主应用按页面/包名分级限流
 * - source：A11Y_EVENT | FULL_FRAME | SERVICE_DOWN
 *
 * 约束：
 * - 事件风暴：按订阅的 throttleMs 限流（高频 VIEW_CONTENT_CHANGED 不会刷爆 Binder）；
 * - 无障碍掉线：服务 onUnbind/onDestroy 调 [onServiceDown]，广播 onSubscriptionClosed 并清空订阅；
 * - 跨进程回调：oneway + RemoteCallbackList；死亡回调在下次广播时顺手清理，避免悬挂订阅。
 */
object ObservationBus {

    /** 默认推送间隔：低于高频事件（~16ms）但高于静默窗口（120ms），既能限流又不丢稳定判定 */
    private const val DEFAULT_THROTTLE_MS = 120L

    private val EVENT_TYPES = setOf(
        AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
        AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
        AccessibilityEvent.TYPE_VIEW_SCROLLED,
        AccessibilityEvent.TYPE_VIEW_FOCUSED,
        AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED,
        AccessibilityEvent.TYPE_WINDOWS_CHANGED,
    )

    private class Sub(
        val token: Int,
        val consumer: IObservationConsumer,
        val throttleMs: Long,
        var lastSentElapsed: Long = Long.MIN_VALUE,
    )

    private val lock = Any()
    private val callbacks = RemoteCallbackList<IObservationConsumer>()
    private val subs = LinkedHashMap<Int, Sub>()
    private var nextToken = 1
    private val seq = AtomicLong(0)

    @Volatile
    private var lastChangeElapsed: Long = 0L

    @Volatile
    private var lastType: String = ""

    @Volatile
    private var lastPackage: String = ""

    /** 订阅观察帧；返回 token（>0），consumer 为空返回 -1 */
    fun subscribe(consumer: IObservationConsumer?, throttleMs: Int): Int {
        if (consumer == null) return -1
        synchronized(lock) {
            val token = nextToken++
            val throttle = if (throttleMs <= 0) DEFAULT_THROTTLE_MS else throttleMs.toLong()
            subs[token] = Sub(token, consumer, throttle)
            runCatching { callbacks.register(consumer) }
            return token
        }
    }

    /** 退订（token 无效时为空操作） */
    fun unsubscribe(token: Int) {
        synchronized(lock) {
            val sub = subs.remove(token) ?: return
            runCatching { callbacks.unregister(sub.consumer) }
        }
    }

    /** 当前是否有订阅者（测试/诊断用） */
    fun hasSubscribers(): Boolean = synchronized(lock) { subs.isNotEmpty() }

    /**
     * 无障碍事件入口：由 ProviderAccessibilityService.onAccessibilityEvent 调用。
     * 只处理白名单事件类型；其余（文本变化、滚动位置等高频噪声）直接忽略。
     */
    fun onEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val type = event.eventType
        if (type !in EVENT_TYPES) return
        val now = SystemClock.uptimeMillis()
        val typeName = typeName(type)
        val pkg = event.packageName?.toString().orEmpty()
        val stableFor = if (lastChangeElapsed <= 0L) 0L else (now - lastChangeElapsed).coerceAtLeast(0L)
        lastChangeElapsed = now
        lastType = typeName
        lastPackage = pkg
        broadcast(typeName, pkg, stableFor, "A11Y_EVENT", now)
    }

    /** 请求一帧完整观察帧（不截屏，仅把当前状态快照推给订阅者） */
    fun requestFullFrame() {
        val now = SystemClock.uptimeMillis()
        val stableFor = if (lastChangeElapsed <= 0L) 0L else (now - lastChangeElapsed).coerceAtLeast(0L)
        broadcast("full_frame", lastPackage, stableFor, "FULL_FRAME", now)
    }

    /**
     * 无障碍服务掉线：通知全部订阅者并清空订阅。
     * 主应用收到 onSubscriptionClosed 后把总线视为不可用，回退固定等待/完整观察。
     */
    fun onServiceDown(reason: String) {
        val snapshot: List<Sub>
        synchronized(lock) {
            snapshot = subs.values.toList()
            subs.clear()
            runCatching { callbacks.kill() }
        }
        snapshot.forEach { sub ->
            runCatching { sub.consumer.onSubscriptionClosed(reason) }
        }
    }

    private fun broadcast(typeName: String, pkg: String, stableForMs: Long, source: String, nowElapsed: Long) {
        val snapshot: List<Sub>
        val dead = ArrayList<Sub>()
        synchronized(lock) {
            if (subs.isEmpty()) return
            val due = ArrayList<Sub>(subs.size)
            for (sub in subs.values) {
                if (!sub.consumer.asBinder().isBinderAlive) {
                    dead += sub
                    continue
                }
                val dueNow = sub.lastSentElapsed == Long.MIN_VALUE ||
                    nowElapsed - sub.lastSentElapsed >= sub.throttleMs
                if (dueNow) {
                    sub.lastSentElapsed = nowElapsed
                    due += sub
                }
            }
            dead.forEach { d ->
                subs.remove(d.token)
                runCatching { callbacks.unregister(d.consumer) }
            }
            snapshot = due
        }
        if (snapshot.isEmpty()) return
        val n = seq.incrementAndGet()
        val json = JSONObject().apply {
            put("seq", n)
            put("deviceTimeMs", nowElapsed)
            put("stableForMs", stableForMs)
            put("eventType", typeName)
            put("packageName", pkg)
            put("source", source)
        }.toString()
        snapshot.forEach { sub ->
            // oneway 回调不阻塞事件线程；单个订阅者异常不影响其他订阅者
            runCatching { sub.consumer.onObservation(json) }
        }
    }

    private fun typeName(type: Int): String = when (type) {
        AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> "window_state_changed"
        AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> "window_content_changed"
        AccessibilityEvent.TYPE_VIEW_SCROLLED -> "view_scrolled"
        AccessibilityEvent.TYPE_VIEW_FOCUSED -> "view_focused"
        AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED -> "notification_state_changed"
        AccessibilityEvent.TYPE_WINDOWS_CHANGED -> "windows_changed"
        else -> "type_$type"
    }
}
