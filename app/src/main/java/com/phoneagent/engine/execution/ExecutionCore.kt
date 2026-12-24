// 本文件里的数字多为设备指令码、位数与毫秒阈值，语义已在紧邻上下文标注，整文件豁免 MagicNumber
@file:Suppress("MagicNumber")
package com.phoneagent.engine.execution

import android.content.Intent
import android.net.Uri
import com.phoneagent.core.log.runCatchingLogged
import com.phoneagent.core.overlay.ScreenAnnotation
import com.phoneagent.data.prefs.AppSettings
import com.phoneagent.device.a11y.ActionExecutor
import com.phoneagent.device.a11y.AgentAccessibilityService
import com.phoneagent.device.a11y.NodeSelector
import com.phoneagent.device.shell.ShizukuBootstrap
import com.phoneagent.device.shell.ShizukuManager
import com.phoneagent.device.shell.TermuxBridge
import com.phoneagent.domain.model.ActionType
import com.phoneagent.domain.model.AgentAction
import com.phoneagent.domain.model.AgentLog
import com.phoneagent.domain.model.ScreenSnapshot
import com.phoneagent.domain.rules.EngineRules
import com.phoneagent.domain.rules.GestureBudget
import com.phoneagent.domain.rules.ShellCommands
import com.phoneagent.domain.rules.ShellCommands.Motion
import com.phoneagent.engine.context.ContextInjector
import com.phoneagent.engine.isSuccess
import com.phoneagent.engine.perception.PageFingerprint
import com.phoneagent.engine.perf.StageTiming
import com.phoneagent.domain.rules.effectiveLabel
import com.phoneagent.engine.runtime.EngineLimits.RELOCATE_BEFORE_TYPES
import com.phoneagent.engine.runtime.EngineStore
import com.phoneagent.engine.runtime.TaskNoticeCenter
import com.phoneagent.engine.runtime.UiBridge
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

/**
 * 引擎执行核心（重构批次 7b）：把 AI 决策出的动作落到端侧——
 * 带验证执行（executeWithVerify 及其异常安全包装）、文档写入、shell 动作（真实通道/无障碍翻译）、
 * 无障碍端点直调、shell 通道选择与执行、光标回放、按键与滑动端点。
 * 从 AgentEngine 原样迁入，行为不变。
 *
 * 注意：目标定位与坐标换算已收口到 [IntentResolver]（resolveAction / relocateOnLatest / nodeSelectorOf），
 * 本类不做任何重复定位逻辑。
 */
// 参数已按职责分组，合并成参数对象会牵动较多调用方，此处按规则豁免
@Suppress("LongParameterList")
internal class ExecutionCore(
    private val appContext: android.content.Context,
    private val settings: AppSettings,
    private val shizukuManager: ShizukuManager?,
    /** 执行通路启动器（原 AdbBootstrapTransport 位置）：无线调试会话的配对/拉起都经 AIDL 转 Provider */
    private val adbTransport: ShizukuBootstrap?,
    private val termuxBridge: TermuxBridge?,
    private val documentEngine: com.phoneagent.feature.document.DocumentEngine?,
    private val intentResolver: IntentResolver,
    private val appNameResolver: AppNameResolver,
    private val store: EngineStore,
    private val ui: UiBridge,
    private val ctx: ContextInjector,
    /** 引擎钩子：执行耗时埋点（TelemetryRecorder.recordExecMs） */
    private val recordExecMs: (Long) -> Unit,
    /** 引擎钩子：重新观察当前页面（AgentEngine.observe，capture_tree 端点用） */
    private val observe: suspend () -> ScreenSnapshot,
    /**
     * 副屏模式代理：返回非空且已就绪时，触摸/按键/输入/启动类动作改下发到副屏。
     * 由引擎按「本任务是否启用副屏」动态提供，未启用时返回 null（走原无障碍链路）。
     */
    private val virtualDisplay: () -> com.phoneagent.device.screen.VirtualDisplayAgent? = { null },
    /**
     * 引擎钩子：副屏已不可用（启动落点不符等）。由引擎把本任务降级到主屏，
     * 避免后续动作继续打在错误的屏上；默认空实现便于单测与旧调用点。
     */
    private val onVirtualDisplayUnusable: suspend (String) -> Unit = {},
    /**
     * 任务级设置快照：引擎在主循环入口已读过一次设置，这里直接复用，
     * 避免每条 shell 命令都挂起读一次 DataStore（单任务上百步时是纯浪费的 IPC）。
     * 返回 null（引擎尚未读到）时回退到实时读取，行为与改造前一致。
     */
    private val settingsSnapshot: () -> AppSettings.Settings? = { null },
    /**
     * 不可逆动作确认门（生产即 [com.phoneagent.engine.runtime.UserGate.awaitActionConfirmation]）。
     * 危险目标判据下沉到派发层后由 [DangerousTargetGate] 调用它，与执行阶段那道门是同一个。
     * 必填：不给默认值——默认值无论是"总是允许"还是"总是拒绝"都在偷偷改变安全语义。
     */
    private val confirmIrreversible: suspend (AgentAction) -> Boolean,
) {

    /** 派发前的危险目标闸门：点击/长按在 [ClickRunner] 里过，滑动在本类里过，判据只有这一份 */
    private val dangerGate = DangerousTargetGate(confirmIrreversible) { msg ->
        ui.log(AgentLog.Level.INFO, msg)
    }
    /** 当前执行通道偏好：优先用任务级快照，读不到再回退 DataStore */
    private suspend fun channelPreference(): String =
        settingsSnapshot()?.executionChannel ?: settings.settings.first().executionChannel

    // ---- 设备能力快照与通道健康度（重构批次：统一通道/执行抽象） ----
    /** 同一步决策共用一份能力快照，避免动作前后读到不同时刻的可用性 */
    private val capabilityReader = com.phoneagent.device.capability.DeviceCapabilityReader(
        appContext,
        shizukuReady = { shizukuManager?.isAvailable() == true },
        adbConnected = { adbTransport?.isConnectedNow() == true },
        // Termux 的 RUN_COMMAND 由 Provider 持有：快照必须问同一个主体，不能查主应用自己的权限
        termuxAvailable = { termuxBridge?.isAvailable() == true },
    )
    /** 同一任务内按（目标, 通道）记录连续失败：连续失败的通道降权，而不是反复撞同一堵墙 */
    private val channelHealth = ChannelHealth()
    private val channelLadder = ChannelLadder(channelHealth)
    private var healthTaskId: Long = Long.MIN_VALUE

    /** 任务切换时清空通道健康度统计，避免上一个任务的失败记录拖累新任务 */
    private fun syncChannelHealth() {
        val taskId = store.currentTaskId
        if (taskId != healthTaskId) {
            healthTaskId = taskId
            channelHealth.reset()
        }
    }

    /**
     * 当前真正可用的系统 shell 通道（按用户偏好与能力快照一次性定档）。
     * 启动/指针类的降级候选里只保留**这一条**：三个候选同时存在会把同一套命令执行两遍。
     */
    private fun activeSystemShellKind(): ChannelKind? {
        val snapshot = capabilityReader.snapshot()
        val shizuku = snapshot.isUsable(com.phoneagent.device.capability.DeviceCapability.SHELL_SHIZUKU)
        val adb = snapshot.isUsable(com.phoneagent.device.capability.DeviceCapability.SHELL_ADB)
        return when (settingsChannelPreferenceSnapshot()) {
            ShellRules.CHANNEL_SHIZUKU -> if (shizuku) ChannelKind.SHELL_SHIZUKU else null
            // 显式偏好 Termux 时不提供系统命令兜底：Termux 跑不了 am/input，硬走只会失败
            ShellRules.CHANNEL_TERMUX -> null
            else -> when {
                shizuku -> ChannelKind.SHELL_SHIZUKU
                adb -> ChannelKind.SHELL_ADB
                else -> null
            }
        }
    }

    /** 同步读偏好的快照值（执行层拿不到 suspend 的 DataStore 时按 AUTO 处理） */
    private fun settingsChannelPreferenceSnapshot(): String =
        settingsSnapshot()?.executionChannel ?: "AUTO"

    suspend fun executeWithVerify(action: AgentAction,
        snapshot: ScreenSnapshot): com.phoneagent.engine.execution.VerifyResult {
        val execT0 = System.nanoTime()
        // 任务边界切换时清空通道健康度：上一任务的连续失败不该拖累新任务的首选通道
        syncChannelHealth()
        // 规范化文档动作词汇
        val type = ActionType.ALIAS[action.type] ?: action.type

        // 文档写入动作：不依赖屏幕/无障碍，直接把内容落盘（结果在 Agent 页预览）
        if (type == ActionType.WRITE_DOC) {
            return executeWriteDoc(action).also {
                recordExecMs((System.nanoTime() - execT0) / 1_000_000)
            }
        }

        // SHELL 动作优先独立处理：Shizuku 可用时无需无障碍服务即可执行
        if (type == ActionType.SHELL) {
            return executeShellAction(action).also {
                recordExecMs((System.nanoTime() - execT0) / 1_000_000)
            }
        }

        // 无障碍端点直调（自由模式专属）：绕过语义策略，按 AI 指定的端点与参数直接落到底层接口
        if (type == ActionType.A11Y_CALL) {
            return executeA11yEndpoint(action, snapshot).also {
                recordExecMs((System.nanoTime() - execT0) / 1_000_000)
            }
        }

        // 输入框的"空内容"不算一次输入：ACTION_SET_TEXT("") 会把输入框整段覆写为空，
        // 用户已写好的内容被抹掉，回执却是「已向输入框填充文本」。这条与通道无关，
        // 所以在任何通道判定之前就拒掉——转译层已拦缺 text，这里兜住引导/回退路径。
        if (type == ActionType.TYPE_TEXT && action.text.isNullOrBlank()) {
            return VerifyResult(false, "输入内容为空：未下发输入动作（不会把输入框整段覆写为空）。要清空输入框请用 clear_input", "", "")
                .also { recordExecMs((System.nanoTime() - execT0) / 1_000_000) }
        }

        // 等待类动作不依赖任何通道：放在无障碍判定之前，避免"服务临时断开"把纯等待也判失败
        if (type == ActionType.WAIT) {
            delay(action.timeoutMs ?: action.durationMs ?: 1000)
            return com.phoneagent.engine.execution.VerifyResult(true, "等待完成", "", "").also {
                recordExecMs((System.nanoTime() - execT0) / 1_000_000)
            }
        }

        // 可验证等待（对齐 Eta 的 wait_for_text / wait_for_package）：等到目标出现或超时，
        // 不靠固定时长盲等；超时如实回报当前前台与缺失目标，交给 AI 换路。
        if (type == ActionType.WAIT_FOR) {
            return waitForTarget(action).also {
                recordExecMs((System.nanoTime() - execT0) / 1_000_000)
            }
        }

        // 时钟直达/降级：不依赖无障碍服务，因此放在副屏与无障碍判定之前。
        // 每级失败只降级、不终止（静默直达 → shell 写库 → 无障碍确认 → 打开时钟页手动设置）。
        if (type == ActionType.SET_ALARM || type == ActionType.SET_TIMER) {
            return executeClockAction(action, type).also {
                recordExecMs((System.nanoTime() - execT0) / 1_000_000)
            }
        }

        // 屏幕标注：纯浮层提示，不触碰设备、不依赖无障碍/副屏通道，放在通道判定之前
        if (type == ActionType.ANNOTATE) {
            return executeAnnotate(action, snapshot).also {
                recordExecMs((System.nanoTime() - execT0) / 1_000_000)
            }
        }

        // 副屏模式：动作下发到模拟副屏（input -d / am --display），不经过无障碍服务。
        // 副屏读不到元素树，定位只可能来自动作自带的坐标（含 by=coordinate 比例坐标）
        virtualDisplay()?.takeIf { it.isReady }?.let { vd ->
            return executeOnVirtualDisplay(vd, action, type, snapshot).also {
                recordExecMs((System.nanoTime() - execT0) / 1_000_000)
            }
        }

        // 幂等保护不在这一层做了：判据要读「本任务执行历史」，动作是否下发由执行阶段（ExecutionPhase）
        // 在下发前判定。原先这里只看页面文字（「已完成/操作成功」），待办详情页的状态标签就让整条
        // 删除被跳过、却没真正下发（HAPP-5 P0-1）。

        // 解析动作目标：定位口径的唯一入口在 IntentResolver（原引擎内的 resolveTarget/resolvePoint 已并入）
        val resolved = intentResolver.resolveAction(action, snapshot)

        // 无障碍不可用时不再直接判死：先尝试切换可用通道（shell / 本应用直启）。
        // 这与转译层的通道判据是两件事——转译只决定"首选用哪条"，执行失败后仍要能换通道兜底。
        val service = AgentAccessibilityService.instance
        if (service == null) {
            val out = channelFallback(action, type, snapshot, resolved.x, resolved.y, "无障碍服务不可用")
                ?: com.phoneagent.engine.execution.VerifyResult(
                    false,
                    "无障碍服务不可用",
                    "",
                    "",
                    notDelivered = true,
                    // 稳定能力编号：外层可据此给出"去开无障碍"的指引，不必解析文案
                    capabilityCode = com.phoneagent.device.capability.DeviceCapability.ACCESSIBILITY.code,
                )
            recordExecMs((System.nanoTime() - execT0) / 1_000_000)
            return out
        }
        val executor = ActionExecutor(service)
        val verifier = VerifiedClickExecutor()
        var target = resolved.element
        var x = resolved.x
        var y = resolved.y
        // 执行前重定位（与 ClickRunner 同一纪律）：输入/滚动这些动作此前直接拿"观察那一刻"的元素坐标，
        // 中间隔着一次 AI 往返（可能数秒），键盘顶起页面、列表滚动之后坐标就指到别处了。
        // 重定位只按 viewId/文字 + 最近距离（[IntentResolver.relocateOnLatest] 刻意不用遍历序号，跨快照不稳定）；
        // 重定位不到就沿用原坐标，不改变既有行为。
        // 指纹基准同步换成"此刻"的页面：否则这期间页面自身的漂移会被当成"动作已生效"。
        var baseline = snapshot
        if (type in RELOCATE_BEFORE_TYPES) {
            val fresh = runCatchingLogged(TAG, "执行前重定位截图") { service.captureScreenAsync() }
                .getOrNull()?.takeUnless { it.missingAccessibility }
            if (fresh != null && fresh.packageName == snapshot.packageName) {
                baseline = fresh
                intentResolver.relocateOnLatest(resolved.element, snapshot, fresh)?.let { relocated ->
                    target = relocated
                    x = relocated.centerX
                    y = relocated.centerY
                    ui.log(
                        AgentLog.Level.INFO,
                        "执行前重定位：${relocated.effectiveLabel() ?: relocated.className} " +
                            "bounds=(${relocated.left},${relocated.top})-(${relocated.right},${relocated.bottom})" +
                            "（快照坐标为 (${resolved.x}, ${resolved.y})）",
                    )
                }
            }
        }

        // 此处是面向模型/用户的中文长文案或命令模板，硬折行会切断语义，故按规则豁免行长限制
        @Suppress("MaxLineLength")
        val result = when (type) {
            ActionType.CLICK, ActionType.TAP ->
                // 点击走专门的流水线：活节点直点 → 手势点最新位置 → 快照坐标 → 滚动查找，
                // 每步分层确认（控件自身状态 → 整页指纹），失败原因里带前台应用与缺失控件
                ClickRunner(service, executor, intentResolver, dangerGate) { msg -> ui.log(AgentLog.Level.INFO, msg) }
                    .run(action, snapshot, longClick = false)
            ActionType.LONG_CLICK, ActionType.LONG_PRESS ->
                ClickRunner(service, executor, intentResolver, dangerGate) { msg -> ui.log(AgentLog.Level.INFO, msg) }
                    .run(action, snapshot, longClick = true)
            ActionType.SWIPE -> {
                // swipe 常为纯手势（无 target），缺少坐标时按方向给起点：
                // 横向仍以屏幕中心为起点；竖向起点下移到屏幕高度的 SWIPE_START_Y_RATIO 倍，
                // 避开顶部 1/3 的播放器/悬浮按钮热点区，降低误触中心热点控件的风险。
                // 位移量仍保持「默认整屏」不变（效率优先）。
                // 方向先归一化：认不出来就直接失败——起终点相同的零长手势在系统侧是一次定点按压，
                // 不是"没滑动"，不能静默下发。
                val direction = EngineRules.normalizeSwipeDirection(action.direction)
                val horizontal = direction == "left" || direction == "right"
                val px = x ?: (ctx.screenWidth() / 2)
                val py = y ?: if (horizontal) (ctx.screenHeight() / 2) else verticalSwipeStartY()
                val dist = action.distancePx
                    ?: if (horizontal) ctx.screenWidth() else ctx.screenHeight()
                val endpoints = direction?.let { swipeEndpoints(px, py, it, dist) }
                if (endpoints == null) {
                    VerifyResult(false, "swipe 缺少有效方向：direction 只能是 up/down/left/right（当前：${action.direction}）", "", "")
                } else {
                    val (ex, ey) = endpoints
                    // 派发前过危险目标闸门：判据看的是**手指落点下的那个控件**，不是"滑动"这个手势本身
                    // （滑动多数时候只是滚动页面，把"滑动"当危险信号会让每次翻页都弹确认）。
                    val denied = dangerGate.check(action, target, null, executor.hitTest(px, py))
                    if (denied != null) {
                        VerifyResult(false, denied, "", "")
                    } else {
                        verifier.executeAndVerify(baseline) {
                            executor.swipe(px, py, ex, ey,
                                GestureBudget.swipeMs(action.durationMs)).isSuccess()
                        }
                    }
                }
            }
            ActionType.SWIPE_UP -> {
                val px = x ?: (ctx.screenWidth() / 2)
                val py = y ?: verticalSwipeStartY()
                verifier.executeAndVerify(snapshot) { executor.swipe(px, py, px, (py - ctx.screenHeight()).coerceIn(0,
                    ctx.screenHeight() - 1)).isSuccess() }
            }
            ActionType.SWIPE_DOWN -> {
                val px = x ?: (ctx.screenWidth() / 2)
                val py = y ?: verticalSwipeStartY()
                verifier.executeAndVerify(snapshot) { executor.swipe(px, py, px, (py + ctx.screenHeight()).coerceIn(0,
                    ctx.screenHeight() - 1)).isSuccess() }
            }
            ActionType.SWIPE_LEFT -> {
                val px = x ?: (ctx.screenWidth() / 2)
                val py = y ?: (ctx.screenHeight() / 2)
                verifier.executeAndVerify(snapshot) { executor.swipe(px, py, (px - ctx.screenWidth()).coerceIn(0,
                    ctx.screenWidth() - 1), py).isSuccess() }
            }
            ActionType.SWIPE_RIGHT -> {
                val px = x ?: (ctx.screenWidth() / 2)
                val py = y ?: (ctx.screenHeight() / 2)
                verifier.executeAndVerify(snapshot) { executor.swipe(px, py, (px + ctx.screenWidth()).coerceIn(0,
                    ctx.screenWidth() - 1), py).isSuccess() }
            }
            ActionType.SCROLL, ActionType.SCROLL_TO -> verifier.executeAndVerify(baseline,
                target) { executor.scroll(target, action.direction ?: action.text ?: "up").isSuccess() }
            ActionType.TYPE_TEXT -> {
                if ((x == null || y == null) && target == null) com.phoneagent.engine.execution.VerifyResult(false, "当前页面(${snapshot.packageName ?: "未知应用"})没有可输入控件(${action.target?.value ?: "坐标"})：目标应用若未打开，先 launch 到该应用，禁止在页面外凭空输入", "", "")
                else {
                    val r = verifier.executeAndVerify(baseline, target) { executor.typeText(action.text ?: "", target, x,
                        y).isSuccess() }
                    // 密码框：只给结果打标记，正文仍交给执行器用；留档与回注会在执行层换成占位符
                    if (target?.isPassword == true) r.copy(sensitiveInput = true) else r
                }
            }
            ActionType.KEY -> handleKey(executor, action.keycode ?: "BACK")
            ActionType.LAUNCH -> {
                // 启动应用必须"真的到前台"才算成功：部分 ROM 会静默拦截 Provider 的后台 startActivity
                // （不抛异常、窗口根本不出现）。因此按 无障碍 → shell → 本应用直启 逐级切换，
                // 只有确认不到目标应用前台才如实报失败，避免 AI 反复用同一条失败通道重试。
                val targetPkg = action.packageName
                if (targetPkg.isNullOrBlank()) {
                    com.phoneagent.engine.execution.VerifyResult(false, "launch 缺少包名", "", "", notDelivered = true)
                } else {
                    launchAppRobust(service, targetPkg, snapshot)
                }
            }
            ActionType.LAUNCH_ASSISTANT -> {
                // 唤起系统语音助手。这条路径拿不到「指令真的生效」的回执：Provider 的说明只区分
                // 「仅拉起 / 填进输入框 / 点了发送键」，而点到了发送键也不等于助手接受了指令。
                // 因此成功与否只认结构证据（[AssistantHandoffPolicy]）：
                // 输入框里是否还留着那句话、页面有没有变化。说明文案只负责说清走到了哪一步。
                val r = executor.launchAssistant(action.text)
                if (r is com.phoneagent.device.a11y.ActionExecutor.Result.Failure) {
                    // 单目标拉起失败 → shell 兜底：am start 不受后台启动限制，
                    // 在不少机型上是无障碍 startActivity 被静默拦截时唯一能唤醒的通道。
                    // shell 也只发一条命令（入口由探测结果决定），不再连环试三个入口。
                    // 唤醒成功后回到无障碍传话（传话只能靠无障碍，与 AssistantStrategy 的双通道分工一致）
                    val shellWoke = shellWakeAssistant(executor)
                    if (!shellWoke) {
                        com.phoneagent.engine.execution.VerifyResult(
                            false,
                            "${r.reason}；shell 兜底（am start）也未能唤醒语音助手。" +
                                "请在系统设置里确认默认语音助手，或改用本地直达能力完成" +
                                "（定闹钟/倒计时用 set_alarm / set_timer，打开应用用 open_app）",
                            "", "",
                        )
                    } else {
                        delay(600)
                        val desc = enterSendIfFillOnly(executor.handoffToAssistant(action.text))
                        delay(800)
                        assistantHandoff(snapshot, "经 shell 兜底唤醒语音助手；$desc", action.text)
                    }
                } else {
                    // 此处是面向模型/用户的中文长文案或命令模板，硬折行会切断语义，故按规则豁免行长限制
                    @Suppress("MaxLineLength")
                    val desc = enterSendIfFillOnly((r as com.phoneagent.device.a11y.ActionExecutor.Result.Success).description)
                    delay(800)
                    assistantHandoff(snapshot, desc, action.text)
                }
            }
            ActionType.READ_NOTIFS -> {
                // 读取通知：数据来自通知监听缓存（纯本地）。监听未授权时明确告知如何开启
                val text = com.phoneagent.feature.notify.NotificationFeed.readText()
                if (text == null) {
                    com.phoneagent.engine.execution.VerifyResult(
                        false,
                        "通知监听未开启，读不到任何通知。请引导用户到系统设置开启本应用的通知使用权后重试",
                        snapshot.packageName ?: "", "",
                    )
                } else {
                    com.phoneagent.engine.execution.VerifyResult(true, text, snapshot.packageName ?: "", "")
                }
            }
            ActionType.CLEAR_NOTIFS -> {
                // 清理通知：ongoing（常驻）不动；返回成功条数，-1 表示监听未开启
                val cleared = com.phoneagent.feature.notify.NotificationFeed.cancelAll()
                when {
                    cleared < 0 -> com.phoneagent.engine.execution.VerifyResult(
                        false,
                        "通知监听未开启，无法清理通知。请引导用户到系统设置开启本应用的通知使用权后重试",
                        snapshot.packageName ?: "", "",
                    )
                    else -> com.phoneagent.engine.execution.VerifyResult(
                        true, "已清理 $cleared 条通知（常驻通知保留）", snapshot.packageName ?: "", "",
                    )
                }
            }
            ActionType.OPEN -> executeNoVerify(executor) {
                // 优先直接深链 uri；否则按软件页面直达索引(app+page)解析直达方式
                val uri = action.uri
                if (!uri.isNullOrBlank()) {
                    // uri 非空时 app 字段的语义 = "用哪个应用打开"（应用名/包名；解析不出则交回系统默认）
                    executor.openUri(uri, action.app?.let { appNameResolver.resolve(it) }).isSuccess()
                } else {
                    val entry = com.phoneagent.domain.model.AppPageIndex.resolve(action.app, action.page)
                    // 跨模块（:domain）的 public 属性不能智能转换，先落到本地 val
                    val entryUri = entry?.uri
                    val entryIntent = entry?.intentAction
                    val entryPackage = entry?.packageName
                    when {
                        entryUri != null -> executor.openUri(entryUri)
                        entryIntent != null -> executor.openSettingsAction(entryIntent)
                        entryPackage != null -> executor.launchApp(entryPackage)
                        else -> com.phoneagent.device.a11y.ActionExecutor.Result.Failure(
                            "未在软件页面索引中找到 ${action.app ?: "未知软件"} 页面${action.page?.toString() ?: "（未指定页码）"}",
                        )
                    }.isSuccess()
                }
            }
            ActionType.BACK -> executeNoVerify(executor) { executor.back().isSuccess() }
            ActionType.HOME -> executeNoVerify(executor) { executor.home().isSuccess() }
            ActionType.RECENTS -> executeNoVerify(executor) { executor.recents().isSuccess() }
            ActionType.WAIT -> { delay(action.timeoutMs ?: action.durationMs ?: 1000); com.phoneagent.engine.execution.VerifyResult(true,
                "等待完成", "", "") }
            ActionType.REFRESH -> com.phoneagent.engine.execution.VerifyResult(
                false,
                VerifyRules.NO_A11Y_REFRESH + "：请改用 refresh 意图点击页面刷新按钮，或下滑手势",
                "",
                "",
                notDelivered = true,
                // 通道能力缺口：重跑同一通道不会变好，交给 AI 换路子
                structural = true,
            )
            else -> com.phoneagent.engine.execution.VerifyResult(
                false, "未知动作", "", "", notDelivered = true, structural = true,
            )
        }
        // 通道自动切换：只对"没交付"的失败换通道重试；"已交付但未确认"再执行一次就是重复副作用
        val finalResult = if (!result.success && result.delivery == Delivery.NOT_DELIVERED && type != ActionType.LAUNCH) {
            channelFallback(action, type, snapshot, x, y, result.reason) ?: result
        } else {
            result
        }
        // 通道轨迹只在真的发生选择/降级时进日志：正常首通道成功不刷屏
        if (finalResult.trace.isNotBlank()) {
            com.phoneagent.core.log.AppLog.i(
                TAG,
                "动作 $type 通道轨迹：${finalResult.trace}；交付通道=${finalResult.channel.ifBlank { "默认" }}",
            )
        }
        if (!finalResult.success && finalResult.capabilityCode.isNotBlank()) {
            com.phoneagent.core.log.AppLog.w(TAG, "动作 $type 因能力缺失失败：${finalResult.capabilityCode}")
        }
        recordExecMs((System.nanoTime() - execT0) / 1_000_000)
        return finalResult
    }

    /**
     * executeWithVerify 的异常安全包装。
     *
     * 执行链路要经无障碍服务跨进程调用、Shizuku/Termux IPC 与 shell 解析，服务被系统回收或
     * 通道断开时会直接抛异常。异常若穿透主循环会连带终止整个任务，所以这里统一降级为「失败验证结果」，
     * 复用既有的「连续 3 次失败 → 请求用户介入」机制，把问题交回用户而不是无声崩掉。
     */
    suspend fun safeExecute(action: AgentAction,
        snapshot: ScreenSnapshot): com.phoneagent.engine.execution.VerifyResult {
        val t0 = System.nanoTime()
        val result = try {
            executeWithVerify(action, snapshot)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            ui.log(AgentLog.Level.WARN, "动作执行异常：${e.message ?: e.javaClass.simpleName}")
            com.phoneagent.engine.execution.VerifyResult(
                false, "执行异常：${e.message ?: e.javaClass.simpleName}（无障碍服务可能已断开）", "", "",
            )
        }
        return result.copy(elapsedMs = (System.nanoTime() - t0) / 1_000_000)
    }

    /**
     * 副屏执行分支：把动作翻译成 `input -d` / `am start --display` 命令。
     *
     * 与主屏链路的差异（副屏模式的固有限制）：
     * - 没有元素树，定位只认动作自带坐标（`target.method=coordinate` 的比例/像素值，或 x/y 字段）；
     * - 不经过无障碍，因此没有控件级确认，结果只按命令是否被 shell 接受来判定；
     * - 读屏类动作（scroll/scroll_to）用等距滑动近似。
     */
    private suspend fun executeOnVirtualDisplay(
        vd: com.phoneagent.device.screen.VirtualDisplayAgent,
        action: AgentAction,
        type: String,
        snapshot: ScreenSnapshot,
    ): com.phoneagent.engine.execution.VerifyResult {
        val fail = { reason: String -> com.phoneagent.engine.execution.VerifyResult(false, reason, "", "") }
        val ok = { msg: String -> com.phoneagent.engine.execution.VerifyResult(true, msg, "", "") }
        fun wrap(r: com.phoneagent.device.screen.VirtualDisplayAgent.Outcome, successMsg: String) = when (r) {
            is com.phoneagent.device.screen.VirtualDisplayAgent.Outcome.Ok -> ok(successMsg)
            is com.phoneagent.device.screen.VirtualDisplayAgent.Outcome.Fail -> fail("副屏执行失败：${r.reason}")
        }

        // 坐标解析与主屏同一口径：IntentResolver（支持 by=coordinate 比例值 / x,y 字段）
        val resolved = intentResolver.resolveAction(action, snapshot)
        val x = resolved.x ?: action.x
        val y = resolved.y ?: action.y
        val vdW = if (snapshot.screenWidth > 0) snapshot.screenWidth else ctx.screenWidth()
        // 此处是面向模型/用户的中文长文案或命令模板，硬折行会切断语义，故按规则豁免行长限制
        @Suppress("MaxLineLength")
        val vdH = if (snapshot.screenHeight > 0) snapshot.screenHeight else ctx.screenHeight()

        return when (type) {
            ActionType.CLICK, ActionType.TAP -> {
                if (x == null || y == null) return fail("副屏模式下点击缺少坐标：请用 target{method:\"coordinate\",value:\"比例x,比例y\"} 指定落点")
                delay(120)
                wrap(vd.tap(x, y), "已在副屏点击 ($x,$y)")
            }
            ActionType.LONG_CLICK, ActionType.LONG_PRESS -> {
                if (x == null || y == null) return fail("副屏模式下长按缺少坐标")
                // 副屏没有长按命令：同点滑动 + 时长即可被判为长按
                wrap(vd.swipe(x, y, x, y, GestureBudget.holdMs(action.durationMs).toInt()), "已在副屏长按 ($x,$y)")
            }
            ActionType.SWIPE -> {
                val px = x ?: (vdW / 2)
                val py = y ?: verticalSwipeStartY()
                // 副屏同理：方向认不出来就失败，不产出零长手势
                val direction = EngineRules.normalizeSwipeDirection(action.direction)
                    ?: return fail("副屏滑动缺少有效方向：direction 只能是 up/down/left/right（当前：${action.direction}）")
                val dist = action.distancePx ?: if (direction in listOf("left", "right")) vdW else vdH
                val (ex, ey) = swipeEndpoints(px, py, direction, dist) ?: return fail("副屏滑动方向不可用：$direction")
                wrap(
                    vd.swipe(px, py, ex, ey, GestureBudget.swipeMs(action.durationMs).toInt()),
                    "已在副屏滑动 ($px,$py)→($ex,$ey)",
                )
            }
            ActionType.SWIPE_UP, ActionType.SWIPE_DOWN, ActionType.SWIPE_LEFT, ActionType.SWIPE_RIGHT -> {
                val direction = type.removePrefix("swipe_")
                val px = x ?: (vdW / 2)
                val py = y ?: if (direction == "up" || direction == "down") verticalSwipeStartY() else (vdH / 2)
                val (ex, ey) = swipeEndpoints(px, py, direction, action.distancePx)
                    ?: return fail("副屏滑动方向不可用：$direction")
                wrap(vd.swipe(px, py, ex, ey, GestureBudget.swipeMs(action.durationMs).toInt()), "已在副屏向$direction 滑动")
            }
            ActionType.SCROLL, ActionType.SCROLL_TO -> {
                // 副屏读不到滚动容器：用半屏等距滑动近似一次滚动
                val up = (action.direction ?: action.text ?: "up").let { it != "down" }
                val px = vdW / 2
                val py = if (up) (vdH * 0.7f).toInt() else (vdH * 0.3f).toInt()
                val ey = if (up) (vdH * 0.3f).toInt() else (vdH * 0.7f).toInt()
                wrap(vd.swipe(px, py, px, ey, 400), "已在副屏滚动（${if (up) "上" else "下"}滑）")
            }
            ActionType.TYPE_TEXT -> {
                val text = action.text ?: return fail("type 缺少要输入的文字")
                // 输入注入到副屏当前焦点控件：AI 需先点击输入框。
                // 说明里只报位数：reason 会进本地轨迹与下一轮提示词，正文不能带出去
                wrap(vd.typeText(text), "已在副屏输入 ${text.length} 位")
            }
            ActionType.KEY -> when ((action.keycode ?: "").uppercase()) {
                "BACK" -> wrap(vd.keyevent(4), "已在副屏按返回")
                "HOME" -> wrap(vd.keyevent(3), "已在副屏按主页")
                "RECENT", "RECENTS", "APP_SWITCH" -> wrap(vd.keyevent(187), "已在副屏打开最近任务")
                "ENTER" -> wrap(vd.keyevent(66), "已在副屏按回车")
                else -> fail("副屏模式不支持按键 ${action.keycode}")
            }
            ActionType.BACK -> wrap(vd.keyevent(4), "已在副屏按返回")
            ActionType.HOME -> wrap(vd.keyevent(3), "已在副屏按主页")
            ActionType.RECENTS -> wrap(vd.keyevent(187), "已在副屏打开最近任务")
            ActionType.LAUNCH -> {
                val pkg = action.packageName
                if (pkg.isNullOrBlank()) return fail("launch 缺少包名")
                val r = vd.launch(pkg)
                if (r is com.phoneagent.device.screen.VirtualDisplayAgent.Outcome.Ok) {
                    delay(LAUNCH_SETTLE_MS)
                    ok("已在副屏启动应用: $pkg")
                } else {
                    val f = r as com.phoneagent.device.screen.VirtualDisplayAgent.Outcome.Fail
                    // 命令成功但落点不符：把副屏整体降级，别让后续动作打在错的屏上
                    if (f.landingMismatch) onVirtualDisplayUnusable(f.reason)
                    fail(
                        "副屏启动应用失败: ${f.reason}" +
                            if (f.landingMismatch) "，已降级主屏" else "",
                    )
                }
            }
            ActionType.WAIT -> {
                delay(action.timeoutMs ?: action.durationMs ?: 1000)
                ok("等待完成")
            }
            else -> fail("副屏模式暂不支持动作 $type（可用：click/long_click/swipe/swipe_*/scroll/type/key/back/home/recents/launch/wait）")
        }
    }

    /**
     * 执行文档写入动作：把 AI 产出的正文落盘，结果随后在 Agent 页任务流里预览。
     * @return 写成功的 VerifyResult；文档通道未启用时返回失败
     */
    private suspend fun executeWriteDoc(action: AgentAction): com.phoneagent.engine.execution.VerifyResult {
        val engine = documentEngine ?: return com.phoneagent.engine.execution.VerifyResult(false, "文档通道未启用", "", "")
        val content = action.text ?: return com.phoneagent.engine.execution.VerifyResult(false, "文档内容为空", "", "")
        val fileName = action.summary ?: ""
        // 直接落盘（内容已由 AI 决策产出，无需再次生成）
        val written = engine.writeDocument(content, fileName)
        return if (written.isBlank()) {
            com.phoneagent.engine.execution.VerifyResult(false, engine.error.value.ifBlank { "文档写入失败" }, "", "")
        } else {
            com.phoneagent.engine.execution.VerifyResult(true, "文档已生成，可在 Agent 页查看：$written", "", "")
        }
    }

    /**
     * 屏幕标注：把目标控件 bounds 换算成 0~1 屏幕比例，交给覆盖层画圈 / 箭头 / 文字。
     *
     * 不点击、不拦截触摸、不依赖无障碍或副屏通道；只要求已授予悬浮窗权限。
     * 目标定位沿用 [IntentResolver] 的唯一口径（与点击同一套 target 解析），命中后取元素 bounds；
     * 只有坐标（hint 视觉定位 / coordinate）时在落点周围给一个默认大小的标注框。
     */
    // 形状/文字/定位/权限是几类不同失败，逐条早退各自给出准确中文原因
    @Suppress("ReturnCount")
    private fun executeAnnotate(
        action: AgentAction,
        snapshot: ScreenSnapshot,
    ): VerifyResult {
        val shape = ScreenAnnotation.normalizeShape(action.shape)
            ?: return VerifyResult(
                false,
                "annotate 的 shape「${action.shape}」无法识别：只能是 circle / arrow / text",
                "", "", structural = true,
            )
        val text = action.text?.trim().orEmpty()
        if (shape == ScreenAnnotation.SHAPE_TEXT && text.isBlank()) {
            return VerifyResult(
                false, "文字标注缺少 text：请在 text 里填写要显示在目标控件旁的标注文字",
                "", "", structural = true,
            )
        }
        val resolved = intentResolver.resolveAction(action, snapshot)
        val element = resolved.element
        val screenW = (if (snapshot.screenWidth > 0) snapshot.screenWidth else ctx.screenWidth()).coerceAtLeast(1)
        val screenH = (if (snapshot.screenHeight > 0) snapshot.screenHeight else ctx.screenHeight()).coerceAtLeast(1)
        val density = appContext.resources.displayMetrics.density

        // 优先用元素 bounds 紧贴目标控件；只有落点坐标时在周围画一个默认大小的框
        val l: Float
        val t: Float
        val r: Float
        val b: Float
        if (element != null && element.right > element.left && element.bottom > element.top) {
            l = element.left.toFloat()
            t = element.top.toFloat()
            r = element.right.toFloat()
            b = element.bottom.toFloat()
        } else {
            val cx = resolved.x ?: action.x
            val cy = resolved.y ?: action.y
            if (cx == null || cy == null) {
                val wanted = action.target?.value?.takeIf { it.isNotBlank() } ?: "（未指定目标）"
                return VerifyResult(
                    false,
                    "未找到要标注的目标控件「$wanted」：请确认 target 指向当前页面可见的控件 id 或文字",
                    "", "", notDelivered = true, structural = true,
                )
            }
            val half = 28f * density
            l = cx - half
            t = cy - half
            r = cx + half
            b = cy + half
        }

        val annotation = ScreenAnnotation(
            shape = shape,
            left = (l / screenW).coerceIn(0f, 1f),
            top = (t / screenH).coerceIn(0f, 1f),
            right = (r / screenW).coerceIn(0f, 1f),
            bottom = (b / screenH).coerceIn(0f, 1f),
            text = text.ifBlank { null },
            durationMs = ScreenAnnotation.normalizeDuration(action.durationMs),
        )
        val port = com.phoneagent.core.overlay.Overlays.impl
            ?: return VerifyResult(
                false, "浮层能力未安装，无法显示屏幕标注", "", "", structural = true,
            )
        if (!port.showAnnotation(appContext, annotation)) {
            return VerifyResult(
                false,
                "未能显示屏幕标注：需要悬浮窗（显示在其他应用上层）权限，请提示用户开启后重试",
                "", "", structural = true,
            )
        }
        val targetLabel = element?.effectiveLabel()?.trim()?.takeIf { it.isNotEmpty() }
            ?: action.target?.value?.takeIf { it.isNotBlank() }
            ?: "目标控件"
        val duration = ScreenAnnotation.normalizeDuration(action.durationMs)
        val message = when (shape) {
            ScreenAnnotation.SHAPE_TEXT ->
                "已在屏幕上标注文字「$text」给「$targetLabel」（${duration}ms 后自动消失）"
            ScreenAnnotation.SHAPE_ARROW ->
                "已在屏幕上画箭头指向「$targetLabel」" +
                    (if (text.isNotBlank()) "并旁注「$text」" else "") + "（${duration}ms 后自动消失）"
            else ->
                "已在屏幕上画圈标出「$targetLabel」" +
                    (if (text.isNotBlank()) "并旁注「$text」" else "") + "（${duration}ms 后自动消失）"
        }
        return VerifyResult(true, message, snapshot.packageName ?: "", "")
    }

    /**
     * 时钟动作（定闹钟/倒计时）：按 [ClockFallbackPolicy] 的降级链执行。
     *
     * 与其它动作不同，这一条**不依赖无障碍服务**，由 [executeWithVerify] 在无障碍判定之前分流；
     * 每一级失败只记录原因并继续下一级，最终必须给出一句点名「现在用的是什么方式」的中文。
     */
    // 分派函数多处早退以保证可读性，此处按规则豁免
    @Suppress("ReturnCount")
    private suspend fun executeClockAction(
        action: AgentAction,
        type: String,
    ): com.phoneagent.engine.execution.VerifyResult {
        val request = if (type == ActionType.SET_ALARM) {
            val hour = action.hour
            val minute = action.minute
            if (hour == null || minute == null) {
                return com.phoneagent.engine.execution.VerifyResult(
                    false, "闹钟参数不完整：缺少小时/分钟，未设定任何闹钟", "", "",
                )
            }
            com.phoneagent.device.clock.ClockRequests.alarm(
                hour, minute, action.repeatDays, action.text, action.alarmAtMillis,
            )
        } else {
            val seconds = action.durationMs?.let { it / 1000 }
            if (seconds == null || seconds <= 0L) {
                return com.phoneagent.engine.execution.VerifyResult(
                    false, "倒计时参数不完整：缺少有效时长，未启动任何倒计时", "", "",
                )
            }
            com.phoneagent.device.clock.ClockRequests.timer(seconds, action.text)
        }

        val capability = capabilityReader.snapshot()
        val service = AgentAccessibilityService.instance
        val caps = ClockCapabilities(
            accessibility = service != null &&
                capability.isUsable(com.phoneagent.device.capability.DeviceCapability.ACCESSIBILITY),
            shell = activeSystemShellKind() != null,
        )
        val outcome = ClockFallbackRunner(
            context = appContext,
            executor = service?.let { ActionExecutor(it) },
            shell = { cmd -> execShellViaChannel(cmd) },
            caps = caps,
            // 回读验证用同一份观察结果（不新起截图链路），只有无障碍在线时才有内容
            screen = { observe() },
        ).run(request)
        val trace = ClockFallbackPolicy.levels(request, caps).joinToString(" → ") { it.kind.label }

        // 降级链的「现在用的是什么方式」必须让用户看得到：写进任务状态出口，
        // 由浮层线读取展示（本类不直接操作界面）。
        TaskNoticeCenter.publishClock(outcome)

        return when (outcome) {
            // 不能一律当成功：outcome.verified=false 表示「派发了但读不到回执」，
            // 这里必须如实返回未确认，否则历史里会显示「已确认成功」——假成功。
            // notDelivered=false 是因为动作确实已经交付过，禁止通道重试造成重复设置。
            is ClockOutcome.Done -> com.phoneagent.engine.execution.VerifyResult(
                outcome.verified, outcome.message, "", "",
                notDelivered = false,
                unconfirmed = outcome.delivery == Delivery.DELIVERED_UNCONFIRMED,
                channel = outcome.kind.id,
                trace = trace,
            )
            // 只把用户带到时钟页：不算成功，但动作没有再交付一次的风险，禁止通道重试造成重复设置
            is ClockOutcome.Manual -> com.phoneagent.engine.execution.VerifyResult(
                false, outcome.message, "", "", notDelivered = false,
                channel = ClockFallbackKind.OPEN_MANUAL.id, trace = trace,
            )
            is ClockOutcome.Failed -> com.phoneagent.engine.execution.VerifyResult(
                false, outcome.reason, "", "", notDelivered = false, trace = trace,
            )
        }
    }

    /**
     * 执行 shell 动作。
     * - 真实 shell 通道可用（内置 Shizuku binder 就绪）：直接执行原 Shizuku 命令集
     *   （ShellCommands 解析），查询类命令输出回传 AI。
     * - 无真实 shell 通道：禁止执行 shell，把 AI 输出的友好命令翻译为等价的无障碍动作执行，
     *   保证任务在没有 Shizuku 授权时仍能推进，且绝不真正调用 shell。
     *   无线调试会话不在"真实通道"之列：它只用于拉起 Shizuku，本身不能执行命令。
     */
    suspend fun executeShellAction(action: AgentAction): com.phoneagent.engine.execution.VerifyResult {
        val cmd = action.command ?: return com.phoneagent.engine.execution.VerifyResult(
            false, "shell 命令为空", "", "", notDelivered = true, structural = true,
        )
        // Termux 工具链命令（curl / python / jq 等）：adb shell 里没有这些工具，
        // 按命令名判定直接交给 Termux，不受 executionChannel 偏好影响
        if (ShellRules.isTermuxToolCommand(cmd)) {
            val bridge = termuxBridge
            if (bridge == null || !bridge.isAvailable()) {
                return com.phoneagent.engine.execution.VerifyResult(
                    false, "该命令需要 Termux 通道（curl/python 等工具），但 Termux 未安装或未授权", "", "",
                )
            }
            val resolved = ShellCommands.resolve(cmd, ctx.screenWidth(), ctx.screenHeight())
                ?: if (action.aiAuthored) cmd
                else return com.phoneagent.engine.execution.VerifyResult(false, "命令无法解析: $cmd", "", "")
            triggerCursorForShell(resolved)
            return finishShellResult(bridge.executeShell(resolved), action.uri)
        }
        // 无真实 shell 通道：硬性禁止 shell，翻译为无障碍动作
        if (!shellChannelAvailable()) {
            return executeShellViaAccessibility(cmd)
        }
        val resolved = ShellCommands.resolve(cmd, ctx.screenWidth(), ctx.screenHeight())
            // 自由模式：命令是 AI 亲自写的，端侧认不出来也必须原样交下去——
            // 友好命令表只是端侧词汇，不是权限边界，在这里把它当白名单会把自由模式变成均衡模式
            ?: if (action.aiAuthored) cmd
            else return com.phoneagent.engine.execution.VerifyResult(
                false, "未知 shell 命令: $cmd", "", "", notDelivered = true, structural = true,
            )
        triggerCursorForShell(resolved)
        val real = runRealShell(resolved, action.uri)
        if (real.success) return real
        // shell 通道在通道选择之后失效（binder 死亡/ADB 会话断开），或该通道不支持这条系统命令
        // （例如仅 Termux 可用时 monkey/am 执行不了）→ 自动切到无障碍通道再试一次
        val viaA11y = executeShellViaAccessibility(cmd)
        return if (viaA11y.success) {
            // 通道切换已经产生实际结果：上一步结果改写成无障碍通道的说明，避免 AI 读到旧的失败文案
            store.lastShellOutput = viaA11y.reason
            store.pendingShellOutput = viaA11y.reason
            viaA11y.copy(reason = "shell 通道执行失败（${real.reason}），已自动切换无障碍通道完成：${viaA11y.reason}")
        } else {
            real
        }
    }

    /**
     * 无障碍端点直调（自由模式专属）。
     *
     * 绕开语义策略，按 AI 指定的端点名与参数直接落到 [ActionExecutor] / 无障碍服务的底层接口。
     * 端点白名单与必填参数由 ActionPolicy.a11yEndpoints 唯一定义（转译层已校验端点名与必填项），
     * 这里只把字符串参数翻成对应调用，并把**真实结果**如实回报给 AI——感知类端点绝不能假装成功，
     * 否则 AI 会以为"已经看过了"，据此编造页面内容。
     */
    suspend fun executeA11yEndpoint(
        action: AgentAction,
        snapshot: ScreenSnapshot,
    ): com.phoneagent.engine.execution.VerifyResult {
        val name = action.endpoint?.trim()?.lowercase().orEmpty()
        if (name.isEmpty()) {
            return com.phoneagent.engine.execution.VerifyResult(
                false, "a11y 调用缺少 endpoint", "", "", notDelivered = true, structural = true,
            )
        }
        if (ActionPolicy.endpointOf(name) == null) {
            return com.phoneagent.engine.execution.VerifyResult(
                false,
                "未知无障碍端点: $name。可用端点：${ActionPolicy.a11yEndpoints.joinToString("/") { it.name }}",
                "", "",
                notDelivered = true,
                // 端点名写错：重跑多少次都找不到这个端点
                structural = true,
            )
        }
        val args = action.args.orEmpty()
        val fail = { reason: String -> com.phoneagent.engine.execution.VerifyResult(false, reason, "", "") }
        // 必填参数缺失属于请求本身不成立：动作没交付，且重跑同一请求也不会变好
        val badRequest = { reason: String ->
            com.phoneagent.engine.execution.VerifyResult(
                false, reason, "", "", notDelivered = true, structural = true,
            )
        }
        val ok = { msg: String -> com.phoneagent.engine.execution.VerifyResult(true, msg, "", "") }
        fun intArg(key: String): Int? = args[key]?.trim()?.toIntOrNull()
        fun strArg(key: String): String? = args[key]?.trim()?.takeIf { it.isNotBlank() }
        /** 按文字/语义 id 在快照元素树里找控件（坐标兜底与滚动定位共用） */
        fun elementOf(raw: String) = snapshot.elements.firstOrNull {
            // text 是 :domain 的 public 属性：跨模块不能智能转换，先捕获
            val text = it.text
            it.semanticId == raw || (text != null && text.isNotBlank() && text.contains(raw))
        }

        // 感知类端点不经过无障碍动作通道，先单独处理
        when (name) {
            "can_screenshot" -> {
                val service = AgentAccessibilityService.instance ?: return fail("无障碍服务不可用，无法查询截图能力")
                val yes = service.canScreenshot()
                return ok(if (yes) "截图能力：可用" else "截图能力：不可用（需 Android 11+ 且无障碍服务已声明截图能力）")
            }
            "screenshot" -> {
                val service = AgentAccessibilityService.instance ?: return fail("无障碍服务不可用，无法截图")
                if (!service.canScreenshot()) return fail("本机当前不具备截图能力，无法截图")
                val bmp = service.takeScreenshotBitmap() ?: return fail("截图失败或超时")
                val size = "${bmp.width}×${bmp.height}"
                bmp.recycle()
                return ok("已截取当前屏幕位图（$size）。位图本身不在你的上下文里：要看页面内容请读元素树，网页内容请用 browse_read。")
            }
            "capture_tree" -> {
                val fresh = observe()
                return ok("已重新抓取当前页面元素树：${fresh.packageName ?: "未知应用"}，共 ${fresh.elements.size} 个控件。")
            }
        }

        val service = AgentAccessibilityService.instance ?: return fail("无障碍服务不可用")
        val executor = ActionExecutor(service)
        // 比例 → 像素要一个屏幕尺寸：与副屏路径同一套取值顺序（快照优先，读不到退回最近一次观察/真实屏幕）
        val endpointW = if (snapshot.screenWidth > 0) snapshot.screenWidth else ctx.screenWidth()
        val endpointH = if (snapshot.screenHeight > 0) snapshot.screenHeight else ctx.screenHeight()
        // 此处是面向模型/用户的中文长文案或命令模板，硬折行会切断语义，故按规则豁免行长限制
        @Suppress("MaxLineLength")
        fun wrap(r: ActionExecutor.Result): com.phoneagent.engine.execution.VerifyResult = when (r) {
            is ActionExecutor.Result.Success -> ok(r.description.ifBlank { "端点 $name 执行成功" })
            is ActionExecutor.Result.Failure -> fail(r.reason)
        }

        return when (name) {
            // 落点只认 0~1 比例（x=横向、y=纵向），与 target{method:coordinate} 共用同一个解析函数。
            // 端点这边曾经直接按像素下发，于是系统里有比例/像素两套口径——只留一套。
            "click", "long_click" -> {
                val rx = strArg("x") ?: return badRequest("$name 缺少参数 x（0~1 比例，例如 0.5）")
                val ry = strArg("y") ?: return badRequest("$name 缺少参数 y（0~1 比例，例如 0.5）")
                val point = endpointPoint(rx, ry, endpointW, endpointH)
                    ?: return badRequest(
                        "$name 的 x/y 必须是 0~1 的比例值（收到 x=$rx, y=$ry）。" +
                            "绝对像素已不支持：屏幕中央写 x=0.5, y=0.5，右下角写 x=1.0, y=1.0",
                    )
                if (name == "click") {
                    wrap(executor.click(point.first, point.second))
                } else {
                    // 端点直调同样透传上层指定的按压时长（无则默认），与 long_press 动作口径一致
                    wrap(executor.longClick(point.first, point.second, action.durationMs))
                }
            }
            "click_node" -> {
                val raw = strArg("target") ?: return badRequest("click_node 缺少参数 target")
                // 「id:资源名」走 viewId 精确匹配；否则按文字匹配，并把快照中心点作为同字控件并列时的兜底线索
                val selector = if (raw.startsWith("id:", ignoreCase = true)) {
                    NodeSelector(viewId = raw.substringAfter(':').trim())
                } else {
                    NodeSelector(label = raw, centerHint = elementOf(raw)?.let { it.x to it.y })
                }
                val long = args["long_click"]?.trim()?.let { it.equals("true", true) || it == "1" } == true
                wrap(executor.clickNode(selector, longClick = long))
            }
            "swipe" -> wrap(executor.swipe(
                intArg("x1") ?: return badRequest("swipe 缺少参数 x1"),
                intArg("y1") ?: return badRequest("swipe 缺少参数 y1"),
                intArg("x2") ?: return badRequest("swipe 缺少参数 x2"),
                intArg("y2") ?: return badRequest("swipe 缺少参数 y2"),
                (intArg("duration_ms") ?: 400).toLong(),
            ))
            "swipe_direction" -> {
                val direction = strArg("direction") ?: return badRequest("swipe_direction 缺少参数 direction")
                val (ex, ey) = swipeEndpoints(ctx.screenWidth() / 2, ctx.screenHeight() / 2, direction,
                    intArg("distance_px"))
                    ?: return badRequest("swipe_direction 的方向无法识别：只能是 up/down/left/right（当前：$direction）")
                wrap(executor.swipe(ctx.screenWidth() / 2, ctx.screenHeight() / 2, ex, ey, 400))
            }
            "scroll" -> {
                val direction = strArg("direction") ?: return badRequest("scroll 缺少参数 direction")
                wrap(executor.scroll(strArg("target")?.let { elementOf(it) }, direction))
            }
            "scroll_container" -> wrap(
                executor.scrollContainer(
                    strArg("direction") ?: return badRequest("scroll_container 缺少参数 direction"),
                ),
            )
            "global_action" -> wrap(
                executor.globalAction(
                    intArg("action") ?: return badRequest("global_action 缺少参数 action"),
                ),
            )
            "back" -> wrap(executor.back())
            "home" -> wrap(executor.home())
            "recents" -> wrap(executor.recents())
            "launch_app" -> wrap(executor.launchApp(strArg("package") ?: return badRequest("launch_app 缺少参数 package")))
            "open_uri" -> wrap(executor.openUri(
                strArg("uri") ?: return badRequest("open_uri 缺少参数 uri"),
                strArg("package"),
            ))
            "open_settings_action" -> wrap(
                executor.openSettingsAction(
                    strArg("action") ?: return badRequest("open_settings_action 缺少参数 action"),
                ),
            )
            "type_text" -> {
                val text = args["text"]?.takeIf { it.isNotEmpty() } ?: return badRequest("type_text 缺少参数 text")
                val elem = strArg("target")?.let { elementOf(it) }
                val r = wrap(executor.typeText(text, elem, elem?.x, elem?.y))
                // 端点直调同样受密码脱敏约束：留档/回注时正文换成占位符
                if (elem?.isPassword == true) r.copy(sensitiveInput = true) else r
            }
            else -> fail("端点 $name 未实现")
        }
    }

    /**
     * shell 通道也要让用户看到光标：从解析后的完整命令里反查"这一下动了什么"，
     * 按形态回放——点击飞向落点、长按停留呼吸、滑动沿轨迹推进。
     *
     * 三种形态必须分开认：只认"点"的话，长按会被画成点击、滑动干脆没有光标，
     * 用户看到的就是"列表自己跳了一下"。按键、文本、raw 透传等非触摸命令静默跳过。
     */
    private suspend fun triggerCursorForShell(resolved: String) {
        when (val motion = ShellCommands.parseMotion(resolved)) {
            is Motion.Tap ->
                com.phoneagent.core.overlay.Overlays.impl?.cursorPoint(motion.x, motion.y)
            is Motion.LongPress ->
                com.phoneagent.core.overlay.Overlays.impl?.cursorLongPress(motion.x, motion.y, motion.holdMs)
            is Motion.Swipe ->
                com.phoneagent.core.overlay.Overlays.impl?.cursorSwipe(
                    motion.x1, motion.y1, motion.x2, motion.y2, motion.durationMs,
                )
            null -> Unit
        }
    }

    /** 是否具备真实 shell 通道：按执行通道偏好判定（AUTO=Shizuku→Termux | SHIZUKU=仅Shizuku | TERMUX=仅Termux；旧"ADB"偏好归一 AUTO） */
    suspend fun shellChannelAvailable(): Boolean =
        // 通道判据与真实执行共用同一份（ShellRules.pickChannel），避免"这里说可用、那里走不通"
        ShellRules.pickChannel(
            channelPreference(),
            shizukuManager?.isAvailable() == true,
            termuxBridge?.isAvailable() == true,
        ) != ShellRules.Channel.NONE

    /**
     * 按执行通道偏好选择真实 shell 通道执行命令并回传输出。
     * AUTO 顺序：Shizuku binder → Termux。
     * 注意 Termux 是**普通应用权限**的 Linux 环境，只适合 curl/python/文本处理等工具链命令，
     * 系统命令（am/pm/settings）会失败——该边界在提示词里对 AI 显式声明。
     */
    suspend fun runRealShell(
        resolved: String,
        baseUrl: String? = null,
    ): com.phoneagent.engine.execution.VerifyResult {
        val preference = channelPreference()
        val channel = ShellRules.pickChannel(
            preference,
            shizukuManager?.isAvailable() == true,
            termuxBridge?.isAvailable() == true,
        )
        val result: ShizukuManager.ShellResult = when (channel) {
            // 通道状态与实际调用之间可能发生 binder death / 桥断开，用安全调用兜住竞态窗口，
            // 避免 !! 在同一窗口内抛 NPE 穿透主循环（NONE 已另有分支，但状态可能在两次读取间变化）
            ShellRules.Channel.SHIZUKU -> shizukuManager?.executeShell(resolved)
                ?: ShizukuManager.ShellResult.Failure("Shizuku 通道当前不可用")
            ShellRules.Channel.TERMUX -> termuxBridge?.executeShell(resolved)
                ?: ShizukuManager.ShellResult.Failure("Termux 通道当前不可用")
            ShellRules.Channel.NONE -> return com.phoneagent.engine.execution.VerifyResult(
                false, ShellRules.noChannelReason(preference), "", "",
            )
        }
        return finishShellResult(result, baseUrl)
    }

    /**
     * 按执行通道偏好直接执行一条端侧 shell 并返回原始结果（**不写进 AI 上下文**）。
     *
     * 与 runRealShell 共用同一套通道选择，但产物不进「上一步 shell 输出」，
     * 因此适合任务开始/结束时由端侧自己发起的系统命令（如隐藏状态栏）——
     * 这类命令的返回值对 AI 没有意义，不该占用决策上下文。
     * AUTO 顺序：Shizuku binder → Termux（无线 ADB 只用于拉起 Shizuku，不是可执行通道）。
     */
    suspend fun execShellViaChannel(cmd: String): ShizukuManager.ShellResult {
        val preference = channelPreference()
        val channel = ShellRules.pickChannel(
            preference,
            shizukuManager?.isAvailable() == true,
            termuxBridge?.isAvailable() == true,
        )
        return when (channel) {
            // 同 runRealShell：通道可能在 pickChannel 与实际调用之间失效，安全调用兜住竞态
            ShellRules.Channel.SHIZUKU -> shizukuManager?.executeShell(cmd)
                ?: ShizukuManager.ShellResult.Failure("Shizuku 通道当前不可用")
            ShellRules.Channel.TERMUX -> termuxBridge?.executeShell(cmd)
                ?: ShizukuManager.ShellResult.Failure("Termux 通道当前不可用")
            ShellRules.Channel.NONE -> ShizukuManager.ShellResult.Failure(
                ShellRules.noChannelReasonShort(preference),
            )
        }
    }

    /**
     * shell 兜底唤醒语音助手：无障碍 startActivity 被系统静默拦截时，shell 通道不受后台启动限制。
     *
     * 只发**一条**命令：入口由探测结果决定（语音指令入口 / 默认助理入口 / 厂商助手），
     * 不再"语音指令 → 默认助理 → 长按电源键"连环试三条。选错入口或设备确实没配助手时，
     * 多发两条只会把失败时间拖成三倍；探测阶段已经把"用哪一个"确定下来了。
     */
    // 分派函数多处早退以保证可读性，此处按规则豁免
    @Suppress("ReturnCount")
    private suspend fun shellWakeAssistant(executor: ActionExecutor): Boolean {
        val target = runCatchingLogged(TAG, "探测语音助手包名") {
            com.phoneagent.provider.a11y.VoiceAssistantDetector(appContext).probe()
        }.getOrNull() ?: return false
        val pkg = target.packageName
        val cmd = when (target.via) {
            com.phoneagent.provider.a11y.VoiceAssistantDetector.Via.VOICE_COMMAND ->
                "am start -a android.intent.action.VOICE_COMMAND"
            com.phoneagent.provider.a11y.VoiceAssistantDetector.Via.ASSIST,
            com.phoneagent.provider.a11y.VoiceAssistantDetector.Via.ROLE,
            com.phoneagent.provider.a11y.VoiceAssistantDetector.Via.SETTINGS,
            com.phoneagent.provider.a11y.VoiceAssistantDetector.Via.VOICE_INTERACTION,
            -> "am start -a android.intent.action.ASSIST"
            com.phoneagent.provider.a11y.VoiceAssistantDetector.Via.VENDOR ->
                pkg?.let { "monkey -p $it -c android.intent.category.LAUNCHER 1" } ?: return false
        }
        val out = runCatchingLogged(TAG, "shell 唤醒助手 $cmd") { execShellViaChannel(cmd) }.getOrNull()
        val accepted = (out as? ShizukuManager.ShellResult.Success)?.let {
            !it.output.contains("error", ignoreCase = true) && !it.output.contains("exception", ignoreCase = true)
        } ?: false
        if (!accepted) return false
        // 已知包名才验证窗口；系统入口未钉包名时按"指令已被接受"放行（与仅拉起语义一致）
        delay(1200)
        return if (pkg.isNullOrBlank()) true else executor.assistantVisible(pkg)
    }

    /**
     * 传话已填入文字但没点到发送时，用 shell 回车键补发（KEYCODE_ENTER=66）。
     * 厂商助手的发送键常是输入法上的回车/或图标无文字描述，无障碍找不到时，
     * 回车是最通用的发送兜底；指令未被 shell 接受时保留原说明让 AI/用户接手。
     */
    private suspend fun enterSendIfFillOnly(desc: String): String {
        if (!desc.contains("未找到发送按钮")) return desc
        val accepted = runCatchingLogged(TAG, "回车补发") { execShellViaChannel("input keyevent 66") }.getOrNull()
            .let { it is ShizukuManager.ShellResult.Success }
        return if (accepted) "$desc（已补按回车尝试发送）" else desc
    }

    /**
     * 传话结束后的定性：先看「发没发出去」的结构证据，再按页面证据分档（见 [AssistantHandoffPolicy]）。
     *
     * 多读一次页面是必要的：`confirmPageEffect` 的取样快照不外传，而「输入框里还留着这句话」
     * 只能从一份当前页面里看出来。读不到页面时不否决（没有证据就没有结论），交给页面证据那一档。
     */
    private suspend fun assistantHandoff(
        before: ScreenSnapshot,
        handoff: String,
        text: String?,
    ): com.phoneagent.engine.execution.VerifyResult {
        val typedNotSent = readPageQuietly()?.let { AssistantHandoffPolicy.stillInInputBox(it, text) } ?: false
        return AssistantHandoffPolicy.verdict(handoff, typedNotSent, confirmPageEffect(before))
    }

    /** shell 结果收口：捕获输出供 AI 决策复用，并转成执行层可验证结果 */
    private suspend fun finishShellResult(
        result: ShizukuManager.ShellResult,
        baseUrl: String? = null,
    ): com.phoneagent.engine.execution.VerifyResult = when (result) {
        is ShizukuManager.ShellResult.Success -> {
            // 捕获输出：查询类命令回传 AI，指令类命令忽略
            store.lastShellOutput = ShellRules.renderShellOutput(result.output.trim(), baseUrl)
            store.pendingShellOutput = store.lastShellOutput
            delay(300)
            com.phoneagent.engine.execution.VerifyResult(true, "shell 执行成功", "", "")
        }
        is ShizukuManager.ShellResult.Failure -> {
            store.lastShellOutput = ""
            // 失败原因同样回显给用户：不然页面上只看到"未生效"，不知道为什么
            store.pendingShellOutput = result.reason
            com.phoneagent.engine.execution.VerifyResult(false, result.reason, "", "")
        }
    }

    /**
     * Shizuku 不可用时：禁止执行 shell。将 AI 输出的友好命令（tap/lp/sw/back/key/text/launch 等）
     * 翻译为等价的无障碍动作执行；无法翻译的命令返回失败，促使 AI 改用无障碍动作重决策。
     */
    private suspend fun executeShellViaAccessibility(cmd: String): com.phoneagent.engine.execution.VerifyResult {
        val service = AgentAccessibilityService.instance
            ?: return com.phoneagent.engine.execution.VerifyResult(false, "Shizuku 不可用且无障碍服务不可用", "", "")
        val executor = ActionExecutor(service)
        val w = ctx.screenWidth()
        val h = ctx.screenHeight()
        val fail = { reason: String -> com.phoneagent.engine.execution.VerifyResult(false, reason, "", "") }

        val parsed = ShellCommands.parse(cmd)
            ?: return fail("Shizuku 不可用，命令无法转为无障碍动作: $cmd")
        val (name, args) = parsed

        // 结果包装：成功提示已用无障碍代替 shell
        fun wrap(r: ActionExecutor.Result): com.phoneagent.engine.execution.VerifyResult = when (r) {
            is ActionExecutor.Result.Success -> com.phoneagent.engine.execution.VerifyResult(true,
                "已用无障碍代替 shell 执行: $cmd", "", "")
            is ActionExecutor.Result.Failure -> com.phoneagent.engine.execution.VerifyResult(false, r.reason, "", "")
        }

        // 坐标类动作统一处理
        suspend fun coordOp(block: suspend (Int,
            Int) -> ActionExecutor.Result): com.phoneagent.engine.execution.VerifyResult {
            val (x, y) = ShellCommands.coord(args, w, h) ?: return fail("Shizuku 不可用，坐标无效: $cmd")
            return wrap(block(x, y))
        }

        return when (name) {
            "tap" -> coordOp { x, y -> executor.click(x, y) }
            "lp", "long_press" -> coordOp { x, y -> executor.longClick(x, y) }
            "dt", "double_tap" -> coordOp { x, y ->
                val first = executor.click(x, y)
                if (first is ActionExecutor.Result.Success) {
                    // 两次点击之间插入间隔：零间隔会被系统识别成连点而非双击，间隔之后才稳定判为双击
                    delay(DOUBLE_TAP_INTERVAL_MS)
                    executor.click(x, y)
                } else {
                    first
                }
            }
            "su", "swipe_up" -> coordOp { x, y -> executor.swipe(x, y, x, (y - h * 0.25f).toInt().coerceAtLeast(0),
                400) }
            "sd", "swipe_down" -> coordOp { x, y -> executor.swipe(x, y, x, (y + h * 0.25f).toInt().coerceAtMost(h),
                400) }
            "sl", "swipe_left" -> coordOp { x, y -> executor.swipe(x, y, (x - w * 0.25f).toInt().coerceAtLeast(0), y,
                400) }
            "sr", "swipe_right" -> coordOp { x, y -> executor.swipe(x, y, (x + w * 0.25f).toInt().coerceAtMost(w), y,
                400) }
            "sw", "swipe" -> {
                val c = ShellCommands.coords(args, w, h)
                if (c == null) fail("Shizuku 不可用，滑动参数无效: $cmd")
                else wrap(executor.swipe(c[0], c[1], c[2], c[3], 400))
            }
            "back" -> wrap(executor.back())
            "home" -> wrap(executor.home())
            "recents" -> wrap(executor.recents())
            "key" -> when (args.trim().uppercase()) {
                "BACK" -> wrap(executor.back())
                "HOME" -> wrap(executor.home())
                "RECENTS", "RECENT", "APP_SWITCH" -> wrap(executor.recents())
                else -> fail("Shizuku 不可用，按键 $args 无法通过无障碍执行: $cmd")
            }
            "text", "type" -> {
                val t = args.trim().removeSurrounding("\"").removeSurrounding("'")
                if (t.isEmpty()) fail("Shizuku 不可用，输入内容为空: $cmd")
                else wrap(executor.typeText(t, null))
            }
            "launch" -> {
                val pkg = args.trim()
                if (pkg.isEmpty()) fail("Shizuku 不可用，缺少包名: $cmd")
                else wrap(executor.launchApp(pkg))
            }
            "am" -> {
                val intent = args.trim()
                val pkg = intent.substringBefore('/').substringBefore(':').trim()
                if (pkg.isEmpty()) fail("Shizuku 不可用，无法解析 Activity 包名: $cmd")
                else wrap(executor.launchApp(pkg))
            }
            // 裸包名（如 com.tencent.mm）→ 视为实际动作 launch，自动补全并启动应用
            else -> {
                if (cmd.contains('.') && !cmd.contains(" "))
                    wrap(executor.launchApp(cmd))
                else fail("Shizuku 不可用，命令无法通过无障碍执行: $cmd")
            }
        }
    }

    /**
     * 可验证等待：每 400ms 重新观察一次，命中「目标文字」或「目标前台应用」即成功；
     * 到超时如实回报当前前台与页面是否变化（不静默、不假装成功）。
     */
    // 分派逻辑集中在一处，扁平化拆分会破坏原有可读性，此处按规则豁免
    @Suppress("CyclomaticComplexMethod", "ReturnCount")
    private suspend fun waitForTarget(action: AgentAction): com.phoneagent.engine.execution.VerifyResult {
        val text = action.text?.trim().orEmpty()
        val pkg = action.packageName?.trim().orEmpty()
        if (text.isEmpty() && pkg.isEmpty()) {
            return com.phoneagent.engine.execution.VerifyResult(
                false,
                "wait_for 缺少等待目标：请给出 text（要出现的文字）或 app（要进入前台的包名）",
                "",
                "",
                notDelivered = true,
            )
        }
        val timeout = (action.timeoutMs ?: 10_000L).coerceIn(500L, 60_000L)
        val startedAt = System.nanoTime()
        var last: ScreenSnapshot? = null
        while (true) {
            last = runCatchingLogged(TAG, "wait_for 重新观察") { observe() }.getOrNull()
            val hitText = text.isNotEmpty() && last?.elements?.any { el ->
                el.text?.contains(text, ignoreCase = true) == true ||
                    el.contentDescription?.contains(text, ignoreCase = true) == true
            } == true
            val hitPkg = pkg.isNotEmpty() && (last?.packageName == pkg || last?.packageName?.contains(pkg,
                ignoreCase = true) == true)
            if (hitText || hitPkg) {
                val what = when {
                    hitText && hitPkg -> "「$text」已出现且 $pkg 在前台"
                    hitText -> "「$text」已出现"
                    else -> "$pkg 已在前台"
                }
                return com.phoneagent.engine.execution.VerifyResult(true, "等待命中：$what", "", "")
            }
            if ((System.nanoTime() - startedAt) / 1_000_000 >= timeout) break
            delay(400)
        }
        val current = last?.packageName ?: "未知"
        val missing = buildString {
            if (text.isNotEmpty()) append("文字「$text」")
            if (pkg.isNotEmpty()) {
                if (isNotEmpty()) append(" / ")
                append("应用「$pkg」到前台")
            }
        }
        return com.phoneagent.engine.execution.VerifyResult(
            false,
            "等待超时（${timeout}ms）：未等到 $missing；当前前台是 $current",
            "",
            "",
            notDelivered = true,
        )
    }

    /** 计算滑动终点（纯逻辑，见 EngineRules.swipeEndpoints） */
    fun swipeEndpoints(x: Int, y: Int, direction: String?, distanceArg: Int?): Pair<Int, Int>? =
        EngineRules.swipeEndpoints(x, y, direction, distanceArg, ctx.screenWidth(), ctx.screenHeight())

    /**
     * 竖向滑动起点的默认 y：屏幕高度的 [SWIPE_START_Y_RATIO] 倍。
     * 不取几何中心，是为了避开顶部 1/3 的播放器/悬浮按钮等中心热点区，降低误触。
     */
    private fun verticalSwipeStartY(): Int = (ctx.screenHeight() * SWIPE_START_Y_RATIO).toInt()

    /**
     * 启动应用的**多通道**执行：无障碍(Provider) → shell(Shizuku/ADB) → 本应用直启。
     *
     * 为什么不能只看接口返回值：部分 ROM 会静默拦截 Provider 的后台 startActivity
     * （不抛异常、窗口根本不出现），接口"成功"但应用没起来。只认返回值的话，AI 会一直
     * 以为"已打开"而反复用同一条无效通道（真机表现就是"不停用无障碍转译执行"）。
     * 因此每一级发出启动指令后都验证目标应用是否真的到了前台；某一级失败就换下一级。
     *
     * @return true=已确认前台；false=整个观察窗都没见到变化；null=读不到页面，无法确认（按尽力而为放行）
     */
    private suspend fun awaitLaunched(
        service: AgentAccessibilityService,
        targetPkg: String,
        before: ScreenSnapshot,
    ): Boolean? = LaunchWatch.watch(
        capture = { runCatchingLogged(TAG, "启动后轮询截图") { service.captureScreenAsync() }.getOrNull() },
        targetPkg = targetPkg,
        before = before,
    )

    /**
     * 启动应用的多通道阶梯（见 [awaitLaunched] 对"静默拦截"的说明）。
     *
     * 改造点：候选与顺序不再写死在函数里，而是由 [ChannelPolicy] 按能力快照生成、
     * 由 [ChannelLadder] 执行；同一目标连续失败的通道会在本任务内自动后移。
     * 语义保持不变：只要某一级确认到前台就立即停止，三级都确认不到才如实报失败。
     */
    private suspend fun launchAppRobust(
        service: AgentAccessibilityService,
        pkg: String,
        snapshot: ScreenSnapshot,
    ): com.phoneagent.engine.execution.VerifyResult =
        StageTiming.measure(store.currentTaskId, "启动阶梯") { runLaunchLadder(service, pkg, snapshot) }

    // 结构完整、拆分风险高，强行拆分会牵动较多调用方，此处按规则豁免
    @Suppress("LongMethod", "CyclomaticComplexMethod", "NestedBlockDepth")
    private suspend fun runLaunchLadder(
        service: AgentAccessibilityService,
        pkg: String,
        snapshot: ScreenSnapshot,
    ): com.phoneagent.engine.execution.VerifyResult {
        val shellKind = activeSystemShellKind()
        // shell 候选收敛成"当前真正可用的那一条"，避免把同一套 am/monkey 重复执行两遍
        val candidates = ChannelPolicy.candidates(
            goal = ChannelGoal.LAUNCH,
            snapshot = capabilityReader.snapshot(),
            includeLocalLaunch = true,
        ).mapNotNull { candidate ->
            when (candidate.kind) {
                ChannelKind.SHELL_SHIZUKU, ChannelKind.SHELL_ADB ->
                    shellKind?.let { ChannelCandidate(it, candidate.reason) }
                ChannelKind.ACCESSIBILITY, ChannelKind.LOCAL_ACTIVITY -> candidate
                else -> null
            }
        }

        var delivered: com.phoneagent.engine.execution.VerifyResult? = null
        val ladder = channelLadder.run(ChannelGoal.LAUNCH, candidates) { candidate ->
            when (candidate.kind) {
                ChannelKind.ACCESSIBILITY -> {
                    val a11y = runCatchingLogged(TAG, "无障碍启动应用 $pkg") { ActionExecutor(service).launchApp(pkg) }
                        .getOrNull()
                    when (a11y) {
                        is ActionExecutor.Result.Success -> {
                            val v = LaunchLadderPolicy.verdict(
                                observed = awaitLaunched(service, pkg, snapshot),
                                beforeFingerprint = snapshot.packageName ?: "",
                                afterFingerprint = pkg,
                                confirmedReason = "已启动应用: $pkg",
                                unconfirmedReason = "已启动应用: $pkg（已交付，但读不到页面，未能确认前台；以下一步观察为准）",
                                notDeliveredReason = "无障碍启动指令已发出但目标应用未到前台",
                            )
                            v.result?.let { delivered = it }
                            v.step
                        }
                        is ActionExecutor.Result.Failure -> ChannelStepResult.NotDelivered("无障碍启动失败：${a11y.reason}")
                        null -> ChannelStepResult.NotDelivered("无障碍启动异常")
                    }
                }

                ChannelKind.SHELL_SHIZUKU, ChannelKind.SHELL_ADB -> {
                    val r = runCatchingLogged(TAG, "shell 启动应用 $pkg") { execShellViaChannel("monkey -p $pkg 1") }
                        .getOrNull()
                    if (r is ShizukuManager.ShellResult.Success) {
                        val v = LaunchLadderPolicy.verdict(
                            observed = awaitLaunched(service, pkg, snapshot),
                            beforeFingerprint = snapshot.packageName ?: "",
                            afterFingerprint = pkg,
                            confirmedReason = "无障碍未确认前台，已自动切换 shell 通道启动应用: $pkg",
                            unconfirmedReason = "已自动切换 shell 通道启动应用: $pkg（已交付，但读不到页面，未能确认前台；以下一步观察为准）",
                            notDeliveredReason = "shell 启动指令已被接受但目标应用未到前台",
                        )
                        v.result?.let { delivered = it }
                        v.step
                    } else {
                        val reason = (r as? ShizukuManager.ShellResult.Failure)?.reason ?: "通道无响应"
                        ChannelStepResult.NotDelivered("shell 启动失败：$reason")
                    }
                }

                ChannelKind.LOCAL_ACTIVITY -> {
                    if (!launchLocally(pkg)) {
                        ChannelStepResult.Skipped("未找到可启动入口")
                    } else {
                        val v = LaunchLadderPolicy.verdict(
                            observed = awaitLaunched(service, pkg, snapshot),
                            beforeFingerprint = snapshot.packageName ?: "",
                            afterFingerprint = pkg,
                            confirmedReason = "已自动切换本应用直启打开: $pkg",
                            unconfirmedReason = "已切换本应用直启打开: $pkg（已交付，但读不到页面，未能确认前台；以下一步观察为准）",
                            notDeliveredReason = "本应用直启请求已发出但目标应用未到前台",
                        )
                        v.result?.let { delivered = it }
                        v.step
                    }
                }

                else -> ChannelStepResult.Skipped("不适用于启动")
            }
        }

        // 启动阶梯发生过降级（或全部不可用）时，把「现在用的是哪种方式」写进状态出口。
        TaskNoticeCenter.publishLadder(ladder, source = "launch")

        val result = delivered ?: VerifyResult(
            false,
            "启动应用失败: $pkg（${ladder.detail}）",
            "",
            "",
            notDelivered = true,
        )
        return result.copy(
            channel = ladder.channel?.id ?: "",
            fallbackFrom = ladder.degradedFrom()?.id ?: "",
            trace = ladder.trace(),
        )
    }

    /**
     * 执行通道自动切换：把一条"没交付"的动作换成另一条通道再执行一次。
     *
     * - 设备动作（点/滑/长按/输入/按键/滚动）→ 切到真实 shell（input / keyevent）；
     * - 启动与深链 → shell（monkey / am start）失败后还有"本应用直启"兜底；
     * - 没有任何可用替代通道时返回 null，由调用方保留原始失败原因。
     */
    // 参数已按职责分组，合并成参数对象会牵动较多调用方，此处按规则豁免
    @Suppress("LongParameterList")
    private suspend fun channelFallback(
        action: AgentAction,
        type: String,
        snapshot: ScreenSnapshot,
        x: Int?,
        y: Int?,
        originalReason: String,
    ): com.phoneagent.engine.execution.VerifyResult? =
        StageTiming.measure(store.currentTaskId, "通道回退") {
            fallbackViaChannels(action, type, snapshot, x, y, originalReason)
        }

    // 参数已按职责分组，合并成参数对象会牵动较多调用方，此处按规则豁免
    @Suppress("LongParameterList", "LongMethod", "CyclomaticComplexMethod", "NestedBlockDepth")
    private suspend fun fallbackViaChannels(
        action: AgentAction,
        type: String,
        snapshot: ScreenSnapshot,
        x: Int?,
        y: Int?,
        originalReason: String,
    ): com.phoneagent.engine.execution.VerifyResult? {
        val goal = ChannelGoal.of(type) ?: return null
        val w = ctx.screenWidth().takeIf { it > 0 } ?: snapshot.screenWidth.takeIf { it > 0 } ?: 1080
        val h = ctx.screenHeight().takeIf { it > 0 } ?: snapshot.screenHeight.takeIf { it > 0 } ?: 2400
        val commands = buildFallbackCommands(action, type, w, h, x, y)
        val shellKind = commands?.let { activeSystemShellKind() }
        // 候选同样由 ChannelPolicy 的"目标"口径推出；这里只有 shell 与本应用直启两类
        val candidates = buildList {
            if (commands != null && shellKind != null) {
                add(ChannelCandidate(shellKind, "系统命令兜底"))
            }
            if (type == ActionType.LAUNCH || type == ActionType.OPEN) {
                add(ChannelCandidate(ChannelKind.LOCAL_ACTIVITY, "本应用直启兜底"))
            }
        }

        var delivered: com.phoneagent.engine.execution.VerifyResult? = null
        val ladder = channelLadder.run(goal, candidates) { candidate ->
            when (candidate.kind) {
                ChannelKind.SHELL_SHIZUKU, ChannelKind.SHELL_ADB -> {
                    // 走到这里时 commands 必非空（候选构造时已判定）
                    var failed: String? = null
                    // 真正下发成功的命令：多命令序列（TYPE_TEXT = tap + text）中途失败时，
                    // 这几条已经落到设备上了，绝不能在外层重试时再执行一遍
                    val issued = mutableListOf<String>()
                    for ((index, cmd) in commands.orEmpty().withIndex()) {
                        val r = runCatchingLogged(TAG, "通道切换兜底 $cmd") { execShellViaChannel(cmd) }.getOrNull()
                        if (r !is ShizukuManager.ShellResult.Success) {
                            failed = (r as? ShizukuManager.ShellResult.Failure)?.reason ?: "shell 通道无响应"
                            break
                        }
                        issued += cmd
                        // 光标回放让用户看到"这一下落到哪"；只对第一条（真正的触摸动作）回放
                        if (index == 0) triggerCursorForShell(cmd)
                    }
                    when (val outcome = ShellFallbackPolicy.sequenceOutcome(commands.orEmpty(), issued, failed)) {
                        ShellFallbackPolicy.SequenceOutcome.Issued -> {
                            delay(300)
                            // 命令退出码 0 只证明事件被注入，不证明 UI 上生效（见 [ShellFallbackPolicy]）：
                            // 必须回读一次页面才敢说「已确认」。判据是纯函数，通道阶梯只按结论分流。
                            val verdict = confirmPageEffect(snapshot)
                            // 已确认 = 这步生效；未确认仍是「已交付」（notDelivered=false 见下），
                            // 两个概念在结构化结果里分开表达，不再由退出码顶替
                            delivered = VerifyResult(
                                verdict.confirmed,
                                "$originalReason；已自动切换 shell 通道执行: " +
                                    commands.orEmpty().joinToString(" && ") + verdict.suffix,
                                verdict.beforeFingerprint,
                                verdict.afterFingerprint,
                                // 命令已经下发到系统 = 已交付：绝不能标 notDelivered，
                                // 否则外层会换一条通道把同一下再执行一遍（发送/删除就是重复副作用）
                                notDelivered = false,
                                unconfirmed = verdict.unconfirmed,
                            )
                            ChannelStepResult.Delivered(confirmed = verdict.confirmed, detail = verdict.suffix)
                        }
                        // 一条都没下发：可以安全地换通道/换落点
                        is ShellFallbackPolicy.SequenceOutcome.NothingIssued ->
                            ChannelStepResult.NotDelivered(outcome.reason)

                        // 部分交付：前半段已经落到设备上。既不能算未交付（外层会重跑整条序列，
                        // 把那次 tap 再打一遍），也不能算成功（后半段没成）。
                        // 结构化结果里如实标 notDelivered=false，重试判据据此停手（见 VerifyRules.shouldRetry）。
                        is ShellFallbackPolicy.SequenceOutcome.Partial -> {
                            delivered = VerifyResult(
                                success = false,
                                reason = "$originalReason；${outcome.reason}",
                                beforeFingerprint = "",
                                afterFingerprint = "",
                                notDelivered = false,
                            )
                            ChannelStepResult.Delivered(confirmed = false, detail = "部分交付：${outcome.failed}")
                        }
                    }
                }

                // 启动/深链：shell 也失败时再试主应用自己的 startActivity（有悬浮窗权限时不受后台启动限制）
                ChannelKind.LOCAL_ACTIVITY -> {
                    val local = fallbackLocally(action, type, originalReason)
                    if (local != null) {
                        // 本应用直启同样没有页面级证据：startActivity 返回成功只说明 Intent 被本应用发出，
                        // 不代表目标应用真的到了前台。与 shell 兜底同一口径——回读确认，拿不到证据就只说「已执行」。
                        val verdict = confirmPageEffect(snapshot)
                        delivered = local.copy(
                            success = verdict.confirmed,
                            reason = local.reason + verdict.suffix,
                            beforeFingerprint = verdict.beforeFingerprint,
                            afterFingerprint = verdict.afterFingerprint,
                            unconfirmed = verdict.unconfirmed,
                        )
                        ChannelStepResult.Delivered(confirmed = verdict.confirmed, detail = verdict.suffix)
                    } else {
                        ChannelStepResult.Skipped("本应用无法直接拉起")
                    }
                }

                else -> ChannelStepResult.Skipped("该目标没有此类通道")
            }
        }

        // 动作通道发生过降级（或全部不可用）时，把「现在用的是哪种方式」写进状态出口。
        TaskNoticeCenter.publishLadder(ladder, source = "action")

        val out = delivered
        return when {
            out != null -> out.copy(
                channel = ladder.channel?.id ?: "",
                fallbackFrom = ladder.degradedFrom()?.id ?: "",
                trace = ladder.trace(),
            )
            // 只有真的"未交付"才报"切换失败"；纯不可用（skipped）保持原有 null 语义
            ladder.attempts.any { it.outcome == ChannelOutcome.NOT_DELIVERED } ->
                VerifyResult(
                    false,
                    "$originalReason；已尝试切换 shell 通道仍失败（${ladder.detail}）",
                    "",
                    "",
                    notDelivered = true,
                    trace = ladder.trace(),
                )
            else -> null
        }
    }

    /**
     * 动作之后的页面级确认（[ShellFallbackPolicy] 的采样实现）。
     *
     * 取样节奏与点击链路同一套 [VerifyTiming]：一旦回读到页面变化立即返回，不必等满观察窗；
     * 读不到页面（无障碍断开 / Provider 超时）按「未确认」处理，不拿命令退出码冒充生效。
     *
     * 通道兜底、本应用直启、语音助手传话三条「没有回执」的路径共用它，
     * 「已确认 / 未确认 / 看到了没变化」只有一个判据来源。
     */
    // 单次采样窗：`continue` 跳过读不到页面的样本、`break` 命中变化即停，两个跳转各表达一件不同的事
    @Suppress("LoopWithTooManyJumpStatements")
    private suspend fun confirmPageEffect(before: ScreenSnapshot): ShellFallbackPolicy.Verdict {
        val beforeFp = runCatching { PageFingerprint.computeEffect(before) }.getOrNull()
        if (beforeFp.isNullOrBlank()) return ShellFallbackPolicy.judge(null, null)
        // 最后一次成功回读到的指纹：两次取样都没变化时用它区分「页面没变」与「读不到页面」，
        // 这两种情况给 AI 的下一步提示完全不同（一个该换落点，一个该等页面可读）
        var lastAfterFp: String? = null
        for (delayMs in VerifyTiming.SAMPLE_DELAYS_MS) {
            delay(delayMs)
            val after = readPageQuietly() ?: continue
            val afterFp = PageFingerprint.computeEffect(after)
            lastAfterFp = afterFp
            if (afterFp != beforeFp) break
        }
        return ShellFallbackPolicy.judge(beforeFp, lastAfterFp)
    }

    /** 读一份当前页面；读不到（无障碍断开 / 元素树为空壳）返回 null，不抛异常打断任务 */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun readPageQuietly(): ScreenSnapshot? =
        try {
            val page = observe()
            if (page.missingAccessibility) null else page
        } catch (e: kotlinx.coroutines.CancellationException) {
            // 取消是控制流：必须原样抛出，否则用户停止后这一步还会继续等取样
            throw e
        } catch (e: Throwable) {
            // 读页面失败按「未取到」处理，但异常本身不能吞掉：否则任务卡在这里时
            // 日志里只剩「读不到页面」，分不清是超时、取树失败还是 Provider 崩了。
            ui.log(AgentLog.Level.WARN, "读取页面失败，按未取到处理：${e.message ?: e.javaClass.simpleName}")
            null
        }

    /** 把动作翻译成替代通道的 shell 命令；无对应命令返回 null */
    // 参数已按职责分组，合并成参数对象会牵动较多调用方，此处按规则豁免
    @Suppress("LongParameterList", "CyclomaticComplexMethod", "NestedBlockDepth", "MaxLineLength")
    private fun buildFallbackCommands(
        action: AgentAction,
        type: String,
        w: Int,
        h: Int,
        x: Int?,
        y: Int?,
    ): List<String>? = when (type) {
        ActionType.LAUNCH -> action.packageName?.takeIf { PACKAGE_RE.matches(it) }?.let { listOf("monkey -p $it 1") }

        ActionType.OPEN -> buildOpenCommands(action)

        ActionType.CLICK, ActionType.TAP -> point(x, y, w, h)?.let { (cx, cy) -> listOf("input tap $cx $cy") }

        ActionType.LONG_CLICK, ActionType.LONG_PRESS -> point(x, y, w, h)?.let { (cx, cy) ->
            listOf("input swipe $cx $cy $cx $cy ${GestureBudget.holdMs(action.durationMs)}")
        }

        ActionType.SWIPE -> {
            val direction = EngineRules.normalizeSwipeDirection(action.direction) ?: return null
            val horizontal = direction == "left" || direction == "right"
            val px = x ?: (w / 2)
            val py = y ?: if (horizontal) (h / 2) else (h * SWIPE_START_Y_RATIO).toInt()
            val dist = action.distancePx ?: if (horizontal) w else h
            val (ex, ey) = EngineRules.swipeEndpoints(px, py, direction, dist, w, h) ?: return null
            listOf("input swipe ${clampX(px, w)} ${clampY(py, h)} ${clampX(ex, w)} ${clampY(ey, h)} ${GestureBudget.swipeMs(action.durationMs)}")
        }

        ActionType.SWIPE_UP -> verticalSwipe(x, y, -h, w, h)
        ActionType.SWIPE_DOWN -> verticalSwipe(x, y, h, w, h)
        ActionType.SWIPE_LEFT -> horizontalSwipe(x, y, -w, w, h)
        ActionType.SWIPE_RIGHT -> horizontalSwipe(x, y, w, w, h)

        ActionType.SCROLL, ActionType.SCROLL_TO -> {
            val up = (action.direction ?: action.text ?: "up") != "down"
            val px = clampX(x ?: (w / 2), w)
            val py = if (up) (h * 0.7f).toInt() else (h * 0.3f).toInt()
            val ey = if (up) (h * 0.3f).toInt() else (h * 0.7f).toInt()
            listOf("input swipe $px $py $px $ey 400")
        }

        ActionType.TYPE_TEXT -> {
            val text = action.text.orEmpty()
            // Android 的 input text 只支持 ASCII 可见字符；中文/emoji 必须走无障碍或输入法，
            // 硬切 shell 只会把半句话丢在输入框里，所以这类内容不做 shell 兜底
            when {
                text.isEmpty() || text.any { it.code !in 32..126 } -> null
                else -> ShellCommands.resolve("text $text")?.let { typed ->
                    point(x, y, w, h)?.let { (cx, cy) -> listOf("input tap $cx $cy", typed) } ?: listOf(typed)
                }
            }
        }

        ActionType.KEY -> ShellCommands.resolve("key ${action.keycode ?: "BACK"}")?.let { listOf(it) }
        ActionType.BACK -> listOf("input keyevent 4")
        ActionType.HOME -> listOf("input keyevent 3")
        ActionType.RECENTS -> listOf("input keyevent 187")

        else -> null
    }

    /** OPEN 的 shell 等价命令：深链 → am start -d；页面索引 → am start -a / monkey */
    private fun buildOpenCommands(action: AgentAction): List<String>? {
        val entry = com.phoneagent.domain.model.AppPageIndex.resolve(action.app, action.page)
        val uri = action.uri?.takeIf { isShellSafe(it) } ?: entry?.uri?.takeIf { isShellSafe(it) }
        // 跨模块（:domain）的 public 属性不能智能转换，先落到本地 val
        val entryIntent = entry?.intentAction
        val entryPackage = entry?.packageName
        return when {
            uri != null -> listOf("am start -a android.intent.action.VIEW -d '$uri'")
            entryIntent != null && INTENT_ACTION_RE.matches(entryIntent) ->
                listOf("am start -a $entryIntent")
            entryPackage != null && PACKAGE_RE.matches(entryPackage) ->
                listOf("monkey -p $entryPackage 1")
            else -> null
        }
    }

    /**
     * 本应用直启（最后一道通道）：主应用若持有悬浮窗权限，就不受 Android 10+ 的后台
     * Activity 启动限制，能拉起 shell 与 Provider 都被拦下的场景。
     */
    private fun fallbackLocally(
        action: AgentAction,
        type: String,
        originalReason: String,
    ): com.phoneagent.engine.execution.VerifyResult? = when (type) {
        ActionType.LAUNCH -> action.packageName
            ?.takeIf { launchLocally(it) }
            ?.let { VerifyResult(true, "$originalReason；已自动切换本应用直启打开: $it", "", "") }
        ActionType.OPEN -> {
            val entry = com.phoneagent.domain.model.AppPageIndex.resolve(action.app, action.page)
            // 跨模块（:domain）的 public 属性不能智能转换，先落到本地 val
            val actionUri = action.uri
            val entryUri = entry?.uri
            val entryIntent = entry?.intentAction
            when {
                actionUri != null && openLocally(actionUri, action.app?.let { appNameResolver.resolve(it) }) ->
                    VerifyResult(true, "$originalReason；已自动切换本应用直启打开链接: $actionUri", "", "")
                entryUri != null && openLocally(entryUri, null) ->
                    VerifyResult(true, "$originalReason；已自动切换本应用直启打开链接: $entryUri", "", "")
                entryIntent != null && openActionLocally(entryIntent) ->
                    VerifyResult(true, "$originalReason；已自动切换本应用直启: $entryIntent", "", "")
                else -> null
            }
        }
        else -> null
    }

    // 分派函数多处早退以保证可读性，此处按规则豁免
    @Suppress("ReturnCount")
    private fun launchLocally(pkg: String): Boolean {
        if (!PACKAGE_RE.matches(pkg)) return false
        // 此处是面向模型/用户的中文长文案或命令模板，硬折行会切断语义，故按规则豁免行长限制
        @Suppress("MaxLineLength")
        val intent = runCatching { appContext.packageManager.getLaunchIntentForPackage(pkg) }.getOrNull() ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return runCatching { appContext.startActivity(intent); true }.getOrDefault(false)
    }

    private fun openLocally(uri: String, pkg: String?): Boolean = runCatching {
        // 不把 addFlags 的返回值当 Intent 用：它是平台类型，链式写法在 JVM 单测的 Android 桩上
        // 返回 null 会直接 NPE，让这条兜底在测试里永远走不通；语句式写法两边语义完全一致。
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri))
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        pkg?.takeIf { PACKAGE_RE.matches(it) }?.let { intent.setPackage(it) }
        appContext.startActivity(intent)
        true
    }.getOrDefault(false)

    private fun openActionLocally(action: String): Boolean {
        if (!INTENT_ACTION_RE.matches(action)) return false
        return runCatching {
            appContext.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }.getOrDefault(false)
    }

    /** 坐标取整并钳进屏幕（像素坐标） */
    private fun point(x: Int?, y: Int?, w: Int, h: Int): Pair<Int, Int>? =
        if (x == null || y == null) null else clampX(x, w) to clampY(y, h)

    private fun verticalSwipe(x: Int?, y: Int?, dy: Int, w: Int, h: Int): List<String> {
        val px = clampX(x ?: (w / 2), w)
        val py = clampY(y ?: (h * SWIPE_START_Y_RATIO).toInt(), h)
        return listOf("input swipe $px $py $px ${clampY(py + dy, h)} 400")
    }

    private fun horizontalSwipe(x: Int?, y: Int?, dx: Int, w: Int, h: Int): List<String> {
        val px = clampX(x ?: (w / 2), w)
        val py = clampY(y ?: (h / 2), h)
        return listOf("input swipe $px $py ${clampX(px + dx, w)} $py 400")
    }

    private fun clampX(v: Int, w: Int): Int = v.coerceIn(0, (w - 1).coerceAtLeast(0))
    private fun clampY(v: Int, h: Int): Int = v.coerceIn(0, (h - 1).coerceAtLeast(0))

    /** 单引号包裹后能安全交给 shell 的 URI：只排除会破坏引号/换行的字符 */
    private fun isShellSafe(uri: String): Boolean =
        uri.isNotBlank() && uri.none { it == '\'' || it == '\n' || it == '\r' }


    private suspend fun handleKey(executor: ActionExecutor,
        keycode: String): com.phoneagent.engine.execution.VerifyResult {
        return when (keycode.uppercase()) {
            "BACK" -> executeNoVerify(executor) { executor.back().isSuccess() }
            "HOME" -> executeNoVerify(executor) { executor.home().isSuccess() }
            "RECENT", "RECENTS" -> executeNoVerify(executor) { executor.recents().isSuccess() }
            "ENTER" -> com.phoneagent.engine.execution.VerifyResult(
                false,
                "无障碍通道无法直接发送回车键：请改用点击页面上的发送/搜索按钮；若内置 Shizuku 可用可执行 input keyevent 66",
                "",
                "",
                notDelivered = true,
            )
            else -> com.phoneagent.engine.execution.VerifyResult(
                false, "未知按键 $keycode", "", "", notDelivered = true, structural = true,
            )
        }
    }

    private suspend fun executeNoVerify(executor: ActionExecutor,
        block: suspend () -> Boolean): com.phoneagent.engine.execution.VerifyResult {
        val ok = block()
        delay(500)
        return com.phoneagent.engine.execution.VerifyResult(
            ok,
            if (ok) "已执行" else "执行失败",
            "", "",
            // 接口返回失败＝动作没交付，允许上层换通道（如 shell keyevent / am start）
            notDelivered = !ok,
        )
    }

    private companion object {
        /** 日志标签：执行链路里被降级吞掉的失败统一挂这个标签，便于在调试页过滤 */
        const val TAG = "ExecutionCore"

        /** 竖向滑动起点默认 y 占屏幕高度的比例：避开顶部 1/3 的播放器/悬浮按钮热点区 */
        const val SWIPE_START_Y_RATIO = 0.62f

        /** 双击两次点击之间的间隔（毫秒）：零间隔会被系统当成连点，间隔之后才稳定判为双击 */
        const val DOUBLE_TAP_INTERVAL_MS = 120L

        /**
         * launch 后等待目标页面出现的最长时间（毫秒），口径见 [LaunchWatch.SETTLE_MS]。
         */
        const val LAUNCH_SETTLE_MS = LaunchWatch.SETTLE_MS

        /** 合法的包名形态：通道切换拼 shell 命令前必须校验，避免把 AI/解析结果里的任意串拼进命令 */
        val PACKAGE_RE = Regex("^[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)*$")

        /** 合法的系统 Intent action（如 android.settings.WIFI_SETTINGS） */
        val INTENT_ACTION_RE = Regex("^[A-Za-z0-9_.]+$")
    }
}
