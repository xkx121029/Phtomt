package com.phoneagent.ui.agent

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.phoneagent.domain.model.ClarificationOption
import com.phoneagent.domain.model.TaskPlan
import com.phoneagent.ui.MainViewModel
import com.phoneagent.ui.components.ComposerActionButton
import com.phoneagent.ui.components.ComposerField
import com.phoneagent.ui.components.ComposerPanel
import com.phoneagent.ui.components.LocalSnackbar
import com.phoneagent.ui.components.PressableScale
import com.phoneagent.ui.components.StatusPill
import com.phoneagent.ui.components.rememberHapticClick
import androidx.core.content.ContextCompat
import com.phoneagent.ui.voice.CloudAsrConfig
import com.phoneagent.ui.voice.CloudAsrEngine
import com.phoneagent.ui.voice.SpeechRecognizerEngine
import com.phoneagent.ui.voice.VoiceFinishMode
import com.phoneagent.ui.voice.VoicePrefetch
import com.phoneagent.ui.voice.VoiceRecordGestureBox
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import com.phoneagent.ui.icons.AppIcons
import com.phoneagent.ui.theme.AppSpacing
import com.phoneagent.ui.theme.AppTheme
import com.phoneagent.ui.theme.appBorder

/**
 * 输入区状态机。
 *
 * 关键约束来自引擎真实行为（见方案 2.5）：
 * - 运行中不禁用输入，走「排队下一条」而不是并发执行；
 * - Planning 阶段必须锁定——此时引擎的规划 job 尚空闲，
 *   若下发新任务会与规划并发跑，所以这个阶段一律 LOCKED；
 * - AwaitingApproval 不锁定输入框（没有输入框），而是整块换成计划面板：
 *   步骤清单与「批准并开始 / 取消」都落在输入栏里，任务流里不再另出一张卡片。
 */
internal enum class ComposerMode {
    NEW_TASK, QUEUE_FOLLOW_UP, GUIDE_AGENT, ANSWER_CLARIFY, LOCKED, PLAN_APPROVAL,
    /** 漫游运行中：发送 = 立刻追加指令（不排队），停止 = 结束漫游 */
    ROAM_FOLLOW_UP,
}

/** 细行开关已退役：两枚同级选项改用同高度的文字胶囊（见 [ComposerOptionChip]），
 *  一个"开关 + 标签"的行高比输入框矮太多，读起来像设置项而不像输入区的一部分。*/

/** 等待执行队列入口：只在有排队任务时出现，点开查看明细 */
@Composable
private fun QueueStrip(count: Int, onOpen: () -> Unit) {
    val colors = AppTheme.colors
    val buzz = rememberHapticClick()
    PressableScale(
        onPress = buzz,
        onClick = onOpen,
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = AppSpacing.Sm)
            .clip(RoundedCornerShape(AppTheme.metrics.tileRadius))
            .background(colors.brandContainer)
            .padding(horizontal = AppSpacing.Md, vertical = AppSpacing.Sm),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "还有 $count 条任务排队等待执行",
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                color = colors.onBrandContainer,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "查看",
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = colors.brand,
            )
        }
    }
}

/** 澄清态的候选答案：竖排铺在输入面正上方，一行一个，点一下即答。
 *
 * 规划期 AI 反问时，"问题 + 选项"整个落在输入栏里，任务流与浮层都不再重复——
 * 使用者看到的就是"该我答了"，而不是"列表里多了一条记录"。
 *
 * 为什么是竖排、而不是原先那排横向滚动的胶囊：选项自带说明文字，横排时每条都被
 * 压成一行省略号，且第三条起就滑出屏幕——"一共有哪些可选"这件事本身先看不见了，
 * 而这正是用户此刻唯一要判断的事。竖排一行一个，说明完整可读，AI 给的选项
 * （连同最末的"我想自己说"）一屏看全。
 * 高度上限 [OptionsMaxHeight] 兜住极端条数：选项再多也只内滚，不会把底部面板顶到半屏高。
 */
@Composable
private fun ClarifyOptionList(
    options: List<ClarificationOption>,
    onPick: (ClarificationOption) -> Unit,
    onManualInput: () -> Unit,
) {
    val colors = AppTheme.colors
    val buzz = rememberHapticClick()
    val shape = RoundedCornerShape(AppTheme.metrics.tileRadius)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = AppSpacing.Sm)
            .heightIn(max = OptionsMaxHeight)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(AppSpacing.Sm),
    ) {
        options.forEach { option ->
            // "✏️ 我想自己说"不是一个答案，而是"我要打字"的入口：点它把焦点交给下面的输入框。
            // 不能当成选项提交——那会把"我想自己说"这句话原样发给规划模型。
            val manual = option.id == ManualOptionId
            PressableScale(
                onPress = buzz,
                onClick = { if (manual) onManualInput() else onPick(option) },
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .background(colors.surfaceSunken)
                    .appBorder(1.dp, colors.outlineSoft, shape)
                    .padding(horizontal = AppSpacing.Md, vertical = AppSpacing.Sm),
            ) {
                Column {
                    Text(
                        text = option.label,
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    if (option.description.isNotBlank()) {
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = option.description,
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceRaised,
                        )
                    }
                }
            }
        }
    }
}

/**
 * 待批准的计划面板：整块占据输入栏的位置。
 *
 * 为什么放在输入栏而不是任务流里：批准是"该我拍板了"的动作，和输入框一样属于
 * 底部操作区；摆进任务流会跟历史消息混在一起，用户得往上翻才找得到按钮。
 * 步骤清单限高内滚——步骤多时也不能把底部面板顶到半屏高。
 */
@Composable
private fun PlanApprovalPanel(
    plan: TaskPlan,
    vm: MainViewModel,
    onApprove: () -> Unit,
    onCancel: () -> Unit,
) {
    val colors = AppTheme.colors
    val shape = RoundedCornerShape(AppTheme.metrics.cardRadius)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surfaceRaised)
            .appBorder(1.dp, colors.outlineSoft, shape)
            .padding(horizontal = AppSpacing.Lg, vertical = AppSpacing.Md),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "执行计划",
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            StatusPill(text = "共 ${plan.steps.size} 步", color = colors.brand)
            Spacer(Modifier.width(AppSpacing.Xs))
            StatusPill(
                text = "把握 ${(plan.confidence * 100).toInt()}%",
                color = confidenceColor(plan.confidence),
            )
        }
        if (plan.estimatedTimeSeconds > 0) {
            Spacer(Modifier.height(2.dp))
            Text(
                text = "预计耗时约 ${plan.estimatedTimeSeconds} 秒",
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceRaised,
            )
        }
        Spacer(Modifier.height(AppSpacing.Sm))

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = PlanListMaxHeight)
                .verticalScroll(rememberScrollState()),
        ) {
            plan.steps.forEachIndexed { index, step ->
                val desc = rememberTranslated(step.description, vm)
                val intent = rememberTranslated(step.intent, vm)
                Row(
                    modifier = Modifier.padding(vertical = 2.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Text(
                        text = "${index + 1}",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                        color = colors.brand,
                        modifier = Modifier.width(16.dp),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = desc,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        if (intent.isNotBlank()) {
                            Text(
                                text = intent,
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceRaised,
                            )
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(AppSpacing.Sm))
        Row(horizontalArrangement = Arrangement.spacedBy(AppSpacing.Sm)) {
            AgentActionButton(
                text = "取消",
                tone = AgentButtonTone.NEUTRAL,
                onClick = onCancel,
                modifier = Modifier.weight(1f),
            )
            AgentActionButton(
                text = "批准并开始",
                icon = AppIcons.Play,
                onClick = onApprove,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/** 计划步骤清单在输入栏里的最大高度：超出内滚，底部面板不会被顶高 */
private val PlanListMaxHeight = 132.dp

/**
 * 澄清候选答案在输入栏里的最大高度：约四行（每行 ≈54dp + 8dp 间距）。
 * 规划提示词约定给 2~5 个选项，四行是常见条数，再多也只内滚。
 */
private val OptionsMaxHeight = 240.dp

/** "我想自己说"选项的固定 id，由规划提示词约定（见 AgentPrompts 的澄清输出格式） */
private const val ManualOptionId = "manual"

/**
 * 固定底部输入区：输入框与动作按钮同处一个容器，圆角与内边距随聚焦形变，
 * 按钮随 [mode] 切换。不使用系统弹窗，队列入口为内嵌细条。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AgentComposer(
    vm: MainViewModel,
    draft: String,
    onDraftChange: (String) -> Unit,
    mode: ComposerMode,
    lockHint: String,
    queueCount: Int,
    onOpenQueue: () -> Unit,
    reviewEnabled: Boolean,
    onToggleReview: (Boolean) -> Unit,
    /** 先规划再执行：与「审核 AI」同级，默认关闭；关闭时直接进入执行 */
    planBeforeAct: Boolean,
    onTogglePlanBeforeAct: (Boolean) -> Unit,
    /**
     * 发送：回传待发文本，而不是让宿主读自己的 draft。
     *
     * 语音"松手即发"这条路径上，识别结果是在 composer 内部拿到的，宿主的 draft 还停在
     * 上一帧的值；若宿主自己读 draft，就会把空串（或上一次的旧草稿）发出去。
     * 由调用方接收文本，谁先算出文本谁传参，就不存在读到旧状态的问题。
     */
    onSend: (String) -> Unit,
    onStop: () -> Unit,
    onDismissUser: () -> Unit,
    /** 澄清态的可选答案：非空时输入面顶部先铺一排选项胶囊，点一下即答 */
    options: List<ClarificationOption> = emptyList(),
    onPickOption: (ClarificationOption) -> Unit = {},
    /** 待批准的计划：非空且 mode 为 [ComposerMode.PLAN_APPROVAL] 时，整块输入面换成计划面板 */
    plan: TaskPlan? = null,
    onApprovePlan: () -> Unit = {},
    onCancelPlan: () -> Unit = {},
    /** 模型 / 执行与授权两枚转盘：放在面板内部第一行，与 Coding 页节奏一致；横屏矮屏传 null */
    dialRow: (@Composable () -> Unit)? = null,
    /** 漫游开关：空闲时作为第三枚胶囊出现；开启后输入栏转为「随时补充指令」 */
    roaming: Boolean = false,
    onToggleRoam: (Boolean) -> Unit = {},
    /** 端侧 3B 视觉决策：与「审核 AI」同级，默认关闭；实验性，须真机评测达标后开启 */
    visionDecisionEnabled: Boolean = false,
    onToggleVisionDecision: (Boolean) -> Unit = {},
    focusRequester: FocusRequester,
    modifier: Modifier = Modifier,
) {
    val locked = mode == ComposerMode.LOCKED
    var focused by remember { mutableStateOf(false) }

    // 语音录入：长按输入框进入录音（取代原麦克风按钮）；引擎随组合销毁释放。
    // 配置了语音输入 API（云端模型页）走 CloudAsrEngine，否则回退系统 SpeechRecognizer
    val context = LocalContext.current
    val snackbar = LocalSnackbar.current
    val asrSettings by vm.settingsFlow.collectAsStateWithLifecycle()
    val voiceEngine = remember(
        asrSettings.asrBaseUrl, asrSettings.asrApiKey, asrSettings.asrModel,
    ) {
        if (asrSettings.asrBaseUrl.isNotBlank()) {
            CloudAsrEngine(
                context,
                CloudAsrConfig(asrSettings.asrBaseUrl, asrSettings.asrApiKey, asrSettings.asrModel),
            )
        } else {
            SpeechRecognizerEngine(context)
        }
    }
    DisposableEffect(voiceEngine) {
        onDispose {
            (voiceEngine as? SpeechRecognizerEngine)?.destroy()
            (voiceEngine as? CloudAsrEngine)?.destroy()
        }
    }
    // R5 早启动：语音 partial 出现「触发词 + 目标」高置信前缀即预取观察帧并预热端侧模型，
    // 用户说完后只剩确认意图与执行。只在可发送任务的输入态启用，锁定/澄清/批准时不预取
    val voicePrefetchEnabled = mode == ComposerMode.NEW_TASK ||
        mode == ComposerMode.QUEUE_FOLLOW_UP ||
        mode == ComposerMode.ROAM_FOLLOW_UP ||
        mode == ComposerMode.GUIDE_AGENT
    LaunchedEffect(voiceEngine, voicePrefetchEnabled) {
        if (!voicePrefetchEnabled) return@LaunchedEffect
        voiceEngine.partialText.collect { partial ->
            VoicePrefetch.onPartial(context, partial)
        }
    }
    val scope = rememberCoroutineScope()
    var micPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED,
        )
    }
    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        micPermission = granted
        if (!granted) snackbar?.show("需要麦克风权限才能语音输入")
    }
    val currentDraft by rememberUpdatedState(draft)

    val placeholder = when (mode) {
        ComposerMode.LOCKED -> lockHint.ifBlank { "请稍候…" }
        ComposerMode.PLAN_APPROVAL -> "请先批准或取消计划"
        ComposerMode.ANSWER_CLARIFY -> "或者自己说一个答案"
        ComposerMode.QUEUE_FOLLOW_UP -> "追加下一条，当前任务结束后执行"
        ComposerMode.ROAM_FOLLOW_UP -> "随时补充指令或提问，AI 会持续运行"
        ComposerMode.GUIDE_AGENT -> "直接告诉我该怎么做"
        ComposerMode.NEW_TASK -> "想让 AI 做什么？"
    }

    // 自身不铺底：这一层被 AgentScreen 的底部毛玻璃板包着，
    // 底色交给玻璃，输入区才有"浮在任务流之上"的层次。
    // 玻璃板已退到屏幕里一段，这里把那段距离补回来，输入框在屏幕上仍是原来的位置
    Column(
        modifier = modifier.fillMaxWidth(),
    ) {
        if (queueCount > 0) {
            QueueStrip(count = queueCount, onOpen = onOpenQueue)
        }

        // 澄清态：输入面顶部竖排候选答案，点一下即答；下面的输入框留给选项覆盖不到的情况
        if (mode == ComposerMode.ANSWER_CLARIFY && options.isNotEmpty()) {
            ClarifyOptionList(
                options = options,
                onPick = onPickOption,
                // "我想自己说"那一行不是答案，点它就把焦点交给下面的输入框
                onManualInput = { focusRequester.requestFocus() },
            )
        }

        // 待批准：整块输入面换成计划面板——步骤清单与批准键就在输入栏的位置上
        if (mode == ComposerMode.PLAN_APPROVAL && plan != null) {
            PlanApprovalPanel(
                plan = plan,
                vm = vm,
                onApprove = onApprovePlan,
                onCancel = onCancelPlan,
            )
            return@Column
        }

        // 输入面：与 Coding 页共用同一个面板组件（ComposerPanel / ComposerField），
        // 两页只换占位文案与右侧动作；容器、圆角、内边距、行高只在这里定义一次
        ComposerPanel(
            modifier = Modifier.alpha(if (locked) 0.7f else 1f),
            focused = focused && !locked,
            above = dialRow,
            field = { fieldModifier ->
            VoiceRecordGestureBox(
                engine = voiceEngine,
                voiceEnabled = !locked && !focused,
                onTap = { focusRequester.requestFocus() },
                onFinishRecord = { _, _, finishMode ->
                    // 松手浮层立即消失；识别文本与错误谁先到谁生效
                    scope.launch {
                        val outcome = withTimeoutOrNull(8_000) {
                            combine(voiceEngine.finalText, voiceEngine.error) { t, e -> t to e }
                                .first { (t, e) -> !t.isNullOrEmpty() || !e.isNullOrEmpty() }
                        }
                        val text = outcome?.first
                        val err = outcome?.second
                        when {
                            !text.isNullOrEmpty() && finishMode == VoiceFinishMode.SEND -> {
                                // 原地松手：识别结果并入输入框后直接作为任务发出。
                                // 直接把这段文本交给 onSend，不走 onDraftChange 转手——
                                // 那是异步的，下一帧宿主才看得到，当帧就发会用旧草稿
                                onSend(if (currentDraft.isBlank()) text else "$currentDraft $text")
                            }
                            !text.isNullOrEmpty() -> {
                                // 上滑预览：填入输入框由用户编辑后再发
                                onDraftChange(
                                    if (currentDraft.isBlank()) text else "$currentDraft $text",
                                )
                            }
                            !err.isNullOrEmpty() -> snackbar?.show(err)
                            else -> snackbar?.show("未识别到内容")
                        }
                    }
                },
                onStartFailed = {
                    if (!micPermission) micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    else snackbar?.show("系统语音识别服务不可用")
                },
                onCancelRecord = { snackbar?.show("已取消发送") },
                onRecordTooShort = { snackbar?.show("说话时间太短") },
                modifier = fieldModifier,
            ) {
                ComposerField(
                    value = draft,
                    onValueChange = { if (!locked) onDraftChange(it) },
                    // 键盘未拉起时提示语音手势；聚焦后（长按让位文本选择）只留纯占位
                    placeholder = if (!locked && !focused) "$placeholder · 长按语音" else placeholder,
                    enabled = !locked,
                    modifier = Modifier.fillMaxWidth(),
                    focusRequester = focusRequester,
                    maxLines = 5,
                    onFocusedChange = { focused = it },
                )
            }
            },
            // 输入框右侧只留动作本身：旁路出口（停止 / 取消规划 / 已手动处理）
            // 一律让位到下方的胶囊行，不再跟打字抢输入框的宽度
            actions = {
            when (mode) {
                // 漫游中：停止键语义变成「结束漫游」（宿主接 stopRoam），发送不再排队而是下步生效
                ComposerMode.ROAM_FOLLOW_UP -> {
                    ComposerActionButton(
                        icon = AppIcons.Stop,
                        description = "结束漫游",
                        danger = true,
                        onClick = onStop,
                    )
                    ComposerActionButton(
                        icon = AppIcons.Send,
                        description = "发送指令",
                        enabled = draft.isNotBlank(),
                        onClick = { onSend(draft) },
                    )
                }

                // 运行中：停止与「追加下一条」并排。停止是红色实心圆、排队是品牌实心圆，
                // 两枚同尺寸，位置固定，不随文字长度跳动
                ComposerMode.QUEUE_FOLLOW_UP -> {
                    ComposerActionButton(
                        icon = AppIcons.Stop,
                        description = "停止",
                        danger = true,
                        onClick = onStop,
                    )
                    // 排队用「加号」：它的含义是"把这条追加到队列末尾"，不是"发出去"
                    ComposerActionButton(
                        icon = AppIcons.Add,
                        description = "排队执行下一条",
                        enabled = draft.isNotBlank(),
                        onClick = { onSend(draft) },
                    )
                }

                // 规划期：发送键置灰，出口在下方那颗「取消规划」胶囊上
                ComposerMode.LOCKED -> ComposerActionButton(
                    icon = AppIcons.Send,
                    description = lockHint.ifBlank { "请稍候…" },
                    enabled = false,
                    onClick = {},
                )

                ComposerMode.NEW_TASK -> ComposerActionButton(
                    icon = AppIcons.Send,
                    description = "发送",
                    enabled = draft.isNotBlank(),
                    onClick = { onSend(draft) },
                )

                ComposerMode.ANSWER_CLARIFY -> ComposerActionButton(
                    icon = AppIcons.Send,
                    description = "提交回答",
                    enabled = draft.isNotBlank(),
                    onClick = { onSend(draft) },
                )

                ComposerMode.GUIDE_AGENT -> ComposerActionButton(
                    icon = AppIcons.Send,
                    description = "指导 AI",
                    enabled = draft.isNotBlank(),
                    onClick = { onSend(draft) },
                )

                // 计划面板不走这一行（上面已经整块替换掉了），这里只为穷尽分支
                ComposerMode.PLAN_APPROVAL -> Unit
            }
            },
            // 输入框下方：两枚同级选项胶囊，或规划期 / 指导期的旁路出口。
            // 「审核 AI / 先出计划」各自带勾选态，读的是"开着没有"，而不是"开关朝哪边"
            below = {
            when (mode) {
                ComposerMode.NEW_TASK -> FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(AppSpacing.Sm),
                    verticalArrangement = Arrangement.spacedBy(AppSpacing.Xs),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    ComposerOptionChip(
                        label = "审核 AI",
                        checked = reviewEnabled,
                        onToggle = onToggleReview,
                    )
                    ComposerOptionChip(
                        label = "先出计划",
                        checked = planBeforeAct,
                        onToggle = onTogglePlanBeforeAct,
                    )
                    ComposerOptionChip(
                        label = "漫游模式",
                        checked = roaming,
                        onToggle = onToggleRoam,
                    )
                    ComposerOptionChip(
                        label = "端侧视觉决策",
                        checked = visionDecisionEnabled,
                        onToggle = onToggleVisionDecision,
                    )
                }

                // 漫游中不再显示「先出计划」这类一次性任务选项，只提示当前运行形态
                ComposerMode.ROAM_FOLLOW_UP -> Text(
                    text = "持续运行中 · 指令下一步生效，随时可提问",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                // 规划可能迟迟不归：出口摆在输入框下方，用户不必干等（与状态条上的取消同一动作）
                ComposerMode.LOCKED -> ComposerExitChip(
                    label = "取消规划",
                    icon = AppIcons.Close,
                    onClick = onCancelPlan,
                )

                ComposerMode.GUIDE_AGENT -> ComposerExitChip(
                    label = "已手动处理",
                    icon = AppIcons.TaskAlt,
                    onClick = onDismissUser,
                )

                else -> Unit
            }
            },
        )
    }
}

/**
 * 输入框下方的一枚选项胶囊：点一下切换，选中时铺品牌淡底、显示勾。
 *
 * 取代原来的"标签 + 细行开关"：开关读的是"这颗小圆点现在朝哪边"，
 * 胶囊读的是"这一项开着没有"，后者才是用户此刻要判断的事；两枚胶囊同高同宽，
 * 视觉重量也压得住上面的输入框。语义仍是 [Role.Checkbox]——读屏念"已选中 / 未选中"，
 * 双击即切换。
 */
@Composable
private fun ComposerOptionChip(
    label: String,
    checked: Boolean,
    onToggle: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = AppTheme.colors
    val buzz = rememberHapticClick()
    val shape = RoundedCornerShape(AppTheme.metrics.chipRadius)
    Row(
        modifier = modifier
            .clip(shape)
            .background(if (checked) colors.brandContainer else colors.surfaceSunken)
            .appBorder(
                width = 1.dp,
                color = if (checked) colors.brand.copy(alpha = 0.45f) else colors.outlineSoft,
                shape = shape,
            )
            .toggleable(
                value = checked,
                role = Role.Checkbox,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) {
                buzz()
                onToggle(it)
            }
            .padding(horizontal = AppSpacing.Md, vertical = AppSpacing.Sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (checked) {
            Icon(
                imageVector = AppIcons.Check,
                contentDescription = null,
                tint = colors.brand,
                modifier = Modifier.size(13.dp),
            )
            Spacer(Modifier.width(AppSpacing.Xxs))
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.copy(
                fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Medium,
            ),
            color = if (checked) colors.onBrandContainer else colors.onSurfaceRaised,
        )
    }
}

/**
 * 输入框下方的旁路出口（取消规划 / 已手动处理）。
 *
 * 与选项胶囊同形同高，但不带选中态——它是"我要离开这个状态"的动作，
 * 不再挤进输入框里跟打字抢宽度。
 */
@Composable
private fun ComposerExitChip(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = AppTheme.colors
    val buzz = rememberHapticClick()
    val shape = RoundedCornerShape(AppTheme.metrics.chipRadius)
    PressableScale(
        onPress = buzz,
        onClick = onClick,
        modifier = modifier
            .clip(shape)
            .appBorder(1.dp, colors.outlineSoft, shape),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = AppSpacing.Md, vertical = AppSpacing.Sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = colors.onSurfaceRaised,
                modifier = Modifier.size(13.dp),
            )
            Spacer(Modifier.width(AppSpacing.Xs))
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                color = colors.onSurfaceRaised,
            )
        }
    }
}

