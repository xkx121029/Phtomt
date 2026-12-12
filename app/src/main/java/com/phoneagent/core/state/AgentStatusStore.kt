package com.phoneagent.core.state

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * 任务状态总线：引擎每步进度经 FloatingWindowService.update 汇入这里，
 * 桌面 Widget 与快速设置磁贴都读这一份快照，不再各自挂监听。
 *
 * 只存「最后一次推送」：Widget 刷新由推送方顺手触发（见 [WidgetPush.push]），
 * 不引入轮询，也不用为它建常驻连接。
 *
 * 放在 core：引擎、浮层、快捷入口（feature.entry）都要读写同一份快照，
 * 谁都不该为了一条状态去依赖 Android 原生浮层的实现类。
 * Widget 刷新所需的 Context 由 [attach] 在 Application.onCreate 注入。
 */
object AgentStatusStore {

    /** 一次任务状态快照（phase 为引擎 AgentState.Phase 名，done 表示收尾态） */
    data class Snapshot(
        val task: String? = null,
        val status: String? = null,
        val reasoning: String? = null,
        val step: Int = 0,
        val phase: String? = null,
        val done: Boolean = false,
        val updatedAt: Long = 0L,
    )

    private val _snapshot = MutableStateFlow(Snapshot())
    val snapshot: StateFlow<Snapshot> = _snapshot

    /** Widget 广播需要的 Application Context；未注入时只更新状态、不刷新 Widget */
    @Volatile
    private var appContext: Context? = null

    /** 由 PhoneAgentApp.onCreate 调用一次；重复调用无副作用 */
    fun attach(context: Context) {
        appContext = context.applicationContext
    }

    /** 引擎/悬浮窗推送状态；同时刷新桌面 Widget（有实例才刷，冷启动开销为零） */
    fun update(snap: Snapshot) {
        _snapshot.value = snap.copy(updatedAt = System.currentTimeMillis())
        WidgetPush.push(appContext)
    }

    /** 悬浮窗销毁 / 任务结束后复位为空闲（保留最后任务名供 Widget 展示一句摘要） */
    fun idle(lastTask: String?) {
        _snapshot.value = Snapshot(
            task = lastTask,
            status = "空闲",
            done = true,
            updatedAt = System.currentTimeMillis(),
        )
        WidgetPush.push(appContext)
    }
}

/** Widget 刷新入口：状态变化后广播一次 APPWIDGET_UPDATE（无 Widget 实例时开销为零） */
internal object WidgetPush {

    /**
     * 接收方的 FQCN：与 AndroidManifest 里 `<receiver android:name=".overlay.AgentStatusWidgetProvider">`
     * 一致。用组件名而不是 `::class.java`，是为了让 core 层不必引用 overlay 的类。
     */
    private const val WIDGET_PROVIDER = "com.phoneagent.overlay.AgentStatusWidgetProvider"

    fun push(context: Context?) {
        val ctx = context ?: return
        runCatching {
            val manager = AppWidgetManager.getInstance(ctx)
            val component = ComponentName(ctx, WIDGET_PROVIDER)
            val ids = manager.getAppWidgetIds(component)
            if (ids.isEmpty()) return
            ctx.sendBroadcast(
                Intent().setComponent(component)
                    .setAction(AppWidgetManager.ACTION_APPWIDGET_UPDATE)
                    .putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids),
            )
        }
    }
}