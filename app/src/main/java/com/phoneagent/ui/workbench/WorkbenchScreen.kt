package com.phoneagent.ui.workbench

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.phoneagent.data.prefs.AppSettings
import com.phoneagent.ui.MainViewModel
import com.phoneagent.ui.agent.AgentChrome
import com.phoneagent.ui.agent.AgentScreen
import com.phoneagent.ui.components.LocalNavClearance
import com.phoneagent.ui.icons.AppIcons
import com.phoneagent.ui.settings.SettingsPage
import com.phoneagent.ui.theme.AppElevation
import com.phoneagent.ui.theme.AppSize
import com.phoneagent.ui.theme.AppSpacing
import com.phoneagent.ui.theme.AppStyle
import com.phoneagent.ui.theme.AppTheme
import com.phoneagent.ui.theme.DurationFast
import com.phoneagent.ui.theme.EaseOut
import com.phoneagent.ui.theme.UiStyle
import com.phoneagent.ui.theme.appBorderStroke
import com.phoneagent.ui.theme.appElevation
import com.phoneagent.ui.theme.motionSettings

// 顶栏高度、配置面板上限、触摸目标全部取 AppSize / AppSpacing 令牌：
// 这三类尺寸在设置页与 Agent 页也有对应物，各自写死一份会各自漂移。

/**
 * 工作台（[UiStyle.WORKBENCH]）的首屏。
 *
 * 结构与 Eta 的壳层对齐，但视觉完全走本项目令牌：一条顶栏负责身份、视图切换与配置，
 * 一条状态条交代当前视图的事实，正文铺满到屏幕底、由各视图自己接管。
 * 与经典首页的区别不在配色，而在**层级组织**：
 * - 经典：页眉玻璃板浮在滚动内容上，卡片一层层往下排；
 * - 工作台：顶栏是实心横条 + 发丝线，不浮起、不投影，正文是唯一主角。
 *
 * Agent 视图是工作台的唯一正文，切换状态落在 [AppSettings.Settings.workbenchView]。
 * Agent 视图回答"任务在做什么"，正文复用既有的 AgentScreen。
 */
@Composable
// 参数已按职责分组，合并成参数对象会牵动较多调用方，此处按规则豁免
@Suppress("LongParameterList", "LongMethod")
fun WorkbenchScreen(
    vm: MainViewModel,
    modifier: Modifier = Modifier,
    /** Agent 页的记忆入口（原「记忆」Tab 已并入 Agent 页） */
    onOpenMemory: () -> Unit = {},
    /** Agent 生成内容的全屏阅读 */
    onOpenDocFullscreen: () -> Unit = {},
    /** 配置面板里的深链：翻到设置页对应分类 */
    onOpenSettingsPage: (SettingsPage) -> Unit = {},
    /** 任务抽屉开合：抽屉盖住整页，外层据此让悬浮导航栏让位 */
    onDrawerOpenChange: (Boolean) -> Unit = {},
) {
    val settings by vm.settingsFlow.collectAsStateWithLifecycle()
    val conversationSummary = rememberConversationSummary()
    val summary by conversationSummary.text.collectAsStateWithLifecycle()
    val agentState by vm.agentState.collectAsStateWithLifecycle()
    val agentTurns by vm.chatTurns.collectAsStateWithLifecycle()
    val agentBusy = agentState.isRunning || agentTurns.lastOrNull()?.answer?.isBlank() == true
    val agentTranscript = buildList {
        if (agentState.task.isNotBlank()) add("用户：" + agentState.task)
        if (agentState.message.isNotBlank()) add("助手：" + agentState.message)
        agentTurns.forEach { turn ->
            add("用户：" + turn.question)
            if (turn.answer.isNotBlank()) add("助手：" + turn.answer)
        }
    }.joinToString("\n").takeLast(7000)
    LaunchedEffect(agentBusy, agentTranscript) {
        if (!agentBusy && agentTranscript.isNotBlank()) {
            conversationSummary.submit(agentTranscript, agentTurns.lastOrNull()?.question ?: agentState.task)
        }
    }
    LaunchedEffect(agentTranscript) {
        if (agentTranscript.isBlank()) conversationSummary.reset()
    }

    var configOpen by rememberSaveable { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    // 任务抽屉的开合状态放在壳层：打开它的汉堡按钮在顶栏上，而抽屉本身在 Agent 页里
    var drawerOpen by rememberSaveable { mutableStateOf(false) }
    BackHandler(enabled = configOpen) { configOpen = false }
    BackHandler(enabled = drawerOpen) { drawerOpen = false }

    val motion = motionSettings()

    Box(modifier = modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            // 顶栏只有两枚图标：左边开任务抽屉，右边是溢出菜单。
            // 配置面板与记忆都收进溢出菜单——Eta 的首页顶栏就是这样
            // 把"身份"和"功能入口"压到最小，正文才是唯一主角。
            WorkbenchTopBar(
                summary = summary,
                menuOpen = menuOpen,
                onMenuOpenChange = { menuOpen = it },
                onOpenDrawer = { drawerOpen = true },
                onOpenConfig = {
                    menuOpen = false
                    configOpen = true
                },
                onOpenMemory = {
                    menuOpen = false
                    onOpenMemory()
                },
            )

            AgentScreen(
                vm = vm,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                onOpenMemory = onOpenMemory,
                onOpenDocFullscreen = onOpenDocFullscreen,
                onOpenSettings = { onOpenSettingsPage(SettingsPage.QUICK_START) },
                onDrawerOpenChange = {
                    drawerOpen = it
                    onDrawerOpenChange(it)
                },
                chrome = AgentChrome.SHELL,
                drawerOpenState = drawerOpen,
            )
        }

        // 配置面板：嵌入式，自下而上进出；关闭方式为点面板外或返回手势
        if (configOpen) {
            Box(
                Modifier
                    .fillMaxSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { configOpen = false },
            )
        }
        AnimatedVisibility(
            visible = configOpen,
            enter = slideInVertically(
                animationSpec = tween(motion.scaledDuration(DurationFast), easing = EaseOut),
            ) { it } + fadeIn(tween(motion.scaledDuration(DurationFast), easing = EaseOut)),
            exit = slideOutVertically(
                animationSpec = tween(motion.scaledDuration(DurationFast), easing = EaseOut),
            ) { it } + fadeOut(tween(motion.scaledDuration(DurationFast), easing = EaseOut)),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            WorkbenchConfigPanel(
                settings = settings,
                currentStyle = AppStyle.current,
                onSave = { vm.saveSettings(it) },
                onClose = { configOpen = false },
                onOpenSettingsPage = {
                    configOpen = false
                    onOpenSettingsPage(it)
                },
            )
        }
    }
}

/**
 * 顶栏：左边开任务抽屉，右边溢出菜单。不画标题、不叠玻璃板、不加分割线。
 *
 * 工作台配置与记忆都收进溢出菜单——顶栏只留"两个入口"，
 * 其余功能不跟正文抢位置。
 */
@Composable
// 参数已按职责分组，合并成参数对象会牵动较多调用方，此处按规则豁免
@Suppress("LongParameterList")
private fun WorkbenchTopBar(
    summary: String,
    menuOpen: Boolean,
    onMenuOpenChange: (Boolean) -> Unit,
    onOpenDrawer: () -> Unit,
    onOpenConfig: () -> Unit,
    onOpenMemory: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(AppSize.Bar)
            .padding(horizontal = AppSpacing.Xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TopBarAction(
            icon = AppIcons.Menu,
            contentDescription = "任务列表",
            onClick = onOpenDrawer,
        )
        Text(
            text = summary,
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(horizontal = AppSpacing.Md),
        )
        Box {
            TopBarAction(
                icon = AppIcons.More,
                contentDescription = "更多",
                onClick = { onMenuOpenChange(true) },
            )
            DropdownMenu(
                expanded = menuOpen,
                onDismissRequest = { onMenuOpenChange(false) },
            ) {
                DropdownMenuItem(text = { Text("工作台配置") }, onClick = onOpenConfig)
                DropdownMenuItem(text = { Text("记忆") }, onClick = onOpenMemory)
            }
        }
    }
}

@Composable
private fun TopBarAction(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
) {
    val colors = AppTheme.colors
    Box(
        modifier = Modifier
            .size(AppSize.TouchTarget)
            .clip(RoundedCornerShape(AppTheme.metrics.chipRadius))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = colors.onSurfaceBase,
            modifier = Modifier.size(AppSize.Icon),
        )
    }
}

/**
 * 配置面板：把散落各处的入口按功能聚类，一处找齐。
 *
 * 只做两件事：能就地改的（风格 / 默认视图 / Coding 审批）直接改并即时落盘；
 * 需要成组表单项的（模型、权限、导航、数据）给一条深链，跳到设置页对应分类，
 * 不在面板里重造一份表单——配置项仍然只有设置页那一份真源。
 */
@Composable
// 结构完整、拆分风险高，强行拆分会牵动较多调用方，此处按规则豁免
@Suppress("LongMethod")
private fun WorkbenchConfigPanel(
    settings: AppSettings.Settings,
    currentStyle: UiStyle,
    onSave: (AppSettings.Settings) -> Unit,
    onClose: () -> Unit,
    onOpenSettingsPage: (SettingsPage) -> Unit,
) {
    val colors = AppTheme.colors
    val panelShape = RoundedCornerShape(topStart = AppTheme.metrics.cardRadius, topEnd = AppTheme.metrics.cardRadius)
    Surface(
        shape = panelShape,
        color = colors.surfaceBase,
        border = appBorderStroke(AppSize.Hairline, colors.outlineSoft),
        modifier = Modifier
            .fillMaxWidth()
            // 面板停在悬浮导航上方：底部内容不被导航压住，也不在导航底下留一条被截断的正文
            .padding(bottom = LocalNavClearance.current.calculateBottomPadding())
            // 它是真正盖住正文的一层，给一点抬手高度；工作台风格下 appElevation 自动为 no-op
            .appElevation(AppElevation.Sheet, panelShape),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = AppSize.PanelMax)
                .verticalScroll(rememberScrollState())
                .padding(
                    start = AppSpacing.Lg,
                    end = AppSpacing.Lg,
                    bottom = AppSpacing.Lg,
                    top = AppSpacing.Lg,
                ),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "工作台配置",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = colors.onSurfaceBase,
                    )
                    Spacer(Modifier.height(AppSpacing.Xxs))
                    Text(
                        "按功能归类；改完立即生效，无需重启",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceRaised,
                    )
                }
                Box(
                    modifier = Modifier
                        .size(AppSize.TouchTarget)
                        .clip(RoundedCornerShape(AppTheme.metrics.chipRadius))
                        .clickable(onClick = onClose),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        AppIcons.Close,
                        contentDescription = "关闭",
                        tint = colors.onSurfaceRaised,
                        modifier = Modifier.size(AppSize.IconSm),
                    )
                }
            }

            Spacer(Modifier.height(AppSpacing.Lg))

            ConfigGroup("外观") {
                ChoiceRow(
                    label = "界面风格",
                    options = UiStyle.values().map { it.id to it.label },
                    selected = currentStyle.id,
                    onSelect = { id -> onSave(settings.copy(uiStyle = id)) },
                )
                LinkRow("主题 / 效果 / 选项卡", "外观与导航", onClick = { onOpenSettingsPage(SettingsPage.APPEARANCE) })
            }

            ConfigGroup("模型与执行") {
                LinkRow(
                    label = "模型与接入",
                    value = settings.model.ifBlank { "未配置" },
                    onClick = { onOpenSettingsPage(SettingsPage.AI_MODELS) },
                )
                LinkRow(
                    label = "权限与能力",
                    value = "无障碍 / 悬浮窗 / 截屏",
                    onClick = { onOpenSettingsPage(SettingsPage.PERMISSIONS) },
                )
            }

            ConfigGroup("导航与数据") {
                LinkRow("数据与记忆", "导出 / 清空", onClick = { onOpenSettingsPage(SettingsPage.DATA) })
                LinkRow("关于与更新", "版本 / 频道", onClick = { onOpenSettingsPage(SettingsPage.ABOUT) })
            }

            Spacer(Modifier.height(AppSpacing.Sm))
        }
    }
}

@Composable
private fun ConfigGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
    val colors = AppTheme.colors
    Text(
        title,
        style = MaterialTheme.typography.labelSmall,
        color = colors.onSurfaceRaised,
        modifier = Modifier.padding(top = AppSpacing.Md, bottom = AppSpacing.Xs),
    )
    Column(Modifier.fillMaxWidth(), content = content)
}

/** 就地可改的一行：左侧名称，右侧是若干文字选项，选中项用底色 + 主色文字标出 */
@Composable
private fun ChoiceRow(
    label: String,
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit,
) {
    val colors = AppTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = AppSpacing.Xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = colors.onSurfaceBase,
            modifier = Modifier.weight(1f),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(AppSpacing.Xs)) {
            options.forEach { (id, text) ->
                val active = id == selected
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(AppTheme.metrics.chipRadius))
                        .background(if (active) colors.brandContainer else colors.surfaceSunken)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) { if (!active) onSelect(id) }
                        .padding(horizontal = AppSpacing.Sm, vertical = AppSpacing.Xs),
                ) {
                    Text(
                        text,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (active) colors.onBrandContainer else colors.onSurfaceRaised,
                    )
                }
            }
        }
    }
}

/** 需要成组表单的行：右侧一句摘要 + 箭头，整行可点，跳到设置页对应分类 */
@Composable
private fun LinkRow(
    label: String,
    value: String,
    onClick: () -> Unit,
) {
    val colors = AppTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            )
            .padding(vertical = AppSpacing.Sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = colors.onSurfaceBase,
            modifier = Modifier.weight(1f),
        )
        Text(
            value,
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceRaised,
        )
        Spacer(Modifier.width(AppSpacing.Xs))
        Icon(
            AppIcons.ChevronRight,
            contentDescription = null,
            tint = colors.onSurfaceRaised,
            modifier = Modifier.size(AppSize.IconSm),
        )
    }
}

