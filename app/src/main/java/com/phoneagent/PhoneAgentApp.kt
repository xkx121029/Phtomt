package com.phoneagent

import android.app.Application
import android.content.Context
import com.phoneagent.core.perf.StartupTrace
import com.phoneagent.di.initKoin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class PhoneAgentApp : Application() {

    override fun onCreate() {
        super.onCreate()
        StartupTrace.mark("Application.onCreate 开始")
        appContext = this
        // 状态总线：引擎/浮层推送任务状态，桌面 Widget 读同一份快照（core 层不自带 Context）
        com.phoneagent.core.state.AgentStatusStore.attach(this)
        // 浮层端口：设备层（截图 / 点击轨迹）只管调用能力，不依赖 overlay 的实现类
        com.phoneagent.core.overlay.Overlays.install(com.phoneagent.overlay.AndroidOverlayPort)
        initKoin(this)
        StartupTrace.mark("Koin 容器注册完成")
        // 本机控制 API + ACP（仅 127.0.0.1，Bearer token）：外部脚本 / 桌面桥接经 adb forward 调用。
        // 引擎按需惰性解析，这里不会构造 AgentEngine；端口占用等失败只记日志、不影响启动。
        runCatching {
            com.phoneagent.feature.agentapi.AgentApiHost.ensureStarted(this) {
                org.koin.core.context.GlobalContext.get().get<com.phoneagent.engine.AgentEngine>()
            }
        }
        // 远程无障碍会话：注入 appContext，观察 Provider 绑定与无障碍连接状态
        com.phoneagent.device.a11y.AgentAccessibilityService.install(this)
        // 内置浏览器桥：AI 执行 browse_* 时在后台静默宿主里加载网页（不切前台；无悬浮窗权限才回退到可见浏览器页）
        com.phoneagent.feature.browser.BrowserBridge.init(this)
        // 设置首读预热：界面首帧门控要等 `agent_settings` 读完 —— 首读要解 protobuf，随后整段
        // Settings 解码（6 次 SecretCodec 解密 + 两次 JSON 解码）。放到 IO 上跑，与 Activity 的
        // inflate 和首次组合并行，门控只需等这一段里剩下的零头。
        ioScope.launch {
            StartupTrace.span("设置首读预热") {
                runCatching {
                    val settings = org.koin.core.context.GlobalContext.get()
                        .get<com.phoneagent.data.prefs.AppSettings>()
                    val first = settings.settings.first()
                    // 镜像只做门控加速：权威值一读到就对齐，不一致时以 DataStore 为准修镜像
                    if (settings.syncOnboardingMirror(first.onboardingDone)) {
                        StartupTrace.mark("引导门控镜像已按 DataStore 修复")
                    }
                }
            }
        }
        // 幽灵副屏清理：上个进程被强杀会把 overlay_display_devices 留在系统设置里，
        // 系统因此一直挂着一块没人用的副屏（显示设置里能看到"第二块屏"）。
        // Shizuku 通道由 Provider 异步轮询得到，等它就绪后再清（最多 20 秒），没有通道就跳过。
        ioScope.launch {
            runCatching {
                val shizuku = org.koin.core.context.GlobalContext.get()
                    .get<com.phoneagent.device.shell.ShizukuManager>()
                val ready = kotlinx.coroutines.withTimeoutOrNull(20_000L) {
                    shizuku.state.first { it == com.phoneagent.device.shell.ShizukuManager.State.READY }
                } != null
                if (ready) {
                    com.phoneagent.device.screen.VirtualDisplayAgent.cleanupGhost(shizuku)
                    StartupTrace.mark("幽灵副屏清理完成")
                }
            }
        }
        StartupTrace.mark("Application.onCreate 结束")
    }

    companion object {
        /** 进程级 IO 协程域：只用于启动期非首帧必需的磁盘准备 */
        private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        /** 全局 Application Context：无 Activity 的场景（Widget / 状态总线）取用 */
        @Volatile
        lateinit var appContext: Context
            private set
    }
}