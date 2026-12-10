package com.phoneagent.provider

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import com.phoneagent.provider.a11y.ProviderAccessibilityService
import com.phoneagent.provider.watchdog.WatchdogConfig
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 紧急释放：主程序已卸载 / 服务组件连续崩溃时，主动摘掉无障碍并停掉看门狗。
 *
 * 为什么需要它：Provider 是无界面应用，无障碍开关一旦开启，用户只能去系统设置里关；
 * 主程序被卸载后没有任何入口能通知 Provider 退出，看门狗还会每 10s 把无障碍补回来，
 * 结果就是「主程序没了、无障碍还锁着系统」。这里给出唯一的安全出口：
 * 1. 先停看门狗（避免下一轮巡检把开关补回来）；
 * 2. 优先 disableSelf()（无需权限，系统会从启用列表摘除），实例不在时直写安全设置，
 *    再不行经 Shizuku 兜底；
 * 3. 发一条带「卸载服务组件」入口的通知；
 * 4. 主程序已卸载且 Shizuku 可用时，直接 pm uninstall 自身，彻底清掉残留。
 */
object EmergencyRelease {

    private const val TAG = "EmergencyRelease"

    /** 主应用包名（与 :app 的 applicationId 一致） */
    const val MAIN_PACKAGE = "com.phoneagent"

    private const val CHANNEL_ID = "release"
    private const val NOTIFICATION_ID = 2

    /** 进程内只释放一次：重复调用会把用户手动重开的开关又关掉 */
    private val releasing = AtomicBoolean(false)

    /** 是否已进入释放态（无障碍服务重连时据此拒绝再次挂载） */
    @Volatile
    var released: Boolean = false
        private set

    /** 主应用是否仍安装（Android 11+ 依赖 Manifest <queries> 声明才可见） */
    fun isMainAppInstalled(context: Context): Boolean =
        runCatching { context.packageManager.getPackageInfo(MAIN_PACKAGE, 0) }.isSuccess

    /**
     * 执行释放。可从任意线程调用；内部的重活（Shizuku / 卸载）会切到独立线程。
     *
     * @param uninstallIfOrphan 主程序已卸载时是否尝试自动卸载自身（需 Shizuku shell 权限）
     */
    fun release(context: Context, reason: String, uninstallIfOrphan: Boolean) {
        if (!releasing.compareAndSet(false, true)) return
        released = true
        val app = context.applicationContext
        runCatching {
            // 1. 先停看门狗：它每 10s 会把无障碍补回来，必须先关掉
            WatchdogConfig.save(
                app,
                WatchdogConfig.Config(enabled = false, autoRepairA11y = false, autoRepairShizuku = false),
            )
            WatchdogConfig.stop(app)

            // 2. 释放无障碍：disableSelf 不需要任何权限，系统会把它从启用列表摘除
            val service = ProviderAccessibilityService.instance
            val disabledBySelf = service != null && runCatching {
                service.disableSelf()
                true
            }.getOrDefault(false)
            if (!disabledBySelf) {
                // 实例不在（服务尚未连上）：直写安全设置；没有 WRITE_SECURE_SETTINGS 时走 Shizuku
                if (!WatchdogConfig.removeFromA11yList(app)) {
                    startWorker { removeFromA11yListViaShizuku(app) }
                }
            }

            WatchdogConfig.recordRepair(app, "已释放无障碍：$reason")
            Log.w(TAG, "已释放无障碍：$reason")

            // 3. 通知用户（带卸载入口）：通知权限未授予时静默失败，不影响释放本身
            notifyRelease(app, reason)

            // 4. 主程序已卸载：尝试自动卸载自身，彻底清掉残留
            if (uninstallIfOrphan) startWorker { uninstallSelf(app) }
        }.onFailure { Log.e(TAG, "释放流程异常", it) }
    }

    private fun startWorker(block: () -> Unit) {
        Thread(block, "emergency-release").apply { isDaemon = true }.start()
    }

    /** 经 Shizuku 从启用列表摘除本组件（保留其它应用的辅助服务） */
    private fun removeFromA11yListViaShizuku(context: Context) {
        runCatching {
            if (ShellBridge.shizukuState() != 2) return
            val pkg = context.packageName
            val cls = ProviderAccessibilityService::class.java.name
            val current = runBlocking { ShellBridge.execShizuku("settings get secure enabled_accessibility_services") }
            if (!current.success) return
            val list = current.output.trim().removeSurrounding("\"")
            val without = list.split(':').filter { entry ->
                if (entry.isBlank()) return@filter false
                val cn = ComponentName.unflattenFromString(entry.trim()) ?: return@filter true
                var c = cn.className
                if (c.startsWith(".")) c = cn.packageName + c
                !(cn.packageName.equals(pkg, true) && c.equals(cls, true))
            }.joinToString(":")
            runBlocking { ShellBridge.execShizuku("settings put secure enabled_accessibility_services \"$without\"") }
            Log.i(TAG, "已经 Shizuku 摘除无障碍组件")
        }.onFailure { Log.w(TAG, "Shizuku 摘除无障碍失败：${it.message}") }
    }

    /** 经 Shizuku 卸载自身（shell uid 持有 DELETE_PACKAGES） */
    private fun uninstallSelf(context: Context) {
        runCatching {
            if (ShellBridge.shizukuState() != 2) {
                Log.i(TAG, "Shizuku 不可用，保留服务组件并等待用户手动卸载")
                return
            }
            val pkg = context.packageName
            val result = runBlocking { ShellBridge.execShizuku("pm uninstall --user 0 $pkg") }
            Log.i(TAG, "自动卸载服务组件：success=${result.success} ${result.output} ${result.reason}")
        }.onFailure { Log.w(TAG, "自动卸载服务组件失败：${it.message}") }
    }

    private fun notifyRelease(context: Context, reason: String) {
        runCatching {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "服务组件释放", NotificationManager.IMPORTANCE_DEFAULT)
                    .apply { setShowBadge(true) },
            )
            val uninstall = PendingIntent.getActivity(
                context,
                0,
                Intent(Intent.ACTION_DELETE, Uri.parse("package:${context.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle("服务组件已释放无障碍")
                .setContentText("$reason。点此卸载服务组件，避免残留。")
                .setContentIntent(uninstall)
                .setAutoCancel(true)
                .build()
            manager.notify(NOTIFICATION_ID, notification)
        }.onFailure { Log.w(TAG, "释放通知发送失败：${it.message}") }
    }
}
