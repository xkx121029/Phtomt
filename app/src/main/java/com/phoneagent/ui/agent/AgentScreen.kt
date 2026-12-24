package com.phoneagent.ui.agent

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import com.phoneagent.core.ai.ModelRole
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.phoneagent.domain.model.AgentState
import com.phoneagent.data.prefs.OverlayDisplaySettings
import com.phoneagent.domain.model.ClarificationOption
import com.phoneagent.engine.PlanPhase
import com.phoneagent.ui.MainViewModel
import com.phoneagent.ui.components.GlassHeaderScaffold
import com.phoneagent.ui.components.GlassSurface
import com.phoneagent.ui.components.GlassSurfaceStyle
import com.phoneagent.ui.components.LocalIsLandscape
import com.phoneagent.ui.components.LocalNavClearance
import com.phoneagent.ui.components.LocalHeaderContentPad
import com.phoneagent.ui.components.PressableScale
import com.phoneagent.ui.components.animateListItem
import com.phoneagent.ui.components.contentColumn
import com.phoneagent.ui.icons.AppIcons
import com.phoneagent.ui.model.PermissionKind
import com.phoneagent.ui.theme.AppRadii
import com.phoneagent.ui.theme.AppSpacing
import com.phoneagent.ui.theme.AppTheme
import com.phoneagent.ui.theme.DurationFast
import com.phoneagent.ui.theme.DurationNormal
import com.phoneagent.ui.workbench.rememberConversationSummaryText
import com.phoneagent.ui.theme.EaseOut
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 底部输入区玻璃板距屏幕左右的外边距。
 * 面板里的内容还要再让出 [AgentGlassInnerPad]——这段外边距只管"面板离屏幕多远"，
 * 面板边框与内容之间得有自己的一圈呼吸感，不能靠它充数。
 *
 * 顶部那块玻璃板不再用这个常量：它的外边距随吸顶进度收放（贴顶 0、离顶 12dp），
 * 固定在顶部会与"贴顶通栏"的形态打架。
 */
internal val AgentGlassInset = AppSpacing.Md

/**
 * 底部玻璃板内层内容的左右留白，与 [AgentComposer] 自己的上下留白同为 [AppSpacing.Md]：
 * 内层输入框距面板边框 12dp，面板四周的"壁厚"才均匀。
 *
 * 原先取 [AppSpacing.Lg] - [AgentGlassInset] = 4dp（想把面板退进去的那 16dp 补回来），
 * 结果是「审核 AI」首字和输入框左边框一起贴在面板边线上——等于没有留白，
 * 而同一个容器的上下留白却是 12dp，横竖不对称。
 */
internal val AgentGlassInnerPad = AppSpacing.Md

/**
 * 页面壳层归属。
 *
 * - [STANDARD]：本页自带玻璃页眉与底部毛玻璃输入板（经典首页与 Agent Tab）。
 * - [SHELL]：顶栏由外层壳层（工作台）绘制，本页只留任务流与输入面——
 *   输入面直接落在页面上、不再套玻璃板，抽屉开合交给外层持有。
 */
enum class AgentChrome { STANDARD, SHELL }

/**
 * Agent 页：固定的顶栏 + 输入区夹着一条可滚动的任务流。
 *
 * 数据全部来自引擎已有状态（traces / executionHistory / AgentState / PlanPhase / planStream），
 * 由 [AgentTimelineMapper] 纯函数合成列表项——**不渲染 AgentEngine.conversation**，
 * 那里 user 角色存的是发给模型的完整决策 prompt。
 */
@Composable
// 参数已按职责分组，合并成参数对象会牵动较多调用方，此处按规则豁免
@Suppress("LongParameterList", "LongMethod", "CyclomaticComplexMethod")
fun AgentScreen(
    vm: MainViewModel,
    modifier: Modifier = Modifier,
    /** 打开全屏记忆页（原底部「记忆」Tab 已并入 Agent 页） */
    onOpenMemory: () -> Unit = {},
    /** 全屏阅读 AI 生成的内容（任务流里的文档卡片只能限高内滚，通读要走整屏） */
    onOpenDocFullscreen: () -> Unit = {},
    /** 打开设置页（失败卡「去配置」出口） */
    onOpenSettings: () -> Unit = {},
    /** 任务抽屉开合变化：抽屉是盖住整页的，打开时外层要让悬浮导航栏让位，别浮在抽屉上 */
    onDrawerOpenChange: (Boolean) -> Unit = {},
    /** 页面壳层：见 [AgentChrome] */
    chrome: AgentChrome = AgentChrome.STANDARD,
    /** 壳层顶栏的抽屉开合状态；null 时由本页自己持有 */
    drawerOpenState: Boolean? = null,
) {
    val agent by vm.agentState.collectAsStateWithLifecycle()
    val queue by vm.taskQueue.collectAsStateWithLifecycle()
    val needsUser by vm.needsUser.collectAsStateWithLifecycle()
    val paused by vm.paused.collectAsStateWithLifecycle()
    val pendingShellCommand by vm.pendingShellCommand.collectAsStateWithLifecycle()
    val a11yEnabled by vm.a11yEnabled.collectAsStateWithLifecycle()
    val planPhase by vm.planPhase.collectAsStateWithLifecycle()
    val traces by vm.traces.collectAsStateWithLifecycle()
    val history by vm.executionHistory.collectAsStateWithLifecycle()
    val settings by vm.settingsFlow.collectAsStateWithLifecycle()
    // 「先规划执行计划」与浮层显示同库存放（overlay_display 独立 prefs）：
    // 引擎在任务启动时读同一个键，UI 这里只负责写入与即时反映状态
    val context = LocalContext.current
    var planBeforeAct by remember { mutableStateOf(OverlayDisplaySettings.planBeforeAct(context)) }
    val doc by vm.docResult.collectAsStateWithLifecycle()
    val memoryEvents by vm.memoryEvents.collectAsStateWithLifecycle()
    val sayEvents by vm.sayEvents.collectAsStateWithLifecycle()
    val clarifyEvents by vm.clarifyEvents.collectAsStateWithLifecycle()
    // 合并形态下「对话」的产出也落在同一条时间线上：问答成对气泡
    val chatTurns by vm.chatTurns.collectAsStateWithLifecycle()
    val sessions by vm.taskSessions.collectAsStateWithLifecycle()
    val conversationStart by vm.conversationStart.collectAsStateWithLifecycle()
    // 最近一次任务的终态：引擎收尾会把 phase 落回 IDLE，失败/停止因此只从这里取得到
    val lastOutcome by vm.lastOutcome.collectAsStateWithLifecycle()
    val screenshotActive by vm.screenshotActive.collectAsStateWithLifecycle()
    // 不可逆动作确认门：引擎挂起等待放行时非空，任务流末尾插一张确认卡
    val pendingConfirm = vm.pendingActionConfirmation.collectAsStateWithLifecycle().value
    // 实时视图只铺开本对话（起点之后）的执行痕迹：新建对话后主区域因此是干净的。
    // 回看历史任务时由 AgentTimelineMapper 按 taskId 精确取，不受这里影响。
    val liveTraces = remember(traces, conversationStart) { traces.filter { it.taskId >= conversationStart } }

    var draft by rememberSaveable { mutableStateOf("") }
    // 空闲时用户预先勾选的「漫游模式」；一旦起跑，真实形态以引擎状态为准
    var roamRequested by rememberSaveable { mutableStateOf(false) }
    val roaming = agent.roaming || roamRequested
    LaunchedEffect(agent.isRunning, agent.roaming) {
        // 停止 / 结束后取消预选，避免下一次普通任务被上一次的漫游勾选带偏
        if (!agent.isRunning && !agent.roaming) roamRequested = false
    }
    // 用户本轮是否已经明确选了「截图模式」：选了就不再反复追问，但这条选择只在本次会话内有效
    var screenshotModeChosen by rememberSaveable { mutableStateOf(false) }
    // 发送前预检拦下的待发任务：用户做完「开启无障碍 / 仍然尝试」的选择后才真正起跑
    var preflightTask by remember { mutableStateOf<PreflightRequest?>(null) }
    // 协助浮层独立的输入草稿：与主输入框分开，避免两边共用同一份文本互相串扰
    // （在浮层里打一半的字，不该出现在主输入框；提交/关闭也只清自己的那份）
    var assistDraft by rememberSaveable { mutableStateOf("") }
    var submittedTask by rememberSaveable { mutableStateOf("") }
    var previewVisible by rememberSaveable { mutableStateOf(false) }
    var internalDrawerOpen by remember { mutableStateOf(false) }
    // 壳层模式（工作台）里抽屉由外层顶栏的汉堡按钮控制，状态也放在外层；
    // 经典模式仍由本页自己持有。两种模式都通过 onDrawerOpenChange 通知外层导航让位。
    val drawerOpen = drawerOpenState ?: internalDrawerOpen
    fun setDrawerOpen(open: Boolean) {
        internalDrawerOpen = open
        onDrawerOpenChange(open)
    }
    // 离开本页时（组合被回收）必须复位，否则导航栏会一直藏着。
    DisposableEffect(Unit) { onDispose { onDrawerOpenChange(false) } }
    // 侧边栏里选中的任务；-1 = 跟随实时（最新一次执行 + 正在进行的规划）。
    // 新建任务时一律复位到这里，保证「新建任务打开的是新任务」而不是接着看旧的。
    var selectedTaskId by rememberSaveable { mutableStateOf(-1L) }

    val viewingTaskId = selectedTaskId.takeIf { it > 0 }
    val archivedSession = viewingTaskId?.let { id -> sessions.firstOrNull { it.taskId == id } }

    val focusRequester = remember { FocusRequester() }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val fold = remember { LiveStatusFold() }

    // planStream 每个 delta 都会变，节流到 150ms 再重算整条列表（否则流式 markdown 会被反复重解析）
    var planText by remember { mutableStateOf("") }
    // 决策流式回显同理节流：逐字更新会让 LazyColumn 每字重建一次
    var decisionText by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        while (true) {
            planText = vm.planStream.value
            decisionText = vm.decisionStream.value
            delay(150)
        }
    }

    val items = remember(
        submittedTask, agent, planPhase, planText, decisionText, traces, history,
        queue, needsUser, a11yEnabled, fold, doc, memoryEvents, sayEvents, clarifyEvents,
        chatTurns,
        selectedTaskId, archivedSession,
        conversationStart,
        lastOutcome, settings.configProblem,
    ) {
        AgentTimelineMapper.build(
            submittedTask = submittedTask,
            state = agent,
            planPhase = planPhase,
            planText = planText,
            traces = traces,
            history = history,
            queue = queue,
            needsUser = needsUser,
            needsUserReason = if (needsUser) agent.message else "",
            a11yEnabled = a11yEnabled,
            fold = fold,
            doc = doc,
            decisionStream = decisionText,
            memoryEvents = memoryEvents,
            sayEvents = sayEvents,
            clarifyEvents = clarifyEvents,
            chatTurns = chatTurns,
            focusTaskId = viewingTaskId,
            archived = archivedSession,
            conversationStart = conversationStart,
            lastOutcome = lastOutcome,
            configProblem = settings.configProblem,
        )
    }

    val mode = when {
        needsUser -> ComposerMode.GUIDE_AGENT
        planPhase is PlanPhase.Clarifying -> ComposerMode.ANSWER_CLARIFY
        planPhase is PlanPhase.Planning -> ComposerMode.LOCKED
        // 待批准的步骤清单与「批准并开始 / 取消」都搬进输入栏，任务流里不再出卡片
        planPhase is PlanPhase.AwaitingApproval -> ComposerMode.PLAN_APPROVAL
        agent.isRunning && roaming -> ComposerMode.ROAM_FOLLOW_UP
        agent.isRunning -> ComposerMode.QUEUE_FOLLOW_UP
        else -> ComposerMode.NEW_TASK
    }
    val lockHint = when (planPhase) {
        is PlanPhase.Planning -> "AI 正在规划，请稍候…"
        else -> "请稍候…"
    }

    // 「起跑」只留一个入口：输入栏发送与预检确认都走这里，
    // 否则两条路径迟早会在「重置哪些状态」上走岔
    fun submitTask(text: String, submitMode: ComposerMode) {
        when (submitMode) {
            ComposerMode.NEW_TASK -> {
                submittedTask = text
                // 新任务一律切回实时视图：主区域打开新任务，旧任务退到侧边栏
                selectedTaskId = -1L
                // 漫游没有终点，不经过"先出计划"：计划天然带完成判据，会把漫游拉回一次性任务
                if (roamRequested) {
                    vm.startRoam(text)
                } else if (planBeforeAct) {
                    vm.startPlanning(text)
                } else {
                    vm.startAgent(text)
                }
            }

            // 漫游中发送 = 立刻追加指令，下步生效，不排队等本回合结束
            ComposerMode.ROAM_FOLLOW_UP -> vm.submitRoamInstruction(text)
            ComposerMode.QUEUE_FOLLOW_UP -> vm.startAgent(text)
            ComposerMode.ANSWER_CLARIFY ->
                vm.answerClarification(ClarificationOption(id = "manual", label = text))

            ComposerMode.GUIDE_AGENT -> vm.provideUserHint(text)
            ComposerMode.LOCKED, ComposerMode.PLAN_APPROVAL -> Unit
        }
    }

    // 当前是否有待用户处理的交互（协助）：有就让底部浮层顶上来。
    // 澄清不走这里——提问与选项已经由输入栏承载，浮层再浮一次就是第三个入口
    val clarifyPhase = planPhase as? PlanPhase.Clarifying
    val assist = when {
        // 自由模式的首次自写命令确认：与「协助」互不影响（各自独立信箱），
        // 但确认是"卡住任务"的一环，优先展示，避免用户先看到协助面板而漏掉确认
        pendingShellCommand != null -> AssistSpec(
            title = "确认执行命令",
            message = "AI 在自由模式下写了一条命令，需要你确认后才会真正执行（批准后本次任务内不再询问）：\n${pendingShellCommand}",
            options = listOf(
                ClarificationOption(id = "approve", label = "批准执行", description = "本任务内不再询问"),
                ClarificationOption(id = "reject", label = "拒绝", description = "AI 会换一种做法继续"),
            ),
            allowManualHandle = false,
            isShellApproval = true,
        )
        needsUser -> AssistSpec(
            title = "需要你的协助",
            message = agent.message,
            options = emptyList(),
            allowManualHandle = true,
        )
        else -> null
    }
    // 退场动画期间 assist 已经变成 null，缓存最后一次内容，避免面板先空掉再滑走
    var shownAssist by remember { mutableStateOf(assist) }
    LaunchedEffect(assist) { if (assist != null) shownAssist = assist }

    // 任务流为空（无任何执行痕迹）时展示起步空态；回看历史任务时不摆空态。
    // 终态卡（失败 / 停止 / 完成）本身就是内容：任务结束不等于「什么都没发生过」。
    // 这也是「旧标题 + 空态」那组自相矛盾画面的修法——只要这次对话有结论卡，就不摆空态。
    val hasResultCard = items.any { it is AgentTimelineItem.Terminal || it is AgentTimelineItem.Done }
    val showEmpty = viewingTaskId == null && !agent.isRunning && !needsUser && !hasResultCard &&
        liveTraces.isEmpty() && queue.isEmpty() && planPhase is PlanPhase.Idle && doc == null &&
        chatTurns.isEmpty()
    // 规划期的新任务还没有会话记录，单独交给侧边栏置顶展示（纯对话也已产出一句回答，同样算本轮任务）
    val planningTitle = submittedTask.takeIf {
        it.isNotBlank() && (planPhase is PlanPhase.Planning || planPhase is PlanPhase.Clarifying ||
            planPhase is PlanPhase.AwaitingApproval || planPhase is PlanPhase.Reply)
    }

    val latestRunKey = liveTraces.maxOfOrNull { it.taskId }?.let { "r$it" }
    // 工具调用已按"连续若干步"收成工具链，这里摊平回来取最新一次任务的步
    val latestSteps = items.filterIsInstance<AgentTimelineItem.ToolChain>()
        .filter { it.runKey == latestRunKey }
        .flatMap { it.steps }
    val plannedSteps = (planPhase as? PlanPhase.Approved)?.plan?.steps?.size ?: 0
    // agent 的步数/错误相位都是跨对话留存的：不属于本对话时一律不展示，
    // 否则新建对话后的第一条消息就会带出上一段对话的进度轨与错误条
    val stateInConversation = agent.isRunning || agent.startedAtMillis >= conversationStart
    val stepsInConversation = if (stateInConversation) agent.stepCount else 0
    val totalSteps = maxOf(plannedSteps, stepsInConversation, latestSteps.size)
    // 进度轨只在实时视图出现：历史任务回放时的"当前步"没有意义，摆一条会误导
    val railVisible = viewingTaskId == null && !showEmpty && totalSteps >= 2
    val confidence = latestSteps.lastOrNull()?.confidence
        ?: (planPhase as? PlanPhase.Approved)?.plan?.confidence
    val showStrip = agent.isRunning || needsUser ||
        (agent.phase == AgentState.Phase.ERROR && stateInConversation) ||
        // 规划期也给状态条：这是用户唯一看得到「正在规划」并可取消的地方
        planPhase is PlanPhase.Planning

    val stepIndexMap = remember(items) {
        // 一条工具链承载多步：链内任意一步都定位到链所在的那一行
        buildMap {
            items.forEachIndexed { index, item ->
                (item as? AgentTimelineItem.ToolChain)?.steps?.forEach { put(it.step, index) }
            }
        }
    }
    // 运行中拖动会与自动跟随打架，故只在停止时接管手势
    val onSeek: ((Int) -> Unit)? = if (agent.isRunning || stepIndexMap.isEmpty()) {
        null
    } else {
        { step -> stepIndexMap[step]?.let { index -> scope.launch { listState.scrollToItem(index) } } }
    }

    // 自动跟随：只在用户已在底部、且没有主动上滑时贴到最新
    val follow by remember { derivedStateOf { !listState.canScrollForward } }
    // 空态里已带无障碍引导文案，再把任务流的 Notice 摆在同一屏就是重复提示
    val visibleItems = if (showEmpty) {
        items.filterNot { it is AgentTimelineItem.Notice }
    } else {
        items
    }
    // LazyColumn 里排在任务流之前/之后固定条目的数量：滚动定位要把它算进去，
    // 否则壳层历史提示条会整体错位一行（跟随滚不到最新项、确认卡定位到上一项）
    val leadingItems = (if (chrome == AgentChrome.SHELL && viewingTaskId != null) 1 else 0) +
        (if (showEmpty) 1 else 0)
    LaunchedEffect(visibleItems.size, planText.length, decisionText.length, follow) {
        if (follow && visibleItems.isNotEmpty()) {
            listState.animateScrollToItem(leadingItems + visibleItems.lastIndex)
        }
    }
    // 确认卡出现时滚到卡片本身：这是引擎的阻塞态，不能让用户误以为 AI 没了动静
    LaunchedEffect(pendingConfirm != null) {
        if (pendingConfirm != null) {
            listState.animateScrollToItem(leadingItems + visibleItems.size)
        }
    }

    val density = LocalDensity.current
    // 底部输入区的实测高度回填成任务流的内边距，末项才不会被压在玻璃下面。
    // 页眉那块不必再自己量：它的净空由骨架下发的 PaddingValues 带进来。
    var dockHeight by remember { mutableIntStateOf(0) }

    // 顶栏与底部输入区都是浮在任务流之上的玻璃面，两者必须共用同一份毛玻璃取样源；
    // 整页交给统一的 GlassHeaderScaffold：它内部持有唯一的取样源、把页眉实测高度
    // 通过 PaddingValues 交给正文，并把底部浮层槽位与取样源一起递出来（dock）。
    // 这样"吸顶通栏 ↔ 离顶圆角浮板"的形态与其他主页面出自同一份实现，不再各写一套。
    //
    // 本页有单一的 LazyColumn（listState），直接传官网风格的绝对位置判定：
    // 不在首项或首项 offset 过 8px → 浮起胶囊。比内部 NestedScrollConnection 更稳
    // （不依赖手势方向约定，方向翻也不会反）。
    // 页眉：经典模式是本页自带的一条玻璃顶栏；壳层模式（工作台）由外层画顶栏，
    // 这里传 null，骨架不再绘制页眉、正文也不为页眉留净空。
    val workspaceHeader: (@Composable () -> Unit)? = if (chrome == AgentChrome.SHELL) {
        null
    } else {
        {
            AgentHeaderBar(
                summary = rememberConversationSummaryText(vm),
                onOpenTasks = { setDrawerOpen(true) },
                onOpenMemory = onOpenMemory,
            )

            // 回看历史任务时的提示条：明确当前主区域不是实时任务，并给一键回到当前任务的出口
            if (viewingTaskId != null) {
                HistoryViewBanner(
                    title = archivedSession?.title.orEmpty(),
                    onBack = { selectedTaskId = -1L },
                    modifier = Modifier.padding(
                        start = LocalHeaderContentPad.current,
                        end = LocalHeaderContentPad.current,
                        top = AppSpacing.Xs,
                    ),
                )
            }
        }
    }

    GlassHeaderScaffold(
        modifier = modifier,
        floating = { listState.firstVisibleItemIndex != 0 || listState.firstVisibleItemScrollOffset > 8 },
        header = workspaceHeader,
        content = { headerPad ->
            Box(modifier = Modifier.fillMaxSize()) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        // 侧栏已占住左侧空间（内容整体右移），这里只需常规呼吸；
                        // 底部条形态下导航是浮层，净空由 LocalNavClearance 垫在末尾
                        start = AppSpacing.Lg,
                        end = if (railVisible) 22.dp else AppSpacing.Lg,
                        // 页眉净空（含上缘外边距）由骨架下发；任务流再多让出 8dp 呼吸
                        top = headerPad.calculateTopPadding() + AppSpacing.Sm,
                        // 末项要能滚到输入区之上；输入区本身又浮在悬浮导航之上，
                        // 所以导航的净空也算进来，任务流才真正铺到屏幕底、从两层面板下穿过
                        bottom = with(density) { dockHeight.toDp() } +
                            AppSpacing.Lg +
                            LocalNavClearance.current.calculateBottomPadding(),
                    ),
                ) {
                    // 壳层模式下页眉不在了，历史回看提示改挂在任务流首项：
                    // 它仍然要在"当前看的不是实时任务"这件事上先开口，并给回实时的出口
                    if (chrome == AgentChrome.SHELL && viewingTaskId != null) {
                        item(key = "history-banner") {
                            HistoryViewBanner(
                                title = archivedSession?.title.orEmpty(),
                                onBack = { selectedTaskId = -1L },
                            )
                            Box(modifier = Modifier.padding(bottom = AgentItemSpacing))
                        }
                    }
                    if (showEmpty) {
                        item(key = "empty") {
                            AgentEmptyState(
                                a11yEnabled = a11yEnabled,
                                onPickSuggestion = { draft = it },
                                grid = chrome == AgentChrome.SHELL,
                                screenshotModeChosen = screenshotModeChosen,
                                onOpenPermissions = {
                                    vm.openPermissionSettings(context, PermissionKind.ACCESSIBILITY)
                                },
                                onOpenSettings = onOpenSettings,
                                onChooseScreenshotMode = { screenshotModeChosen = true },
                            )
                        }
                    }
                    itemsIndexed(items = visibleItems, key = { _, item -> item.key }) { index, item ->
                        Box(modifier = Modifier.animateListItem(index = index)) {
                            AgentTimelineItemView(
                                item = item,
                                vm = vm,
                                onOpenDocFullscreen = onOpenDocFullscreen,
                                onOpenSettings = onOpenSettings,
                                onOpenPermissions = {
                                    vm.openPermissionSettings(context, PermissionKind.ACCESSIBILITY)
                                },
                            )
                        }
                        Box(modifier = Modifier.padding(bottom = AgentItemSpacing))
                    }
                    // 待确认的不可逆动作卡：摆在任务流末尾，自动跟随会把它带到眼前；
                    // 是阻塞态（引擎在此挂起），回看历史任务时也照样显示，避免用户找不到出口
                    pendingConfirm?.let { confirm ->
                        item(key = "action-confirm") {
                            PendingActionConfirmCard(
                                summary = confirm.actionSummary,
                                reason = confirm.reason,
                                onConfirm = { vm.confirmPendingAction() },
                                onDeny = { vm.denyPendingAction() },
                            )
                        }
                    }
                }

                if (railVisible) {
                    AgentStepRail(
                        totalSteps = totalSteps,
                        completed = latestSteps.count { it.verified },
                        current = agent.stepCount.coerceIn(0, totalSteps),
                        onSeek = onSeek,
                        modifier = Modifier.align(Alignment.CenterEnd),
                    )
                }
            }
        },

        // 底部玻璃浮层：与页眉同一套形态——四角全圆的浮动卡片（只圆上面两角会在
        // 下沿留出一条硬边，与整页"浮起的面板"读法不一致）。imePadding 放在玻璃外层，
        // 键盘弹出时整块玻璃一起上移，而不是玻璃留在原地、内容从它下面钻出来。
        // 净空padding放在 onSizeChanged 之外，让 dockHeight 只反映玻璃本体高度，
        // 否则列表会按「玻璃 + 净空」再加一次净空，末项被顶得过高
        dock = { glass ->
            val dockModifier = Modifier
                // 宽屏下输入面与正文列等宽居中，不再整屏拉通
                .contentColumn()
                .align(Alignment.BottomCenter)
                .imePadding()
                .padding(
                    // 侧栏已占位，左右只留面板自身的外边距
                    start = AgentGlassInset,
                    end = AgentGlassInset,
                    bottom = LocalNavClearance.current.calculateBottomPadding(),
                )
                .onSizeChanged { dockHeight = it.height }

            val dockBody: @Composable () -> Unit = {
                // 横屏手机可用高度只有 411dp：两张转盘卡（约 72dp）会把任务流压没，
                // 这里直接不摆——模型与授权等级在设置页同样可改，输入面保持单行可操作。
                // 横竖屏统一读 LocalIsLandscape，不直读 LocalConfiguration
                val shortScreen = LocalIsLandscape.current
                Column(modifier = Modifier.fillMaxWidth()) {
                    AnimatedVisibility(
                        visible = showStrip,
                        // 与条目出现方向一致：由下向上
                        enter = fadeIn(tween(DurationNormal, easing = EaseOut)) +
                            slideInVertically(tween(DurationNormal, easing = EaseOut)) { it / 3 },
                        exit = fadeOut(tween(DurationNormal, easing = EaseOut)) +
                            slideOutVertically(tween(DurationNormal, easing = EaseOut)) { it / 3 },
                    ) {
                        AgentRunStatusStrip(
                            state = agent,
                            plannedSteps = plannedSteps,
                            confidence = confidence,
                            needsUser = needsUser,
                            previewVisible = previewVisible,
                            onTogglePreview = { previewVisible = !previewVisible },
                            paused = paused,
                            onTogglePause = { if (paused) vm.resumeAgent() else vm.pauseAgent() },
                            planning = planPhase is PlanPhase.Planning,
                        )
                    }

                    // 有协助浮层时输入区让位，避免同屏出现两个输入框。
                    // 判断必须看 assist 而不是 shownAssist：后者只是退场动画的内容缓存，
                    // 用了它输入区会在浮层退场后一直消失
                    if (assist == null) {
                        // 模型与授权等级：两张默认折叠的转盘卡，现在是输入面板的第一行。
                        // 与 Coding 页同一组件、同一位置；矮屏（横屏手机）下不摆——两张卡
                        // 会把任务流压没，输入面在横屏只保留输入框本身
                        val dialRow: (@Composable () -> Unit)? = if (shortScreen) {
                            null
                        } else {
                            {
                                AgentConfigDialRow(
                                    settings = settings,
                                    onPickModel = { name, endpointId ->
                                        val ep = endpointId?.let { id ->
                                            settings.endpoints.firstOrNull { it.id == id }
                                        }
                                        // 模型配置只改 ModelConfig：端点存在则把主模型指过去，否则只换模型名
                                        val cfg = if (ep != null) {
                                            settings.modelConfig
                                                .withEndpointId(ModelRole.MAIN, ep.id)
                                                .withModel(ModelRole.MAIN, name)
                                        } else {
                                            settings.modelConfig.withModel(ModelRole.MAIN, name)
                                        }
                                        vm.saveSettings(settings.copy(modelConfig = cfg))
                                    },
                                    onPickMode = { mode -> vm.saveSettings(settings.copy(actionMode = mode)) },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }

                        AgentComposer(
                            vm = vm,
                            dialRow = dialRow,
                            draft = draft,
                            onDraftChange = { draft = it },
                            mode = mode,
                            lockHint = lockHint,
                            queueCount = queue.size,
                            onOpenQueue = {
                                if (items.isNotEmpty()) scope.launch { listState.animateScrollToItem(items.lastIndex) }
                            },
                            reviewEnabled = settings.enableReview,
                            onToggleReview = { enabled -> vm.saveSettings(settings.copy(enableReview = enabled)) },
                            planBeforeAct = planBeforeAct,
                            onTogglePlanBeforeAct = { enabled ->
                                planBeforeAct = enabled
                                OverlayDisplaySettings.setPlanBeforeAct(context, enabled)
                            },
                            options = clarifyPhase?.clarification?.options.orEmpty(),
                            onPickOption = { vm.answerClarification(it) },
                            plan = (planPhase as? PlanPhase.AwaitingApproval)?.plan,
                            onApprovePlan = { vm.approvePlan() },
                            onCancelPlan = { vm.cancelPlanning() },
                            roaming = roaming,
                            onToggleRoam = { enabled ->
                                roamRequested = enabled
                                if (!enabled && agent.roaming) vm.stopRoam()
                            },
                            visionDecisionEnabled = settings.enableOnDeviceVisionDecision,
                            onToggleVisionDecision = { enabled ->
                                vm.saveSettings(settings.copy(enableOnDeviceVisionDecision = enabled))
                            },
                            onSend = { raw ->
                                // 文本由 composer 回传（语音松手即发时宿主 draft 还是旧值）
                                val text = raw.trim()
                                if (text.isNotEmpty()) {
                                    // 能力预检：无障碍没开时先做一次明确选择，
                                    // 而不是让用户等 40–60 秒才收到一条注定失败的记录。
                                    // 判据只看「无障碍可用 + 本轮选过没有」，模型配置只是一句附注
                                    val ask = AgentPreflight.ask(
                                        a11yEnabled = a11yEnabled,
                                        configProblem = settings.configProblem,
                                        screenshotModeChosen = screenshotModeChosen,
                                    )
                                    val needsConsent = ask.consent &&
                                        (mode == ComposerMode.NEW_TASK || mode == ComposerMode.QUEUE_FOLLOW_UP)
                                    if (needsConsent) {
                                        preflightTask = PreflightRequest(text, mode, ask.configNote)
                                    } else {
                                        submitTask(text, mode)
                                    }
                                    draft = ""
                                }
                            },
                            // 停止是运行中唯一的操作出口，统一走这里：
                            // 规划期取消规划、执行期停止任务，两个阶段不会各自漂一条回调
                            onStop = {
                                when {
                                    agent.roaming -> vm.stopRoam()
                                    planPhase is PlanPhase.Planning -> vm.cancelPlanning()
                                    else -> vm.stopAgent()
                                }
                            },
                            onDismissUser = { vm.dismissUser() },
                            focusRequester = focusRequester,
                        )
                    }

                    // 协助浮层：从页面下方浮入，承载指导输入；此时输入区让位（否则同屏两个输入框）
                    AnimatedVisibility(
                        visible = assist != null,
                        enter = slideInVertically(tween(DurationNormal, easing = EaseOut)) { it } +
                            fadeIn(tween(DurationNormal, easing = EaseOut)),
                        exit = slideOutVertically(tween(DurationFast, easing = EaseOut)) { it } +
                            fadeOut(tween(DurationFast, easing = EaseOut)),
                    ) {
                        shownAssist?.let { spec ->
                            AgentAssistSheet(
                                vm = vm,
                                title = spec.title,
                                message = spec.message,
                                options = spec.options,
                                allowManualHandle = spec.allowManualHandle,
                                allowFreeText = !spec.isShellApproval,
                                // 浮层用自己的草稿：与主输入框互不串扰，提交/关闭只清自己的
                                draft = assistDraft,
                                onDraftChange = { assistDraft = it },
                                onPickOption = { option ->
                                    if (spec.isShellApproval) vm.resolveShellApproval(option.id == "approve")
                                    else vm.answerClarification(option)
                                    assistDraft = ""
                                },
                                onSubmitText = { text ->
                                    if (spec.allowManualHandle) {
                                        vm.provideUserHint(text)
                                    } else {
                                        vm.answerClarification(ClarificationOption(id = "manual", label = text))
                                    }
                                    assistDraft = ""
                                },
                                onManualHandled = { vm.dismissUser() },
                                modifier = Modifier.padding(
                                    horizontal = AgentGlassInnerPad,
                                    vertical = AppSpacing.Md,
                                ),
                            )
                        }
                    }
                }
            }

            // 壳层模式（工作台）：输入面直接落在页面上——与 Eta 的实心输入卡同形。
            // 玻璃是经典风格的材质语言，壳层不放这层玻璃，让输入卡自己浮在任务流之上。
            if (chrome == AgentChrome.SHELL) {
                Box(dockModifier) { dockBody() }
            } else {
                GlassSurface(
                    hazeState = glass,
                    // 输入浮层圆角由皮肤下发：经典 28dp、石墨 20dp
                    style = GlassSurfaceStyle(shape = RoundedCornerShape(AppTheme.metrics.heroRadius)),
                    modifier = dockModifier,
                ) { dockBody() }
            }
        },
        overlay = {
            // 发送前预检：无障碍没开时，先让用户做一次明确选择（去开启 / 仍用截图模式），
            // 而不是让这次请求跑一整轮再失败
            preflightTask?.let { request ->
                ScreenshotModeDialog(
                    screenshotActive = screenshotActive,
                    // 配置也拦着这一轮时如实说清：否则用户点了「仍然尝试」却什么都不会起跑
                    configProblem = request.configNote,
                    onOpenPermissions = {
                        preflightTask = null
                        vm.openPermissionSettings(context, PermissionKind.ACCESSIBILITY)
                    },
                    onContinue = {
                        preflightTask = null
                        screenshotModeChosen = true
                        submitTask(request.text, request.mode)
                    },
                    onDismiss = { preflightTask = null },
                )
            }

            // 运行画面是 500ms 轮询取帧，必须挂在与列表同层的浮层上，不能进列表项
            if (previewVisible) {
                AgentPreviewPanel(onDismiss = { previewVisible = false })
            }

            // 任务侧边栏常驻组合（关闭时是一层空 Box，不吃触摸），这样打开时才播得进入场动画
            AgentTaskDrawer(
                open = drawerOpen,
                sessions = sessions,
                pendingTitle = planningTitle,
                viewingTaskId = viewingTaskId,
                onSelect = { taskId ->
                    selectedTaskId = taskId ?: -1L
                    setDrawerOpen(false)
                },
                onNewTask = {
                    selectedTaskId = -1L
                    // 新建对话：清掉上一段的输入回显与文档预览，主区域随即变成一张白纸
                    submittedTask = ""
                    vm.newConversation()
                    setDrawerOpen(false)
                    focusRequester.requestFocus()
                },
                // 任务运行中不能另起对话（引擎侧同样会拒绝）：入口据此置灰并说明原因
                newConversationEnabled = !agent.isRunning,
                onDismiss = { setDrawerOpen(false) },
            )
        },
    )
}

/**
 * 回看历史任务的提示条：说清当前看的是哪一次、给一个回到实时的出口。
 * 不做"只读"字样——历史视图本身就不带任何可点操作，多说一句反而像在甩锅。
 */
@Composable
private fun HistoryViewBanner(
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = AppTheme.colors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(AppRadii.Inline))
            .background(colors.brandContainer)
            .padding(start = AppSpacing.Md, end = AppSpacing.Xs, top = AppSpacing.Xs, bottom = AppSpacing.Xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = AppIcons.History,
            contentDescription = null,
            tint = colors.onBrandContainer,
            modifier = Modifier.size(16.dp),
        )
        Spacer(Modifier.width(AppSpacing.Sm))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "正在回看历史任务",
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = colors.onBrandContainer,
            )
            if (title.isNotBlank()) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onBrandContainer,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        PressableScale(onClick = onBack) {
            Text(
                text = "返回当前任务",
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = colors.onBrandContainer,
                modifier = Modifier.padding(horizontal = AppSpacing.Md, vertical = AppSpacing.Sm),
            )
        }
    }
}

/** 底部协助浮层的场景规格（当前只有「协助」一种；骨架仍与答疑共用） */private data class AssistSpec(
    val title: String,
    val message: String,
    val options: List<ClarificationOption>,
    val allowManualHandle: Boolean,
    /** 自写命令确认：选项走 resolveShellApproval，且不给自由输入（输入的内容无处可去） */
    val isShellApproval: Boolean = false,
)

/**
 * 不可逆动作确认卡：引擎在执行需要用户确认的动作前挂起等待放行。
 * 与悬浮窗的确认面板共用引擎的同一信箱，谁先答复都算数。卡片抄 NeedsUserItem 的骨架
 * （errorContainer 配色表明"不可逆，需谨慎"）；交互就地落卡——它出现时底部输入区
 * 可能正被协助浮层/计划面板占用，不能再指望用户去那里找出口。
 */
@Composable
private fun PendingActionConfirmCard(
    summary: String,
    reason: String,
    onConfirm: () -> Unit,
    onDeny: () -> Unit,
) {
    val colors = AppTheme.colors
    AlertCard(title = "等待确认执行") {
        Spacer(Modifier.height(AppSpacing.Xs))
        Text(
            text = summary,
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
            color = colors.onErrorContainer,
        )
        if (reason.isNotBlank()) {
            Spacer(Modifier.height(AppSpacing.Xs))
            Text(
                text = reason,
                style = MaterialTheme.typography.bodySmall,
                color = colors.onErrorContainer.copy(alpha = 0.85f),
            )
        }
        Spacer(Modifier.height(AppSpacing.Md))
        Row(horizontalArrangement = Arrangement.spacedBy(AppSpacing.Sm)) {
            AgentActionButton(
                text = "取消",
                tone = AgentButtonTone.NEUTRAL,
                onClick = onDeny,
                modifier = Modifier.weight(1f),
            )
            AgentActionButton(
                text = "确认执行",
                tone = AgentButtonTone.PRIMARY,
                onClick = onConfirm,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/** 单个任务流列表项。抽成独立函数避免 LazyColumn 的 item 块过长 */
@Composable
private fun AgentTimelineItemView(
    item: AgentTimelineItem,
    vm: MainViewModel,
    onOpenDocFullscreen: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenPermissions: () -> Unit,
) {
    when (item) {
        is AgentTimelineItem.UserTask -> UserTaskItem(item)
        is AgentTimelineItem.PlanStreaming -> PlanStreamingItem(item, vm)
        is AgentTimelineItem.PlanApproved -> PlanApprovedItem(item)
        is AgentTimelineItem.PlanFailed -> PlanFailedItem(item.message, vm)
        is AgentTimelineItem.AssistantNote -> AssistantNoteItem(item, vm)
        is AgentTimelineItem.Say -> SayItem(item, vm)
        is AgentTimelineItem.ClarifyQuestion -> ClarifyQuestionItem(item)
        is AgentTimelineItem.ClarifyAnswer -> ClarifyAnswerItem(item)
        is AgentTimelineItem.ToolChain -> ToolChainItem(item, vm)
        is AgentTimelineItem.LiveStatus -> LiveStatusItem(item, vm)
        is AgentTimelineItem.NeedsUser -> NeedsUserItem(item)
        is AgentTimelineItem.Done -> DoneItem(item)
        is AgentTimelineItem.Terminal -> TerminalItem(
            item,
            vm,
            onOpenSettings = onOpenSettings,
            onOpenPermissions = onOpenPermissions,
        )
        is AgentTimelineItem.Notice -> NoticeItem(item)
        is AgentTimelineItem.DocPreview -> DocPreviewItem(
            item,
            onDismiss = { vm.dismissDoc() },
            onExpandFullscreen = onOpenDocFullscreen,
        )
        is AgentTimelineItem.MemoryAdded -> MemoryCardItem(item, onUndo = { vm.undoMemory(it) })
        is AgentTimelineItem.ChatTurn -> ChatTurnItem(item, vm)
    }
}

/**
 * 预检拦下的待发任务：用户做完选择后按原来的发送模式起跑。
 * [configNote] 在按下发送那一刻取定：弹窗要如实说出「这一轮也起不来」的原因
 */
private data class PreflightRequest(val text: String, val mode: ComposerMode, val configNote: String?)

/**
 * 发送前的一次性说明：无障碍没开时，这一轮只能用截图模式跑。
 *
 * 摆出「能力边界 + 两个出口」，而不是先发出去再报错——后者要白等一整轮，
 * 用户拿到的结论还会是「AI 出问题了」，而真实原因只是没授权。
 */
@Composable
private fun ScreenshotModeDialog(
    screenshotActive: Boolean,
    configProblem: String?,
    onOpenPermissions: () -> Unit,
    onContinue: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "无障碍没开，这一轮只能靠截图",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            )
        },
        text = {
            Column {
                Text(
                    text = "AI 读不到屏幕上的控件，只能按画面猜位置：步骤更慢、更容易失败；" +
                        "支付、密码这类页面读不到内容，它会停下来等你接管。",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.height(AppSpacing.Sm))
                Text(
                    text = if (screenshotActive) {
                        "截屏权限已授权，可以直接试。"
                    } else {
                        "截屏权限也还没授权：不补授权的话 AI 连画面都看不到，建议先去开启无障碍。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = AppTheme.colors.onSurfaceRaised,
                )
                // 模型配置同样拦着这一轮时不能不说：预检照问，但「仍然尝试」不会真的起跑
                configProblem?.let { problem ->
                    Spacer(Modifier.height(AppSpacing.Sm))
                    Text(
                        text = "另外，模型配置也还没通过，这一轮点了「仍然尝试」会停在配置失败上：$problem",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onContinue) { Text("仍然尝试") }
        },
        dismissButton = {
            TextButton(onClick = onOpenPermissions) { Text("去开启无障碍") }
        },
    )
}