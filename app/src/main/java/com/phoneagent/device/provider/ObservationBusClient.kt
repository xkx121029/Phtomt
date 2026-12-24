package com.phoneagent.device.provider

import android.content.Context
import android.os.SystemClock
import com.phoneagent.provider.IObservationConsumer
import com.phoneagent.engine.execution.SettlePolicy
import com.phoneagent.engine.execution.VerifyRules
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * 主应用侧的观察总线帧（R1）。字段与 Provider 侧 `ObservationBus` 输出的 JSON 一一对应。
 *
 * @property receivedAtElapsedMs 本进程收到该帧的时刻（uptimeMillis），用于诊断网络/Binder 延迟
 * @property unstable 等待静默窗口超时仍未见稳定时的标记（仅 [ObservationBusClient] 本地合成）
 */
data class ObservationFrame(
    val seq: Long,
    val deviceTimeMs: Long,
    val stableForMs: Long,
    val eventType: String,
    val packageName: String,
    val source: String,
    val receivedAtElapsedMs: Long,
    val unstable: Boolean = false,
)

/**
 * 观察总线客户端（R1/R2）：对 `IDeviceProvider.subscribeObservation` 的生命周期封装。
 *
 * 职责：
 * 1. **订阅维持**：Provider 绑定成功后订阅一次；连接代次（[ProviderManager.connectionGeneration]）
 *    变化或收到 `onSubscriptionClosed` 后自动重新订阅；不可用时降级让调用方回退固定等待。
 * 2. **帧缓存与流**：[latest] 保留最近一帧；[frames] 供等待静默窗口使用。
 * 3. **自适应 settle**：[settle] 等待静默窗口，超时返回 `false`（unstable）；总线不可用时
 *    回退 [VerifyRules.stepSettleMs] 固定等待并返回 `true`，不改变既有验证语义。
 *
 * 线程模型：AIDL `oneway` 回调在 Binder 线程写入；[settle] 在引擎协程调用，所有可变状态
 * 用 `@Volatile` 或锁保护。
 */
object ObservationBusClient {

    /** 默认订阅限流间隔（与 Provider 侧默认值一致） */
    const val DEFAULT_THROTTLE_MS = 120

    /** 订阅/退订的 AIDL 调用超时 */
    private const val CONTROL_TIMEOUT_MS = 3_000L

    private val frames_ = MutableSharedFlow<ObservationFrame>(
        replay = 1,
        extraBufferCapacity = 16,
    )

    /** 观察帧流（replay=1：订阅者立刻拿到最近一帧，再等后续帧） */
    val frames: SharedFlow<ObservationFrame> = frames_.asSharedFlow()

    @Volatile
    var latest: ObservationFrame? = null
        private set

    @Volatile
    private var token: Int = -1

    @Volatile
    private var subscribedGeneration: Long = -1L

    @Volatile
    private var closedReason: String? = null

    /** 最近一次订阅关闭原因（诊断/测试用）；正常订阅时为 null */
    val lastClosedReason: String? get() = closedReason

    private val subMutex = Mutex()

    private val consumer = object : IObservationConsumer.Stub() {
        override fun onObservation(frameJson: String?) {
            val frame = parseFrame(frameJson.orEmpty(), SystemClock.uptimeMillis()) ?: return
            latest = frame
            frames_.tryEmit(frame)
        }

        override fun onSubscriptionClosed(reason: String?) {
            token = -1
            closedReason = reason?.takeIf { it.isNotBlank() } ?: "closed"
        }
    }

    /**
     * 解析 Provider 推送的观察帧 JSON；字段缺失或 `seq<=0` 视为无效帧返回 null。
     * 解析异常一律吞掉：坏帧不能让 Binder 回调崩掉。
     */
    internal fun parseFrame(json: String, receivedAtElapsedMs: Long = 0L): ObservationFrame? {
        val obj = json.takeIf { it.isNotBlank() }
            ?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?: return null
        val seq = obj.optLong("seq", 0L)
        return if (seq <= 0L) {
            null
        } else {
            ObservationFrame(
                seq = seq,
                deviceTimeMs = obj.optLong("deviceTimeMs", 0L),
                stableForMs = obj.optLong("stableForMs", 0L).coerceAtLeast(0L),
                eventType = obj.optString("eventType"),
                packageName = obj.optString("packageName"),
                source = obj.optString("source"),
                receivedAtElapsedMs = receivedAtElapsedMs,
            )
        }
    }

    /** 当前订阅是否仍对应本次 Provider 连接（未关闭、代次一致且连接在线） */
    private fun isSubscriptionAlive(): Boolean =
        token > 0 &&
            ProviderManager.connected.value &&
            ProviderManager.connectionGeneration == subscribedGeneration

    /**
     * 确保已订阅观察总线。返回是否处于可用状态（调用方据此决定走静默窗口还是固定等待）。
     */
    suspend fun ensureSubscribed(context: Context): Boolean {
        if (isSubscriptionAlive()) return true
        return subMutex.withLock {
            if (isSubscriptionAlive()) return@withLock true
            token = -1
            subscribedGeneration = -1L
            var newToken = -1
            ProviderManager.call(context, CONTROL_TIMEOUT_MS) { remote ->
                newToken = remote.subscribeObservation(consumer, DEFAULT_THROTTLE_MS)
            }
            if (newToken > 0) {
                token = newToken
                subscribedGeneration = ProviderManager.connectionGeneration
                closedReason = null
                true
            } else {
                false
            }
        }
    }

    /** 主动退订（Provider 已不可用或引擎退出时调用；失败静默） */
    suspend fun unsubscribe(context: Context) {
        val current = token
        token = -1
        subscribedGeneration = -1L
        if (current <= 0) return
        runCatching {
            ProviderManager.call(context, CONTROL_TIMEOUT_MS) { remote ->
                remote.unsubscribeObservation(current)
            }
        }
    }

    /** 请求一帧完整观察帧（不截屏，只带当前状态与稳定时长元数据） */
    suspend fun requestFullFrame(context: Context): Boolean {
        if (!isSubscriptionAlive()) return false
        val ok = ProviderManager.call(context, CONTROL_TIMEOUT_MS) { remote ->
            remote.requestObservationFullFrame()
            true
        }
        return ok == true
    }

    /**
     * 自适应 settle（R2）：动作下发后调用，返回界面是否已稳定。
     *
     * - 不碰界面的动作（say/remember/device_query）：保留既有极短固定等待，返回 true；
     * - 观察总线不可用：回退 [VerifyRules.stepSettleMs] 固定等待，返回 true（不误报 unstable）；
     * - 总线可用：按 [SettlePolicy] 页面分级等待静默窗口；窗口内无新帧即稳定返回 true；
     *   - 期间订阅掉线：清订阅并回退固定等待，返回 true；
     *   - 总超时仍不静默：返回 false（unstable），由调用方按未稳定处理/记录，不额外计步。
     */
    suspend fun settle(context: Context, actionType: String): Boolean {
        // 不碰界面的动作直接固定等待；总线不可用时同样回退固定等待（|| 短路保证前者不会触发订阅）
        if (!SettlePolicy.needsBus(actionType) || !ensureSubscribed(context)) {
            delay(VerifyRules.stepSettleMs(actionType))
            return true
        }
        val profile = SettlePolicy.profile(actionType, latest?.packageName, latest?.eventType)
        val quiet = withTimeoutOrNull(profile.timeoutMs) { awaitQuietWindow(profile.quietMs) }
        return when (quiet) {
            true -> true
            false -> {
                // 订阅在等待中失效：降级固定等待，下一次调用会尝试重新订阅
                token = -1
                delay(VerifyRules.stepSettleMs(actionType))
                true
            }
            null -> {
                // 超时仍无静默窗口：标记 unstable（最后一次已知帧仍保留）
                latest?.let { latest = it.copy(unstable = true) }
                false
            }
        }
    }

    /**
     * 等待一段连续 [quietMs] 内没有任何新帧。
     * 返回 true=静默窗口达成且订阅仍存活；false=等待期间订阅失效。
     */
    private suspend fun awaitQuietWindow(quietMs: Long): Boolean {
        var lastSeq = latest?.seq ?: 0L
        while (true) {
            val next = withTimeoutOrNull(quietMs) {
                frames.first { it.seq != lastSeq }
            }
            if (next == null) return isSubscriptionAlive()
            lastSeq = next.seq
        }
    }

    /** 仅测试/重置用：清空本地缓存与订阅状态（不发起跨进程调用） */
    internal fun resetForTest() {
        token = -1
        subscribedGeneration = -1L
        closedReason = null
        latest = null
    }
}
