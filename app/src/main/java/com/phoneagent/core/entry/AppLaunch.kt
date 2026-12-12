package com.phoneagent.core.entry

import android.content.Context
import android.content.Intent
import com.phoneagent.core.log.AppLog

/**
 * 主界面启动入口（core 层）。
 *
 * 为什么不用 `Intent(context, MainActivity::class.java)`：overlay / device / feature / engine
 * 只是「要回到 App」，不该在编译期依赖 Compose 界面层。这里经 PackageManager 取本应用的
 * LAUNCHER 意图，对 ui 包零引用；Manifest 里 MainActivity 是唯一的 LAUNCHER 入口
 * （app/src/main/AndroidManifest.xml），解析结果稳定。
 *
 * 与 [com.phoneagent.core.notify.TaskProgressNotifier] 的做法一致——那是同一约束下的既有先例。
 * 四个 flag 与原实现保持一致，落地仍走 MainActivity 的 onNewIntent 分支，行为不变。
 */
object AppLaunch {

    /** 引擎要求把用户引导回 Agent 页（AI 的 show_agent 意图） */
    const val EXTRA_AGENT_PAGE = "com.phoneagent.extra.AGENT_PAGE"

    /** 引导回来的同时是否全屏展示 AI 生成的内容 */
    const val EXTRA_AGENT_DOC = "com.phoneagent.extra.AGENT_DOC"

    /**
     * 回到主界面的启动意图。
     *
     * 解析不到 LAUNCHER 入口时退回「包级 MAIN 意图」：本应用一定声明了 LAUNCHER Activity，
     * 这条兜底正常走不到，只是让调用方（通知 / Widget 的 PendingIntent）不必处理 null。
     */
    fun mainIntent(context: Context): Intent {
        val base = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: Intent(Intent.ACTION_MAIN).apply {
                setPackage(context.packageName)
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
        return base.apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP,
            )
        }
    }

    /** 只把 App 拉到前台 */
    fun openMain(context: Context): Boolean = start(context) { }

    /**
     * 把 App 拉到前台并切到 Agent 页，供引擎（AI 的 show_agent 意图）调用。
     *
     * 已在栈上时走 MainActivity.onNewIntent（SINGLE_TOP|CLEAR_TOP），
     * @param showDocument 是否顺带全屏展示 AI 生成的内容（无内容时界面自行忽略）
     */
    fun showAgentPage(context: Context, showDocument: Boolean): Boolean = start(context) {
        putExtra(EXTRA_AGENT_PAGE, true)
        putExtra(EXTRA_AGENT_DOC, showDocument)
    }.also { ok ->
        if (!ok) AppLog.w("AppLaunch", "拉起 Agent 页失败（系统可能限制了后台启动）")
    }

    private inline fun start(context: Context, configure: Intent.() -> Unit): Boolean {
        val intent = mainIntent(context)
        intent.configure()
        return runCatching { context.startActivity(intent) }.isSuccess
    }
}