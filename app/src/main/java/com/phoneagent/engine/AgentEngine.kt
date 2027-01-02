// 本文件里的数字多为设备指令码、位数与毫秒阈值，语义已在紧邻上下文标注，整文件豁免 MagicNumber
@file:Suppress("MagicNumber")
package com.phoneagent.engine

import android.graphics.Bitmap
import com.phoneagent.device.a11y.ActionExecutor
import com.phoneagent.device.a11y.AgentAccessibilityService
import com.phoneagent.core.ai.AiClient
import com.phoneagent.core.ai.ApiProtocol
import com.phoneagent.core.ai.ChatMessageDto
import com.phoneagent.core.cancel.CancelBus
import com.phoneagent.engine.prompt.AgentHookRegistry
import com.phoneagent.core.ai.ContentPart
import com.phoneagent.core.ai.ModelAbility
import com.phoneagent.core.ai.ModelCatalogCodec
import com.phoneagent.core.ai.VisionRouting
import com.phoneagent.data.prefs.AgentSurface
import com.phoneagent.data.prefs.AppSettings
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import com.phoneagent.domain.rules.EngineRules
import com.phoneagent.domain.rules.LocalDecisionEngine
import com.phoneagent.domain.rules.ShellCommands
import com.phoneagent.engine.execution.ActionMode
import com.phoneagent.engine.execution.DegradationTrigger
import com.phoneagent.engine.execution.AppNameResolver
import com.phoneagent.engine.execution.CapabilityManager
import com.phoneagent.engine.execution.IntentResolver
import com.phoneagent.engine.execution.IntentTranslator
import com.phoneagent.engine.execution.VerifyRules
import com.phoneagent.core.overlay.Overlays
import com.phoneagent.core.state.AgentStatusStore
import com.phoneagent.data.store.AnomalyMemoryEngine
import com.phoneagent.data.store.MemoryStore
import com.phoneagent.data.store.ProfileLearner
import com.phoneagent.data.store.TaskMemoryEntry
import com.phoneagent.engine.memory.PageMemoryRecorder
import com.phoneagent.domain.model.AgentAction
import com.phoneagent.domain.model.ActionTarget
import com.phoneagent.domain.model.AgentIntent
import com.phoneagent.domain.model.IntentType
import kotlinx.serialization.json.booleanOrNull
import com.phoneagent.domain.model.AgentLog
import com.phoneagent.domain.model.AgentMetrics
import com.phoneagent.domain.model.AgentState
import com.phoneagent.domain.model.Clarification
import com.phoneagent.domain.model.ClarificationOption
import com.phoneagent.domain.model.ConversationMessage
import com.phoneagent.domain.model.ScreenSnapshot
import com.phoneagent.domain.model.StepRecord
import com.phoneagent.device.vision.StepShot
import com.phoneagent.domain.model.TaskOutcome
import com.phoneagent.domain.model.TaskPlan
import com.phoneagent.domain.model.TaskStatus
import com.phoneagent.engine.network.CloudAgent
import com.phoneagent.engine.perception.PageAnnotator
import com.phoneagent.engine.perception.PageFingerprint
import com.phoneagent.domain.rules.effectiveLabel
import com.phoneagent.device.screen.ScreenCapture
import com.phoneagent.core.security.DataSanitizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext
import com.phoneagent.engine.runtime.EngineStore
import com.phoneagent.engine.runtime.LoopGuard
import com.phoneagent.engine.runtime.TaskNoticeCenter
import com.phoneagent.engine.runtime.StepObserver
import com.phoneagent.engine.runtime.StepTexts
import com.phoneagent.engine.runtime.UiBridge
import com.phoneagent.engine.runtime.TelemetryRecorder
import com.phoneagent.engine.runtime.TaskLifecycle
import com.phoneagent.engine.runtime.EngineLimits.EXTERNAL_VISION_TIMEOUT
import com.phoneagent.engine.runtime.EngineLimits.MAX_BROWSE_MISSING_STREAK
import com.phoneagent.engine.runtime.EngineLimits.MAX_CONVERSATION_CHATS
import com.phoneagent.engine.docs.retrieveSafely
import com.phoneagent.engine.runtime.EngineLimits.MAX_DEVICE_QUERY_OUTPUT
import com.phoneagent.engine.runtime.EngineLimits.MAX_DECISION_TIMEOUT_STREAK
import com.phoneagent.engine.runtime.EngineLimits.MAX_EXECUTION_HISTORY
import com.phoneagent.engine.runtime.EngineLimits.MAX_PARAM_REFILL
import com.phoneagent.engine.runtime.EngineLimits.METHOD_DOC_STEP_TIMEOUT_MS
import com.phoneagent.engine.runtime.EngineLimits.VISION_FALLBACK_THRESHOLD
import com.phoneagent.engine.runtime.EngineLimits.WATCHDOG_DECIDE_MS
import com.phoneagent.engine.runtime.EngineLimits.WATCHDOG_VISION_MS
import com.phoneagent.device.ops.OpsResult

/**
 * Agent 引擎：编排“观察 → 本地/云端决策 → 带验证执行 → 记录”的 ReAct 循环。
 *
 * 集成（对应 HPAv2.0 计划文档）：
 * - 第 2 层：页面标注（页面类型/上下文/优先级）
 * - 第 3 层：页面指纹（执行前后验证）
 * - 第 4 层：带验证执行
 * - 第 5 层：端侧决策优先（弹窗/加载/异常/完成不调云端）
 * - 第 6 层：稳健 JSON 解析 + 重试
 * - 第 10 层：异常记忆（命中复用）
 * - 第 11 层：多任务队列
 * - 第 12 层：安全（敏感页只读 / 数据脱敏）
 */
// 参数已按职责分组，合并成参数对象会牵动较多调用方，此处按规则豁免
@Suppress("LongParameterList")
class AgentEngine(
    private val settings: AppSettings,
    private val aiClient: AiClient,
    private val appContext: android.content.Context,
    private val shizukuManager: com.phoneagent.device.shell.ShizukuManager? = null,
    /** 执行通路启动器（原 AdbBootstrapTransport 位置，迁移后由 ShizukuBootstrap 门面承担） */
    private val adbTransport: com.phoneagent.device.shell.ShizukuBootstrap? = null,
    private val termuxBridge: com.phoneagent.device.shell.TermuxBridge? = null,
    private val documentEngine: com.phoneagent.feature.document.DocumentEngine? = null,
    /** 技能执行网关：把 AI 输出的"技能名/技能 id"归一化为意图或 MCP 调用（见 [SkillCompat.normalize]） */
    private val skillGateway: com.phoneagent.feature.skill.SkillExecutionGateway? = null,
    /**
     * 记忆存储：AppModule 注入 Koin 单例，与记忆页/设置页读写的是**同一个实例**。
     *
     * 原实现引擎内自建一份，与 UI 各持一份互不相干的内存态（页面记忆每步解码、UI 删除后引擎读不到新版）；
     * 缺省时就地构造只作为构造点兜底（测试/独立构造场景），生产装配始终显式注入。
     */
    memoryStore: MemoryStore? = null,
    /**
     * 云端执行文档仓库：规划与每步决策按任务命中的文档注入标准操作流程（见 feature/agentdoc）。
     * 缺省 null（单测/独立构造场景），生产装配由 AppModule 注入。
     */
    private val docRepository: com.phoneagent.feature.agentdoc.AgentDocRepository? = null,
    /**
     * 方法文档检索器：动手前按任务描述查一次「这件事怎么做成」。
     * 线上接口未就绪时用空实现（查不到 → 提示词写明「没有对应方法，按常规判断」并继续）。
     */
    private val methodDocRetriever: com.phoneagent.engine.docs.MethodDocRetriever =
        com.phoneagent.engine.docs.EmptyMethodDocRetriever,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

    /**
     * 最近一次读到的设置快照。
     *
     * 规划入口是同步函数（UI 直接调用），不能在那里挂起读 DataStore；
     * 由 init 的订阅持续刷新，供配置预检这类"必须先同步判定"的场景使用。
     * null = 尚未读到，预检此时放行（不能因为没读到就拦住用户）。
     */
    @Volatile
    private var latestSettings: com.phoneagent.data.prefs.AppSettings.Settings? = null

    /** 设备与环境事实（应用清单 / 屏幕 / 网络 / 电量 / 存储）的读取入口，见 [DeviceFacts] */
    private val deviceFacts = DeviceFacts(appContext)

    /** 引擎运行期状态仓：全部 StateFlow 与任务级 var 收口于此（重构批次 1，见 [EngineStore]） */
    private val store = EngineStore()

    private val cloudAgent = CloudAgent(aiClient)
    private val localDecision = LocalDecisionEngine(selfPackage = appContext.packageName)
    private val memory = memoryStore ?: MemoryStore(appContext)

    /** 系统直连执行器（不操控 GUI；命令由端侧拼装，AI 只选 op 与参数） */
    private val deviceOpsChannel by lazy {
        com.phoneagent.device.ops.DeviceOpsChannel(
            context = appContext,
            shell = { cmd -> deviceShell(cmd) },
            memory = memory,
            virtualDisplay = { virtualDisplay },
            // 模型直调 virtual_display launch 时同样校验落点：不符就降级
            onVirtualDisplayUnusable = { reason -> abandonVirtualDisplay(reason) },
            // 失败时把"卡在哪一环"直接告诉用户与 AI，而不是统一报「需要注入通道」
            channelAdvice = { channelAdvice() },
        )
    }
    private val anomalyEngine = AnomalyMemoryEngine(memory)
    private val profileLearner = ProfileLearner(memory)
    /** UI 桥：悬浮窗推送 + 日志环形缓冲 + 对话追加（重构批次 2，见 [UiBridge]） */
    private val uiBridge = UiBridge(appContext, settings, store)
    /** 遥测记录器：指标 / 轨迹 / 事件流 / 会话归档 / 调试持久化（重构批次 2，见 [TelemetryRecorder]） */
    private val telemetry = TelemetryRecorder(appContext, memory, store)
    /** 云端反馈上报：开关默认关闭；开启后任务收尾上传一条脱敏执行记录 */
    private val feedbackReporter = com.phoneagent.engine.network.FeedbackReporter(appContext)
    /** 任务收尾：任务记忆终态 / 模板健康回写 / 记忆提炼（重构批次 8，见 [TaskFinalizer]） */
    private val finalizer = com.phoneagent.engine.runtime.TaskFinalizer(
        store, memory, aiClient, appContext, deviceFacts, telemetry, scope,
        log = { level, message, detail -> uiBridge.log(level, message, detail) },
    )
    /** AI 连接工具：翻译 / 连接测试 / 模型列表 / 能力探测（重构批次 3，见 [com.phoneagent.engine.connect.AiTools]） */
    private val aiTools = com.phoneagent.engine.connect.AiTools(settings, aiClient)
    /** 停止旗标（Superagent 融合 Phase 4）：stop() 置位，直答的挂起点轮询到即自行收尾 */
    @Volatile private var chatStopRequested = false
    /**
     * 意图判定缓存（任务原文 → 云端判定结果）。
     *
     * 同一句话会被判定两次：Agent 页提交时先判一次决定进哪个执行体，
     * 批准/派发时 [routeTask] 还要再判一次。缓存把第二次的云端请求省掉，
     * 也让「先判 chat 再派发」这条路径不会因为两次判定不一致而跑到另一条链路上。
     * 只缓存拿到明确结果的判定；失败降级不进缓存，下一轮还能重新问云端。
     */
    private val intentCache = java.util.concurrent.ConcurrentHashMap<String, TaskIntent>()
    /** 任务生命周期：队列 / worker / 单任务协程启停（重构批次 5，见 [TaskLifecycle]）；router 按云端意图分流 */
    private val lifecycle = TaskLifecycle(
        scope, store, uiBridge,
        runTask = { task, plan, startStep -> run(task, plan, startStep) },
        safeReset = { taskId, message -> safeResetRuntime(taskId, message) },
        router = { task, chatOnly -> routeTask(task, chatOnly) },
        // 配置预检要同步拿到当前设置（start 是同步入口）；极早期读不到时返回 null，预检放行
        settingsSnapshot = { latestSettings },
    )
    /** 技能调用历史：fire-and-forget 留档每次技能调用（成功/失败/耗时/参数），供缺参推断与「上次教训」注入 */
    private val skillCallHistory = com.phoneagent.feature.skill.SkillCallHistory(appContext, scope)
    /** 技能执行器：技能提示词 / 宏接力 / MCP 调用 / 缺参推断（重构批次 6，见 [com.phoneagent.engine.skill.SkillRunner]） */
    private val skillRunner = com.phoneagent.engine.skill.SkillRunner(
        store, uiBridge, skillGateway, skillCallHistory,
        recordStep = { step, action, verification, before, after, detail ->
            recordStep(step, action, verification, before, after, detail)
        },
        recordProgress = { step, action -> recordProgress(step, action) },
    )
    /** 用户协作门：三套等待/确认信箱 + 搁置闸门（重构批次 7，见 [com.phoneagent.engine.runtime.UserGate]） */
    private val userGate = com.phoneagent.engine.runtime.UserGate(
        store, uiBridge,
        mutateTaskMemory = { transform -> finalizer.mutateTaskMemory(transform) },
        actionLabel = { type -> EngineRules.actionLabel(type) },
    )
    /** 页面记忆采集器：任务执行自动沉淀页面热点与跳转路径（内存快照 + 异步落库，见 PageMemoryRecorder） */
    private val pageMemoryRecorder = PageMemoryRecorder(memory, scope)
    /** 主循环护栏：广告自动点击 / 同签名动作熔断 / 无进展看门狗（重构阶段 A，见 [LoopGuard]） */
    private val loopGuard = LoopGuard()
    /** 观察段执行器：页面标注 / semanticId 回填 / 截图决策与复用（重构阶段 B1，见 [StepObserver]） */
    /** 端侧 3B 的按需预热闸门：同一任务只预热一次（见 [com.phoneagent.device.vision.VisionWarmup]） */
    private val visionWarmup = com.phoneagent.device.vision.VisionWarmup()
    private val stepObserver = StepObserver(
        capture = { tryOrNull("截图失败") { captureScreenshot() } },
        log = { level, message -> uiBridge.log(level, message) },
        treeStats = { AgentAccessibilityService.instance?.lastTreeStats },
        mainSeesImage = { s -> decisionConfig.mainSeesImage(s) },
        warm3b = { need3b ->
            // 端侧 3B 按需预热：只有本步路由真的要用它、且模型还没加载、本任务还没预热过时才启动
            if (visionWarmup.shouldStart(need3b, com.phoneagent.device.vision.OnDeviceVision.modelLoaded)) {
                scope.launch {
                    com.phoneagent.device.vision.OnDeviceVision.loadModel(appContext)
                }
            }
        },
        // 截图编码预取：图确定要发给主模型时立刻在后台编码 base64，与后续决策准备并行
        prefetchImage = { bmp -> scope.launch { aiClient.prefetchImage(bmp) } },
    )

    /** 「动作即观察」统计：观察段与执行段共用同一份，指标才对得上（原先是全局单例） */
    private val afterObservationStats = com.phoneagent.engine.loop.AfterObservationStats()

    /**
     * 观察阶段执行器（阶段 B2）：读屏 → 掉线检测 → 广告过滤 → 标注截图 → 敏感页 → 页面记忆。
     * 带 continue/return 的控制流统一返回 StepOutcome，主循环不再内联这些分支。
     */
    private val observationPhase = com.phoneagent.engine.loop.ObservationPhase(
        readScreen = { observe() },
        observer = stepObserver,
        loopGuard = loopGuard,
        a11yOnline = { AgentAccessibilityService.instance != null },
        clickPoint = { x, y ->
            AgentAccessibilityService.instance?.let { service ->
                com.phoneagent.device.a11y.ActionExecutor(service).click(x, y)
            }
        },
        virtualDisplayActive = { virtualDisplayActive },
        onPageObserved = { snapshot, annotated -> pageMemoryRecorder.onPageObserved(snapshot, annotated) },
        pageMemoryHintFor = { snapshot, hit -> contextInjector.pageMemoryHintFor(snapshot, hit) },
        updatePageMarks = { hit ->
            Overlays.impl?.updatePageMarks(appContext, hit?.hotspots.orEmpty())
        },
        bumpSensitiveTakeover = { ++sensitiveTakeoverStreak },
        hooks = com.phoneagent.engine.loop.ObservationHooks(
            log = { level, message -> uiBridge.log(level, message) },
            pushFloating = { status, phase -> uiBridge.pushFloating(status, phase) },
            showInteraction = { type, title, content -> uiBridge.showFloatingInteraction(type, title, content) },
            setMessage = { message -> _state.value = _state.value.copy(message = message) },
            setNeedsUser = { _needsUser.value = it },
            emitHintRequest = { reason -> _userHintRequest.tryEmit(reason) },
            awaitUserHint = { userGate.awaitUserHint() },
        ),
        afterStats = afterObservationStats,
        observationSeq = { com.phoneagent.device.provider.ObservationBusClient.latest?.seq ?: -1L },
        // 并行化：完整观察时读屏与截图并行。只在「图真的会被消费」的设置口径下预取，
        // 副屏模式由 observe() 自己截图，不重复抓帧
        shouldPrefetchShot = { s ->
            !virtualDisplayActive && (
                (s.attachScreenshot && decisionConfig.mainSeesImage(s)) ||
                    (s.enableExternalVision && !s.smartVisionRoute)
                )
        },
    )
    /**
     * 决策阶段执行器（阶段 B3）：宏注入 → 端侧/云端决策 → 技能归一化 → 动作模式门控。
     * 带 continue/return 的分支统一返回 StepOutcome；浏览器通道的落地留给执行阶段。
     */
    private val decisionPhase = com.phoneagent.engine.loop.DecisionPhase(
        localDecision = localDecision,
        loopGuard = loopGuard,
        skillGateway = skillGateway,
        skillRunner = skillRunner,
        macro = com.phoneagent.engine.loop.MacroRelay(
            active = { macroQueue.isNotEmpty() || macroName.isNotBlank() },
            next = { messages -> skillRunner.nextMacroIntent(messages) },
            name = { macroName },
            dispatched = { macroDispatched },
            start = { normalized ->
                macroName = normalized.skill.name
                macroArgs = normalized.args
                macroQueue = normalized.skill.steps
                macroResults = emptyList()
                macroDispatched = 0
            },
            abort = {
                macroQueue = emptyList()
                macroName = ""
            },
        ),
        hooks = com.phoneagent.engine.loop.DecisionHooks(
            log = { level, message -> uiBridge.log(level, message) },
            pushFloating = { status, phase -> uiBridge.pushFloating(status, phase) },
            markDecisionFatal = { message ->
                _state.value = _state.value.copy(
                    phase = AgentState.Phase.ERROR,
                    message = message,
                    failureKind = AgentState.FailureKind.DECISION,
                )
            },
            markModeFatal = { message ->
                _state.value = _state.value.copy(phase = AgentState.Phase.ERROR, message = message)
            },
            markSkillFatal = { message ->
                _state.value = _state.value.copy(phase = AgentState.Phase.ERROR, message = message)
            },
            notifyLocalLoop = {
                com.phoneagent.core.notify.ActiveNotifier.notify(
                    appContext, com.phoneagent.core.notify.ActiveNotifier.ID_LOCAL_LOOP,
                    "任务可能卡住了", "AI 已在同一页面反复做出相同判断，正准备强制调整路线，避免原地打转。",
                )
            },
            notifyNoProgress = {
                com.phoneagent.core.notify.ActiveNotifier.notify(
                    appContext, com.phoneagent.core.notify.ActiveNotifier.ID_NO_PROGRESS,
                    "AI 长时间没动静", "任务似乎卡住了，已延长检查时间；若仍未进展可用「已手动处理」接管。",
                )
            },
            pageMemoryOnIntent = { intent -> pageMemoryRecorder.onIntent(intent) },
        ),
        cloudDecide = { task, snapshot, annotated, messages, screenshot, settingsVal, pageMemoryHint ->
            cloudDecide(task, snapshot, annotated, messages, screenshot, settingsVal, pageMemoryHint)
        },
        clearImageCache = { aiClient.clearImageCache() },
        invokeVisionAsk = { step, vision, messages, screenshot, settingsVal ->
            invokeVisionAsk(step, vision, messages, screenshot, settingsVal)
        },
        recordLocalTrace = { step, intent -> telemetry.recordLocalStepTrace(step, intent) },
        decisionFailureStreak = { decisionFailureStreak },
        setDecisionFailureStreak = { decisionFailureStreak = it },
        skillErrorStreak = { skillErrorStreak },
        setSkillErrorStreak = { skillErrorStreak = it },
        modeDenyStreak = { modeDenyStreak },
        setModeDenyStreak = { modeDenyStreak = it },
        actionMode = { activeActionMode },
        completedSteps = { completedSteps },
        classifyOnDevice = { task, snapshot, pageType ->
            com.phoneagent.device.vision.OnDeviceIntentClassifier.classify(
                appContext, snapshot, pageType, task,
            )
        },
        visionDecide = { task, screenshot, snapshot ->
            val decider = com.phoneagent.device.vision.OnDeviceVisionDecider
            if (decider.enabled) {
                val controlsText = decider.buildControlsText(snapshot.elements)
                decider.decide(appContext, task, screenshot, controlsText)
            } else null
        },
    )
    /**
     * 漫游模式的会话状态：没有终点、用户指令随时插入、完成意图转成回合汇报。
     * 字段声明在阶段器之前，保证 hooks 的 lambda 执行时它一定已初始化。
     */
    private val roam = com.phoneagent.engine.runtime.RoamController()
    /** 上一回合产出的推进语，在下一步开头注入对话上下文（避免执行阶段直接改 messages） */
    private var roamPendingPrompt: String? = null

    /**
     * 执行阶段执行器（阶段 B4）：浏览器分流 → 转译/补参 → 完成判定 → 端侧代办 → 确认门 →
     * 执行+验证重试 → 留档/回注 → 连续失败引导。带 continue/return 的分支统一返回 StepOutcome。
     */
    private val executionPhase = com.phoneagent.engine.loop.ExecutionPhase(
        loopGuard = loopGuard,
        currentPlan = { activePlan },
        ui = com.phoneagent.engine.loop.ExecutionUiHooks(
            log = { level, message -> uiBridge.log(level, message) },
            pushFloating = { status, phase -> uiBridge.pushFloating(status, phase) },
            state = { _state.value },
            setState = { state -> _state.value = state },
            showFloatingInteraction = { type, title, content -> uiBridge.showFloatingInteraction(type, title, content) },
            setNeedsUser = { need -> _needsUser.value = need },
            emitHintRequest = { reason -> _userHintRequest.tryEmit(reason) },
            awaitUserHint = { userGate.awaitUserHint() },
            pushThinking = { sent, delta -> uiBridge.pushThinking(sent, delta) },
            showDone = { text, status, reason ->
                Overlays.impl?.showDone(buildOutcome(status, text, reason))
            },
            setAgentRunning = { running -> AgentAccessibilityService.agentRunning = running },
            addConversation = { role, content -> uiBridge.addConversation(role, content) },
            // 漫游：完成/放弃只是回合产出，续跑与计数都走这里，绝不在这个 hook 里 stop
            roaming = { roam.active },
            onRoamTurn = { summary, blocked ->
                val n = roam.markTurn()
                roamPendingPrompt = roam.nextTurnPrompt(currentLang, summary, blocked)
                _state.value = _state.value.copy(
                    isRunning = true,
                    roaming = true,
                    roamTurns = n,
                    phase = AgentState.Phase.ACTING,
                    message = if (blocked) "漫游第 $n 轮受阻：$summary" else "漫游第 $n 轮产出：$summary",
                )
                uiBridge.addConversation(
                    "assistant",
                    "【漫游 · 第 $n 轮${if (blocked) "受阻" else "产出"}】$summary",
                )
                uiBridge.pushFloating("漫游第 $n 轮${if (blocked) "受阻" else "产出"}", "ACTING")
            },
        ),
        record = com.phoneagent.engine.loop.ExecutionRecordHooks(
            recordStep = { step, action, status, before, after, reason ->
                recordStep(step, action, status, before, after, reason)
            },
            recordsIntoHistory = { step, action, verify -> recordsIntoHistory(step, action, verify) },
            stepShotCapture = { step, action, verified -> stepShotCapture(step, action, verified) },
            recordProgress = { step, action -> recordProgress(step, action) },
            saveCheckpoint = {
                com.phoneagent.data.store.TaskStore.saveCheckpoint(
                    appContext, currentTaskName ?: "", activePlan,
                    completedSteps, totalPlannedSteps, currentTaskId,
                )
            },
            takeShellOutput = { lastShellOutput.also { lastShellOutput = "" } },
            recordAnomalyUse = { verified ->
                currentAnomalyEntry?.let { entry ->
                    runCatching { anomalyEngine.recordUse(entry, verified) }
                    currentAnomalyEntry = null
                }
            },
            learnSolution = { snapshot, actionType, description, solution ->
                runCatching {
                    profileLearner.learnAnomalySolution(
                        fingerprint = runCatching {
                            com.phoneagent.engine.perception.PageFingerprint.computeMeaningful(snapshot)
                        }.getOrDefault(""),
                        labels = snapshot.elements.mapNotNull { it.effectiveLabel() }.take(30),
                        anomalyType = "stuck_$actionType",
                        description = description,
                        solution = solution,
                        resolvedAction = actionType,
                        appPackage = snapshot.packageName.orEmpty(),
                    )
                }
            },
            pageMemoryOnIntent = { intent -> pageMemoryRecorder.onIntent(intent) },
            pageMemoryOnStepResult = { verified -> pageMemoryRecorder.onStepResult(verified) },
        ),
        device = com.phoneagent.engine.loop.ExecutionDeviceHooks(
            takeVisualCoordinate = { lastVisualCoordinate.also { lastVisualCoordinate = null } },
            translate = { intent, snapshot, carry -> intentTranslator.translate(intent, snapshot, carry) },
            fillMissingParam = { translation, intent, snapshot, settingsVal ->
                fillMissingParam(translation, intent, snapshot, settingsVal)
            },
            execute = { action, snapshot -> safeExecute(action, snapshot) },
            // R2：自适应 settle——观察总线静默窗口，不可用时内部退回固定等待
            settle = { type -> com.phoneagent.device.provider.ObservationBusClient.settle(appContext, type) },
            reobserve = { observe() },
            ensureShellApproval = { action -> userGate.ensureShellApproval(action) },
            awaitActionConfirmation = { action -> userGate.awaitActionConfirmation(action) },
            handleRemember = { task, step, action -> handleRemember(task, step, action) },
            handleDeviceQuery = { step, action, messages -> handleDeviceQuery(step, action, messages) },
            handleDeviceOps = { step, action, messages -> handleDeviceOps(step, action, messages) },
            handleSay = { step, action -> handleSay(step, action) },
            handleShowAgent = { step, action -> handleShowAgent(step, action) },
            browserHandles = { op -> browserChannel.handles(op) },
            handleBrowse = { step, intent, messages -> handleBrowseIntent(step, intent, messages) },
            decideWithUserHint = { messages, hint ->
                // 与原文一致：先按看门狗调一次；失败/认为完成再调一次，两次都无效返回 null
                val sv = taskSettingsVal ?: settings.settings.first()
                suspend fun once(): AgentIntent? = withVisionWatchdog(WATCHDOG_DECIDE_MS) {
                    cloudAgent.decideWithUserHint(
                        sv.apiBaseUrl, sv.apiKey, sv.model, messages, hint,
                        onDelta = { uiBridge.pushThinking(delta = it) },
                        protocol = protocolOf(sv.apiBaseUrl, sv),
                    ).getOrNull()
                }
                var guided = once()
                if (guided == null || guided.intent == IntentType.FINISH || guided.intent == IntentType.GIVE_UP) {
                    guided = once()
                }
                guided
            },
            actionMode = { activeActionMode },
            idempotencyDone = { snapshot -> EngineRules.idempotencyDone(snapshot) },
            // 幂等判据的唯一来源：本任务内真的下发并确认过的副作用动作（不是页面文字）
            committedEffects = { store.committedEffects.toList() },
            recordEffect = { action, step, realLabel -> store.recordCommittedEffect(action, step, realLabel) },
            a11yDisconnectedNote = {
                if (AgentAccessibilityService.instance == null) "（无障碍服务已断开）" else ""
            },
            observationSeq = { com.phoneagent.device.provider.ObservationBusClient.latest?.seq ?: -1L },
        ),
        finish = com.phoneagent.engine.loop.ExecutionFinishHooks(
            finishTaskMemory = { status, note ->
                if (note != null) finalizer.finishTaskMemory(status, note)
                else finalizer.finishTaskMemory(status)
            },
            learnTemplate = { finalizer.learnTemplate() },
            clearCheckpoint = { com.phoneagent.data.store.TaskStore.clearCheckpoint(appContext) },
            onTaskCompleted = { doneSummary ->
                val planSteps = activePlan?.steps?.size ?: 0
                if (reusedTemplateId == null && planSteps > 0) {
                    pendingTemplateTask = store.lastFullTask
                    pendingTemplatePlan = activePlan
                    requestConfirmSaveTemplate()
                } else {
                    Overlays.impl?.showDone(buildOutcome(TaskStatus.SUCCESS, doneSummary))
                }
            },
            distillMemories = { summary ->
                val sv = taskSettingsVal
                if (sv != null) finalizer.distillMemories(store.lastFullTask ?: "", summary, sv)
            },
            stopEngine = { stop() },
        ),
        counters = com.phoneagent.engine.loop.ExecutionCounters(
            earlyDoneRejections = { earlyDoneRejections },
            setEarlyDoneRejections = { earlyDoneRejections = it },
            sayStreak = { sayStreak },
            setSayStreak = { sayStreak = it },
            consecutiveFailures = { consecutiveFailures },
            setConsecutiveFailures = { consecutiveFailures = it },
            invalidCommandStreak = { invalidCommandStreak },
            setInvalidCommandStreak = { invalidCommandStreak = it },
            pendingInput = { pendingInput },
            setPendingInput = { pendingInput = it },
            inputCommitRejections = { inputCommitRejections },
            setInputCommitRejections = { inputCommitRejections = it },
            completionRecheckRejections = { completionRecheckRejections },
            setCompletionRecheckRejections = { completionRecheckRejections = it },
        ),
        afterStats = afterObservationStats,
    )
    /** 本次任务起跑时的设置快照（执行阶段做记忆提炼时用，保证与决策同源） */
    private var taskSettingsVal: AppSettings.Settings? = null
    // ---- 运行期状态收口到 [EngineStore]（重构批次 1）：以下为裸名委托，读写语义与迁移前一致 ----
    private var lastSkillOutput by store::lastSkillOutput
    private var macroQueue by store::macroQueue
    private var macroArgs by store::macroArgs
    private var macroResults by store::macroResults
    private var macroName by store::macroName
    private var macroDispatched by store::macroDispatched
    private var pageMemoryHintFingerprint by store::pageMemoryHintFingerprint
    private var pageMemoryHintText by store::pageMemoryHintText

    // ---- 意图化转译层（HPA动作执行逻辑优化文档 v2.1）：AI 输出意图，端侧按授权模式转译执行 ----
    private val capabilityManager = CapabilityManager(appContext, shizukuManager) { adbTransport?.isConnectedNow() == true }
    private val appNameResolver = AppNameResolver(appContext)
    private val intentResolver = IntentResolver()
    /** 本机语音助手探测：assistant 意图据此拉起系统智能助手（系统入口优先、厂商包名兜底） */
    private val assistantDetector = com.phoneagent.provider.a11y.VoiceAssistantDetector(appContext)
    private val intentTranslator = IntentTranslator(
        capabilityManager, appNameResolver, intentResolver,
        // Termux 命令行通道可用性：转译层据此决定 fetch 这类"命令行取数"意图能否落地
        termuxAvailable = { termuxBridge?.isAvailable() == true },
        // 语音助手探测 + 无障碍在线状态：assistant 意图据此选择"拉起+传话"或"仅拉起"通道
        assistantProbe = { assistantDetector.probe() },
        a11yReady = { com.phoneagent.device.a11y.AgentAccessibilityService.instance != null },
        // 动作模式：仅用于自由模式专属意图（shell / a11y）在转译层内的纵深防御自检。
        // 主门控在上面 run() 里——只有那里才能一并覆盖不走转译层的 browse_* 通道。
        actionMode = { activeActionMode },
    )
    /** 本次任务生效的动作模式（保守 / 均衡 / 自由）：每步决策都读它，转译层与门控共用同一个值（存于 [EngineStore]） */
    private var activeActionMode: ActionMode
        get() = store.activeActionMode
        set(value) { store.activeActionMode = value }
    /**
     * 内置浏览器通道：**与 [intentTranslator] 同级**的独立通道，browse_* 意图在这里落地，
     * 不进转译层策略表。网页读写走本 App 自己的 WebView（DOM 脚本），因此不受无障碍 / Shizuku /
     * 无线 ADB 是否可用影响——"手机没法自动操作"不该影响能不能上网。
     *
     * [BrowserChannel.readOnly] 用 lambda 现取模式：任务中途用户可能去开无障碍或接上无线 ADB。
     */
    private val browserChannel = com.phoneagent.feature.browser.BrowserChannel(
        readOnly = { capabilityManager.currentMode() == CapabilityManager.Mode.READONLY },
        // 与手机操作共用同一道确认门：网页上的不可逆点击不许另起一套确认机制
        confirm = { action -> userGate.awaitActionConfirmation(action) },
    )
    /** 上下文注入器：记忆/规则/异常经验/页面记忆/会话承接/环境事实（重构批次 6，见 [com.phoneagent.engine.context.ContextInjector]） */
    private val contextInjector = com.phoneagent.engine.context.ContextInjector(
        appContext, memory, anomalyEngine, appNameResolver, deviceFacts, store,
    )
    /** 规划流：歧义检测/澄清/计划生成/批准（重构批次 4，见 [com.phoneagent.engine.planning.PlanningFlow]） */
    private val planningFlow = com.phoneagent.engine.planning.PlanningFlow(
        appContext, settings, aiClient, memory, scope, store, uiBridge, contextInjector,
        shellChannelAvailable = { executionCore.shellChannelAvailable() },
        reasoningCfg = { decisionConfig.reasoningConfig(it) },
        emitSay = { text, runKey, step -> telemetry.emitSayEvent(text, runKey, step) },
        rememberChatTurn = { q, a -> rememberChatTurn(q, a) },
        launchTask = { t, p -> lifecycle.launchSingleTask(t, p) },
        // 配置预检要同步拿到当前设置：读不到（极早期）时返回默认值，让预检不阻断正常流程
        settingsSnapshot = { latestSettings ?: com.phoneagent.data.prefs.AppSettings.Settings() },
        docRepository = docRepository,
        methodDocRetriever = methodDocRetriever,
    )
    /** 执行核心：带验证执行 / shell 通道 / 无障碍端点直调（重构批次 7b，见 [com.phoneagent.engine.execution.ExecutionCore]） */
    private val executionCore = com.phoneagent.engine.execution.ExecutionCore(
        appContext, settings, shizukuManager, adbTransport, termuxBridge, documentEngine,
        intentResolver, appNameResolver, store, uiBridge, contextInjector,
        recordExecMs = { ms -> telemetry.recordExecMs(ms) },
        observe = { observe() },
        // 副屏模式：只有本任务真正挂上副屏时动作才走副屏通道
        virtualDisplay = { if (virtualDisplayActive) virtualDisplay else null },
        // 副屏启动落点不符：整体降级主屏，并保留原因到下次成功创建
        onVirtualDisplayUnusable = { reason -> abandonVirtualDisplay(reason) },
        // 执行通道偏好复用引擎持续缓存的设置快照，避免每条 shell 命令都挂起读 DataStore
        settingsSnapshot = { latestSettings },
        // 危险词确认与执行阶段那道门是同一个：判据下沉到派发层后，确认也走同一处
        confirmIrreversible = { action -> userGate.awaitActionConfirmation(action) },
    )
    /** 副屏模式代理（仅 Shizuku 通道可用时才有实例，见 [com.phoneagent.device.screen.VirtualDisplayAgent]） */
    private val virtualDisplay: com.phoneagent.device.screen.VirtualDisplayAgent? by lazy {
        shizukuManager?.let { com.phoneagent.device.screen.VirtualDisplayAgent(it) }
    }
    /** 本任务是否在副屏上运行：`ensure()` 成功才为 true，失败自动降级主屏模式 */
    private var virtualDisplayActive = false
    /** 决策链路模型配置：主模型识图/视觉端点/思考端点（重构批次 8，见 [com.phoneagent.engine.decision.DecisionConfig]） */
    private val decisionConfig = com.phoneagent.engine.decision.DecisionConfig()
    /** 视觉结果缓存：页面未变时复用上一步视觉产物（阶段 B2，见 [com.phoneagent.engine.decision.VisionResultCache]） */
    private val visionCache = com.phoneagent.engine.decision.VisionResultCache()
    /** decision 阶段对 hint 目标视觉定位得到的像素坐标，供转译层本次使用（存于 [EngineStore]） */
    private var lastVisualCoordinate: Pair<Int, Int>?
        get() = store.lastVisualCoordinate
        set(value) { store.lastVisualCoordinate = value }

    private val _state by store::state
    val state: StateFlow<AgentState> get() = _state.asStateFlow()

    // ---- 以下 Flow / 序列号 / 计数器均存于 [EngineStore]，此处仅做裸名委托（重构批次 1）----

    private val _memoryEvents by store::memoryEvents
    val memoryEvents: StateFlow<List<MemoryEvent>> get() = _memoryEvents.asStateFlow()

    private val _sayEvents by store::sayEvents
    val sayEvents: StateFlow<List<SayEvent>> get() = _sayEvents.asStateFlow()

    private val saySeq by store::saySeq

    private val clarifySeq by store::clarifySeq

    private val _clarifyEvents by store::clarifyEvents
    val clarifyEvents: StateFlow<List<ClarifyAnswered>> get() = _clarifyEvents.asStateFlow()

    /** 合并形态：本对话内的纯对话问答（问题 + 回答），Agent 页据此出气泡 */
    private val _chatTurns by store::chatTurns
    val chatTurns: StateFlow<List<com.phoneagent.engine.runtime.ChatTurnEvent>> get() =
        _chatTurns.asStateFlow()

    private var sayStreak: Int
        get() = store.sayStreak
        set(value) { store.sayStreak = value }

    /**
     * 任务会话归档（Agent 页侧边栏数据源），最新一次任务排在最前。
     * 任务开始时插入一条「进行中」记录，结束时按 taskId 就地收尾为终态。
     */
    private val _taskSessions by store::taskSessions
    val taskSessions: StateFlow<List<TaskSession>> get() = _taskSessions.asStateFlow()

    private var lastDistilledTaskId: Long
        get() = store.lastDistilledTaskId
        set(value) { store.lastDistilledTaskId = value }

    private var memoryRawCache by store::memoryRawCache

    private val foregroundPkgCounts by store::foregroundPkgCounts

    private val touchedRuleIds by store::touchedRuleIds

    private var sessionContextCache: String?
        get() = store.sessionContextCache
        set(value) { store.sessionContextCache = value }

    private val _conversationStart by store::conversationStart
    val conversationStart: StateFlow<Long> get() = _conversationStart.asStateFlow()

    private val conversationChats by store::conversationChats
    private val chatLock by store::chatLock

    private var anomalyHintFingerprint: String
        get() = store.anomalyHintFingerprint
        set(value) { store.anomalyHintFingerprint = value }

    private var currentAnomalyEntry: com.phoneagent.data.store.AnomalyMemoryEntry?
        get() = store.currentAnomalyEntry
        set(value) { store.currentAnomalyEntry = value }

    private val _logs by store::logs
    val logs: StateFlow<List<AgentLog>> get() = _logs.asStateFlow()

    private val _conversation by store::conversation
    val conversation: StateFlow<List<ConversationMessage>> get() = _conversation.asStateFlow()

    private val _metrics by store::metrics
    val metrics: StateFlow<AgentMetrics> get() = _metrics.asStateFlow()

    private val _executionHistory by store::executionHistory
    private val _stepShot by store::stepShot
    val executionHistory: StateFlow<List<StepRecord>> get() = _executionHistory.asStateFlow()
    val stepShot: StateFlow<StepShot> get() = _stepShot.asStateFlow()

    /**
     * 调试页可见性：由界面在进入/离开调试页时设置。
     *
     * 留档截图是纯展示，调试页没打开时没人看它——每步补抓一帧全屏截图（IPC + 解码）
     * 只是白付一次开销。只有可见时才补抓，见 [stepShotCapture]。
     */
    fun setDebugPanelVisible(visible: Boolean) {
        store.debugPanelVisible = visible
    }
    private val _traces by store::traces
    val traces: StateFlow<List<com.phoneagent.device.vision.StepTrace>> get() = _traces.asStateFlow()

    // ---- 规划/澄清/批准流程 ----
    private val _planPhase by store::planPhase
    val planPhase: StateFlow<PlanPhase> get() = _planPhase.asStateFlow()
    private val _planStream by store::planStream
    val planStream: StateFlow<String> get() = _planStream.asStateFlow()
    private var pendingTask by store::pendingTask
    private var activePlan by store::activePlan
    private var reusedTemplateId by store::reusedTemplateId
    private var pendingTemplateTask by store::pendingTemplateTask
    private var pendingTemplatePlan by store::pendingTemplatePlan
    private var invalidCommandStreak by store::invalidCommandStreak
    private var skillErrorStreak by store::skillErrorStreak
    private var browseMissingStreak by store::browseMissingStreak

    private var currentTaskId: Long
        get() = store.currentTaskId
        set(value) { store.currentTaskId = value }
    var reviewOverride: Boolean?
        get() = store.reviewOverride
        set(value) { store.reviewOverride = value }
    private var currentTaskName by store::currentTaskName
    private var earlyDoneRejections by store::earlyDoneRejections
    private var inputCommitRejections by store::inputCommitRejections
    private var completionRecheckRejections by store::completionRecheckRejections
    private var pendingInput by store::pendingInput

    private var currentTaskMemory: com.phoneagent.data.store.TaskMemoryEntry?
        get() = store.currentTaskMemory
        set(value) { store.currentTaskMemory = value }
    private var completedSteps by store::completedSteps
    private var totalPlannedSteps by store::totalPlannedSteps
    /** 本任务最后一次实际交付动作的通道中文名；空串 = 未记录（完成卡片据此省略，不编造） */
    private var lastChannelLabel = ""

    // ---- 设置页工具型 AI 调用已收口到 connect/AiTools（重构批次 3），以下为转发 ----

    /** 若文本为中文则原样返回；否则调用 AI 翻译成简体中文（带缓存） */
    suspend fun translateText(text: String): String = aiTools.translateText(text)

    suspend fun summarizeConversation(transcript: String): String = aiTools.summarizeConversation(transcript)

    // 下面三个是 UI（设置页的连接测试 / 获取模型 / 能力探测）的唯一入口：
    // aiTools 本身是私有协作者，所以这三层转发必须留在本类上，不能当作冗余删除。

    /** 测试主模型连接是否可用（设置保存前校验用） */
    suspend fun testConnection(
        baseUrl: String,
        apiKey: String,
        model: String,
        protocol: ApiProtocol = ApiProtocol.OPENAI,
    ): Result<String> = aiTools.testConnection(baseUrl, apiKey, model, protocol)

    /** 拉取端点可用模型列表（设置页「获取模型」） */
    suspend fun listModels(
        baseUrl: String,
        apiKey: String,
        protocol: ApiProtocol = ApiProtocol.OPENAI,
    ): Result<List<String>> = aiTools.listModels(baseUrl, apiKey, protocol)

    /** 探测单个模型的能力（识图 / 工具调用） */
    suspend fun probeModel(
        baseUrl: String,
        apiKey: String,
        model: String,
        protocol: ApiProtocol = ApiProtocol.OPENAI,
    ): Result<com.phoneagent.core.ai.ModelAbility> = aiTools.probeModel(baseUrl, apiKey, model, protocol)

    // ---- 第 11 层：多任务队列（队列与 worker 已收口到 runtime/TaskLifecycle，重构批次 5） ----
    val taskQueue: StateFlow<List<String>> get() = lifecycle.taskQueue

    // ---- 第 9 层：用户协作 ----
    private val _userHintRequest by store::userHintRequest
    val userHintRequest: SharedFlow<String> get() = _userHintRequest.asSharedFlow()
    private val _needsUser by store::needsUser
    val needsUser: StateFlow<Boolean> get() = _needsUser.asStateFlow()
    private val userHintMailbox by store::userHintMailbox

    // ---- 自由模式：AI 自写命令的首次确认 ----
    private var shellApprovedForTask: Boolean?
        get() = store.shellApprovedForTask
        set(value) { store.shellApprovedForTask = value }

    private val _pendingShellCommand by store::pendingShellCommand
    val pendingShellCommand: StateFlow<String?> get() = _pendingShellCommand.asStateFlow()

    private val shellApprovalMailbox by store::shellApprovalMailbox

    // ---- 不可逆动作确认门（AgentAction.needsUserConfirmation）----
    /** 一条等待用户确认的不可逆动作摘要 */
    data class PendingActionConfirmation(
        /** 动作摘要（如「点按：确认支付」），供确认面板展示 */
        val actionSummary: String,
        /** AI 给出的动作理由/说明 */
        val reason: String,
    )

    companion object {
        /** 暂停态的状态条文案：暂停与"在思考"必须一眼可分，否则用户会以为任务卡住 */
        const val PAUSED_NOTE = "任务已暂停，点「继续」从当前步接着跑"
    }

    /**
     * 待确认的不可逆动作；null = 没有正在等待的确认。
     * 与 [_needsUser]（用户指导等待）、[_pendingShellCommand]（自写命令确认）是三套互相独立的
     * 状态与信箱：确认等待若共用 needsUser 标志，一边收尾会把另一边的等待一起掐掉（互相覆盖）。
     */
    private val _pendingActionConfirmation by store::pendingActionConfirmation
    val pendingActionConfirmation: StateFlow<PendingActionConfirmation?> get() = _pendingActionConfirmation.asStateFlow()

    private val actionConfirmationMailbox by store::actionConfirmationMailbox

    /**
     * 用户对「不可逆动作确认」的答复（悬浮窗 / App 内确认面板的「允许执行 / 取消」按钮）。
     * 与 [resolveShellApproval] 同理**不受 [_needsUser] 约束**；没有等待中的确认时调用是空操作。
     */
    fun respondActionConfirmation(allow: Boolean) = userGate.respondActionConfirmation(allow)

    private var modeDenyStreak by store::modeDenyStreak

    private var taskPaused: Boolean
        get() = store.taskPaused
        set(value) { store.taskPaused = value }

    private var lastSnapshot by store::lastSnapshot

    private var currentLang by store::currentLang
    private var consecutiveFailures by store::consecutiveFailures

    private var sensitiveTakeoverStreak by store::sensitiveTakeoverStreak
    private var decisionFailureStreak by store::decisionFailureStreak
    /** 连续「单步决策看门狗超时」次数：网络长期不通时用来收尾，见 cloudDecide */
    private var decisionTimeoutStreak = 0
    /** P0 仪表：本轮云端决策的首 token 耗时（-1 = 未知/端侧），由 cloudDecide 写入、主循环消费后清空 */
    @Volatile
    private var lastDecisionFirstTokenMs: Long = -1L
    /** P0 仪表：本轮云端决策的视觉来源标签，由 cloudDecide 写入、主循环消费后清空 */
    @Volatile
    private var lastDecisionVisionSource: String = ""
    /** P0 仪表：本轮模型输出是否解析失败落到 give_up（与网络异常 Retry 分开统计） */
    @Volatile
    private var lastDecisionParseFailed: Boolean = false
    private var lastShellOutput by store::lastShellOutput

    private var pendingShellOutput by store::pendingShellOutput

    private val _decisionStream by store::decisionStream
    val decisionStream: StateFlow<String> = _decisionStream.asStateFlow()

    private val _lastOutcome = MutableStateFlow<TaskOutcome?>(null)

    /**
     * 最近一次任务的终态（成功 / 失败 / 用户停止都在内）。
     *
     * 主界面必须看得见「上一次到底怎么结束的」。任务的收尾会把 [AgentState.phase] 落回 IDLE
     * （见 [stop]），单看 phase 的话失败会在界面上凭空消失，只剩一张空态——用户以为任务从没发生过。
     * 新任务开始时清空，因此它恒指「最近一次」，不会串到正在跑的任务上。
     */
    val lastOutcome: StateFlow<TaskOutcome?> = _lastOutcome.asStateFlow()

    private val _lastChatCompletion = MutableStateFlow<ChatCompletion?>(null)

    /**
     * 最近一次纯对话直答的完成记录（供本机控制 API 的适配层 EngineControlBackend 收尾任务）。
     *
     * 纯对话不走 ReAct 主循环，不写 [state] / [lastOutcome]（界面有自己的对话气泡，写 lastOutcome
     * 会多出一张终态卡）；但控制 API 提交的任务可能被路由到对话直答，需要一份可观测的完成信号，
     * 否则任务会永远停在 created。
     */
    val lastChatCompletion: StateFlow<ChatCompletion?> = _lastChatCompletion.asStateFlow()

    /**
     * 启动悬浮窗：仅在「设置里开启悬浮窗」且「已授权悬浮窗权限」时启动。
     * 悬浮窗是可选能力——关闭或未授权时任务照常执行，进度只在 App 内展示。
     * （App 在后台时 startForegroundService 可能受限，需兜底防崩溃）
     */



    /**
     * 组装交回展示层的任务结果。
     *
     * 终态由调用点**显式**给出（谁收尾谁定性）；耗时、步数、执行通道都取本任务的真实数据，
     * 取不到就留空，让完成卡片省略该行——不补一个看起来合理的默认值。
     */
    private fun buildOutcome(
        status: TaskStatus,
        summary: String,
        failureReason: String = "",
        kind: AgentState.FailureKind = AgentState.FailureKind.UNKNOWN,
    ): TaskOutcome {
        val st = _state.value
        val elapsed = if (st.startedAtMillis > 0) System.currentTimeMillis() - st.startedAtMillis else 0L
        val outcome = TaskOutcome(
            status = status,
            summary = summary,
            elapsedMs = elapsed.coerceAtLeast(0L),
            steps = maxOf(st.stepCount, completedSteps),
            channel = lastChannelLabel,
            failureReason = failureReason,
            failureKind = kind,
            atMillis = System.currentTimeMillis(),
        )
        // 所有终态都在这里汇合（成功 / 失败 / 未达成 / 用户停止）：交一份给主界面，
        // 界面不必再从 phase 猜「任务是不是刚刚结束、怎么结束的」
        _lastOutcome.value = outcome
        return outcome
    }


    /**
     * 上一步执行结果文本（✅/⚠️/❌），供决策 Prompt 使用。
     * 必须跟随提示词语言：英文提示词的三态段写作 verified / sent but unverified / failed，
     * 若这里仍回中文，模型得自己做一次中英映射，等于人为制造歧义。
     */
    private fun lastStepResultText(lang: PromptLang): String =
        StepTexts.lastStepResult(_executionHistory.value, lang)

    /**
     * 把「可能抛异常」的调用降级为 null，但显式放行协程取消。
     *
     * 主循环里所有兜底都必须用它而不是 `runCatching`：`runCatching` 会把
     * `CancellationException` 一并吞掉，`stop()` 发的取消信号就再也打不断任务，
     * 还会把「用户主动停止」误报成「执行异常」。
     *
     * 用 inline 是因为 `block` 内联后才能在主循环的挂起上下文里调用挂起函数。
     */
    private inline fun <T> tryOrNull(message: String, block: () -> T): T? =
        try {
            block()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            uiBridge.log(AgentLog.Level.WARN, "$message：${e.message ?: e.javaClass.simpleName}")
            null
        }

    /**
     * 任务异常退出的兜底复位：把引擎从「运行中」拉回可再次启动的干净状态。
     *
     * 队列协程里的任何未捕获异常都会让 `while` 循环提前结束，若不在此复位，
     * 界面会永久停在「运行中」、无障碍服务的 Agent 标志也一直挂着。
     *
     * @param taskId 本次任务的 id；null 表示无归属信息（任务记忆尚未建立），只靠终态守卫
     * @param message 非空表示异常退出：状态置 ERROR 并把原因展示出来；null 表示正常收尾，回落 IDLE
     */
    private fun safeResetRuntime(taskId: Long?, message: String?) {
        if (!EngineRules.shouldFallbackReset(taskId, currentTaskId, _state.value.phase)) return
        AgentAccessibilityService.agentRunning = false
        _needsUser.value = false
        val s = _state.value
        _state.value = s.copy(
            isRunning = false,
            phase = if (message != null) AgentState.Phase.ERROR else AgentState.Phase.IDLE,
            message = message ?: s.message,
            // 走到这里 message 非空就是"异常终止"，归为未分类失败：失败卡会给「重试」出口
            failureKind = AgentState.FailureKind.UNKNOWN,
            retryingNote = "",
        )
        Overlays.impl?.stopFloating(appContext)
        runCatching { Overlays.impl?.hideCursor() }
        runCatching { Overlays.impl?.hidePageMarks() }
        // 副屏随任务生命周期收尾：残留的 overlay_display_devices 会让系统一直挂着一块黑屏
        scope.launch { releaseVirtualDisplay() }
    }

    fun clearDebug() = uiBridge.clearDebug()


    init {
        // 回载上次的调试记录（日志/轨迹/执行历史/对话/会话归档）。
        // **必须放在构造之后异步做**：这份存档随使用时长增长（上限 800 条日志 + 300 张缩略图），
        // 实测可达数 MB、回载要几百毫秒到数秒；同步放在这里会把首帧一起拖住
        // （冷启动时引擎在首帧的组合里构建）。异步回载与启动后新产生的数据按时间合并，见 TelemetryRecorder。
        scope.launch(Dispatchers.IO) { telemetry.loadPersistedDebug() }
        // 持续缓存设置快照：供同步入口（规划预检）读取，避免在那里挂起读 DataStore
        scope.launch {
            settings.settings.collect { latestSettings = it }
        }
        // 悬浮窗交互回调挂在引擎上而不是 ViewModel：引擎是单例、随进程存活，
        // 界面销毁后后台任务仍能在悬浮窗上点「停止 / 批准 / 澄清」。
        // 旧实现挂在 MainViewModel.init，onCleared 一清空，后台任务就再也收不到这些操作。
        Overlays.impl?.setInteractionHandler { action, payload ->
            when (action) {
                "approve" -> approvePlan()
                "cancel" -> cancelPlanning()
                "clarify" -> answerClarification(
                    com.phoneagent.domain.model.ClarificationOption(
                        id = payload,
                        label = payload,
                        description = payload,
                    ),
                )
                "hint" -> provideUserHint(payload)
                "dismiss" -> dismissUser()
                // 自由模式：AI 自写命令的首次确认（与 hint/dismiss 分开，见 resolveShellApproval 的说明）
                "shell_approve" -> resolveShellApproval(payload == "yes")
                // 任务完成：用户确认是否保存执行模板（主动确认才入库）
                "save_template" -> confirmSaveTemplate(payload == "yes")
                // 关闭悬浮窗 → 同步停止正在运行的任务（用户显式操作）
                "close" -> stop()
                // 收起悬浮窗（只留悬浮球）→ 搁置任务；点悬浮球唤出 → 从当前步继续
                "hide" -> pauseTask()
                "resume" -> resumeTask()
            }
        }
    }

    /** 提交任务到队列并开始处理（转发 [TaskLifecycle.start]，重构批次 5） */
    fun start(task: String) = lifecycle.start(task)

    /** 当前是否处于漫游会话（UI 用它切换输入栏与停止按钮文案） */
    val isRoaming: Boolean get() = roam.active
    val roamTurnCount: Int get() = roam.turnCount

    /**
     * 开启漫游：把首条输入作为漫游起点，之后不因完成/放弃而停止。
     * 走同一条队列入口，保证「同一时刻只有一个执行协程」的语义不变。
     */
    fun startRoam(task: String) {
        if (task.isBlank()) return
        // 配置缺失时不要先置 active：否则界面挂着"漫游中"却根本没有协程在跑
        if (latestSettings?.configProblem != null) {
            lifecycle.start(task) // 由统一入口写 ERROR 状态与「去配置」出口
            return
        }
        roam.begin()
        uiBridge.log(AgentLog.Level.INFO, "开启漫游：$task")
        lifecycle.start(task)
    }

    /**
     * 运行中追加用户指令：投进漫游信箱，下一步决策前注入，不排队、不开第二个协程。
     * 非漫游态退回普通任务提交，保证任何入口的按钮都不会变成空操作。
     */
    fun submitRoamInstruction(text: String) {
        if (text.isBlank()) return
        if (roam.submit(text)) {
            // 带标记写会话：漫游页据此筛出人话指令（conversation 里 user 还混有完整决策 prompt）
            uiBridge.addConversation("user", "【指令】$text")
            uiBridge.log(AgentLog.Level.INFO, "漫游指令已加入下一步：$text")
        } else {
            start(text)
        }
    }

    /** 用户主动结束漫游：先关模式再停止，避免停止收尾又按"完成"归档 */
    fun stopRoam() {
        roam.end()
        stop()
    }

    /**
     * 重试最近一次任务：把它的**完整原文**重新提交一次。
     *
     * 失败卡上的「重试」走这里。任务原文由 [EngineStore.lastFullTask] 保留，
     * 不复用 [currentTaskName]（只留 60 字，重跑会丢需求细节）。
     * 没有可重试的任务时是空操作。
     */
    fun retryLastTask() {
        val task = store.lastFullTask
        if (task.isBlank()) return
        uiBridge.log(AgentLog.Level.INFO, "用户选择重试上一次任务")
        start(task)
    }

    /**
     * 对话页提交（对话模式）：只作答、不执行。
     *
     * 与 [start] 的唯一区别是带上了「对话页提交」标记，路由侧据此强制走纯对话直答，
     * 绝不分流到 Coding / Agent 执行体——对话页里说一句话不该开启任务执行模式
     * （不设 isRunning、不开悬浮窗 / 跑马灯、不亮边缘光效、不碰无障碍操控）。
     * 需要实操手机的请求由直答如实说明，并请用户到 Agent 页下达（见 chatSystem）。
     */
    fun chatTurn(task: String) = lifecycle.start(task, chatOnly = true)


    // ==================== 对话边界 ====================

    /**
     * 新建对话：把对话起点推到现在，并清空只属于上一段对话的界面态与上下文。
     *
     * 清的是「本对话的上下文与实时视图」——上一段对话的任务仍留在侧边栏可回看，
     * 但它的目标/结论不再进提示词，它的执行痕迹也不再铺在实时视图里。
     *
     * 任务运行中不允许另起对话：否则实时视图与本任务互相矛盾（视图声称是新对话，
     * 却仍有任务在跑）。界面据此把入口置灰，这里再兜一层。
     */
    fun newConversation() {
        if (_state.value.isRunning) return
        _conversationStart.value = System.currentTimeMillis()
        synchronized(chatLock) { conversationChats.clear() }
        sessionContextCache = null
        _sayEvents.value = emptyList()
        _memoryEvents.value = emptyList()
        _clarifyEvents.value = emptyList()
        // 合并形态的时间线事件同属本对话：上一段对话的问答不再铺开
        _chatTurns.value = emptyList()
        _conversation.value = emptyList()
        _planPhase.value = PlanPhase.Idle
        _planStream.value = ""
        pendingTask = ""
        activePlan = null
        // 上一段对话残留的「批准计划 / 需要澄清」面板必须收掉：任务已被作废，
        // 留着按钮只会点了没反应
        Overlays.impl?.interaction(null, null, null)
        uiBridge.log(AgentLog.Level.INFO, "已新建对话（上一段对话的上下文与视图已清空）")
    }

    /** 记下本对话内的一次纯对话问答，供下一轮承接（新建对话时清空） */
    private fun rememberChatTurn(question: String, answer: String) {
        if (question.isBlank() || answer.isBlank()) return
        synchronized(chatLock) {
            conversationChats += EngineStore.ConversationChat(
                at = System.currentTimeMillis(),
                question = question.trim().take(200),
                answer = answer.trim().take(200),
            )
            while (conversationChats.size > MAX_CONVERSATION_CHATS) conversationChats.removeAt(0)
        }
    }

    // ==================== 规划 / 澄清 / 批准（已收口到 planning/PlanningFlow，重构批次 4，以下为转发） ====================

    /**
     * 开始规划：AI 流式思考并检测歧义。不直接执行。
     *
     * 合并形态（[AgentSurface.UNIFIED]）下，Agent 页是操控 + 对话的统一工作台：
     * 先交由云端判定意图，纯对话直接作答，其余才进手机操控的规划流。
     * 分开形态保持原样——规划流自己识别纯对话（[PlanPhase.Reply]），对话与编码各有独立页面。
     * 编码两种形态下都不经这里：Coding 页直接驱动编码 agent。
     */
    // 分派函数多处早退以保证可读性，此处按规则豁免
    @Suppress("ReturnCount")
    fun startPlanning(task: String) {
        if (task.isBlank()) return
        if (!unifiedSurface()) {
            planningFlow.startPlanning(task)
            return
        }
        // 配置缺失交给规划流：它会把原因写成一张可操作的失败卡（含「去配置」出口），
        // 而不是在这里静默吞掉
        if (latestSettings?.configProblem != null) {
            planningFlow.startPlanning(task)
            return
        }
        // 判定要调一次云端（约一秒），先给用户一声"在识别意图"的回显，避免提交后一片空白
        store.pendingTask = task
        store.sessionContextCache = null
        _sayEvents.value = emptyList()
        _clarifyEvents.value = emptyList()
        _planStream.value = "正在识别你的意图…"
        _planPhase.value = PlanPhase.Planning
        scope.launch {
            when (classifyIntent(task)) {
                // 对话：走队列的对话通道（只作答、不执行，不开悬浮窗/跑马灯）
                TaskIntent.CHAT -> {
                    _planPhase.value = PlanPhase.Idle
                    _planStream.value = ""
                    lifecycle.start(task, chatOnly = true)
                }
                // 操控：照旧进规划流（它会重新置 Planning 并清空这段回显）
                TaskIntent.AGENT -> planningFlow.startPlanning(task)
            }
        }
    }

    /** 用户回答澄清问题后重新规划（流式） */
    fun answerClarification(option: ClarificationOption) = planningFlow.answerClarification(option)

    /** 用户批准计划后开始执行 */
    fun approvePlan() = planningFlow.approvePlan()

    fun cancelPlanning() = planningFlow.cancelPlanning()

    /**
     * 从 AI 响应中提取 JSON 对象（纯逻辑实现见 [EngineRules.extractJsonObject]）。
     * 策略（按优先级）：
     * 1. 代码块包裹（```json ... ``` 或 ``` ... ```）
     * 2. 反向搜索：从末尾 '}' 向前匹配最外层完整 JSON 对象（推荐）
     * 3. 兜底：首 '{' 到末 '}'
     *
     * 反向搜索优势：AI 可能在 JSON 前输出解释文字，从末尾反向搜索能精准定位
     * 实际输出的 JSON 对象，避免被前文干扰。
     */

    /**
     * 从字符串末尾反向搜索最外层完整 JSON 对象。
     * 从最后一个 '}' 开始，向前匹配括号直到找到对应的 '{'。
     * 正确处理字符串内的括号（不参与计数）。
     *
     * @return 提取到的 JSON 字符串，若未找到有效 JSON 则返回 null
     */

    /** 查询最近一次任务的检查点（供中断后展示/续传） */
    suspend fun lastCheckpoint(): com.phoneagent.data.store.Checkpoint? =
        runCatching { com.phoneagent.data.store.TaskStore.loadCheckpoint(appContext) }.getOrNull()

    /**
     * 断点续传（v2.2 5.3）：用最近一次检查点保存的任务与计划，**从已完成的步之后**继续。
     *
     * 必须把 `completedSteps` 带进主循环（见 [com.phoneagent.engine.runtime.CheckpointResume]）：
     * 从第 1 步重放整条计划，等于把已经做过的不可逆动作（发送/删除/下单）再做一遍。
     * 幂等保护在这里指望不上——它要求页面元素 ≤6 且含确认语，真实发生过副作用之后基本不成立。
     */
    fun resumeFromCheckpoint() {
        scope.launch {
            val ck = runCatching { com.phoneagent.data.store.TaskStore.loadCheckpoint(appContext) }.getOrNull()
                ?: return@launch
            val plan = ck.planJson
                ?.let { runCatching { json.decodeFromString(com.phoneagent.domain.model.TaskPlan.serializer(), it) }.getOrNull() }
                ?: return@launch
            if (plan.steps.isEmpty()) return@launch
            val startStep = com.phoneagent.engine.runtime.CheckpointResume.startStep(ck.completedSteps, plan.steps.size)
            pendingTask = ck.task
            activePlan = plan
            uiBridge.log(
                AgentLog.Level.INFO,
                "从检查点续传任务：${ck.task}（已完成 ${ck.completedSteps} 步，从第 ${startStep + 1} 步继续）",
            )
            com.phoneagent.core.notify.ActiveNotifier.notify(
                appContext, com.phoneagent.core.notify.ActiveNotifier.ID_CHECKPOINT,
                "已从断点恢复", "正在继续上次任务「${ck.task}」，已完成 ${ck.completedSteps} 步，接下来不再重复这些步骤。",
            )
            lifecycle.launchSingleTask(ck.task, plan, startStep)
        }
    }

    /** 设置执行策略（v2.2 7，热切换一路生效） */
    suspend fun setExecutionStrategy(s: com.phoneagent.data.store.ExecutionStrategy) {
        runCatching { com.phoneagent.data.store.TaskStore.setStrategy(appContext, s) }
    }

    suspend fun currentStrategy(): com.phoneagent.data.store.ExecutionStrategy =
        runCatching { com.phoneagent.data.store.TaskStore.getStrategy(appContext) }
            .getOrDefault(com.phoneagent.data.store.ExecutionStrategy.AUTO)

    fun stop() {
        // 所有停止路径（用户停止 / 硬故障 / 结束漫游）都会关掉漫游模式，
        // 否则下次普通任务仍会被当作漫游无限跑
        roam.end()
        // R5：统一取消通道优先于一切在途请求——立刻取消 OkHttp 调用/停止消费流，不等协程调度
        CancelBus.cancel()
        // 直答会话的停止旗标（Superagent 融合 Phase 4）：直答不走 ReAct 主循环，
        // cancelWorker 取消 job 协程同样能打断它，但旗标能让挂起点先做状态复位（状态中心清零）
        chatStopRequested = true
        lifecycle.cancelWorker()
        // R1/R2：任务停止时主动退订 Provider 观察总线，避免悬挂订阅残留到下一次任务
        scope.launch { runCatching { com.phoneagent.device.provider.ObservationBusClient.unsubscribe(appContext) } }
        // 用户主动停止：任务记忆收尾为「已中断」，否则记忆页会永远显示「进行中」。
        // 没有进行中的任务时 finishTaskMemory 内部直接返回，不会凭空写库
        finalizer.finishTaskMemory(TaskMemoryEntry.STATUS_ABORTED)
        // 停止即彻底结束：搁置标志必须一并清掉，否则下一个任务会带着上一个任务的搁置态起不来
        store.setPaused(false)
        // 停止时若正卡在「等待确认自写命令」，把待确认命令一并清掉：
        // 否则面板已收，协助面板仍挂着一个再也等不到答复的确认框
        _pendingShellCommand.value = null
        // 不可逆动作确认门同理：停止后不能再挂着一个等不到答复的确认面板
        _pendingActionConfirmation.value = null
        // 先把状态落到 IDLE 再走统一复位：safeResetRuntime 带 DONE 终态守卫，
        // 而「停止」的语义就是立刻回到空闲，即使任务刚好完成也要收起面板。
        // 用户按下的停止也要留下终态：主界面据此显示「已停止」，而不是退回一张空态。
        // onFatal / onMaxSteps 在调 stop() 之前已经各自交出过终态，这里只在还没有终态时补，
        // 不会把「链路失败」误写成「用户停止」。
        if (_lastOutcome.value == null && _state.value.isRunning) {
            _lastOutcome.value = buildOutcome(TaskStatus.ABORTED, "已按你的要求停止任务")
        }
        // failureKind 只在 ERROR 相位有意义：这里落 IDLE，顺手清掉上一轮的分类，
        // 否则下一个任务若因别的原因失败，界面可能读到残留分类
        _state.value = _state.value.copy(
            isRunning = false,
            phase = AgentState.Phase.IDLE,
            retryingNote = "",
            failureKind = AgentState.FailureKind.UNKNOWN,
            roaming = false,
        )
        safeResetRuntime(null, null)
        // 复用的截图缓存必须随任务结束释放：一张全屏位图动辄 8MB 原生内存，
        // 留在引擎单例上等于任务结束后还占着不放
        stepObserver.reset()
        uiBridge.log(AgentLog.Level.WARN, "任务已停止")
    }

    // ---- 用户协作门已收口到 runtime/UserGate（重构批次 7），以下为转发 ----

    /** 当前任务是否处于用户暂停（搁置）态，供状态条切换「暂停 / 继续」 */
    val paused: StateFlow<Boolean> get() = store.pausedState.asStateFlow()

    /** 用户搁置任务（悬浮窗上的「隐藏」按钮 / App 内状态条的「暂停」）：把执行挂起 */
    fun pauseTask() {
        if (store.taskPaused) return
        store.setPaused(true)
        // 搁置是用户主动行为，界面上必须看得见：否则状态条仍显示「第 N 步」，用户以为还在跑
        store.state.value = store.state.value.copy(message = PAUSED_NOTE)
        uiBridge.pushFloating("已暂停", "OBSERVING")
        uiBridge.log(AgentLog.Level.INFO, "任务已搁置：等待用户恢复")
    }

    /** 用户恢复：解除搁置，任务从当前步继续 */
    fun resumeTask() {
        if (!store.taskPaused) return
        store.setPaused(false)
        // 撤掉暂停提示：主循环下一轮会重新写回真实阶段文案
        if (store.state.value.message == PAUSED_NOTE) {
            store.state.value = store.state.value.copy(message = "")
        }
        uiBridge.pushFloating("继续执行", "OBSERVING")
        uiBridge.log(AgentLog.Level.INFO, "用户已恢复任务，从当前步继续执行")
    }


    /** 用户协作者：提供下一步指导 */
    fun provideUserHint(hint: String) = userGate.provideUserHint(hint)

    fun dismissUser() = userGate.dismissUser()

    fun resolveShellApproval(approve: Boolean) = userGate.resolveShellApproval(approve)



    // processQueue 已随任务队列收口到 runtime/TaskLifecycle（重构批次 5）

    /**
     * 执行任务。外层只做一件事：兜底收尾任务记忆。
     * 主循环里有多个提前 return / 异常退出点，逐个补状态容易漏；任务记忆一旦停在「进行中」，
     * 记忆页就会永远显示「进行中」，所以这里统一兜底。
     *
     * 兜底必须按 taskId 收尾：stop() 取消协程后 finally 是异步执行的，用户若立刻发起新任务，
     * 旧任务的 finally 会在新任务已经开始之后才跑到，此时 currentTaskMemory 已换成新任务的记忆，
     * 不加 taskId 判断就会把新任务误标为「未完成」（且新任务随后成功时会被终态守卫挡住写不进去）。
     *
     * @param startStep 已完成的步数（检查点续传）：主循环从这里之后继续，不重放已完成步骤。
     *   0 = 全新任务
     */
    private suspend fun run(task: String, plan: TaskPlan? = null, startStep: Int = 0) {
        // 漫游会话在用户主动结束时不算"任务失败"：按中断归档，异常仍按失败归档
        val roamingRun = roam.active
        // 由 runInner 在创建任务记忆时把引用带出来，作为「本次任务的记忆」的唯一凭据
        var owned: TaskMemoryEntry? = null
        var cancelled = false
        var abnormal = false
        try {
            // 新任务一律从「未搁置」开始：上一个任务的搁置标志不能带过来，否则任务起来就挂住
            store.setPaused(false)
            runInner(task, plan, startStep) { owned = it }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // 用户停止 / 协程取消属于正常控制流，必须原样抛出：
            // 吞掉它会让 stop() 再也打不断任务，还会把「已停止」误报成「执行异常」
            cancelled = true
            throw e
        } catch (e: Throwable) {
            abnormal = true
            // runInner 内的未捕获异常在此收敛，不让它穿透到 processQueue ——
            // 否则队列协程会被一起带走，界面永久停在「运行中」、后续排队任务也不再执行
            uiBridge.log(AgentLog.Level.ERROR, "任务异常终止：${e.message}", e.stackTraceToString().take(1200))
            safeResetRuntime(owned?.taskId, "任务异常终止：${e.message ?: e.javaClass.simpleName}")
        } finally {
            val mem = owned
            if (mem != null) finalizer.finishTaskMemory(
                mem.taskId,
                if (roamingRun && !abnormal) TaskMemoryEntry.STATUS_ABORTED else TaskMemoryEntry.STATUS_FAILED,
            )
            // 归档本次任务会话（侧边栏数据源）。与上面同理按 taskId 归属，
            // 且不能有挂起调用：协程已被取消时挂起点会直接抛出，收尾就丢了
            mem?.taskId?.let { telemetry.settleTaskSession(it, cancelled) }
            // 云端反馈（默认关闭）：只在用户主动开启时上报；payload 已在 Reporter 内做去隐私裁剪。
            // 指标只属于“当前任务”，旧任务的异步收尾不能把新任务的指标混进来。
            val feedback = latestSettings
            if (feedback?.feedbackUploadEnabled == true) {
                mem?.taskId?.let { taskId ->
                    feedbackReporter.submit(
                        baseUrl = feedback.feedbackBaseUrl,
                        session = telemetry.taskSession(taskId),
                        records = store.executionHistory.value.filter { it.taskId == taskId },
                        metrics = if (taskId == currentTaskId) store.metrics.value else AgentMetrics(),
                    )
                }
            }
            // 无论成功 / 失败 / 用户停止 / 异常，任务一结束就撤下点击光标。
            // 光标是「任务正在执行」的视觉反馈，任务结束后它仍停在最后一次点击的位置，
            // 屏幕上就凭空多出一个不属于任何操作的光标。
            // 归属判定同 [finishTaskMemory]：停止协程后 finally 是异步跑的，
            // 用户若立刻发起新任务，旧任务的收尾不能把新任务的光标一并撤掉
            if (mem == null || mem.taskId == currentTaskId) {
                runCatching { Overlays.impl?.hideCursor() }
        runCatching { Overlays.impl?.hidePageMarks() }
            }
        }
    }

    /**
     * 把「属于一次任务」的内存状态全部归零。
     *
     * 这些字段原先散落在 [runInner] 开头，几十行首尾无关的手工赋值；新增任务级字段时
     * 很容易漏掉一处，而漏掉的表现就是上一任务的残留串进下一任务（旧的已批准命令、
     * 旧的视觉坐标、旧的会话上下文）。收成一个方法后，加字段只需要改这里。
     *
     * 注意：依赖入参的状态（计划本身、步数上限）不在此处，留在 [runInner] 里按 plan 赋值。
     */
    private fun resetTaskScopedState() {
        // 纯数据字段（各类连续计数 / 宏接力 / 页面缓存 / 留档槽）的归零收在 EngineStore 内：
        // 复位逻辑与字段声明相邻，新增任务级字段时不容易漏
        store.resetTaskScoped()
        // 以下为引擎自己持有的 Flow、协作者与信箱
        _conversation.value = emptyList()
        decisionTimeoutStreak = 0
        // 页面记忆：清上一任务的内存快照与提示缓存（DataStore 里的历史记忆保留，供本任务命中参考）
        pageMemoryRecorder.reset()
        // 视觉缓存随任务复位：上一个任务的视觉产物（含任务目的性提问的描述）不带入本任务
        visionCache.invalidate()
        // 主循环护栏（广告点击 / 同签名熔断 / 无进展看门狗 / 端侧决策节流）按任务归零
        loopGuard.reset()
        // 端侧决策引擎的连续本地计数也按任务复位：不清的话上一任务结尾的高计数
        // 会让新任务开头被强制走一次云端（防死循环计数跨任务残留）
        localDecision.reset()
        // 3B 预热闸门同样按任务复位：新任务重新获得一次「需要才预热」的机会
        visionWarmup.reset()
        // 清空上一任务的记忆事件流（本任务产生的记忆卡片只发生在本次执行期间）
        _memoryEvents.value = emptyList()
        // 同样清掉上一任务里 AI 说过的话，避免新任务开头飘着上一条气泡
        _sayEvents.value = emptyList()
        // 待确认交互一并收掉，并排空信箱里可能残留的答复
        _pendingShellCommand.value = null
        while (shellApprovalMailbox.tryReceive().isSuccess) { /* drain */ }
        _pendingActionConfirmation.value = null
        while (actionConfirmationMailbox.tryReceive().isSuccess) { /* drain */ }
        // 环境与应用清单按任务重算：应用数量可能变了，上一轮任务清单也变了
        deviceFacts.resetAppCache()
    }

    // 主循环本身：编排十余个阶段，拆分会把跨阶段共享的局部状态提成字段，风险大于收益
    @Suppress("LongMethod", "CyclomaticComplexMethod")
    private suspend fun runInner(
        task: String,
        plan: TaskPlan? = null,
        /** 检查点续传：已完成的步数（主循环从这里之后继续，不重放已完成步骤） */
        startStep: Int = 0,
        onMemoryCreated: (TaskMemoryEntry) -> Unit = {},
    ) {
        // 每次任务开始生成独立任务 ID，用于分任务日志查看与导出
        currentTaskId = System.currentTimeMillis()
        currentTaskName = task.take(60)
        // 完整原文单独留一份：「重试」要原样重跑，不能拿截断过的标题
        store.lastFullTask = task
        // 每次任务开始彻底清空 AI 上下文：对话历史、失败/提前完成/无效命令计数、“上一条 shell 输出”、
        // 上一页截图快照与上一任务计划，避免上一个任务的指令/决策/命令串扰本任务（防止 AI 沿用不存在/失效的命令）
        resetTaskScopedState()
        activePlan = plan
        // 新任务重置长线工作记忆；检查点续传时从已完成的步数起算（否则这一步会退化成"从第 1 步重放"：
        // 步数预算与 AI 的任务记忆进度都会归零，已做过的不可逆动作会再执行一遍）
        completedSteps = startStep
        totalPlannedSteps = plan?.steps?.size ?: 0
        // 任务记忆：任务原文既是既定目标，也是第一条用户要求。
        // 先落库再执行，任务跑到一半（甚至中断）时记忆页也能看到它到底要做什么
        val taskMemory = TaskMemoryEntry(
            taskId = currentTaskId,
            taskName = task,
            goal = task,
            requirements = listOf(task),
            status = TaskMemoryEntry.STATUS_RUNNING,
        )
        currentTaskMemory = taskMemory
        onMemoryCreated(taskMemory)
        scope.launch { runCatching { memory.upsertTaskMemory(taskMemory) } }
        // 侧边栏：任务一开跑就先占一条「进行中」会话，用户随时能在任务列表里看到它
        telemetry.startTaskSession(
            TaskSession(
                taskId = currentTaskId,
                title = task,
                plan = plan,
                status = TaskSession.Status.RUNNING,
            ),
        )
        reusedTemplateId = null
        // 新任务清掉上一份文档预览，避免旧结果被误认为本次任务的产出
        documentEngine?.dismiss()
        // 读取执行策略（v2.2 7）：记录当前模式，供任务标签区分
        val strategy = runCatching { com.phoneagent.data.store.TaskStore.getStrategy(appContext) }
            .getOrDefault(com.phoneagent.data.store.ExecutionStrategy.AUTO)
        uiBridge.log(AgentLog.Level.INFO, "任务开始：$task")
        uiBridge.log(AgentLog.Level.INFO, "执行策略=${strategy.name}")
        val settingsVal = settings.settings.first()
        // 用户显式放行明文时，日志里留一条明确的风险提示（Key 会明文上路）
        if (settingsVal.allowCleartext && settingsVal.apiBaseUrl.trim().startsWith("http://", ignoreCase = true)) {
            uiBridge.log(AgentLog.Level.WARN, com.phoneagent.core.ai.AiClient.CLEARTEXT_ALLOWED_NOTICE)
        }
        // 任务级设置快照：执行阶段做记忆提炼/引导决策时复用同一份，避免中途读到的设置漂移
        taskSettingsVal = settingsVal
        // 动作模式：整个任务期间固定不动（每步读同一个值，档位不会中途漂移）
        activeActionMode = ActionMode.fromKey(settingsVal.actionMode)
        // 端侧 3B 视觉决策开关随任务设置生效（默认关闭，需真机评测达标后开启）
        com.phoneagent.device.vision.OnDeviceVisionDecider.enabled = settingsVal.enableOnDeviceVisionDecision
        uiBridge.log(AgentLog.Level.INFO, "动作模式=${activeActionMode.label}（${activeActionMode.key}）")
        val lang = runCatching { PromptLang.valueOf(settingsVal.promptLanguage) }.getOrDefault(PromptLang.CN)
        currentLang = lang
        // 方法文档的注入分两处，刻意不在这里预取：
        // - 规划阶段在 PlanningFlow 里按任务描述检索（计划要按方法文档走）；
        // - 执行阶段在每步决策里按「任务 + 当前前台应用」检索（见 cloudDecide），
        //   页面状态变化时能换到对应应用的方法文档，且只注入紧凑块。
        // 这里预取会在两个阶段之外多查一次、并把整块文档塞进每一步，预算不可控。
        // 提示词里的"能看图"必须与实际是否真的发图一致：关掉"附送屏幕截图"后每步都不带图，
        // 此时仍告诉 AI"可视"会让它去描述图里看到的东西（实际没收到图）。
        // 判定走三态（见 VisionRouting）：AUTO 听模型库里真实探测出的能力，ON/OFF 是用户覆盖
        val effectiveHasVision = decisionConfig.mainSeesImage(settingsVal) && settingsVal.attachScreenshot
        // 技能区块：可用 MCP 技能（含参数）+ 调用格式 + 已停用技能，随系统提示注入（一次任务构建一次）
        val skillsPrompt = skillRunner.skillPromptText()
        // 漫游是会话级模式：任务开始时取一次快照，全程不变（用户中途结束会取消协程，不会半途切回任务模式）
        val roamingNow = roam.active
        val messages = mutableListOf<ChatMessageDto>().apply {
            // task 只用于按任务类型裁剪与当下无关的大块（见 TaskKindDetector），不参与正文渲染
            add(ChatMessageDto(role = "system", content = listOf(ContentPart(type = "text", text = AgentPrompts.system(lang, settingsVal.systemPrompt, effectiveHasVision, executionCore.shellChannelAvailable(), skills = skillsPrompt, actionMode = activeActionMode, task = task)))))
            add(ChatMessageDto(role = "system", content = listOf(ContentPart(type = "text", text = AgentPrompts.capabilitiesLang(lang, effectiveHasVision)))))
            // 执行通道与坐标对 AI 透明：端侧自动选择执行方式，AI 无需指定通道或坐标
            add(ChatMessageDto(role = "system", content = listOf(ContentPart(type = "text", text = when (lang) {
                PromptLang.CN -> "执行通道（无障碍/Shizuku）由端侧自动选择，无需你指定。打开应用用 open_app（写应用名即可）；目标定位与坐标计算全部由端侧完成，你不输出像素坐标。"
                PromptLang.EN -> "Execution channel (accessibility/Shizuku) is auto-selected on-device; you never specify it. Open apps with open_app (write the app name); target location and coordinate computing are all handled on-device — you never output pixel coordinates."
            }))))
        }
        // 漫游行为约定：和任务模式只差这一条系统消息，后续观察/决策/执行链路完全复用。
        // 放在 hook 之前，保证 hook 里的增强件看到的也是漫游口径。
        if (roamingNow) {
            messages.add(
                ChatMessageDto(
                    role = "system",
                    content = listOf(ContentPart(type = "text", text = roam.systemPrompt(lang))),
                ),
            )
            uiBridge.log(AgentLog.Level.INFO, "漫游模式已开启：无终点运行，完成意图按回合产出处理")
        }
        // Hook 管线：任务级系统提示扩展（记忆/环境摘要等增强件在此注入；单个 hook 失败不影响其余）
        AgentHookRegistry.runSystemHooks(
            AgentHookRegistry.HookContext(task, lang, step = 0, actionModeKey = activeActionMode.key),
        ).forEach { messages.add(it) }

        // 副屏模式：任务全程在模拟副屏上进行（不抢用户前台）。
        // 创建失败一律降级为主屏模式继续执行 —— 副屏是增强能力，不能成为任务的前置阻断
        virtualDisplayActive = prepareVirtualDisplay(settingsVal)
        if (virtualDisplayActive) {
            messages.add(
                ChatMessageDto(
                    role = "system",
                    content = listOf(
                        ContentPart(
                            type = "text",
                            text = if (lang == PromptLang.CN) {
                                "【副屏模式】任务运行在独立副屏（1080x1920）上：观察以副屏无障碍元素树为主；" +
                                    "截图可用时会附上，不可用时会明确告知且不带截图（不会拿主屏画面冒充副屏）。" +
                                    "所有触摸动作必须给坐标 —— click/long_click 用 target={method:\"coordinate\",value:\"比例x,比例y\"}（0~1 之间）；" +
                                    "输入文字前先点击输入框使其获得焦点；启动应用仍用 launch（包名）。"
                            } else {
                                "[Virtual display mode] The task runs on a separate virtual display (1080x1920): observation relies primarily on the accessibility tree of that display. " +
                                    "A screenshot is attached only when actually available from the virtual display — never a main-screen capture in disguise. " +
                                    "All touch actions must carry coordinates — click/long_click use target={method:\"coordinate\",value:\"ratioX,ratioY\"} (0..1). " +
                                    "Tap an input field before typing. Launch apps with launch (package name)."
                            },
                        ),
                    ),
                ),
            )
            uiBridge.log(AgentLog.Level.INFO, "副屏模式已启用：任务在模拟副屏上运行（display=${virtualDisplay?.displayId}）")
        }

        // 漫游没有终点：步数上限交给护栏（LoopGuard）而不是循环壳，避免"跑满 N 步自动停"。
        // TaskRunner 约定 maxSteps<=0 表示不设上限，正好复用。
        val maxSteps = if (roamingNow) 0 else settingsVal.maxSteps
        // 无局部步数变量：步数起点与推进全部由 TaskRunner 持有（续传时从 startStep 起算）
        // 无障碍服务在本任务中是否观测到过在线：用于识别"任务中途掉线"（vivo 安全守护清除授权等）。
        // 服务一旦中途掉线，读屏与操作通道全断，继续跑只会变成"读不到→反复重启应用"的盲循环（真机 BUG 22）
        var a11ySeenAlive = false
        // 新任务的通道记录清零：上一个任务用过的通道不能顶替这一次的事实
        lastChannelLabel = ""
        AgentAccessibilityService.agentRunning = true
        // 上一轮的终态卡随新任务开始退场：否则它会与正在执行的新任务同屏，
        // 变成一张「上一次失败了」的卡挂在一次正常运行的旁边
        _lastOutcome.value = null
        _state.value = AgentState(
            isRunning = true,
            task = task,
            phase = AgentState.Phase.OBSERVING,
            startedAtMillis = System.currentTimeMillis(),
            roaming = roamingNow,
            roamTurns = roam.turnCount,
        )
        uiBridge.maybeStartFloating()
        uiBridge.pushFloating(if (roamingNow) "开始漫游" else "开始执行", "OBSERVING")
        // 主循环壳（阶段 B2）：搁置等待 / 取消检查 / 步数推进 / 重试回退 / 失败与最大步数收尾
        // 全部收口到 TaskRunner；每轮固定三步（观察 → 决策 → 执行），各自返回 StepOutcome。
        val taskRunner = com.phoneagent.engine.loop.TaskRunner(
            awaitResume = { userGate.awaitResume() },
            isActive = { coroutineContext.isActive },
            onStepStart = { s ->
                _state.value = _state.value.copy(
                    phase = AgentState.Phase.OBSERVING,
                    stepCount = s,
                    hasAccessibility = AgentAccessibilityService.isServiceEnabled(appContext),
                )
                uiBridge.pushFloating("正在观察屏幕", "OBSERVING")
            },
            onStepRolledBack = { s ->
                _state.value = _state.value.copy(stepCount = s.coerceAtLeast(0))
            },
            onFatal = { outcome ->
                // 失败也走完成卡片：用户必须看到「为什么停」，而不是只在跑马灯上闪一下
                runCatching {
                    Overlays.impl?.showDone(
                        buildOutcome(
                            TaskStatus.FAILED,
                            outcome.taskMemoryNote.ifBlank { outcome.reason },
                            outcome.reason,
                            // 分类随终态一起交给展示层：失败卡据此决定给「重试」还是「去配置 / 去授权」
                            outcome.failureKind,
                        ),
                    )
                }
                finalizer.finishTaskMemory(TaskMemoryEntry.STATUS_FAILED, outcome.taskMemoryNote)
                stop()
            },            onMaxSteps = {
                _state.value = _state.value.copy(
                    phase = AgentState.Phase.ERROR,
                    message = "达到最大步数限制",
                    failureKind = AgentState.FailureKind.MAX_STEPS,
                )
                uiBridge.log(AgentLog.Level.WARN, "达到最大步数限制，自动停止")
                uiBridge.pushFloating("达到最大步数限制", "ERROR")
                // 步数用尽不是链路故障：终态给 NOT_ACHIEVED，卡片说「未达成」而不是「失败」
                runCatching {
                    Overlays.impl?.showDone(
                        buildOutcome(
                            TaskStatus.NOT_ACHIEVED,
                            "达到最大步数限制",
                            "已执行 $maxSteps 步仍未拿到完成证据",
                            AgentState.FailureKind.MAX_STEPS,
                        ),
                    )
                }
                // 收尾段（阶段 B4）：模板健康回写 + 任务记忆失败终态 + 失败路径记忆提炼已迁到 TaskFinalizer
                finalizer.finishOnMaxSteps(task, settingsVal)
                stop()
            },
        )
        // 单步编排（阶段 B2）：观察 → 决策 → 执行，任一阶段返回非 Continue 即短路。
        // - 观察（B2）：读屏 / 掉线检测 / 广告过滤 / 标注截图 / 敏感页 / 页面记忆
        // - 决策（B3）：宏注入 / 端侧优先 / 云端决策 / 技能归一化 / 动作模式门控
        // - 执行（B4）：浏览器分流 / 转译补参 / 执行与验证重试 / 留档回注 / 完成与放弃收尾
        // 阶段产物（快照/标注图/语义快照/截图/页面记忆提示）由 StepSession 承载，交给后续阶段复用。
        val stepRunner = com.phoneagent.engine.loop.StepRunner(
            observe = com.phoneagent.engine.loop.StepPhase { session ->
                val observeT0 = System.nanoTime()
                val outcome = observationPhase.run(session)
                session.timing.observeMs = (System.nanoTime() - observeT0) / 1_000_000
                // 观察段只要没失败就回写两项跨步任务态（与迁移前一致）：
                // - a11ySeenAlive：迁移前在无障碍检查处就地赋值，这里在段尾统一回写，效果相同
                // - lastSnapshot：迁移前在广告过滤后赋值；唯一的差异是「广告自动关闭后提前进入
                //   下一轮」时这里会多写一次，而写的是同一份屏幕快照，对屏幕尺寸读取无影响
                if (outcome == com.phoneagent.engine.loop.StepOutcome.Continue) {
                    a11ySeenAlive = session.a11ySeenAlive
                    lastSnapshot = session.snapshot
                }
                outcome
            },
            decide = com.phoneagent.engine.loop.StepPhase { session ->
                val decideT0 = System.nanoTime()
                val outcome = decisionPhase.run(session)
                session.timing.decisionMs = (System.nanoTime() - decideT0) / 1_000_000
                session.timing.localDecision = session.fromLocal
                // P0 仪表：消费 cloudDecide 写入的首 token / 视觉来源（端侧决策无云端值，保持 -1 / 空）
                session.timing.firstTokenMs = lastDecisionFirstTokenMs.also { lastDecisionFirstTokenMs = -1L }
                session.timing.visionSource = lastDecisionVisionSource.also { lastDecisionVisionSource = "" }
                session.timing.parseFailed = lastDecisionParseFailed.also { lastDecisionParseFailed = false }
                outcome
            },
            execute = executionPhase,
        )
        taskRunner.run(maxSteps, startStep = startStep) { s ->
            // 漫游的用户指令与回合推进语在「下一步开始」注入：
            // - 用户指令优先级最高，模型在这一步就会看到并据此决策，不必等当前回合结束
            // - 推进语来自上一回合的 finish/give_up，告诉模型"继续"而不是"退出"
            if (roamingNow) {
                roamPendingPrompt?.takeIf { it.isNotBlank() }?.let { prompt ->
                    messages.add(ChatMessageDto(role = "user", content = listOf(ContentPart(type = "text", text = prompt))))
                }
                roamPendingPrompt = null
                roam.drain().forEach { text ->
                    messages.add(
                        ChatMessageDto(
                            role = "user",
                            content = listOf(ContentPart(type = "text", text = "用户随时指令（最高优先级）：$text")),
                        ),
                    )
                    // 用户消息在 submitRoamInstruction 时已即时上屏，这里不再重复写一遍
                    uiBridge.log(AgentLog.Level.INFO, "漫游收到用户指令：$text")
                }
            }
            // 留档槽按步清空：上一步的截图/控件绝不能当成这一步的证据展示
            store.stepShotScreenshot = null
            store.stepShotRegions = null
            val session = com.phoneagent.engine.loop.StepSession(
                task = task,
                plan = plan,
                step = s,
                settingsVal = settingsVal,
                lang = lang,
                messages = messages,
            ).also { it.a11ySeenAlive = a11ySeenAlive }
            val stepT0 = System.nanoTime()
            val outcome = stepRunner.run(session)
            val elapsedMs = (System.nanoTime() - stepT0) / 1_000_000
            val overBudget = com.phoneagent.engine.loop.StepBudget.exceeded(elapsedMs)
            telemetry.recordStepMs(elapsedMs, overBudget)
            // P0 仪表：每步一条结构化耗时记录（观察/决策/转译/执行/稳定等待/重试），落 DebugRecordsStore 并导出
            if (outcome is com.phoneagent.engine.loop.StepOutcome.Retry) {
                session.timing.retryCount = 1
                // 网络/决策异常回退不计步；与模型输出解析失败（parseFailed）分开归因
                session.timing.retryReason = "decision_exception"
            }
            runCatching {
                telemetry.recordStepTiming(
                    session.timing.build(store.currentTaskId, store.currentTaskName, elapsedMs),
                )
            }
            if (overBudget && outcome == com.phoneagent.engine.loop.StepOutcome.Continue) {
                uiBridge.log(
                    AgentLog.Level.WARN,
                    "第 $s 步耗时 ${elapsedMs / 1000}s，超出单步预算" +
                        "（${com.phoneagent.engine.loop.StepBudget.BUDGET_MS / 1000}s）",
                )
                // 注入下一步决策：整步慢到超预算时，原样重复只会把任务时间继续耗光
                messages.add(
                    ChatMessageDto(
                        role = "assistant",
                        content = listOf(
                            ContentPart(
                                type = "text",
                                text = com.phoneagent.engine.loop.StepBudget.hint(s, elapsedMs),
                            ),
                        ),
                    ),
                )
            }
            outcome
        }

    }

    /**
     * 构造送往 AI 决策的消息列表：**稳定前缀 + 最近 K 步执行反馈 + 当前轮**（见 [ContextWindow]）。
     *
     * 原先全量发送本任务的全部历史：长线任务里 prompt 随步数线性膨胀，每一步都为全部旧反馈重复付
     * prefill/TTFT。现在更早的步骤整步丢弃——进度由当轮 user 消息里的「本任务已执行的操作」时间线、
     * 任务记忆与页面记忆承载（它们本就为「历史被压缩后仍能感知进度」而建）。
     */
    private fun chatHistory(messages: List<ChatMessageDto>, currentUserMsg: ChatMessageDto): List<ChatMessageDto> {
        val window = com.phoneagent.engine.loop.ContextWindow.build(
            messages, currentUserMsg, com.phoneagent.engine.runtime.EngineLimits.HISTORY_KEEP_STEPS,
        )
        if (window.droppedMessages > 0) {
            uiBridge.log(
                AgentLog.Level.INFO,
                "上下文窗口：保留最近 ${window.keptSteps}/${window.totalSteps} 步反馈，丢弃 ${window.droppedMessages} 条旧消息" +
                    "（字符 ${window.charsBefore} → ${window.charsAfter}）",
            )
        } else {
            // 基线指标：未触发裁剪时也记一行上下文规模，便于对照裁剪前后的单步耗时
            uiBridge.log(
                AgentLog.Level.INFO,
                "决策上下文：${window.totalSteps} 步反馈（全部保留），文本 ${window.charsAfter} 字符",
            )
        }
        return window.messages
    }

    /**
     * 参数缺失补全：当转译结果因缺少必需参数 [IntentTranslator.TranslationResult.MissingParam]
     * （如 tap 没给 target、open_app 没给 app）而失败时，端侧不直接放弃，而是向 AI 发起一条补充请求，
     * 让它只补全所缺字段后返回完整意图，再重新转译。最多补 [MAX_PARAM_REFILL] 轮；
     * 补全后仍缺参则降级为 [IntentTranslator.TranslationResult.Failed]，交给上层按失败处理。
     */
    private suspend fun fillMissingParam(
        translation: IntentTranslator.TranslationResult,
        intent: AgentIntent,
        snapshot: ScreenSnapshot,
        settingsVal: AppSettings.Settings,
    ): IntentTranslator.TranslationResult {
        val missing = translation as? IntentTranslator.TranslationResult.MissingParam ?: return translation
        var cur = intent
        var result: IntentTranslator.TranslationResult = missing
        var missingField = missing.field
        var missingReason = missing.reason
        // 两个 break 是两种不同的中止：补全请求没拿到结果、补全结果被拒绝（换意图）
        @Suppress("LoopWithTooManyJumpStatements")
        for (i in 0 until MAX_PARAM_REFILL) {
            val ask = "你上一步输出的意图缺少「$missingField」参数：$missingReason\n" +
                "请只输出补全后的完整意图 JSON（保留原 intent 及已有字段，仅补上缺失的 target 或 app 字段），不要任何解释。\n" +
                "例如 tap 需补 target:{\"by\":\"text\",\"value\":\"控件文字\"}；open_app 需补 app:\"应用名\"。\n原意图：$cur"
            // 看门狗（BUG 24）：补全请求若云端挂起，主循环会停在转译阶段；超时按补全失败处理
            val refilled = withVisionWatchdog(WATCHDOG_DECIDE_MS) {
                aiClient.chatForAction(
                    baseUrl = settingsVal.apiBaseUrl, apiKey = settingsVal.apiKey, model = settingsVal.model,
                    messages = listOf(
                        ChatMessageDto(role = "system", content = listOf(ContentPart(type = "text", text = "你是手机智能体，负责把一句意图补全为合规 JSON 意图，只输出一个 JSON 对象。"))),
                        ChatMessageDto(role = "user", content = listOf(ContentPart(type = "text", text = ask))),
                    ),
                    screenshot = null, temperature = 0.2,
                    protocol = protocolOf(settingsVal.apiBaseUrl, settingsVal),
                    structured = structuredOutputOf(settingsVal),
                    guided = guidedDecodingOf(settingsVal),
                ).getOrNull()?.action
            }
            if (refilled == null) break
            // 补全轮只许补参数、不许换意图：AI 在补全时改主意，端侧就会执行一条和用户要求、
            // 和时间线记录都不同的动作（时间线记的始终是原意图）。
            paramRefillRejection(intent, refilled)?.let {
                missingReason = it
                break
            }
            cur = refilled
            result = tryOrNull("补全后转译失败") { intentTranslator.translate(refilled, snapshot, null) }
                ?: IntentTranslator.TranslationResult.Failed("AI 补全参数后仍无法转译")
            if (result is IntentTranslator.TranslationResult.Command) return result
            if (result is IntentTranslator.TranslationResult.Failed) return result
            (result as? IntentTranslator.TranslationResult.MissingParam)?.let {
                missingField = it.field
                missingReason = it.reason
            }
        }
        return IntentTranslator.TranslationResult.Failed(missingReason ?: "AI 补全参数后仍无法转译")
    }

    /**
     * 给“阻塞式”视觉调用套上看门狗。
     *
     * 云端视觉走 OkHttp 同步请求（读超时 120s），端侧 3B 走 AIDL 同步调用，
     * 直接 `withTimeoutOrNull { 阻塞调用 }` 无法打断（超时不会立即返回，仍要等阻塞调用结束），
     * 所以把它们放到独立协程里 await：超时后立刻返回 null，主循环继续往下走，
     * 被放弃的请求在后台自行结束（结果丢弃）。
     */
    private suspend fun <T> withVisionWatchdog(timeoutMs: Long, block: suspend () -> T): T? {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val deferred = scope.async { runCatching { block() }.getOrNull() }
        return try {
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } finally {
            if (!deferred.isCompleted) deferred.cancel()
            scope.cancel()
        }
    }

    // 云端决策把重试/看门狗/工具编排收在一处，结构完整、拆分风险高，此处按规则豁免
    @Suppress("ComplexCondition", "LongMethod", "CyclomaticComplexMethod", "LongParameterList")
    private suspend fun cloudDecide(
        task: String,
        snapshot: ScreenSnapshot,
        annotated: com.phoneagent.engine.perception.AnnotatedPage,
        messages: MutableList<ChatMessageDto>,
        screenshot: android.graphics.Bitmap?,
        settingsVal: AppSettings.Settings,
        /** 页面记忆提示块（命中已记忆页面时非空，见 pageMemoryHintFor），空串不占上下文 */
        pageMemoryHint: String = "",
    ): AgentIntent? {
        // 数据脱敏后再发送
        val safeText = DataSanitizer.sanitizePage(snapshot.toAiText(), snapshot.hasPasswordField)
        val planSteps = activePlan?.steps?.mapIndexed { i, s -> "${i + 1}. ${s.description}" }?.joinToString("\n")
        val planNote = if (!planSteps.isNullOrBlank()) "\n\n## 已批准的执行计划\n$planSteps" else ""
        // 视觉链路：主模型不支持图片输入时，先用视觉模型描述截图，再让主模型基于文本决策。
        // visionMode: CLOUD=仅云端 | LOCAL=仅本地OCR | AUTO=优先云端、失败/未配置回退本地
        // 端侧视觉（enableExternalVision）优先于云端/本地，仅在未启用或不可用时才走后续来源。
        // 混合路由（smartVisionRoute）：端侧 3B 只认「简单任务」（元素树可读）——框选快、省云端额度；
        //  复杂任务（元素树稀疏，需强语义理解，如游戏/WebView/小程序）跳过 3B，直接走云端视觉。
        // 页面是否复杂：元素树稀疏即视为复杂（无障碍读不到控件，需强视觉理解）
        val complexPage = snapshot.elements.size <= VISION_FALLBACK_THRESHOLD
        // 元素树稀疏/为空时必须拿到视觉配置（force）：此时视觉是唯一的信息来源，
        // 不能因为「视觉总开关关着」就把这一路掐掉，否则 AI 面对的是完全不可见的页面
        val visionCfg = decisionConfig.visionConfig(settingsVal, force = complexPage)
        // 云端视觉配置是否就绪：有配置且没有明确指定只走 LOCAL
        val cloudReady = visionCfg != null && settingsVal.visionMode != "LOCAL"
        // 主模型自身能识图（三态合流，见 VisionRouting）且本轮确实拍到了图 → 图片直接进主模型上下文。
        // 局部变量刻意不叫 mainSeesImage：那是"能力判定"，这里还要叠加"本轮有图"
        val mainGetsImage = decisionConfig.mainSeesImage(settingsVal) && settingsVal.attachScreenshot && screenshot != null
        // 三条视觉链路（端侧 3B / 云端描述 / 端侧描述）怎么走，以及"主模型识图时跳过视觉描述"：
        // 路由判据（含"复杂任务且云端可用时跳过 3B，但云端不可用时必须回落 3B"）下沉 VisionRouting.route，可单测
        val route = VisionRouting.route(
            VisionRouting.RouteInput(
                complexPage = complexPage,
                cloudReady = cloudReady,
                smartRoute = settingsVal.smartVisionRoute,
                externalEnabled = settingsVal.enableExternalVision,
                mainGetsImage = mainGetsImage,
                skipDescWhenMainSees = settingsVal.skipVisionDescWhenMainSees,
            ),
        )
        val useOnDevice3b = route.useOnDevice3b
        val cloudVision = route.cloudVision
        val wantVisionDesc = route.wantVisionDesc
        var localRegions: List<com.phoneagent.device.vision.DetectedControl>? = null
        var externalUsed = false
        // 本步控件表是哪一帧识别出来的：视觉定位时据此判断「重跑识别」是不是重复劳动（见 needsFreshOnDeviceDetect）
        var detectedShot: android.graphics.Bitmap? = null
        var pageText = safeText
        var desc: String? = null
        // 视觉缓存（阶段 B2）：页面指纹 + 截图尺寸 + 任务 id 命中时，整段跳过 3B/云端/OCR 视觉调用——
        // 页面未变时连续两步决策的视觉产物完全相同，重跑只是白耗 10-40s 与模型额度
        val visionFp = if (screenshot != null) {
            runCatching { com.phoneagent.engine.perception.PageFingerprint.computeMeaningful(snapshot) }.getOrDefault("")
        } else ""
        val cachedVision = visionCache.get(
            visionFp, screenshot?.width ?: 0, screenshot?.height ?: 0, store.currentTaskId,
        )
        if (cachedVision != null) {
            desc = cachedVision.desc
            localRegions = cachedVision.regions
            externalUsed = cachedVision.usedExternal
            if (!desc.isNullOrBlank()) pageText += "\n\n## 视觉描述（截图）\n$desc"
            uiBridge.log(AgentLog.Level.INFO, "页面未变，复用上一步视觉结果（省一次视觉调用）")
        }
        val needVisionRun = cachedVision == null
        if (screenshot != null && needVisionRun) {
            val shot = screenshot
            // 观察已结束、视觉分析还没开始时先切状态：视觉链路（端侧 3B / 云端视觉）可能耗时数十秒，
            // 之前界面一直停在“观察屏幕”，用户会以为卡死
            _state.value = _state.value.copy(phase = AgentState.Phase.THINKING, message = "正在识别屏幕内容...")
            uiBridge.pushFloating("正在识别屏幕内容", "THINKING")
            // 看门狗：视觉链路全是阻塞式调用（云端 OkHttp 读超时 120s、端侧 3B 单次 20s 且同一步可能调用两次），
            // 超时即放弃视觉描述，仅用无障碍元素树继续决策，保证主循环不被打死
            val triedOnDevice3b = useOnDevice3b
            val visionDone = withVisionWatchdog(WATCHDOG_VISION_MS) {
                // 1) 优先：端侧 3B 视觉控件框选（类型 + 用途 + 归一化坐标）。
                //    混合模式下 3B 仅用于简单任务，复杂任务跳过此处直接走云端
                if (useOnDevice3b) {
                    uiBridge.log(AgentLog.Level.INFO, "端侧视觉 3B 控件识别…")
                    val t0 = System.nanoTime()
                    val controls = com.phoneagent.device.vision.OnDeviceVision.detectControls(
                        context = appContext,
                        bitmap = shot,
                        timeoutMs = EXTERNAL_VISION_TIMEOUT,
                    )
                    telemetry.recordVisionMs((System.nanoTime() - t0) / 1_000_000)
                    detectedShot = shot
                    if (controls.isNotEmpty()) {
                        externalUsed = true
                        localRegions = controls
                        // 跳过描述时仍保留框选坐标：hint 目标定位要靠它，文字描述则可以不给
                        if (wantVisionDesc) desc = com.phoneagent.device.vision.ControlFormat.describe(controls)
                    } else {
                        uiBridge.log(AgentLog.Level.INFO, "端侧视觉未就绪/不可用，回退云端或本地")
                    }
                }
                // 2) 云端视觉（只产文字描述，主模型能看图时整段跳过）
                if (desc.isNullOrBlank() && cloudVision && wantVisionDesc) {
                    uiBridge.log(AgentLog.Level.INFO, "视觉模型描述截图…（${visionCfg?.model}）")
                    val t0 = System.nanoTime()
                    // 提问带目的：把"这次任务想推进什么"直接写进提问，视觉模型不必再整屏铺开罗列
                    desc = aiClient.visionAsk(
                        baseUrl = visionCfg?.baseUrl ?: "",
                        apiKey = visionCfg?.apiKey ?: "",
                        model = visionCfg?.model ?: "",
                        screenshot = shot,
                        purpose = "根据用户任务「$task」，找出当前页面上可用于推进任务的操作目标",
                        protocol = protocolOf(visionCfg?.baseUrl ?: "", settingsVal),
                    ).getOrNull()?.text
                    telemetry.recordVisionMs((System.nanoTime() - t0) / 1_000_000)
                }
                // 3) LOCAL，或 AUTO 云端失败/未配置 → 端侧（OCR/3B）识别兜底。
                //    本地读图统一由进程内端侧视觉承担
                //    同一步第 1 步已经找过端侧视觉且没结果时不再重复调用（同一张图，重试只是白等）
                if (desc.isNullOrBlank() && !externalUsed && !triedOnDevice3b &&
                    (settingsVal.visionMode == "LOCAL" || settingsVal.visionMode == "AUTO")
                ) {
                    uiBridge.log(AgentLog.Level.INFO, "端侧视觉识别（LOCAL/兜底）…")
                    val t0 = System.nanoTime()
                    val controls = com.phoneagent.device.vision.OnDeviceVision.detectControls(
                        context = appContext,
                        bitmap = shot,
                        timeoutMs = EXTERNAL_VISION_TIMEOUT,
                    )
                    telemetry.recordVisionMs((System.nanoTime() - t0) / 1_000_000)
                    detectedShot = shot
                    if (controls.isNotEmpty()) {
                        externalUsed = true
                        localRegions = controls
                        // 同第 1 步：坐标留着，描述按开关决定要不要
                        if (wantVisionDesc) desc = com.phoneagent.device.vision.ControlFormat.describe(controls)
                    } else {
                        // 只记日志，不往上下文里写「未识别到控件」：
                        // 那句话会被 AI 当成"页面上没有可操作控件"的事实，从而放弃尝试、编造动作或直接收尾，
                        // 而真实情况只是这一路视觉没结果，元素树/其它来源仍然有效
                        uiBridge.log(AgentLog.Level.WARN, "端侧视觉不可用，本地无可识别控件")
                    }
                }
                if (!desc.isNullOrBlank()) pageText += "\n\n## 视觉描述（截图）\n$desc"
                true
            }
            if (visionDone == null) {
                uiBridge.log(AgentLog.Level.WARN, "视觉分析超过 ${WATCHDOG_VISION_MS / 1000}s 未返回，本步放弃视觉描述，改用无障碍元素树继续决策")
                desc = null
            }
            // 元素树稀疏且视觉也没产出：这一步 AI 实际上"什么都看不到"，
            // 必须明确记下来，否则用户只会看到 AI 在乱猜，不知道是两条感知链路同时空了。
            // 主模型自己能看图（mainGetsImage）时不算"看不到"，那种情况下不发这条警告
            if (complexPage && desc.isNullOrBlank() && localRegions.isNullOrEmpty() && !mainGetsImage) {
                uiBridge.log(
                    AgentLog.Level.WARN,
                    "元素树稀疏（${snapshot.elements.size} 个元素）且视觉链路未产出内容：" +
                        "元素树统计=${AgentAccessibilityService.instance?.lastTreeStats ?: "无统计"}" +
                        "，请检查视觉模型配置",
                )
            }
            // 本步视觉链路真实跑过 → 按页面指纹写入缓存，供下一步页面未变时复用
            val shotForCache = screenshot
            if (needVisionRun && shotForCache != null && visionFp.isNotBlank()) {
                visionCache.put(
                    visionFp, shotForCache.width, shotForCache.height, store.currentTaskId,
                    com.phoneagent.engine.decision.VisionResultCache.Entry(desc, localRegions, externalUsed),
                )
            }
        }
        // 页面语境脱敏只做一次：下面「补检索」与提示词正文用的是同一段文本，
        // 原先各算一次，长页面下等于多扫一遍全量数字
        val safeContextHint = DataSanitizer.sanitize(annotated.contextHint)
        // 决策准备并行化：记忆/规则、执行文档、方法文档三路互不依赖，并发取数后再拼提示词。
        // 三路以本地/磁盘为主（文档索引过期才打网络，已有超时兜底），并行后单步准备耗时取最慢一路。
        val (memoryRules, docHint, stepDocs) = coroutineScope {
            val memoryRulesDeferred = async { contextInjector.memoryAndRules(task, snapshot) }
            val docHintDeferred = async {
                if (settingsVal.docSyncEnabled) {
                    withTimeoutOrNull(METHOD_DOC_STEP_TIMEOUT_MS) {
                        tryOrNull("执行文档检索失败") {
                            docRepository?.docsFor(task, snapshot.packageName, settingsVal)
                        }
                    }?.takeIf { it.isNotEmpty() }
                        ?.let { AgentPrompts.docsBlock(currentLang, it) }
                        .orEmpty()
                } else ""
            }
            val stepDocsDeferred = async {
                var docs = methodDocRetriever.retrieveSafely(
                    task = task,
                    foregroundPackage = snapshot.packageName,
                    timeoutMs = METHOD_DOC_STEP_TIMEOUT_MS,
                    limit = 2,
                )
                // 任务描述本身太笼统时（比如「帮我处理一下」），补一次「当前页面语境」检索；
                // 只在首次没命中时补查，避免把页面噪声词混进正常检索把结果带偏。
                if (docs.isEmpty() && safeContextHint.isNotBlank()) {
                    val pageContext = safeContextHint.take(30)
                    if (pageContext.isNotBlank()) {
                        docs = methodDocRetriever.retrieveSafely(
                            task = "$task $pageContext",
                            foregroundPackage = snapshot.packageName,
                            timeoutMs = METHOD_DOC_STEP_TIMEOUT_MS,
                            limit = 2,
                        )
                    }
                }
                docs
            }
            Triple(memoryRulesDeferred.await(), docHintDeferred.await(), stepDocsDeferred.await())
        }
        val (memoryText, ruleText) = memoryRules
        if (_state.value.stepCount == 0) {
            if (stepDocs.isEmpty()) {
                uiBridge.log(AgentLog.Level.INFO, "方法文档：没有对应方法，按常规探索继续")
            } else {
                uiBridge.log(AgentLog.Level.INFO, "方法文档：命中 ${stepDocs.size} 篇（${stepDocs.first().summary.take(40)}）")
            }
        }
        val methodHint = when {
            stepDocs.isNotEmpty() -> AgentPrompts.methodDocStepBlock(currentLang, stepDocs)
            _state.value.stepCount == 0 -> AgentPrompts.methodDocNoMatchBlock(currentLang)
            else -> ""
        }
        val userText = AgentPrompts.decision(
            lang = currentLang,
            task = task,
            stepIndex = _state.value.stepCount,
            totalSteps = totalPlannedSteps.coerceAtLeast(1),
            currentStep = if (!planSteps.isNullOrBlank()) "按计划执行下一步" else "根据当前页面执行下一步",
            lastStepResult = lastStepResultText(currentLang),
            consecutiveFailures = consecutiveFailures,
            contextHint = safeContextHint,
            // 记忆注入：让 AI 每一步都能看到已知偏好与既往经验，而不是只在规划阶段看得到
            memory = memoryText,
            // 经验规则注入：只放"与当前应用/任务相关"的那几条（见 RuleScoper），其余留在记忆里
            evolvedRules = ruleText,
        ) + planNote + docHint + methodHint + "\n\n## 当前页面\n$pageText" +
            DataSanitizer.sanitize(com.phoneagent.engine.perception.PageAnnotator.knownControlsText(annotated.elements)) +
            AgentPrompts.situationalExtras(currentLang, task, termuxBridge?.isAvailable() == true) +
            taskMemoryText() +
            // 已执行操作时间线：对话历史只够放最近几轮，长线任务要靠这段才能记住前几十步做过什么
            opsTimelineText() +
            // 页面记忆：命中已记忆页面时注入已知热点与可去路径（空串不占上下文）
            pageMemoryHint +
            // 通知感知：通知监听开启时注入最新通知（验证码/提醒），屏幕元素树读不到的事实（空串不占上下文）
            com.phoneagent.feature.notify.NotificationFeed.decisionText(appContext.packageName) +
            // 数字助理上下文：用户刚从系统助理唤起（<90s）时带着当时正看着的页面，任务往往与它相关
            com.phoneagent.feature.assistant.AssistContextStore.freshText().let { assist ->
                if (assist.isBlank()) "" else "\n## 用户唤起助理时正看着的页面\n$assist\n"
            } +
            // 环境上下文（时间/前台应用/网络/电量）+ 会话承接（上一轮任务）：页面元素树里读不到的事实
            AgentPrompts.environment(currentLang, contextInjector.envFacts(snapshot)) +
            contextInjector.sessionContextText(task, currentLang)
        val userMsg = ChatMessageDto(role = "user", content = mutableListOf(ContentPart(type = "text", text = userText)))
        uiBridge.addConversation("user", userText, hasImage = mainGetsImage)

        _state.value = _state.value.copy(phase = AgentState.Phase.THINKING, message = "正在思考下一步...")
        uiBridge.pushFloating("正在思考下一步", "THINKING")
        // 实时展示发送给 AI 的决策上下文
        uiBridge.pushThinking(sent = userText)
        // P0/R3：本轮决策发起前清零上一轮遗留的仪表字段——超时/异常提前返回时不会把上一步的值算到本步
        lastDecisionFirstTokenMs = -1L
        lastDecisionParseFailed = false
        lastDecisionVisionSource = ""
        val startNano = System.nanoTime()
        // 主模型能识图（三态合流见 mainSeesImage）时把截图直接交给它；否则只收视觉描述后的文本，
        // 避免不支持图片的模型因 image_url 报错（旧行为是恒不发图，这里改为按能力发）
        // 流式生成，边生成边把返回内容实时显示到悬浮窗 + 通知
        // 看门狗：单步决策超时则本步改为等待、下一轮重试，避免长线任务因云端卡住而无限阻塞
        val result: Result<com.phoneagent.core.ai.AiDecision>? = withTimeoutOrNull(WATCHDOG_DECIDE_MS) {
            aiClient.chatForAction(
                baseUrl = settingsVal.apiBaseUrl,
                apiKey = settingsVal.apiKey,
                model = settingsVal.model,
                // 长线任务历史压缩：只带系统消息 + 最近几轮 + 当前轮，避免上下文无限累积；
                // 发送前过 Hook 出口管线（脱敏/翻译等增强件在此改写，失败保持原样）
                messages = AgentHookRegistry.runMessagePipeline(
                    chatHistory(messages, userMsg),
                    AgentHookRegistry.HookContext(task, currentLang, _state.value.stepCount, activeActionMode.key),
                ),
                screenshot = if (mainGetsImage) screenshot else null,
                // 温度 v0.1 文档：每步决策 = 0.1；失败 3 次进入重规划 = 0.5
                temperature = EngineRules.decisionTemperature(consecutiveFailures),
                protocol = protocolOf(settingsVal.apiBaseUrl, settingsVal),
                structured = structuredOutputOf(settingsVal),
                guided = guidedDecodingOf(settingsVal),
                onRetry = { reason, waitMs ->
                    Overlays.impl?.resetThinking()
                    // 重试会重放文本，流式回显同步清零，避免界面叠加两遍
                    _decisionStream.value = ""
                    // 把「在等什么、等多久」透到状态条：否则用户只看到界面停住，以为卡死
                    val note = if (waitMs > 0) "$reason，${(waitMs / 1000).coerceAtLeast(1)} 秒后重试" else reason
                    _state.value = _state.value.copy(retryingNote = note, message = note)
                    uiBridge.pushFloating(note, "THINKING")
                    uiBridge.log(AgentLog.Level.WARN, "AI 调用重试：$note")
                },
                onDelta = {
                    uiBridge.pushThinking(delta = it)
                    // 同步累积到 Agent 页的流式回显（悬浮窗与 App 内看到同一份内容）
                    _decisionStream.value += it
                },
            )
        }
        if (result == null) {
            decisionTimeoutStreak += 1
            uiBridge.log(
                AgentLog.Level.WARN,
                "单步云端决策超过 ${WATCHDOG_DECIDE_MS / 1000}s，本步改为等待，下一轮重试以防卡死" +
                    "（连续第 $decisionTimeoutStreak 次）",
            )
            // 连续超时不可能是「抖动」了：网络多半一直不通。继续 wait 会在 maxSteps=0 的配置下无限空转，
            // 抛给主循环按失败收尾，让用户看到「检查网络后重试」，而不是永远停在准备中。
            if (decisionTimeoutStreak >= MAX_DECISION_TIMEOUT_STREAK) {
                throw com.phoneagent.engine.runtime.DecisionTimeoutExhaustedException(decisionTimeoutStreak)
            }
            uiBridge.pushFloating("AI 决策超时，将自动重试", "THINKING")
            // 超时降级必须进用户可见出口：只写日志/通知的话，任务卡状态里看不出「已改用等待重试」
            TaskNoticeCenter.publishDegradation(
                DegradationTrigger.MODEL_TIMEOUT,
                detail = "${WATCHDOG_DECIDE_MS / 1000}s",
                method = "等待后重试",
                source = "decision",
            )
            com.phoneagent.core.notify.ActiveNotifier.notify(
                appContext, com.phoneagent.core.notify.ActiveNotifier.ID_CLOUD_TIMEOUT,
                "AI 卡顿了一下", "云端暂时联系不上，已自动改为稍后重试，任务不会被中断。",
            )
            return AgentIntent(intent = "wait", waitMs = 1200, reasoning = "AI 决策超时，等待后重试")
        }
        decisionTimeoutStreak = 0
        val latencyMs = (System.nanoTime() - startNano) / 1_000_000
        // 失败必须显式抛回主循环：静默 return null 会让上层把"单次网络抖动"当成「决策为空」直接杀任务，
        // 且连续失败护栏（decisionFailureStreak）永远统计不到这条路径；
        // 抛出后由主循环计数降级为 wait 重试，达到上限才收尾
        val decision = result.getOrElse { err ->
            if (err is kotlinx.coroutines.CancellationException) throw err
            uiBridge.log(AgentLog.Level.ERROR, "AI 调用失败：${err.message ?: err.javaClass.simpleName}")
            throw err
        }
        // P0 仪表：把首 token 耗时交给主循环的 StepTiming（此处有 AiDecision 的实测值）
        lastDecisionFirstTokenMs = decision.firstTokenMs
        lastDecisionParseFailed = decision.parseFailed
        // 决策已完成：正文已落 trace（可在步骤卡的"原始数据"里回看），清空流式回显避免与下一步混淆
        _decisionStream.value = ""
        // 重试提示同理只在"正在等"时成立：这一轮既然拿到了结果，提示必须撤掉，
        // 否则状态条会一直挂着一条已经过去的重试说明
        if (_state.value.retryingNote.isNotEmpty()) {
            _state.value = _state.value.copy(retryingNote = "")
        }
        uiBridge.apiLog(userText, decision.rawContent.ifBlank { "（无正文，可能为错误）" }, latencyMs)
        telemetry.recordMetrics(decision)
        var intent = decision.action
        // 视觉定位：给元素树里定位不到的目标算出像素坐标，供转译层本次定位使用。
        // 只有"端侧在元素树里已经命中"的目标才跳过这一步——那种情况下转译层会直接精确定位到控件。
        // 不在这里清零 lastVisualCoordinate：坐标改为"消费一次"（转译前取走），上一步 see 的定位不再被本步冲掉
        val tTarget = intent.target
        // 视觉定位的触发条件从「只有 by=hint」放宽为「元素树里没命中」：
        // WebView/自绘页面里，AI 从视觉描述读到的文字往往并不在无障碍元素树中，
        // 以前它按 by=text 给出目标只会收到"目标定位失败"，而视觉模型本就能定位到它。
        // 先在元素树里试一次，命中就不花视觉的钱（by=hint 天然没有 id/文字，直接走视觉）。
        // 条件由多个协议字段组合而成，抽成具名布尔量会分散逻辑，此处按规则豁免
        @Suppress("ComplexCondition")
        val offlineMiss = tTarget != null && tTarget.by != "coordinate" &&
            intentResolver.resolve(tTarget, snapshot).let { it.element == null && it.x == null }
        if (tTarget != null && (tTarget.by == "hint" || offlineMiss) &&
            (cloudVision || localRegions != null || externalUsed)
        ) {
            // 按需补图：默认不再每步抓帧，只有真的要视觉定位时才现场截一帧
            val shot = screenshot ?: tryOrNull("视觉定位补截图失败") { captureScreenshot() }
            val targetText = tTarget.value
            if (shot != null && !targetText.isNullOrBlank()) {
                // 定位同样是阻塞式视觉调用（端侧 AIDL / 云端 OkHttp），套同一只看门狗：
                // 超时即放弃坐标（转译层会提示降级重定位），不让它拖死主循环
                val pos: Pair<Float, Float>? = withVisionWatchdog(EXTERNAL_VISION_TIMEOUT) {
                    // 1) 免费且即时：在已识别到的控件里做字符串匹配（先全等、再包含），零网络零 IPC。
                    //    能命中就绝不发远端 —— 旧逻辑先发 AIDL 远端、失败才回落本地，白等一次跨进程调用
                    val local = localRegions?.let { com.phoneagent.device.vision.ControlFormat.locate(it, targetText) }
                    // 同一帧已经识别过就不再重跑端侧识别：`OnDeviceVision.locate` 内部是「重新识别 + 匹配」，
                    // 识别用的是同一张图，重跑只会得到同一份控件表——零信息，却白付一次 20s 级推理。
                    // 这种情形直接落到云端那一路（它才真的可能给出新坐标）
                    val rerunOnDevice = VisionRouting.needsFreshOnDeviceDetect(
                        externalUsed = externalUsed,
                        sameFrameAlreadyDetected = detectedShot != null && detectedShot === shot,
                    )
                    when {
                        local != null -> local
                        // 2) 本地没匹配上，且端侧视觉这一路是活的、且本帧还没被识别过：发一次精定位
                        rerunOnDevice -> {
                            uiBridge.log(AgentLog.Level.INFO, "端侧视觉定位目标：$targetText")
                            val t0 = System.nanoTime()
                            val p = com.phoneagent.device.vision.OnDeviceVision.locate(
                                appContext, shot, targetText, EXTERNAL_VISION_TIMEOUT,
                            )
                            telemetry.recordVisionMs((System.nanoTime() - t0) / 1_000_000)
                            p
                        }
                        // 3) 最后才是云端：同一张图再上传一次，代价最高
                        cloudVision -> {
                            uiBridge.log(AgentLog.Level.INFO, "视觉模型定位目标：$targetText")
                            val t0 = System.nanoTime()
                            val ans = aiClient.visionAsk(
                                baseUrl = visionCfg?.baseUrl ?: "",
                                apiKey = visionCfg?.apiKey ?: "",
                                model = visionCfg?.model ?: "",
                                screenshot = shot,
                                purpose = "定位用户任务「$task」中需要的目标「$targetText」",
                                target = targetText,
                                protocol = protocolOf(visionCfg?.baseUrl ?: "", settingsVal),
                            ).getOrNull()
                            telemetry.recordVisionMs((System.nanoTime() - t0) / 1_000_000)
                            val ax = ans?.x
                            val ay = ans?.y
                            // 云端这次定位已经花过钱：把结果并进本地表，本次与后续的字符串匹配都能命中，
                            // 不必为同一个目标再上传同一张图
                            if (ax != null && ay != null) {
                                localRegions = (localRegions ?: emptyList()) + com.phoneagent.device.vision.DetectedControl(
                                    label = targetText,
                                    role = "目标",
                                    purpose = "云端定位：$targetText",
                                    bounds = floatArrayOf(),
                                    cx = ax,
                                    cy = ay,
                                    source = "cloud",
                                )
                            }
                            if (ax != null && ay != null) ax to ay else null
                        }
                        else -> null
                    }
                }
                if (pos != null) {
                    lastVisualCoordinate = (pos.first * contextInjector.screenWidth()).toInt() to (pos.second * contextInjector.screenHeight()).toInt()
                }
            }
        }
        // 记录本轮决策的详细追踪（Debug「按任务分类」展示）。
        // 视觉来源与模型名的归属判据下沉 VisionRouting（用枚举替代原先的字符串字面量比对），可单测
        val visionSource = VisionRouting.sourceOf(
            externalUsed = externalUsed,
            mainGetsImage = mainGetsImage,
            hasDescription = !desc.isNullOrBlank(),
            cloudVision = cloudVision,
        )
        lastDecisionVisionSource = visionSource.label
        val visionModel = VisionRouting.modelOf(
            source = visionSource,
            cloudModel = visionCfg?.model ?: "",
            mainModel = settingsVal.model,
        )
        // say 不落决策轨迹：它不是一步操作，落档会在任务流里凭空多出一条「说」的步骤
        // （只有 trace、没有执行记录），读起来像是工具没被识别出来
        if (intent.intent != IntentType.SAY) {
            telemetry.recordStepTrace(
                step = _state.value.stepCount,
                sent = userText,
                decision = decision,
                visionSource = visionSource.label,
                visionModel = visionModel,
                visionDescription = desc?.takeIf { it.isNotBlank() }
                    ?: if (mainGetsImage) "（主模型直接读取截图，本步未生成文字描述）" else "",
                screenshot = screenshot,
                // 密码框输入的原文不能进本地轨迹：模型响应里对应的 text 字段换成「已输入 N 位」
                receivedTextOverride = if (
                    com.phoneagent.engine.execution.SensitiveInput.isPasswordInput(intent, snapshot)
                ) {
                    com.phoneagent.engine.execution.SensitiveInput.redactRawResponse(decision.rawContent, intent.text)
                } else {
                    null
                },
            )
        }

        val reviewOn = (reviewOverride ?: settingsVal.enableReview) &&
            intent.intent != IntentType.GIVE_UP && EngineRules.needsReviewIntent(intent, snapshot)
        // 留档复用槽：本步决策段已经付过成本的截图与控件直接留给调试面板，
        // 执行段不必再为了「画一张带框的图」重跑一次读屏 + 视觉推理
        store.stepShotScreenshot = screenshot
        store.stepShotRegions = localRegions
        return if (reviewOn) {
            // 独立审核者复核：防止执行者脑补现状/点到不存在的控件（仅关键/无元素证据意图进入审核）
            uiBridge.log(AgentLog.Level.INFO, "审核者复核意图…")
            _state.value = _state.value.copy(message = "审核者复核意图…")
            // 性能记账：审核是一次完整云端往返，单独计入阶段耗时，长任务里能看出它占了多少
            com.phoneagent.engine.perf.StageTiming.measure(store.currentTaskId, "审核AI") {
                reviewAction(task, snapshot, annotated, intent, settingsVal)
            }
        } else {
            intent
        }
    }

    /** 本地硬规则预筛：仅当意图确实需要独立审核（完成判断、目标无元素证据的点击/输入）才升审核；
     *  其余动作由执行层验证兜底，跳过二次调用以降低开销（门槛逻辑下沉 EngineRules，便于单测） */
    /** 用独立的审核者 AI 复核执行者意图是否基于当前页面证据；
     *  审核者输出 {pass, why, freefix}，拒绝且给修正时用修正意图，否则沿用原意图（执行层兜底） */
    private suspend fun reviewAction(
        task: String,
        snapshot: ScreenSnapshot,
        annotated: com.phoneagent.engine.perception.AnnotatedPage,
        intent: AgentIntent,
        settingsVal: AppSettings.Settings,
    ): AgentIntent {
        // 审核者模型：非链路聚合时用主模型；开了思考能力/链路聚合时用思考模型（同模型复核）
        val cfg = decisionConfig.reasoningConfig(settingsVal)
        val baseUrl = cfg?.baseUrl ?: settingsVal.apiBaseUrl
        val apiKey = cfg?.apiKey ?: settingsVal.apiKey
        val model = cfg?.model ?: settingsVal.model
        val safePage = DataSanitizer.sanitizePage(snapshot.toAiText(), snapshot.hasPasswordField)
        val user = buildString {
            appendLine("## 任务")
            appendLine(task)
            appendLine()
            appendLine("## 执行者拟执行意图")
            appendLine(intent.toString())
            appendLine()
            appendLine("## 当前页面（真实证据）")
            appendLine("前台应用：${snapshot.packageName ?: "未知"}")
            appendLine(safePage)
            appendLine()
            appendLine("## 页面提示")
            appendLine(annotated.contextHint.ifBlank { "无" })
        }
        val messages = mutableListOf(
            ChatMessageDto(role = "system", content = mutableListOf(ContentPart(type = "text", text = AgentPrompts.reviewSystem(currentLang)))),
            ChatMessageDto(role = "user", content = mutableListOf(ContentPart(type = "text", text = user))),
        )
        // 看门狗（真机 BUG 24）：审核调用只有 OkHttp readTimeout 兜底，网关保活时永不触发——
        // 美团外卖任务在第 39 步后的审核调用挂起，主循环静默卡死 15 分钟。
        // 超时/失败一律降级放行执行者意图：审核是增强置信而非放行前置，不能反过来卡死任务。
        // 性能：审核用独立看门狗（15s），不再与主决策共用 45s——它只阻塞当前步，不触发重试。
        val raw = withVisionWatchdog(com.phoneagent.engine.runtime.EngineLimits.WATCHDOG_REVIEW_MS) {
            aiClient.chat(
                baseUrl = baseUrl, apiKey = apiKey, model = model,
                messages = messages, temperature = 0.1,
                protocol = protocolOf(baseUrl, settingsVal),
            ).getOrNull()
        } ?: run {
            Overlays.impl?.updateReviewText("审核超时或失败，沿用执行者「${intent.intent}」")
            uiBridge.log(
                AgentLog.Level.WARN,
                "审核 AI 超时（${com.phoneagent.engine.runtime.EngineLimits.WATCHDOG_REVIEW_MS / 1000}s）或失败，降级放行执行者意图",
            )
            return intent
        }
        val root = runCatching { json.parseToJsonElement(EngineRules.extractJsonObject(raw)).jsonObject }.getOrNull()
        if (root == null) {
            Overlays.impl?.updateReviewText("审核结果解析失败，沿用执行者「${intent.intent}」")
            return intent
        }
        val pass = root["pass"]?.jsonPrimitive?.booleanOrNull ?: true
        if (pass) {
            Overlays.impl?.updateReviewText("✓ 执行者「${intent.intent}」有页面依据，审核通过")
            return intent
        }
        val why = root["why"]?.jsonPrimitive?.content ?: "无理由"
        Overlays.impl?.updateReviewText("✗ 执行者「${intent.intent}」被拒绝：$why")
        uiBridge.log(AgentLog.Level.WARN, "审核者拒绝：$why")
        // 审核者给出有证据的修正意图时采用；否则沿用原意图（由执行层兜底失败并注入反馈）
        val fix = root["freefix"]
        if (fix is kotlinx.serialization.json.JsonObject) {
            val correction = runCatching { json.decodeFromString<AgentIntent>(fix.toString()) }.getOrNull()
            if (correction != null) {
                Overlays.impl?.updateReviewText("✗ 执行者「${intent.intent}」被拒绝：$why；采用修正「${correction.intent}」")
                uiBridge.log(AgentLog.Level.WARN, "采用审核者修正意图：${correction.intent}")
                return correction
            }
        }
        return intent
    }

    /** 测试主模型连接是否可用（用于设置保存前的校验） */
    // ---- 技能 / 宏 / MCP 已收口到 skill/SkillRunner（重构批次 6），以下为转发 ----


    private suspend fun inferMissingArgs(
        intent: com.phoneagent.domain.model.AgentIntent,
        semanticSnapshot: com.phoneagent.domain.model.ScreenSnapshot?,
    ): com.phoneagent.feature.skill.SkillCompat.Normalized? =
        skillRunner.inferMissingArgs(intent, semanticSnapshot)

    /**
     * 执行一次「看图追问」：就当前截图向视觉模型提一个**带目的**的问题，回答作为"上一步结果"回注下一轮。
     *
     * 与 MCP 技能同类 —— 端侧代办、不触碰设备，故不截图、不走执行通道、不做生效重试；
     * 与每步自动描述的区别：目的由 AI 现场给出，回答只针对这件事，而不是整屏铺开罗列。
     */
    private suspend fun invokeVisionAsk(
        step: Int,
        vision: com.phoneagent.feature.skill.SkillCompat.Normalized.Vision,
        messages: MutableList<ChatMessageDto>,
        screenshot: Bitmap?,
        settingsVal: AppSettings.Settings,
    ) {
        val question = vision.question
        // 按需截图：默认不再每步抓帧，AI 明确要「看」时才现场补一帧（只截这一次）
        val shot = screenshot ?: tryOrNull("看图追问补截图失败") { captureScreenshot() }
        // 连补抓都失败才回注原因，让 AI 换一条路取信息，不要白等一次调用
        if (shot == null) {
            messages.add(
                ChatMessageDto(
                    role = "user",
                    content = listOf(ContentPart(
                        type = "text",
                        text = "⚠️ 本轮没有可用的屏幕截图，看图追问无法进行；请改用元素树里能读到的线索，" +
                            "或用 device_query / browse_* 取信息。",
                    )),
                ),
            )
            return
        }
        // force = true：追问是 AI 明确提出的取数请求，不受「视觉总开关」影响（与元素树稀疏时同理）
        val cfg = decisionConfig.visionConfig(settingsVal, force = true)
        if (cfg == null) {
            messages.add(
                ChatMessageDto(
                    role = "user",
                    content = listOf(ContentPart(
                        type = "text",
                        text = "⚠️ 当前没有可用的视觉模型（未配置视觉模型地址/密钥），看图追问无法进行。",
                    )),
                ),
            )
            return
        }
        val target = vision.target
        uiBridge.log(AgentLog.Level.INFO, "看图追问：$question（定位目标=${target ?: "无"}）")
        _state.value = _state.value.copy(phase = AgentState.Phase.ACTING, message = "看图追问：${question.take(30)}")
        uiBridge.pushFloating("看图追问：${question.take(30)}", "ACTING")
        // 同一步骤的看门狗：云端视觉读超时可达 120s，套上它保证主循环不被拖死
        val t0 = System.nanoTime()
        val answer = withVisionWatchdog(WATCHDOG_VISION_MS) {
            aiClient.visionAsk(
                baseUrl = cfg.baseUrl,
                apiKey = cfg.apiKey,
                model = cfg.model,
                screenshot = shot,
                purpose = question,
                target = target,
                jsonMode = target != null,
                protocol = protocolOf(cfg.baseUrl, settingsVal),
            )
        }
        telemetry.recordVisionMs((System.nanoTime() - t0) / 1_000_000)
        val ans = answer?.getOrNull()
        val text = ans?.text?.trim().orEmpty()
        val x = ans?.x
        val y = ans?.y
        val failed = ans == null || (text.isBlank() && (x == null || y == null))
        val action = AgentAction(
            type = IntentType.SEE,
            reasoning = question.take(60),
            reason = "看图追问：${question.take(30)}",
            confidence = 0.9,
        )
        val injected: String
        val detail: String
        when {
            failed -> {
                val why = if (answer == null) "视觉调用超过 ${WATCHDOG_VISION_MS / 1000}s 未返回" else "视觉调用失败"
                injected = "⚠️ 看图追问失败：$why。请改用其他方式取信息，不要重复追问同一件事。"
                detail = injected
            }
            // 带了目标且拿回坐标：写成像素坐标供**紧接着的那一步**复用一次（下一步开头会自然清零）
            x != null && y != null && target != null -> {
                lastVisualCoordinate = (x * contextInjector.screenWidth()).toInt() to (y * contextInjector.screenHeight()).toInt()
                injected = "看图追问「$question」的结论：${text.ifBlank { "（无文字说明）" }}\n" +
                    "目标「$target」位于比例坐标(x=${"%.3f".format(x)}, y=${"%.3f".format(y)})；" +
                    "如需点击它，可用 by_hint 写同一句目标描述，端侧会复用这次定位。"
                detail = "追问：$question\n目标：$target → 比例坐标(${"%.3f".format(x)}, ${"%.3f".format(y)})"
            }
            else -> {
                injected = "看图追问「$question」的结论：${text.ifBlank { "（模型没有给出内容）" }}"
                detail = "追问：$question\n$text"
            }
        }
        recordStep(
            step = step,
            action = action,
            verification = if (failed) VerifyRules.STATUS_UNVERIFIED else VerifyRules.STATUS_VERIFIED,
            before = "",
            after = "",
            detail = detail,
        )
        messages.add(ChatMessageDto(role = "user", content = listOf(ContentPart(type = "text", text = injected))))
        uiBridge.addConversation("assistant", injected)
        if (failed) {
            uiBridge.log(AgentLog.Level.WARN, "看图追问失败：$question")
            uiBridge.pushFloating("看图追问失败", "ERROR")
        } else {
            uiBridge.log(AgentLog.Level.INFO, "看图追问返回：${text.take(200)}")
            uiBridge.pushFloating("看图追问已返回", "THINKING")
            recordProgress(step, action)
        }
        delay(200)
    }

    // ---- 决策链路模型配置已收口到 decision/DecisionConfig（重构批次 8），以下为转发 ----


    /**
     * 端点协议解析：按归一化 URL 匹配模型库端点的协议档位。
     * 未入库的地址（旧三槽遗留配置等）一律回落 OpenAI 兼容，行为与历史版本一致。
     */
    private fun protocolOf(baseUrl: String, settingsVal: AppSettings.Settings): ApiProtocol =
        ApiProtocol.fromId(
            settingsVal.endpoints.firstOrNull { it.id == AiClient.normalizeBaseUrl(baseUrl) }?.protocol,
        )

    /**
     * 决策请求是否带结构化输出约束：三态（自动/强制开/强制关）+ 模型库真实探测合流。
     * 判定本身全在 [com.phoneagent.core.ai.StructuredOutputRouting]，这里只负责取设置。
     */
    private fun structuredOutputOf(settingsVal: AppSettings.Settings): Boolean =
        com.phoneagent.core.ai.StructuredOutputRouting.resolve(
            com.phoneagent.core.ai.StructuredOutputRouting.modeFromKey(settingsVal.structuredOutputMode),
            com.phoneagent.core.ai.StructuredOutputRouting.probedOf(
                settingsVal.catalog, settingsVal.apiBaseUrl, settingsVal.model,
            ),
        )

    /** 端点级引导解码档位（手动档）；未入库端点按关闭处理 */
    private fun guidedDecodingOf(settingsVal: AppSettings.Settings): com.phoneagent.core.ai.GuidedDecoding =
        com.phoneagent.core.ai.StructuredOutputRouting.guidedOf(settingsVal.endpoints, settingsVal.apiBaseUrl)

    /** 每步决策温度：失败越频繁越鼓励换思路（对应温度文档第三节，逻辑下沉 EngineRules） */

    /**
     * 判断动作是否属于"有副作用、需幂等保护"的操作（提交/发送/下单/支付/删除/发布等）。
     * 依据动作类型 + 目标 label/理由 中的触发词。
     */

    /** 幂等判定：当前页面是否已出现"完成成功"证据（避免重复执行副作用后再次触发） */

    // ---- 执行家族已收口到 execution/ExecutionCore（重构批次 7b），以下为转发 ----

    private suspend fun safeExecute(action: AgentAction, snapshot: ScreenSnapshot): com.phoneagent.engine.execution.VerifyResult =
        executionCore.safeExecute(action, snapshot).also { result ->
            // 记下最后一次真实交付动作用的通道，供收尾卡片展示；动作未经过通道选择时保留上一次的值
            if (result.channel.isNotBlank()) {
                lastChannelLabel = com.phoneagent.engine.execution.ChannelKind.entries
                    .firstOrNull { it.id == result.channel }?.label.orEmpty()
            }
        }





    // ==================== 记忆读写 ====================

    /**
     * 处理 AI 的记忆写入意图：落库 + 推入事件流（Agent 页当场插卡）。
     * 纯本地写库，不操作屏幕，因此不截图、不走执行通道、不重试。
     */
    private suspend fun handleRemember(task: String, step: Int, action: AgentAction) {
        val content = action.text.orEmpty().trim()
        if (content.isEmpty()) return
        val upsert = runCatching {
            memory.upsertAiMemory(
                content = content,
                category = action.summary.orEmpty(),
                sourceTask = task,
                source = "agent",
                confidence = action.confidence ?: 0.7,
            )
        }.getOrNull()
        uiBridge.log(AgentLog.Level.INFO, "写入记忆：$content")
        recordStep(step, action, VerifyRules.STATUS_VERIFIED, "", "", "已写入记忆")
        if (upsert == null) return
        telemetry.emitMemoryEvent(upsert, "r$currentTaskId", step)
        // 记忆变了 → 作废素材缓存，让后续步骤立刻用上刚记下的信息
        memoryRawCache = null
        uiBridge.pushFloating("记住了：${content.take(20)}", "THINKING")
    }

    /**
     * 处理 AI 的 device_query 意图：就地读取本机信息，把结果作为"上一步结果"注入下一轮决策。
     *
     * 与 remember / MCP 技能同类——端侧代办、不触碰设备，因此不截图、不走执行通道、不做生效重试。
     */
    private suspend fun handleDeviceQuery(step: Int, action: AgentAction, messages: MutableList<ChatMessageDto>) {
        val kind = action.text?.trim().orEmpty().ifBlank { "all" }
        val filter = action.summary?.trim().orEmpty()
        val text = runCatching { contextInjector.deviceQueryText(kind, filter) }
            .getOrDefault("查询失败")
            .take(MAX_DEVICE_QUERY_OUTPUT)
        uiBridge.log(AgentLog.Level.INFO, "查询本机信息：kind=$kind filter=${filter.ifBlank { "-" }} → ${text.take(120)}")
        recordStep(step, action, VerifyRules.STATUS_VERIFIED, "", "", "查询结果：${text.take(200)}")
        val injected = "device_query（kind=$kind）查询结果：\n$text"
        messages.add(ChatMessageDto(role = "user", content = listOf(ContentPart(type = "text", text = injected))))
        uiBridge.addConversation("assistant", injected)
        recordProgress(step, action)
        uiBridge.pushFloating("已查到本机信息", "THINKING")
        delay(200)
    }

    /**
     * 处理系统直连意图（device_info / device_control / settings_op / clipboard /
     * alarm_manage / virtual_display / memory_get）。
     *
     * 与 device_query 同类：纯端侧代办、不操控 GUI，失败原因作为「上一步结果」回注，
     * 由 AI 自己纠正（换 op、换参数或改走 GUI）。
     */
    private suspend fun handleDeviceOps(step: Int, action: AgentAction, messages: MutableList<ChatMessageDto>) {
        val family = action.endpoint.orEmpty()
        val op = action.op.orEmpty()
        val result = runCatching {
            deviceOpsChannel.run(family, op.ifBlank { null }, action.args.orEmpty())
        }.getOrElse {
            com.phoneagent.device.ops.OpsResult.Fail("系统直连执行异常：${it.message ?: "未知原因"}")
        }
        val ok = result is com.phoneagent.device.ops.OpsResult.Ok
        // 三态：成功 / 已下发但读不到回执 / 根本没执行（见 VerifyRules.deviceOpsStatus）
        val status = when (result) {
            is com.phoneagent.device.ops.OpsResult.Ok -> VerifyRules.STATUS_VERIFIED
            is com.phoneagent.device.ops.OpsResult.Fail ->
                VerifyRules.deviceOpsStatus(ok = false, dispatched = result.dispatched)
        }
        val text = when (result) {
            is com.phoneagent.device.ops.OpsResult.Ok -> result.text
            is com.phoneagent.device.ops.OpsResult.Fail -> result.reason
        }
        uiBridge.log(
            if (ok) AgentLog.Level.INFO else AgentLog.Level.WARN,
            "系统直连：$family/${op.ifBlank { "-" }} → ${text.take(160)}",
        )
        recordStep(
            step, action,
            status,
            "", "", "直连结果：${text.take(200)}",
        )
        val title = "device_ops（$family${op.takeIf { it.isNotBlank() }?.let { "/$it" } ?: ""}）"
        val verdict = when (status) {
            VerifyRules.STATUS_VERIFIED -> "结果"
            VerifyRules.STATUS_UNVERIFIED -> "失败（命令已下发，但读不到回执，无法确认是否生效）"
            else -> "失败（未执行：通道/参数/权限问题）"
        }
        val injected = "$title $verdict：\n$text"
        messages.add(ChatMessageDto(role = "user", content = listOf(ContentPart(type = "text", text = injected))))
        uiBridge.addConversation("assistant", injected)
        recordProgress(step, action)
        uiBridge.pushFloating(if (ok) "已执行系统直连" else "直连未完成", "THINKING")
        delay(200)
    }

    /**
     * 系统直连的注入命令通道：直接复用正常执行链的通道选择（通道偏好 / Shizuku / ADB 引导会话 / Termux）。
     *
     * 之前这里另写了一套「Shizuku 可用就用，否则无线 ADB」的简化选择：既忽略用户在设置里选的
     * 通道偏好，也永远走不到 Termux，导致提示词说「注入通道可用」、真到执行却返回 null——
     * 所有系统直连（闹钟/日历/应用管控/命令行/个人数据）都被判成「没有通道」。
     */
    private suspend fun deviceShell(command: String): String? {
        val r = executionCore.execShellViaChannel(command)
        return when (r) {
            is com.phoneagent.device.shell.ShizukuManager.ShellResult.Success -> r.output
            is com.phoneagent.device.shell.ShizukuManager.ShellResult.Failure -> null
        }
    }

    /**
     * 注入通道诊断：服务组件是否安装、Shizuku 是否就绪/已授权、无线 ADB 是否连接。
     * 只读端侧状态，不做任何探测或授权请求（避免在失败回执里顺手弹窗）。
     */
    // 分派逻辑集中在一处，扁平化拆分会破坏原有可读性，此处按规则豁免
    @Suppress("CyclomaticComplexMethod")
    private fun channelAdvice(): String {
        val shizukuState = shizukuManager?.state?.value
        val shizukuText = when (shizukuState) {
            com.phoneagent.device.shell.ShizukuManager.State.READY -> "就绪"
            com.phoneagent.device.shell.ShizukuManager.State.PERMISSION_DENIED -> "已运行但未授权"
            null -> "未启用"
            else -> "未运行"
        }
        val providerInstalled = com.phoneagent.device.provider.ProviderManager.isInstalled(appContext)
        val providerBound = com.phoneagent.device.provider.ProviderManager.connected.value
        val providerError = com.phoneagent.device.provider.ProviderManager.lastError.value
        val adbConnected = adbTransport?.isConnectedNow() == true
        val tips = buildList {
            if (!providerInstalled) add("先到「设置 → 权限」安装服务组件")
            if (providerInstalled && !providerBound) {
                add("服务组件未连上（${providerError ?: "在设置页重新绑定"}）")
            }
            if (shizukuText != "就绪") add("在设置页一键启动并授权 Shizuku")
            if (!adbConnected) add("或做一次无线 ADB 配对，用会话把内置 Shizuku 拉起来（配对本身不能执行命令）")
        }
        val state = "通道自检：服务组件=${if (providerInstalled) "已安装" else "未安装"}" +
            "/${if (providerBound) "已绑定" else "未绑定"}，" +
            "Shizuku=$shizukuText，ADB引导通路=${if (adbConnected) "已就绪（Shizuku 经会话拉起）" else "未就绪"}"
        return if (tips.isEmpty()) state else "$state；建议：${tips.joinToString("，")}"
    }

    /**
     * 处理 AI 的 say 意图：把一句话呈现在任务流里，并把用户可能的追问空间留在原地。
     *
     * 与 remember / device_query 同类——端侧代办、不触碰设备，因此不截图、不走通道、不做重试，
     * 也**不写 StepRecord**（这句话是一条对话，不是一步操作）。
     */
    private fun handleSay(step: Int, action: AgentAction) {
        val text = action.text.orEmpty().trim()
        if (text.isEmpty()) return
        uiBridge.log(AgentLog.Level.INFO, "AI 说话：${text.take(120)}")
        telemetry.emitSayEvent(text, "r$currentTaskId", step)
        uiBridge.pushFloating(text.take(20), "THINKING")
    }

    /**
     * 处理 AI 的 show_agent 意图：把用户带回 Agent 页当面看结果。
     *
     * 与 remember / device_query / say 同类——端侧代办、不触碰用户设备，因此不截图、不走通道、不做重试，
     * 也**不写 StepRecord**（这一步的意义就是"请你过来看"，不是一次设备操作）。
     *
     * 带上 text 时先按 write_doc 的同一条通道落成文档（于是它既在任务流里留档，也能整屏通读），
     * 再拉起本应用切到 Agent 页；是否整屏展示由界面按"此刻有没有文档"自行决定。
     */
    private fun handleShowAgent(step: Int, action: AgentAction) {
        val text = action.text.orEmpty().trim()
        val title = action.summary.orEmpty().trim()
        val written = if (text.isNotEmpty()) {
            documentEngine?.writeDocument(text, title)?.takeIf { it.isNotBlank() }
        } else null
        uiBridge.log(
            AgentLog.Level.INFO,
            "引导用户回 Agent 页：${written?.let { "并展示文档 $it" } ?: "看已有结果"}",
        )
        // 没带正文时任务流里没东西可看，留一句话说明为什么把用户叫回来
        if (written == null) {
            telemetry.emitSayEvent(title.ifBlank { "结果已经准备好，回 Agent 页看吧" }, "r$currentTaskId", step)
        }
        uiBridge.pushFloating(if (written != null) "已回到 Agent 页看结果" else "已回到 Agent 页", "THINKING")
        com.phoneagent.core.entry.AppLaunch.showAgentPage(appContext, showDocument = written != null)
    }

    /**
     * 处理 AI 的 browse_* 意图：交给内置浏览器通道（[com.phoneagent.feature.browser.BrowserChannel]）执行。
     *
     * 与 remember / device_query / MCP 技能同类——端侧代办、不操控用户设备、不需要无障碍通道与坐标，
     * 失败原因一律回注给 AI 让它自己纠正（比如先 browse_open）。
     *
     * 与旧实现的区别：**判定与执行都在通道里**（含只读护栏与中文措辞），这里只负责
     * 记账（日志 / 悬浮窗 / 失败计数 / 回注消息）；步骤留档（StepRecord / 执行流）由调用方统一做，
     * 因此两条调用路径（主循环与用户引导）不会出现双重留档。
     *
     * @return 合成动作 + 验证结果，供调用方按既有链路留档（浏览器意图不产生 AgentAction，故这里只造一条用于留档）
     */
    private suspend fun handleBrowseIntent(
        step: Int,
        intent: AgentIntent,
        messages: MutableList<ChatMessageDto>,
    ): Pair<AgentAction, com.phoneagent.engine.execution.VerifyResult> {
        val op = intent.intent
        val label = browserChannel.label(op)
        uiBridge.log(
            AgentLog.Level.INFO,
            "内置浏览器：$op uri=${intent.uri ?: "-"} target=${intent.target?.value ?: "-"} text=${intent.text ?: "-"}",
        )
        _state.value = _state.value.copy(phase = AgentState.Phase.ACTING, message = "浏览器：$label")
        uiBridge.pushFloating("浏览器：$label", "ACTING")
        // 用于留档的合成动作：浏览器意图不经转译层，但调试面板/执行流仍要看得到"这一步在干什么"
        val record = AgentAction(
            type = op,
            uri = intent.uri,
            target = intent.target?.let { ActionTarget(method = it.by, value = it.value) },
            text = intent.text,
            direction = intent.direction,
            reasoning = intent.reasoning,
            reason = intent.reasoning ?: intent.reason,
        )
        val outcome = runCatching {
            browserChannel.execute(intent)
        }.getOrElse {
            com.phoneagent.feature.browser.BrowserChannel.Outcome.Failed(
                "浏览器操作异常：${it.message ?: it::class.simpleName}",
            )
        }
        val text = when (outcome) {
            is com.phoneagent.feature.browser.BrowserChannel.Outcome.Ok -> outcome.text
            is com.phoneagent.feature.browser.BrowserChannel.Outcome.Missing -> outcome.reason
            is com.phoneagent.feature.browser.BrowserChannel.Outcome.Refused -> outcome.reason
            is com.phoneagent.feature.browser.BrowserChannel.Outcome.Cancelled -> outcome.reason
            is com.phoneagent.feature.browser.BrowserChannel.Outcome.Failed -> outcome.reason
        }.trim().take(com.phoneagent.feature.browser.BrowserBridge.MAX_RESULT_CHARS)
        val injected = when (outcome) {
            is com.phoneagent.feature.browser.BrowserChannel.Outcome.Ok ->
                "内置浏览器（$op）结果：\n$text"
            is com.phoneagent.feature.browser.BrowserChannel.Outcome.Missing ->
                "⚠️ 内置浏览器（$op）缺少必要参数：$text"
            is com.phoneagent.feature.browser.BrowserChannel.Outcome.Refused ->
                "⛔ 内置浏览器（$op）已被端侧拒绝：$text"
            is com.phoneagent.feature.browser.BrowserChannel.Outcome.Cancelled ->
                "⛔ 内置浏览器（$op）已被用户取消：$text"
            is com.phoneagent.feature.browser.BrowserChannel.Outcome.Failed ->
                "内置浏览器（$op）失败：$text\n请按提示调整：" +
                    "需要打开网页就先用 browse_open；需要知道当前页有什么可以点、可以填什么就先 browse_read" +
                    "（正文里的链接文字与「可操作元素」清单都在里面，清单里的文字可原样用于 browse_click / browse_input）。"
        }
        messages.add(ChatMessageDto(role = "user", content = listOf(ContentPart(type = "text", text = injected))))
        uiBridge.addConversation("assistant", injected)
        when (outcome) {
            is com.phoneagent.feature.browser.BrowserChannel.Outcome.Ok -> {
                browseMissingStreak = 0
                consecutiveFailures = 0
                recordProgress(step, record)
                uiBridge.pushFloating("浏览器：$label 完成", "THINKING")
            }
            is com.phoneagent.feature.browser.BrowserChannel.Outcome.Missing -> {
                // 缺参属"AI 表述不完整"：只提示一次让它补全，连续多次仍不补全则收尾，避免无限追问
                browseMissingStreak++
                consecutiveFailures++
                uiBridge.log(AgentLog.Level.WARN, "浏览器意图缺参（第 $browseMissingStreak 次）：$op → ${text.take(120)}")
                uiBridge.pushFloating("浏览器：$label 缺参数", "THINKING")
            }
            is com.phoneagent.feature.browser.BrowserChannel.Outcome.Refused -> {
                // 只读护栏的拒绝是"设计如此"，不是工具坏了：明确告诉 AI 不要再重试同一个动作
                browseMissingStreak = 0
                consecutiveFailures++
                uiBridge.log(AgentLog.Level.WARN, "只读模式拒绝浏览器操作：$op → ${text.take(120)}")
                uiBridge.pushFloating("浏览器：$label 已按只读规则拒绝", "THINKING")
            }
            is com.phoneagent.feature.browser.BrowserChannel.Outcome.Cancelled -> {
                // 用户这一下点了取消：同样不算工具坏了，但要说清是"人不同意"，不是"端侧不让"
                browseMissingStreak = 0
                consecutiveFailures++
                uiBridge.log(AgentLog.Level.WARN, "用户取消浏览器不可逆操作：$op → ${text.take(120)}")
                uiBridge.pushFloating("浏览器：$label 已取消", "THINKING")
            }
            is com.phoneagent.feature.browser.BrowserChannel.Outcome.Failed -> {
                browseMissingStreak = 0
                consecutiveFailures++
                uiBridge.log(AgentLog.Level.WARN, "浏览器操作失败（第 $consecutiveFailures 次）：$op → ${text.take(120)}")
                uiBridge.pushFloating("浏览器：$label 未成功", "THINKING")
            }
        }
        if (browseMissingStreak >= MAX_BROWSE_MISSING_STREAK) {
            uiBridge.log(AgentLog.Level.ERROR, "连续 $browseMissingStreak 次浏览器意图缺参，停止任务：$text")
            _state.value = _state.value.copy(
                phase = AgentState.Phase.ERROR,
                message = "浏览器意图连续缺少必要参数，已停止任务",
            )
            uiBridge.pushFloating("浏览器意图缺参，已停止", "ERROR")
            finalizer.finishTaskMemory(TaskMemoryEntry.STATUS_FAILED)
            stop()
        }
        delay(200)
        val verify = com.phoneagent.engine.execution.VerifyResult(
            success = outcome is com.phoneagent.feature.browser.BrowserChannel.Outcome.Ok,
            reason = if (outcome is com.phoneagent.feature.browser.BrowserChannel.Outcome.Ok) "" else text,
            beforeFingerprint = "",
            afterFingerprint = "",
        )
        return record to verify
    }

    /** 记忆写入事件入流（转发 [TelemetryRecorder.emitMemoryEvent]，重构批次 2） */
    /** AI 说话事件入流（转发 [TelemetryRecorder.emitSayEvent]，重构批次 2） */
    // ==================== 任务会话归档（Agent 页侧边栏） ====================



    private fun updateTaskSession(taskId: Long, transform: (TaskSession) -> TaskSession) =
        telemetry.updateTaskSession(taskId, transform)

    /** 回载/清空会话归档（由持久化层调用） */

    /** 撤销一条刚写入的记忆：删库 + 从事件流移除（卡片随之消失） */
    suspend fun dismissMemoryEvent(id: Long) = telemetry.dismissMemoryEvent(id)

    /**
     * 本步要注入的（记忆简报, 经验规则简报）。
     *
     * 两段必须一起算，因为**同一条内容只允许注入一遍**：命中的经验规则会先从记忆候选里剔除，
     * 否则"在美团要先关掉首页弹窗"会既出现在记忆段又出现在规则段，白占上下文还显得自相矛盾。
     * 反过来，没命中的规则（作用域不符 / 置信度不够）不会被剔除，它的内容仍由记忆段兜住，信息不丢。
     *
     * 画像 + 记忆 + 规则每任务只读一次库并缓存（记忆被写入后缓存作废）；
     * 异常经验随页面变化，按页面指纹单独缓存，换页才重新查。
     */

    private fun recordStep(
        step: Int,
        action: AgentAction,
        verification: String,
        before: String,
        after: String,
        detail: String = "",
        durationMs: Long = 0,
    ) {
        val rec = StepRecord(
            step = step,
            // 执行层记录与决策层记录（StepTrace）用同一个 taskId 归属到同一次执行，
            // 调试页「执行流」才能把「这一步怎么决定的」和「这一步怎么执行的」并到一张卡里
            taskId = currentTaskId,
            taskName = currentTaskName,
            action = action,
            verificationResult = verification,
            beforeFingerprint = before,
            afterFingerprint = after,
            durationMs = durationMs,
            isConfirmed = verification == VerifyRules.STATUS_VERIFIED,
            // 消费本步暂存的 shell 输出（非 shell 步为空），并立即清空避免串到下一步
            shellOutput = pendingShellOutput.also { pendingShellOutput = "" },
            detail = detail,
        )
        _executionHistory.value = _executionHistory.value + rec
        // 数量上限：环形保留最近 N 条执行历史，防长线/多任务内存无限增长
        if (_executionHistory.value.size > MAX_EXECUTION_HISTORY) {
            _executionHistory.value = _executionHistory.value.takeLast(MAX_EXECUTION_HISTORY)
        }
    }

    /**
     * 每步执行完后留档最新一步：截图 + 已识别控件框选 + 拼装执行说明。
     * 保留在 [StepShot] 中，新任务开始时会由 [start] 清空覆盖。
     *
     * 截图与控件均取自本步决策段（即「AI 看到的那一帧」），与框选结果严格同源，
     * 不会出现「框是按上一页算的、图画的是下一页」的错位。
     *
     * 硬约束：这里**不再自己跑视觉推理**。原实现每步都 `observe()` + 全屏截图 +
     * `detectControls()`，而 `detectControls` 的 `timeoutMs` 只是兼容参数（真实超时是原生层
     * 120s 看门狗），等于给纯展示逻辑留了一条能把单步预算顶穿的路径。
     */
    private suspend fun stepShotCapture(step: Int, action: AgentAction, verified: Boolean) {
        // 本方法只负责「留档展示」，与任务推进无关：任何失败都整段放弃，
        // 不能让展示链路的问题把人拖进任务异常终止
        tryOrNull("步骤留档失败") {
            // 本步没有截图（复用快照路径 / 未开启截图 / 端侧决策）时补抓一帧：
            // 抓帧只是 IPC + 解码（几十毫秒），比一次视觉推理便宜两个数量级。
            // 但调试页没打开时没人看这张图——不补抓，省掉每步一次全屏截图。
            val shot = store.stepShotScreenshot
                ?: if (store.debugPanelVisible) {
                    tryOrNull("截图失败") { com.phoneagent.device.screen.ScreenCapture.capture() }
                } else {
                    null
                }
            // 控件只在决策段真的识别过时才有；没有就只放原图，绝不为了画框补跑一次推理
            val controls = store.stepShotRegions
            val annotated = if (shot != null && !controls.isNullOrEmpty()) {
                com.phoneagent.device.vision.ControlFormat.drawBoxes(shot, controls)
            } else {
                null
            }
            _stepShot.value = StepShot(
                step = step,
                actionType = action.type,
                description = actionDescription(action, verified),
                verified = verified,
                screenshot = shot,
                annotatedScreenshot = annotated,
            )
        }
    }

    /** 将一步动作拼装成人类可读的执行说明（用 AI 的 reasoning/reason + 验证结果）；拼装逻辑下沉 VerifyRules */
    private fun actionDescription(action: AgentAction, verified: Boolean): String =
        VerifyRules.actionDescription(action, verified, EngineRules.actionLabel(action.type))

    /** 每步执行成功后，把该步摘要写入任务记忆（已验证有效的做法，供后续步骤复用） */
    private fun recordProgress(step: Int, action: AgentAction) {
        completedSteps++
        loopGuard.onProgress()
        val label = EngineRules.actionLabel(action.type)
        val reason = action.reasoning?.takeIf { it.isNotBlank() } ?: action.reason?.takeIf { it.isNotBlank() }
        val note = if (reason != null) "第${step}步: $label（$reason）" else "第${step}步: $label"
        // 写进任务记忆而不是易失的内存队列：记忆会落库并注入每轮决策，中途被压缩掉的历史也能找回来
        finalizer.mutateTaskMemory { it.withMethod(note).copy(completedSteps = completedSteps) }
    }

    /** 渲染任务记忆，注入每轮决策上下文（拼装规则下沉 [StepTexts]，可单测） */
    private fun taskMemoryText(): String =
        StepTexts.taskMemory(currentTaskMemory, completedSteps, totalPlannedSteps)

    /** 本任务已执行操作时间线（见 [StepTexts.opsTimeline]）：补上被对话窗口截掉的早期操作记忆 */
    private fun opsTimelineText(): String =
        StepTexts.opsTimeline(_executionHistory.value, currentTaskId, currentLang)

    /** 任务完成后，通过悬浮窗交互请用户确认是否保存为模板（不自动入库） */
    private fun requestConfirmSaveTemplate() {
        uiBridge.showFloatingInteraction(
            type = "savetemplate",
            title = "保存执行模板",
            content = "本次任务已完成，是否将步骤保存为模板，供下次复用？",
        )
    }

    /**
     * 用户在悬浮窗对"保存模板"确认的结果：
     * - save=true → 将该次任务的执行计划写入用户模板库（用户主动确认后才入库）
     * - save=false → 丢弃，不入库
     */
    fun confirmSaveTemplate(save: Boolean) {
        val task = pendingTemplateTask ?: return
        val plan = pendingTemplatePlan ?: return
        pendingTemplateTask = null
        pendingTemplatePlan = null
        // 应答后即隐藏"保存模板"交互面板
        uiBridge.clearFloatingQuery()
        if (!save) {
            // 用户选择不保存：直接显示完成动效
            Overlays.impl?.showDone(buildOutcome(TaskStatus.SUCCESS, "任务完成"))
            return
        }
        scope.launch {
            try {
                val id = "tpl_" + java.util.UUID.randomUUID().toString().take(8)
                com.phoneagent.data.store.TaskStore.upsertTemplate(
                    appContext,
                    com.phoneagent.data.store.TaskTemplate(
                        id = id, goal = task.take(120), plan = plan,
                        executionCount = 1, successCount = 1, failedStreak = 0, enabled = true,
                    ),
                )
                uiBridge.log(AgentLog.Level.INFO, "用户确认，模板已入库：$task")
                Overlays.impl?.showDone(buildOutcome(TaskStatus.SUCCESS, "任务完成且已保存模板"))
            } catch (e: Exception) {
                uiBridge.log(AgentLog.Level.WARN, "模板入库失败：${e.message}")
                Overlays.impl?.showDone(buildOutcome(TaskStatus.SUCCESS, "任务完成"))
            }
        }
    }


    private fun recordsIntoHistory(
        step: Int,
        action: AgentAction,
        verify: com.phoneagent.engine.execution.VerifyResult,
    ) {
        // 失败按交付状态分开计数：没送达 vs 送达未生效，对应"修通道"与"修策略"两种不同的修法
        telemetry.recordDelivery(verify.delivery)
        recordStep(
            step, action, VerifyRules.historyStatus(verify.delivery),
            verify.beforeFingerprint, verify.afterFingerprint, verify.reason, verify.elapsedMs,
        )
    }

    /**
     * 等待用户输入。
     *
     * 信箱是单槽缓冲（CONFLATED），且 [provideUserHint] / [dismissUser] 只在 [_needsUser] 为 true 时投递：
     * 用户抢在订阅之前输入的内容会被缓冲住，订阅一到就能取走，不会像原先 SharedFlow 那样被静默丢弃。
     */

    /**
     * 截图：副屏模式只读副屏（screencap -d），主屏模式读主屏。
     *
     * 副屏截图失败（实测 Android 16 的 screencap 只认物理屏）时**绝不回退主屏截图**：
     * 把主屏画面当成副屏发给模型，等于让模型对着另一个屏的画面算坐标，是假运行。
     * 这里如实返回 null 并写明原因，决策层改用副屏无障碍元素树。
     */
    private suspend fun captureScreenshot(): Bitmap? {
        if (virtualDisplayActive) {
            virtualDisplay?.screenshot()?.let { bytes ->
                val bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                if (bmp != null) return bmp
            }
            uiBridge.log(
                AgentLog.Level.WARN,
                "副屏截图不可用（${virtualDisplay?.lastScreenshotError ?: "原因未知"}）：" +
                    "本轮不带截图，只用副屏无障碍元素树决策",
            )
            return null
        }
        return com.phoneagent.device.screen.ScreenCapture.capture()
    }

    /**
     * 准备副屏：开关打开且 Shizuku 可用时创建模拟副屏。
     * 任何环节失败都返回 false（降级主屏），并在日志里留下可读原因。
     */
    private suspend fun prepareVirtualDisplay(settingsVal: AppSettings.Settings): Boolean {
        if (!settingsVal.virtualDisplayEnabled) return false
        val vd = virtualDisplay
        if (vd == null) {
            uiBridge.log(AgentLog.Level.WARN, "副屏模式需要 Shizuku 通道，当前不可用，已降级主屏模式")
            return false
        }
        return when (val r = vd.ensure()) {
            is com.phoneagent.device.screen.VirtualDisplayAgent.Outcome.Ok -> true
            is com.phoneagent.device.screen.VirtualDisplayAgent.Outcome.Fail -> {
                uiBridge.log(AgentLog.Level.WARN, "副屏创建失败，已降级主屏模式：${r.reason}")
                com.phoneagent.device.screen.VirtualDisplayAgent.lastDiagnostic
                    .takeIf { it.isNotBlank() }
                    ?.let { uiBridge.log(AgentLog.Level.INFO, "副屏诊断：$it") }
                false
            }
        }
    }

    /** 释放副屏（任务结束/停止时调用；未启用时无副作用） */
    private suspend fun releaseVirtualDisplay() {
        if (!virtualDisplayActive) return
        virtualDisplayActive = false
        runCatching { virtualDisplay?.destroy() }
    }

    private suspend fun observe(): ScreenSnapshot {
        // 副屏模式：先读副屏的无障碍树（跨屏窗口），再尝试副屏截图；两条都拿不到才降级主屏
        if (virtualDisplayActive) return observeVirtualDisplay()
        // 无障碍服务可能在任务执行中途被系统回收/关闭，此时读取元素树会抛异常；
        // 观察是每一步的起点，异常必须降级为「空快照」而不是终止任务
        val a11y = AgentAccessibilityService.instance
        if (a11y == null) {
            // 「只截图不读树」的直接证据：说明是会话没连上，而不是元素树被筛选条件清空
            uiBridge.log(
                AgentLog.Level.WARN,
                "无障碍会话未连接：" +
                    (com.phoneagent.device.provider.ProviderManager.lastError.value
                        ?: "服务组件未绑定或无障碍服务未开启") + "，本轮只能靠截图",
            )
        }
        val snapshot = tryOrNull("读取无障碍元素树失败") {
            // 挂起版：observe() 本身是 suspend，阻塞版会在 runBlocking 里占死一个 Default 线程
            a11y?.captureScreenAsync()
        } ?: ScreenSnapshot(
            missingAccessibility = true,
            // 无障碍不可用时也填充真实屏幕尺寸（供 ShellCommands 比例坐标换算）
            screenWidth = contextInjector.screenWidth(),
            screenHeight = contextInjector.screenHeight(),
        )
        _state.value = _state.value.copy(
            hasAccessibility = AgentAccessibilityService.instance != null,
            hasScreenshot = com.phoneagent.device.screen.ScreenCapture.available(),
        )
        return snapshot
    }

    /**
     * 副屏观察：无障碍树优先，截图兜底，两者都不行才降级主屏。
     *
     * 铁律（用户裁定）：不拿主屏截图冒充副屏画面。副屏读不到树时明确标注"走树/无截图"，
     * 降级时必须把原因写进日志（界面事件流会显示同一句）。
     */
    private suspend fun observeVirtualDisplay(): ScreenSnapshot {
        val vd = virtualDisplay
        val displayId = vd?.displayId
        if (vd == null || displayId == null) {
            return degradeVirtualDisplay("副屏代理或 displayId 丢失（创建阶段异常）")
        }
        val a11y = AgentAccessibilityService.instance
        val tree = if (a11y == null) {
            null
        } else {
            tryOrNull("读取副屏元素树失败") { a11y.captureScreenOnDisplay(displayId) }
        }
        val stats = a11y?.lastTreeStats ?: "未连接无障碍会话"
        if (tree != null && tree.elements.isNotEmpty()) {
            val shot = vd.screenshot()
            if (shot == null) {
                uiBridge.log(
                    AgentLog.Level.INFO,
                    "副屏截图不可用（${vd.lastScreenshotError ?: "原因未知"}），本轮按无障碍树观察（$stats）",
                )
            }
            return tree.copy(
                screenWidth = if (tree.screenWidth > 0) tree.screenWidth else com.phoneagent.device.screen.VirtualDisplayAgent.WIDTH,
                screenHeight = if (tree.screenHeight > 0) tree.screenHeight else com.phoneagent.device.screen.VirtualDisplayAgent.HEIGHT,
                hasScreenshot = shot != null,
            )
        }
        // 树读不到：副屏截图是第二条路（能拿到就仍算副屏观察，只是没有元素树）
        val shot = vd.screenshot()
        if (shot != null) {
            return ScreenSnapshot(
                packageName = null,
                missingAccessibility = true,
                screenWidth = com.phoneagent.device.screen.VirtualDisplayAgent.WIDTH,
                screenHeight = com.phoneagent.device.screen.VirtualDisplayAgent.HEIGHT,
                hasScreenshot = true,
            )
        }
        return degradeVirtualDisplay(
            "副屏无障碍树不可用（$stats），" +
                "副屏截图也不可用（${vd.lastScreenshotError ?: "原因未知"}）",
        )
    }

    /**
     * 副屏两条观察路径都失败时降级主屏：释放副屏、复位开关、写清原因，然后返回主屏观察结果。
     * 降级是"明示"的——日志与界面事件流都会出现同一句原因，不再静默换屏。
     */
    private suspend fun degradeVirtualDisplay(reason: String): ScreenSnapshot {
        abandonVirtualDisplay(reason)
        return observe()
    }

    /**
     * 把本任务从副屏降级到主屏，并把原因留在状态里（不立即重新观察）。
     *
     * 观察全失败与「启动落点不符」两条路径共用：`destroy(reason)` 会发布
     * [com.phoneagent.device.screen.VirtualDisplayStatus.Degraded]，设置页不会再回到「已就绪」。
     */
    private suspend fun abandonVirtualDisplay(reason: String) {
        if (!virtualDisplayActive) return
        virtualDisplayActive = false
        runCatching { virtualDisplay?.destroy(reason) }
        uiBridge.log(
            AgentLog.Level.WARN,
            "副屏不可用，已降级主屏模式（后续步骤在主屏执行）：$reason",
        )
        uiBridge.pushFloating("副屏不可用，已降级主屏", "OBSERVING")
    }

    // ---- 上下文注入已收口到 context/ContextInjector（重构批次 6），以下为转发 ----


    // 真实屏幕尺寸（不依赖无障碍服务）：直接问 WindowManager，取数细节见 [DeviceFacts]



    /** 累计前台应用出现次数（同一任务内），供经验规则推断作用域；本 App 自己不计入 */




    // ---- 任务路由（Superagent 融合 Phase 4）：普通对话 / 原操控链路 ----

    /**
     * 纯对话直答：跳过感知循环，主模型一次问答完成。回答写入对话区，并按现有
     * 「上一问一答」承接机制留档（[rememberChatTurn]）。不适用「≥3 步」完成判定。
     * 系统提示走 [AgentPrompts.chatSystem]：直答端侧不解析意图、回答原样展示，
     * 操控链路的铁律/意图表/动作模式/技能表一概不注入（注入了会把直答模型带偏
     * 去输出意图 JSON 而不是回答本身），只保留身份与直答规则。
     * TODO(Superagent Phase 5+): 换成主模型流式输出，把 token 增量实时推进对话区。
     */
    private suspend fun chatDirectAnswer(task: String): String {
        chatStopRequested = false
        // 提问先上屏：回答要等模型回来（数秒），先把用户那句话放成气泡，
        // 否则合并形态下提交完会退回空态，看起来像什么都没发生
        val turnId = beginChatTurn(task)
        var answer = ""
        try {
            val settingsVal = settings.settings.first()
            val lang = runCatching { PromptLang.valueOf(settingsVal.promptLanguage) }.getOrDefault(PromptLang.CN)
            val system = AgentPrompts.chatSystem(lang, settingsVal.systemPrompt)
            answer = aiClient.chat(
                baseUrl = settingsVal.apiBaseUrl,
                apiKey = settingsVal.apiKey,
                model = settingsVal.model,
                messages = listOf(
                    ChatMessageDto(role = "system", content = listOf(ContentPart(type = "text", text = system))),
                    ChatMessageDto(role = "user", content = listOf(ContentPart(type = "text", text = task))),
                ),
                temperature = CHAT_TEMPERATURE,
                protocol = protocolOf(settingsVal.apiBaseUrl, settingsVal),
            ).getOrElse { "抱歉，这次没有答上来（${it.message ?: "网络或模型异常"}）。请稍后再试。" }
            uiBridge.addConversation("assistant", answer)
            rememberChatTurn(task, answer)
            AgentStatusStore.update(AgentStatusStore.Snapshot(task = task, status = answer.take(80)))
            uiBridge.log(AgentLog.Level.INFO, "对话直答完成")
        } finally {
            // 合并形态：对话页被并入 Agent 页后，这一问一答要靠时间线气泡留在原地。
            // 停止/取消也要收尾，否则气泡会永远停在「正在回答」
            finishChatTurn(turnId, answer)
        }
        return answer
    }

    /** 当前是否「合并为一个 Agent」的工作台形态（设置缺省即合并：三个能力必须合起来） */
    private fun unifiedSurface(): Boolean =
        AgentSurface.normalize(latestSettings?.agentSurface) == AgentSurface.UNIFIED

    /** 提问先上屏：记下本条问题（回答留空，界面显示「正在回答」），返回用于回填回答的 id */
    private fun beginChatTurn(question: String): Long {
        val id = store.chatTurnSeq.incrementAndGet()
        val ev = com.phoneagent.engine.runtime.ChatTurnEvent(
            id = id,
            at = System.currentTimeMillis(),
            question = question.trim().take(200),
            answer = "",
        )
        store.chatTurns.value = (store.chatTurns.value + ev).takeLast(MAX_CHAT_TURNS)
        return id
    }

    /** 回答回填到同一条问答里（保持问答成组，不在时间线上另起一条） */
    private fun finishChatTurn(id: Long, answer: String) {
        val text = answer.ifBlank { "（已停止）" }
        store.chatTurns.value = store.chatTurns.value.map { if (it.id == id) it.copy(answer = text) else it }
    }

    /**
     * 云端意图判定（合并形态的唯一判定点）。
     * 失败 / 拿不到明确结果一律降级为 [TaskIntent.AGENT]：操控链路能力最完整，判错也还能补救。
     */
    // 分派函数多处早退以保证可读性，此处按规则豁免
    @Suppress("ReturnCount")
    private suspend fun classifyIntent(task: String): TaskIntent {
        intentCache[task]?.let { return it }
        val settingsVal = runCatching { settings.settings.first() }.getOrNull() ?: return TaskIntent.AGENT
        val lang = runCatching { PromptLang.valueOf(settingsVal.promptLanguage) }.getOrDefault(PromptLang.CN)
        val raw = runCatching {
            aiClient.chat(
                baseUrl = settingsVal.apiBaseUrl,
                apiKey = settingsVal.apiKey,
                model = settingsVal.model,
                messages = listOf(
                    ChatMessageDto(
                        role = "system",
                        content = listOf(ContentPart(type = "text", text = IntentRouter.systemPrompt(lang))),
                    ),
                    ChatMessageDto(
                        role = "user",
                        content = listOf(ContentPart(type = "text", text = task)),
                    ),
                ),
                // 分流只要一个分类结果：温度 0 让它稳定，不需要任何发挥
                temperature = 0.0,
                protocol = protocolOf(settingsVal.apiBaseUrl, settingsVal),
            ).getOrNull()
        }.getOrNull()
        val parsed = raw?.let(IntentRouter::parse)
        if (parsed == null) {
            uiBridge.log(AgentLog.Level.WARN, "意图判定未得到明确结果，按手机操控任务处理：${raw?.take(60).orEmpty()}")
            return TaskIntent.AGENT
        }
        if (intentCache.size >= MAX_INTENT_CACHE) intentCache.clear()
        intentCache[task] = parsed
        uiBridge.log(AgentLog.Level.INFO, "意图判定：${IntentRouter.label(parsed)}")
        return parsed
    }

    /**
     * 合并形态的两形态路由：在任务进入执行体前判定一次。
     * - Chat：主模型直答一步完成；
     * - Agent：走原 runTask 链路，行为不变。
     *
     * 编码不在本链路里：它是独立入口（Coding 页直接驱动编码 agent）。
     * 判定交给云端（[classifyIntent]）而不是端侧词表：词表只认字面词，
     * 分不清「帮我把这段代码解释一下」该答还是该动手。两种处置共用同一套执行体，
     * 所以这里只决定「进哪条」，不改变任何一条的内部行为。
     *
     * [chatOnly] 为「对话页提交」标记：置位时**不做判定**、直接给 Chat 决策。
     * 对话页里发一句话是聊天，不该因为判定成操控就滑进执行链路。
     */
    private suspend fun routeTask(task: String, chatOnly: Boolean = false): RouteDecision {
        if (chatOnly) return chatRoute(task)
        return when (classifyIntent(task)) {
            TaskIntent.CHAT -> chatRoute(task)
            TaskIntent.AGENT -> RouteDecision.Agent
        }
    }

    /** 纯对话决策：主模型直答一步完成；收尾按停止旗标补「已停止」状态，并留一份完成记录供控制 API 收尾 */
    private fun chatRoute(task: String) = RouteDecision.Chat {
        var answer = ""
        try {
            answer = chatDirectAnswer(task)
        } finally {
            if (chatStopRequested) {
                AgentStatusStore.update(AgentStatusStore.Snapshot(task = task, status = "已停止", done = true))
            }
            // 不走 state / lastOutcome（避免界面多出终态卡），单独写完成记录（见 lastChatCompletion 说明）
            _lastChatCompletion.value = ChatCompletion(
                task = task,
                answer = answer,
                aborted = chatStopRequested,
                atMillis = System.currentTimeMillis(),
            )
        }
    }
}

/**
 * 待执行任务队列（线程安全）。
 *
 * 入队来自主线程（用户在界面提交任务），出队来自队列协程（Dispatchers.Default 调度器）。
 * 原先 AgentEngine 直接对 `MutableStateFlow.value` 做「读—改—写」，而读改写在并发时
 * 会互相覆盖，任务就此丢失；这里用一把锁把入队 / 出队 / 判空收敛为原子操作。
 */
/**
 * 解析某次调用应使用的 API 协议档位：按 baseUrl 在模型库端点表里查 protocol 字段
 * （用户在模型库编辑端点时选定），查不到（脏 URL / 端点已删）回落 OpenAI 兼容。
 */
internal fun protocolOf(baseUrl: String, settings: AppSettings.Settings): ApiProtocol =
    settings.endpoints.firstOrNull { it.id == ModelCatalogCodec.endpointId(baseUrl) }
        ?.let { ApiProtocol.fromId(it.protocol) }
        ?: ApiProtocol.OPENAI

/** 队列项：任务文本 + 是否来自对话页（对话页提交只作答、不进执行体，见 [TaskLifecycle.start]） */
internal data class PendingTask(val text: String, val chatOnly: Boolean)

internal class PendingTaskQueue {
    private val lock = Any()
    private val _items = MutableStateFlow<List<String>>(emptyList())

    /** 与 [_items] 一一对应的「对话页提交」标记：与队列内容在同一把锁内增删，下标始终对齐 */
    private val chatOnlyFlags = ArrayList<Boolean>()

    /** 队列快照（供界面展示，只读） */
    val items: StateFlow<List<String>> get() = _items.asStateFlow()

    /** 追加一个待执行任务；[chatOnly] 语义见 [TaskLifecycle.start] */
    fun enqueue(task: String, chatOnly: Boolean = false) {
        synchronized(lock) {
            _items.value = _items.value + task
            chatOnlyFlags += chatOnly
        }
    }

    /** 取出队首任务（连同其队列标记）；队列为空返回 null */
    fun poll(): PendingTask? = synchronized(lock) {
        val cur = _items.value
        if (cur.isEmpty()) null else {
            _items.value = cur.drop(1)
            PendingTask(cur.first(), chatOnlyFlags.removeAt(0))
        }
    }

    /** 是否还有待执行任务 */
    fun isNotEmpty(): Boolean = synchronized(lock) { _items.value.isNotEmpty() }
}

internal fun ActionExecutor.Result.isSuccess(): Boolean = this is ActionExecutor.Result.Success

/**
 * 参数补全轮的可采纳判据：只允许补参数，不允许换意图。
 *
 * 补全请求只是"你漏了字段，补上再发一遍"，不是重新决策的许可。AI 若在这一轮改主意，
 * 端侧就会执行一条与用户要求不同的动作，而时间线记录的仍是原意图——执行的东西和
 * 记录的东西不是一件事，用户看到的过程也就不是真实过程。换意图一律丢弃并按失败处理，
 * 让主循环重新决策（那里有时间线和用户要求的完整上下文）。
 *
 * @return null = 可以采纳这次补全；非 null = 拒绝原因
 */
internal fun paramRefillRejection(original: AgentIntent, refilled: AgentIntent): String? =
    if (refilled.intent == original.intent) {
        null
    } else {
        "AI 补全参数时把意图从「${original.intent}」换成了「${refilled.intent}」：" +
            "补全轮只能补参数，已丢弃这次改写，不执行与用户要求不同的动作。"
    }

/** 纯对话直答的采样温度（Superagent 融合 Phase 4）：略低于决策温度，稳定输出自然语言回答 */
private const val CHAT_TEMPERATURE = 0.3

/** 合并形态时间线保留的对话问答条数（本对话内滚动保存，新建对话即清空） */
private const val MAX_CHAT_TURNS = 20

/** 意图判定缓存容量：同一句话复用判定，超出即整表清空（判定本身很轻，不值得做成 LRU） */
private const val MAX_INTENT_CACHE = 32

/**
 * AI "对用户说话"的一条记录（引擎内存态），供 Agent 页在任务流里出对话气泡。
 * [id] 为任务内自增序号，用作列表 key（不能用内容哈希，AI 重复说同一句话会撞 key）。
 */
data class SayEvent(
    val id: Long,
    val text: String,
    val runKey: String,
    val step: Int,
    val createdAt: Long = System.currentTimeMillis(),
)

/**
 * 一次纯对话直答的完成记录（见 [AgentEngine.lastChatCompletion]）。
 *
 * [aborted] 为 true 表示被用户停止；[answer] 为空白且未停止表示这次直答没有产出内容。
 */
data class ChatCompletion(
    val task: String,
    val answer: String,
    val aborted: Boolean,
    val atMillis: Long,
)

/**
 * AI 澄清歧义 → 用户选择 的一次往来（引擎内存态）。
 * 供 Agent 页在任务流里成组保留「问题 + 选择」，并在重规划时把两者一起注入上下文。
 */
data class ClarifyAnswered(
    val id: Long,
    val question: String,
    val answer: String,
)

/** 规划流程阶段 */
sealed class PlanPhase {
    /** 空闲，未开始规划 */
    data object Idle : PlanPhase()
    /** 正在向 AI 请求规划 */
    data object Planning : PlanPhase()
    /** 需要用户澄清歧义 */
    data class Clarifying(val clarification: Clarification) : PlanPhase()
    /** 计划已生成，等待用户批准 */
    data class AwaitingApproval(val plan: TaskPlan) : PlanPhase()
    /**
     * 纯对话：不需要操作手机，AI 直接用一句话回答。
     * 这一阶段不请求批准、不进入执行，回答直接作为一条消息呈现（见 [settlePlanPhase]）。
     */
    data class Reply(val text: String) : PlanPhase()
    /** 已批准，开始执行 */
    data class Approved(val plan: TaskPlan?) : PlanPhase()
    /** 规划失败 */
    data class Error(val message: String) : PlanPhase()
}

// 视觉/思考模型配置已提为 internal 顶层类（见 DecisionModels.kt，重构批次 4）
