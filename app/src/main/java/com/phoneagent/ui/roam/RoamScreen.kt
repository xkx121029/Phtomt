package com.phoneagent.ui.roam

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.phoneagent.domain.model.AgentState
import com.phoneagent.ui.MainViewModel
import com.phoneagent.ui.components.AppTopBar
import com.phoneagent.ui.components.ComposerActionButton
import com.phoneagent.ui.components.ComposerField
import com.phoneagent.ui.components.ComposerPanel
import com.phoneagent.ui.components.GlassHeaderScaffold
import com.phoneagent.ui.components.LocalIsExpanded
import com.phoneagent.ui.components.LocalNavClearance
import com.phoneagent.ui.components.MarkdownPreview
import com.phoneagent.ui.components.PressableScale
import com.phoneagent.ui.components.rememberHapticClick
import com.phoneagent.ui.icons.AppIcons
import com.phoneagent.ui.theme.AppSpacing
import com.phoneagent.ui.theme.AppTheme

/**
 * 漫游模式独立页面（底部 Tab 入口）。
 *
 * 视觉与交互刻意做成「一页一个主动作」：
 * - 未开始：整页只有一枚醒目的「开始漫游」。漫游本来就不该要求用户先想好目标，
 *   点一下即用内置起点跑起来，之后随时插话即可。
 * - 运行中：页面变成产物流 + 一条轻量的指令输入；结束出口收进状态行，
 *   不再和输入框并排抢主操作的视觉位置。
 *
 * 离开本页不会停止漫游：引擎继续在后台观察与操作，切回来仍看得到最新产出。
 * 数据来源刻意不用 conversation 全量（user 角色混有发给模型的完整决策 prompt），
 * 只取引擎写出的「【指令】/【漫游」两类人话消息与 SayEvent。
 */
@Composable
fun RoamScreen(vm: MainViewModel, modifier: Modifier = Modifier) {
    val state by vm.agentState.collectAsStateWithLifecycle()
    val conversation by vm.conversation.collectAsStateWithLifecycle()
    val sayEvents by vm.sayEvents.collectAsStateWithLifecycle()
    val conversationStart by vm.conversationStart.collectAsStateWithLifecycle()

    var draft by rememberSaveable { mutableStateOf("") }
    val listState = rememberLazyListState()
    val buzz = rememberHapticClick()
    val running = state.roaming && state.isRunning

    val entries = remember(conversation, sayEvents, conversationStart) {
        buildList {
            conversation.forEach { msg ->
                if (msg.timestamp >= conversationStart &&
                    (msg.content.startsWith(ROAM_MARK) || msg.content.startsWith(TURN_MARK))
                ) {
                    add(
                        RoamEntry(
                            time = msg.timestamp,
                            role = if (msg.content.startsWith(ROAM_MARK)) "user" else "assistant",
                            text = if (msg.content.startsWith(ROAM_MARK)) {
                                msg.content.removePrefix(ROAM_MARK)
                            } else {
                                msg.content
                            },
                        ),
                    )
                }
            }
            sayEvents.forEach { say ->
                if (say.createdAt >= conversationStart) {
                    add(RoamEntry(time = say.createdAt, role = "say", text = say.text))
                }
            }
        }.sortedBy { it.time }
    }

    LaunchedEffect(entries.size) {
        if (entries.isNotEmpty()) listState.animateScrollToItem(entries.lastIndex)
    }

    fun appendInstruction() {
        val text = draft.trim()
        if (text.isEmpty()) return
        buzz()
        draft = ""
        vm.submitRoamInstruction(text)
    }

    GlassHeaderScaffold(
        modifier = modifier.fillMaxSize(),
        header = {
            AppTopBar(
                title = "漫游模式",
                subtitle = if (running) "持续运行中 · 你的指令随时生效" else "没有终点，也不必设定目标",
            )
        },
    ) { contentPad ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .imePadding()
                .padding(top = contentPad.calculateTopPadding())
                .padding(horizontal = AppSpacing.Md)
                .padding(LocalNavClearance.current),
        ) {
            if (!running) {
                RoamStartPanel(
                    onStart = {
                        buzz()
                        draft = ""
                        vm.startRoam(DEFAULT_ROAM_START)
                    },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                )
                return@Column
            }

            // 运行中：状态行（含低调的结束出口）→ 产物流 → 单按钮指令输入
            RoamHeader(state = state, onStop = { vm.stopRoam() })
            Spacer(Modifier.height(AppSpacing.Sm))

            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(AppSpacing.Md),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = AppSpacing.Md),
            ) {
                items(entries, key = { "${it.time}-${it.role}" }) { entry ->
                    RoamEntryItem(entry)
                }
                if (entries.isEmpty()) {
                    item(key = "waiting") {
                        Text(
                            text = "正在观察手机，第一段产出马上就来…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.fillMaxWidth().padding(vertical = AppSpacing.Lg),
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }

            ComposerPanel(
                field = { fieldModifier ->
                    ComposerField(
                        value = draft,
                        onValueChange = { draft = it },
                        placeholder = "补充一句指令，或问点什么…",
                        enabled = true,
                        modifier = fieldModifier,
                        maxLines = 4,
                    )
                },
                actions = {
                    ComposerActionButton(
                        icon = AppIcons.Send,
                        description = "发送指令",
                        enabled = draft.isNotBlank(),
                        onClick = { appendInstruction() },
                    )
                },
            )
            Spacer(Modifier.height(AppSpacing.Sm))
        }
    }
}

/** 漫游起点：不是任务目标，只是一句让 AI 开始持续观察与产出的开场白 */
private const val DEFAULT_ROAM_START =
    "自由观察当前手机，持续做有价值的事并随时汇报；遇到能帮上忙的就做，暂时无事可做时主动提问。"

/** 引擎里漫游用户指令的标记前缀：用于从 conversation 中筛出人话指令 */
private const val ROAM_MARK = "【指令】"
/** 漫游回合汇报的前缀（与 AgentEngine.onRoamTurn 一致） */
private const val TURN_MARK = "【漫游"

private data class RoamEntry(val time: Long, val role: String, val text: String)

/**
 * 未开始态：整页唯一的主动作。
 *
 * 图标 / 标题 / 一句说明 / 一枚大按钮，层级从远到近；不摆输入框、不摆次要按钮，
 * 让「开始」成为视线唯一落点。点下去不需要填任何东西——漫游的本质就是不带目标地跑。
 */
@Composable
private fun RoamStartPanel(onStart: () -> Unit, modifier: Modifier = Modifier) {
    val colors = AppTheme.colors
    val buzz = rememberHapticClick()
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AppSpacing.Lg),
        ) {
            Box(
                modifier = Modifier
                    .size(96.dp)
                    .clip(CircleShape)
                    .background(colors.brandContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = AppIcons.AutoAwesome,
                    contentDescription = null,
                    tint = colors.brand,
                    modifier = Modifier.size(44.dp),
                )
            }

            Spacer(Modifier.height(AppSpacing.Lg))
            Text(
                text = "漫游模式",
                style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(AppSpacing.Sm))
            Text(
                text = "不必设定目标，也不会主动停下。\n" +
                    "AI 会持续观察手机、做事、汇报；\n" +
                    "你随时能补充指令或提问。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                lineHeight = MaterialTheme.typography.bodyMedium.lineHeight * 1.3f,
            )

            Spacer(Modifier.height(AppSpacing.Xl))
            PressableScale(
                onClick = onStart,
                onPress = buzz,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(colors.brand),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = AppIcons.Play,
                        contentDescription = null,
                        tint = colors.onBrand,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = "开始漫游",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.onBrand,
                    )
                }
            }
            Spacer(Modifier.height(AppSpacing.Md))
            Text(
                text = "无需输入，点一下就开始",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** 会话状态行：漫游没有总步数，只报已产出回合数与当前相位；结束出口收在这里 */
@Composable
private fun RoamHeader(state: AgentState, onStop: () -> Unit) {
    val phase = when (state.phase) {
        AgentState.Phase.OBSERVING -> "观察中"
        AgentState.Phase.THINKING -> "思考中"
        AgentState.Phase.ACTING -> "执行中"
        AgentState.Phase.DONE -> "已产出"
        AgentState.Phase.ERROR -> "异常"
        AgentState.Phase.IDLE -> "空闲"
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(AppTheme.metrics.itemRadius))
            .background(AppTheme.colors.surfaceRaised)
            .padding(horizontal = AppSpacing.Md, vertical = AppSpacing.Sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "已产出 ${state.roamTurns} 轮 · 第 ${state.stepCount} 步 · $phase",
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
            color = AppTheme.colors.onSurfaceRaised,
            modifier = Modifier.weight(1f),
        )
        val buzz = rememberHapticClick()
        PressableScale(
            onPress = buzz,
            onClick = onStop,
            modifier = Modifier.padding(vertical = 8.dp, horizontal = AppSpacing.Xs),
        ) {
            Text(
                text = "结束漫游",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

/** 宽屏下气泡最大宽度：正文列不该拉成整屏色带 */
private val RoamBubbleMaxWidth = 640.dp

@Composable
private fun RoamEntryItem(entry: RoamEntry) {
    val isUser = entry.role == "user"
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start,
    ) {
        Box(
            modifier = Modifier
                .widthIn(max = if (LocalIsExpanded.current) RoamBubbleMaxWidth else 300.dp)
                .clip(RoundedCornerShape(AppTheme.metrics.cardRadius))
                .background(
                    if (isUser) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        AppTheme.colors.surfaceRaised
                    },
                )
                .padding(horizontal = AppSpacing.Md, vertical = AppSpacing.Sm),
        ) {
            if (isUser) {
                Text(
                    text = entry.text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            } else {
                MarkdownPreview(
                    content = if (entry.role == "say") "AI：${entry.text}" else entry.text,
                    modifier = Modifier
                        .widthIn(max = RoamBubbleMaxWidth - 32.dp)
                        .fillMaxWidth(),
                )
            }
        }
    }
}
