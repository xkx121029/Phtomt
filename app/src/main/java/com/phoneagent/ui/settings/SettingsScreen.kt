package com.phoneagent.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.imePadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.phoneagent.core.ai.CatalogModel
import com.phoneagent.core.ai.Endpoint
import com.phoneagent.core.ai.GlmDefaults
import com.phoneagent.core.ai.ModelAssignment
import com.phoneagent.core.ai.ModelCatalogCodec
import com.phoneagent.core.ai.ModelConfig
import com.phoneagent.core.ai.ModelRole
import com.phoneagent.data.prefs.AgentSurface
import com.phoneagent.data.prefs.AppSettings
import com.phoneagent.ui.MainViewModel
import com.phoneagent.ui.components.LocalIsExpanded
import com.phoneagent.ui.components.contentColumn
import com.phoneagent.ui.theme.AppSize
import com.phoneagent.ui.theme.ScreenTransitions
import com.phoneagent.ui.theme.motionSettings
import kotlinx.coroutines.launch

// ========== 分层导航：设置主页 → 各分类详情页 ==========

// AD_SKIP 已并入 AGENT 页（内容只有一组开关，不值得独占一级）
// MODEL_CATALOG 是「云端模型」下的二级页：模型库动辄几十上百条，不能平铺在设置页上
// QUICK_START 是「冷启动专用」的一页流程：连模型 → 给无障碍 → 发出第一个任务，
// 不参与分类导航，只从主页主操作卡 / 工作台空态 / 设置主页顶部直达
// 主题 / 界面效果 / 选项卡三页收成一页「外观与导航」（SettingsAppearance），
// 三处改的都是「看起来什么样、导航怎么排」，分开摆只会让用户来回跳
enum class SettingsPage { QUICK_START, HOME, APPEARANCE, AI_MODELS, MODEL_CATALOG, ONDEVICE, AGENT, LONG_RUN,
    PERMISSIONS, PERMISSIONS_CHANNEL, DATA, UPDATE, ABOUT, LICENSES }

@Composable
// 参数已按职责分组，合并成参数对象会牵动较多调用方，此处按规则豁免
@Suppress("LongParameterList", "LongMethod")
fun SettingsScreen(
    vm: MainViewModel,
    modifier: Modifier = Modifier,
    /**
     * 打开二级工具页（调试 / 测试）。
     *
     * 这两个入口原先在首页与 Agent / 技能并排，属于开发工具挤占日常位置；
     * 现在收进「设置 → 关于」的开发者工具分区，由外层把页面切换交给 MainActivity。
     */
    onOpenExtras: (com.phoneagent.ui.ExtrasPage) -> Unit = {},
    /**
     * 工作台配置面板的深链落点：非空时直接翻到对应设置分类，翻页后回调消费掉。
     * 与「让用户在一处集中找到配置」配套——面板只做聚类与跳转，真正的表单元数据仍在设置页。
     */
    initialPage: SettingsPage? = null,
    onInitialPageConsumed: () -> Unit = {},
    /**
     * 快速开始里「发出第一个任务」后回 Agent 页：设置页不持有 Tab 导航，
     * 由外层把页面切过去。任务本身已经由 [MainViewModel.startAgent] 起跑。
     */
    onNavigateAgent: () -> Unit = {},
) {
    val settings by vm.settingsFlow.collectAsStateWithLifecycle()

    val st = remember { SettingsState(settings) }
    // 宽屏双栏：左侧分类常驻，右侧直接翻页。
    // 手机上仍是「主页 → 二级页」的分层结构，行为与改动前一致。
    val twoPane = LocalIsExpanded.current
    // 双栏时左栏没有「主页」这一项，默认直接落在第一个分类上——
    // 一进来就是一块空白总览，等于让用户多点一次
    // 故意不用 rememberSaveable：切走设置 Tab 后组合会被销毁，saveable 会把上次的子页
    // 原样恢复回来，用户再进设置就停在半路；这里每次进入都从首页开始
    var page by remember {
        mutableStateOf(if (twoPane) SettingsPage.AI_MODELS else SettingsPage.HOME)
    }
    // 返回键分层：子页 → 设置首页；设置首页再返回才交给外层（切回首页 Tab）。
    // 之前子页直接掉回首页、下次进设置又停在原页，都是因为导航栈只有外层一层。
    // 双栏没有"子页"概念（左栏常驻），返回仍按外层的 Tab 规则走。
    BackHandler(enabled = !twoPane && page != SettingsPage.HOME) {
        page = SettingsPage.HOME
    }
    // 工作台配置面板的跳转请求：只消费一次，消费后清空，避免设置页重组时反复翻页
    LaunchedEffect(initialPage) {
        if (initialPage != null) {
            page = initialPage
            onInitialPageConsumed()
        }
    }
    // 正在挑选模型的职责（main / vision / reason）；null = 浮层收起
    var pickRole by remember { mutableStateOf<String?>(null) }
    // 挑完模型回到哪一页：从首页「常用」进来回首页，从云端模型页进来回云端模型
    var pickReturnPage by remember { mutableStateOf(SettingsPage.AI_MODELS) }

    /** 打开模型库：role 非空表示「为某个职责挑模型」，null 表示只浏览管理 */
    fun openModelCatalog(role: String?, returnPage: SettingsPage) {
        pickRole = role
        pickReturnPage = returnPage
        page = SettingsPage.MODEL_CATALOG
    }

    // 设置持久化后同步到本地表单
    LaunchedEffect(settings) { st.applyFrom(settings) }

    val scope = rememberCoroutineScope()
    fun saveNonAiSettings() {
        scope.launch { vm.saveSettings(st.toSettings()) }
    }

    // 转场走 Motion.kt 的时长/缓动，并尊重系统「减少动画」设置
    val pageTransitionMs = motionSettings().scaledDuration(ScreenTransitions.Duration)

    // 根节点保持满屏 Box：子页的页内浮层（如拉取模型的勾选浮层）各自挂在自身满屏根节点上，
    // 这里作为统一容器，后续要压全屏的内容也挂得住
    // imePadding 落在**视口**上：各设置子页自己都是 verticalScroll / LazyColumn，
    // 这里先把容器压到键盘之上，子页的滚动区自然止于键盘顶边；
    // 子页内再写 imePadding 的会被 windowInsetsPadding 消费掉，不会叠加（UX-14）
    Box(modifier = modifier.fillMaxSize().imePadding()) {
        CompositionLocalProvider(LocalSettingsTwoPane provides twoPane) {
            if (twoPane) {
                Row(Modifier.fillMaxSize()) {
                    // 分类栏与右侧详情之间一道发丝线：两栏是同层内容，不是浮层关系
                    Box(
                        Modifier
                            .width(SettingsRailWidth)
                            .fillMaxHeight()
                            .background(MaterialTheme.colorScheme.surface),
                    ) {
                        SettingsCatalogRail(
                            st = st,
                            vm = vm,
                            selected = page,
                            onSelect = { page = it },
                        )
                    }
                    Box(
                        Modifier
                            .width(1.dp)
                            .fillMaxHeight()
                            .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                    )
                    Box(
                        Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                        contentAlignment = Alignment.TopCenter,
                    ) {
                        // 详情列同样收口：平板横屏右侧有一千多 dp，输入框被拉成一条长带很难填
                        Box(Modifier.fillMaxHeight().contentColumn()) {
                            SettingsPageContent(
                                page = page,
                                st = st,
                                vm = vm,
                                pickRole = pickRole,
                                pickReturnPage = pickReturnPage,
                                transitionMs = pageTransitionMs,
                                onPage = { page = it },
                                onPickRole = { pickRole = it },
                                onOpenCatalog = { openModelCatalog(null, SettingsPage.AI_MODELS) },
                                onPickRoleInCatalog = { openModelCatalog(it, SettingsPage.AI_MODELS) },
                                onPickModelFromHome = { openModelCatalog("main", SettingsPage.HOME) },
                                saveNonAiSettings = ::saveNonAiSettings,
                                onOpenExtras = onOpenExtras,
                                onNavigateAgent = onNavigateAgent,
                            )
                        }
                    }
                }
            } else {
                // 单栏：正文铺满，页面之间做自下而上的转场
                SettingsPageContent(
                    page = page,
                    st = st,
                    vm = vm,
                    pickRole = pickRole,
                    pickReturnPage = pickReturnPage,
                    transitionMs = pageTransitionMs,
                    onPage = { page = it },
                    onPickRole = { pickRole = it },
                    onOpenCatalog = { openModelCatalog(null, SettingsPage.AI_MODELS) },
                    onPickRoleInCatalog = { openModelCatalog(it, SettingsPage.AI_MODELS) },
                    onPickModelFromHome = { openModelCatalog("main", SettingsPage.HOME) },
                    saveNonAiSettings = ::saveNonAiSettings,
                    onOpenExtras = onOpenExtras,
                    onNavigateAgent = onNavigateAgent,
                )
            }
        }
    }
}

/** 宽屏双栏时左侧分类栏的宽度：够放「图标 + 标题 + 摘要」，又不至于挤掉右侧正文 */
private val SettingsRailWidth = AppSize.Rail

/**
 * 设置页内容区（转场 + 页面分发），单栏与双栏共用。
 *
 * 转场语言、页面路由只有这一处定义：分成两份写，新增一个设置页时必然只加到一边。
 */
@Composable
// 参数已按职责分组，合并成参数对象会牵动较多调用方，此处按规则豁免
@Suppress("LongParameterList", "LongMethod", "CyclomaticComplexMethod")
private fun SettingsPageContent(
    page: SettingsPage,
    st: SettingsState,
    vm: MainViewModel,
    /** 正在挑选模型的职责（main / vision / reason）；非空时模型库页进入「选择」模式 */
    pickRole: String?,
    /** 模型库挑完/返回后落到哪一页（首页或云端模型页） */
    pickReturnPage: SettingsPage,
    transitionMs: Int,
    onPage: (SettingsPage) -> Unit,
    onPickRole: (String?) -> Unit,
    /** 进入模型库浏览管理（不挑职责） */
    onOpenCatalog: () -> Unit,
    /** 进入模型库为某个职责挑模型 */
    onPickRoleInCatalog: (String) -> Unit,
    /** 首页「常用」里的主模型行：直接进模型库挑主模型 */
    onPickModelFromHome: () -> Unit,
    saveNonAiSettings: () -> Unit,
    onOpenExtras: (com.phoneagent.ui.ExtrasPage) -> Unit,
    onNavigateAgent: () -> Unit,
) {
    AnimatedContent(
        targetState = page,
        // 转场语言与底部 Tab 完全一致：只做自下而上的升起 + 淡入，不用水平位移。
        // 沿用 MainActivity 里定下的那条全局规矩——全项目只保留自下而上的入场，
        // 不再引入水平位移；层级感交给"内容换了"本身表达。
        transitionSpec = {
            val fade = tween<Float>(transitionMs, easing = ScreenTransitions.Easing)
            val slide = tween<IntOffset>(transitionMs, easing = ScreenTransitions.Easing)
            (fadeIn(fade) + slideInVertically(slide) { full -> full / 12 })
                .togetherWith(fadeOut(fade))
        },
        label = "settings-page",
        // 不再整块让位：页面铺满到屏幕底，净空由各子页在自己的滚动内容里垫出，
        // 这样滚动视口是满高的，内容能从悬浮导航栏下面穿过去
        modifier = Modifier.fillMaxSize(),
    ) { p ->
        val backToHome = { onPage(SettingsPage.HOME) }
        // 模型库的进入与返回落点由外层（SettingsScreen）持有：从首页「常用」进来要回首页，
        // 从云端模型页进来回云端模型页，两处共用同一条路由
        when (p) {
            // 冷启动一条线：连模型 → 给无障碍 → 发出第一个任务。
            // 发任务前先等落盘完成，否则引擎可能还在读旧的 key/model（DataStore 写入是异步的）
            SettingsPage.QUICK_START -> {
                val quickStartScope = rememberCoroutineScope()
                SettingsQuickStart(
                    vm = vm,
                    st = st,
                    save = saveNonAiSettings,
                    onBack = backToHome,
                    onOpenPermissions = { onPage(SettingsPage.PERMISSIONS) },
                    onStartTask = { task ->
                        quickStartScope.launch {
                            vm.saveSettingsNow(st.toSettings())
                            vm.startAgent(task)
                            onNavigateAgent()
                        }
                    },
                )
            }
            // 双栏时右侧不再重复列一遍入口（左侧分类栏已经是导航），只留就绪度与指引
            SettingsPage.HOME ->
                if (LocalSettingsTwoPane.current) {
                    SettingsOverviewPane(
                        st = st, vm = vm, onOpen = onPage,
                        save = saveNonAiSettings, onPickModel = onPickModelFromHome,
                    )
                } else {
                    SettingsHome(
                        st = st, vm = vm, onOpen = onPage,
                        save = saveNonAiSettings, onPickModel = onPickModelFromHome,
                    )
                }
            SettingsPage.APPEARANCE -> SettingsAppearance(st, save = saveNonAiSettings, onBack = backToHome)
            SettingsPage.AI_MODELS -> SettingsAiModels(
                vm = vm, st = st,
                onBack = backToHome,
                onOpenCatalog = onOpenCatalog,
                onPickRole = onPickRoleInCatalog,
            )
            SettingsPage.MODEL_CATALOG -> SettingsModelCatalog(
                vm = vm,
                st = st,
                pickRole = pickRole,
                onBack = {
                    onPickRole(null)
                    onPage(pickReturnPage)
                },
                onPicked = { endpointId, name ->
                    pickRole?.let { applyRoleModel(st, it, endpointId, name) }
                    onPickRole(null)
                    onPage(pickReturnPage)
                    // 挑完直接落库：模型库页没有保存按钮，用户选完通常就直接退出设置了，
                    // 不在这里存会让「已选模型」看起来生效、重进设置却回退到旧值
                    saveNonAiSettings()
                },
                save = saveNonAiSettings,
            )
            SettingsPage.ONDEVICE -> SettingsOnDevice(st, save = saveNonAiSettings, onBack = backToHome)

            SettingsPage.AGENT -> SettingsAgent(st, save = saveNonAiSettings, onBack = backToHome)
            SettingsPage.LONG_RUN -> SettingsLongRun(vm = vm, onBack = backToHome)
            SettingsPage.PERMISSIONS -> SettingsPermissions(vm = vm, st = st, save = saveNonAiSettings,
                onBack = backToHome)
            // 首页「执行通道」格直落本页的「执行通道」段：那格回答的就是通道通不通，
            // 落「授权」段等于让用户在同一页里再点一次分段
            SettingsPage.PERMISSIONS_CHANNEL -> SettingsPermissions(vm = vm, st = st, save = saveNonAiSettings,
                onBack = backToHome, startOnChannel = true)
            SettingsPage.DATA -> SettingsData(
                vm = vm, st = st,
                save = saveNonAiSettings,
                onBack = backToHome,
            )
            SettingsPage.UPDATE -> SettingsUpdate(
                vm = vm, st = st,
                save = saveNonAiSettings,
                onBack = backToHome,
            )
            SettingsPage.ABOUT -> SettingsAbout(
                onBack = backToHome,
                onOpenDebug = { onOpenExtras(com.phoneagent.ui.ExtrasPage.Debug) },
                onOpenTest = { onOpenExtras(com.phoneagent.ui.ExtrasPage.Test) },
                onOpenLicenses = { onPage(SettingsPage.LICENSES) },
                onOpenUpdate = { onPage(SettingsPage.UPDATE) },
                onOpenQuickStart = { onPage(SettingsPage.QUICK_START) },
            )
            // 许可是关于的二级页，但返回仍按两层口径回设置首页：
            // 不做「三级页」导航栈，否则系统返回与其它子页的行为就不一致
            SettingsPage.LICENSES -> SettingsLicenses(onBack = backToHome)
        }
    }
}

// ========== 本地编辑状态 ==========

/** 设置页本地编辑状态：所有可编辑配置项 + 标定面板展开状态 */
// 表单字段与派生读写天然多，函数数超阈值是结构使然；拆成多个类反而让「一处保存」变难追踪
@Suppress("TooManyFunctions")
class SettingsState(initial: AppSettings.Settings) {
    /**
     * 最近一次落库的设置快照。
     *
     * [toSettings] 以它为基底做 copy：表单只镜像了「可编辑项」，Settings 里还有其他
     * 字段（未来新增或只由别处写入的）。若逐字段重建对象，这些字段会在任一处保存时
     * 被悄悄打回默认值——这种丢失很难在测试里发现，所以基底必须跟着 applyFrom 更新。
     */
    private var base = initial

    /**
     * 职责分配（role.key → 端点 + 模型）。
     *
     * 端点表与模型库仍是可编辑的 SnapshotStateList；地址 / Key / 模型名不再各存一份，
     * 全部由「分配 + 端点表」派生，改端点 Key 会立刻反映到对应职责，不会再出现双轨漂移。
     */
    var assignments by mutableStateOf(initial.modelConfig.assignments)
        private set

    private fun endpointOf(role: ModelRole): Endpoint? {
        val id = assignments[role.key]?.endpointId ?: return null
        return endpoints.firstOrNull { it.id == id }
    }

    /** 把某职责指向一个地址：端点不存在则补建，分配记录随之更新 */
    private fun assignEndpoint(role: ModelRole, url: String, defaultModel: String) {
        val id = ModelCatalogCodec.endpointId(url)
        val current = assignments[role.key]
        if (id.isBlank()) {
            val model = current?.model ?: defaultModel
            assignments = assignments + (role.key to ModelAssignment(endpointId = "", model = model))
            return
        }
        if (endpoints.none { it.id == id }) {
            endpoints.add(Endpoint(id = id, baseUrl = url.trim(), apiKey = ""))
        }
        val model = current?.model ?: defaultModel
        assignments = assignments + (role.key to ModelAssignment(endpointId = id, model = model))
    }

    /** 指定某职责的模型名；首次指定时把默认端点一并落成分配，避免「有模型没地址」的半截状态 */
    private fun assignModel(role: ModelRole, model: String) {
        val current = assignments[role.key]
        if (current == null) {
            assignEndpoint(role, defaultUrlOf(role), model)
        } else {
            assignments = assignments + (role.key to current.copy(model = model))
        }
    }

    /** 改某职责所属端点的 Key；分配不存在时先按默认地址补一条 */
    private fun assignKey(role: ModelRole, key: String, defaultUrl: String, defaultModel: String) {
        if (assignments[role.key]?.endpointId.isNullOrBlank()) {
            assignEndpoint(role, defaultUrl, defaultModel)
        }
        val id = assignments[role.key]?.endpointId ?: return
        val i = endpoints.indexOfFirst { it.id == id }
        if (i >= 0) endpoints[i] = endpoints[i].copy(apiKey = key)
    }

    private fun defaultUrlOf(role: ModelRole): String = when (role) {
        ModelRole.ASR -> ""
        else -> GlmDefaults.BASE_URL
    }

    /**
     * 确保主模型有一条分配记录。
     *
     * 冷启动路径（快速开始 / 开屏引导）会先写端点再落库；若用户只填了地址没碰模型名，
     * 分配可能还没建，落库后主模型会回落默认值。这里在提交前补一次。
     */
    fun ensureMainAssignment() {
        if (!assignments.containsKey(ModelRole.MAIN.key)) {
            assignEndpoint(ModelRole.MAIN, baseUrl, model)
        }
    }

    /** 端点地址改写后，把指向旧 id 的职责分配一起迁到新 id，避免职责变成孤儿 */
    fun renameEndpointId(oldId: String, newId: String) {
        if (oldId == newId) return
        assignments = assignments.mapValues { (_, a) ->
            if (a.endpointId == oldId) a.copy(endpointId = newId) else a
        }
    }

    /** 删除端点：连带清掉它的模型条目与指向它的职责分配 */
    fun removeEndpoint(endpointId: String) {
        endpoints.removeAll { it.id == endpointId }
        catalog.removeAll { it.endpointId == endpointId }
        assignments = assignments.filterValues { it.endpointId != endpointId }
    }

    /** 主模型 API 地址；从未配置过时回落默认端点 */
    var baseUrl: String
        get() = if (assignments.containsKey(ModelRole.MAIN.key)) endpointOf(ModelRole.MAIN)?.baseUrl ?: ""
        else GlmDefaults.BASE_URL
        set(v) = assignEndpoint(ModelRole.MAIN, v, model)

    /** 主模型 API Key；由主模型所属端点提供 */
    var apiKey: String
        get() = endpointOf(ModelRole.MAIN)?.apiKey ?: ""
        set(v) = assignKey(ModelRole.MAIN, v, baseUrl, model)

    /** 主模型名；从未配置过时回落默认模型 */
    var model: String
        get() = if (assignments.containsKey(ModelRole.MAIN.key)) assignments[ModelRole.MAIN.key]?.model ?: ""
        else GlmDefaults.MODEL
        set(v) = assignModel(ModelRole.MAIN, v)

    var mainVisionMode by mutableStateOf(initial.mainVisionMode)
    /** 结构化输出三态：AUTO/ON/OFF，判定口径见 com.phoneagent.core.ai.StructuredOutputRouting */
    var structuredOutputMode by mutableStateOf(initial.structuredOutputMode)
    var maxSteps by mutableIntStateOf(initial.maxSteps)
    var attachScreenshot by mutableStateOf(initial.attachScreenshot)
    var promptLanguage by mutableStateOf(initial.promptLanguage)
    /** 是否允许 http 明文端点；默认禁止，开启会提示 Key 明文传输 */
    var allowCleartext by mutableStateOf(initial.allowCleartext)
    /** 自定义系统提示词：留空=用内置提示词；非空=整体替换内置系统提示词 */
    var systemPrompt by mutableStateOf(initial.systemPrompt)

    /** 视觉模型 API 地址；从未配置过时回落默认端点 */
    var visionBaseUrl: String
        get() = if (assignments.containsKey(ModelRole.VISION.key)) endpointOf(ModelRole.VISION)?.baseUrl ?: ""
        else GlmDefaults.BASE_URL
        set(v) = assignEndpoint(ModelRole.VISION, v, visionModel)

    /** 视觉模型名；从未配置过时回落默认视觉模型 */
    var visionModel: String
        get() = if (assignments.containsKey(ModelRole.VISION.key)) assignments[ModelRole.VISION.key]?.model ?: ""
        else GlmDefaults.VISION_MODEL
        set(v) = assignModel(ModelRole.VISION, v)

    /** 视觉模型 API Key；由视觉模型所属端点提供 */
    var visionApiKey: String
        get() = endpointOf(ModelRole.VISION)?.apiKey ?: ""
        set(v) = assignKey(ModelRole.VISION, v, visionBaseUrl, visionModel)

    /** 思考模型 API 地址；从未配置过时回落默认端点 */
    var reasonBaseUrl: String
        get() = if (assignments.containsKey(ModelRole.REASON.key)) endpointOf(ModelRole.REASON)?.baseUrl ?: ""
        else GlmDefaults.BASE_URL
        set(v) = assignEndpoint(ModelRole.REASON, v, reasonModel)

    /** 思考模型名；从未配置过时回落默认思考模型 */
    var reasonModel: String
        get() = if (assignments.containsKey(ModelRole.REASON.key)) assignments[ModelRole.REASON.key]?.model ?: ""
        else GlmDefaults.REASON_MODEL
        set(v) = assignModel(ModelRole.REASON, v)

    /** 思考模型 API Key；由思考模型所属端点提供 */
    var reasonApiKey: String
        get() = endpointOf(ModelRole.REASON)?.apiKey ?: ""
        set(v) = assignKey(ModelRole.REASON, v, reasonBaseUrl, reasonModel)

    // 语音输入：OpenAI 兼容 /audio/transcriptions；留空回退系统识别
    var asrBaseUrl: String
        get() = endpointOf(ModelRole.ASR)?.baseUrl ?: ""
        set(v) = assignEndpoint(ModelRole.ASR, v, asrModel)

    var asrModel: String
        get() = assignments[ModelRole.ASR.key]?.model ?: ""
        set(v) = assignModel(ModelRole.ASR, v)

    var asrApiKey: String
        get() = endpointOf(ModelRole.ASR)?.apiKey ?: ""
        set(v) = assignKey(ModelRole.ASR, v, asrBaseUrl, asrModel)
    var mainThinking by mutableStateOf(initial.mainThinking)
    var enableReview by mutableStateOf(initial.enableReview)
    var visionEnabled by mutableStateOf(initial.visionEnabled)
    var visionMode by mutableStateOf(initial.visionMode)
    var enableExternalVision by mutableStateOf(initial.enableExternalVision)
    var smartVisionRoute by mutableStateOf(initial.smartVisionRoute)
    var enableOnDeviceVisionDecision by mutableStateOf(initial.enableOnDeviceVisionDecision)
    var enableChain by mutableStateOf(initial.enableChain)
    var chainOrder by mutableStateOf(initial.chainOrder)
    var edgeInsetTop by mutableIntStateOf(initial.edgeInsetTop)
    var edgeInsetBottom by mutableIntStateOf(initial.edgeInsetBottom)
    var edgeInsetLeft by mutableIntStateOf(initial.edgeInsetLeft)
    var edgeInsetRight by mutableIntStateOf(initial.edgeInsetRight)
    var cornerRadius by mutableIntStateOf(initial.cornerRadius)
    var edgeLightingWidth by mutableIntStateOf(initial.edgeLightingWidth)

    var floatingWindowEnabled by mutableStateOf(initial.floatingWindowEnabled)
    var executionChannel by mutableStateOf(initial.executionChannel)
    var actionMode by mutableStateOf(initial.actionMode)
    var marqueeHeight by mutableIntStateOf(initial.marqueeHeight)
    var marqueeAutoColor by mutableStateOf(initial.marqueeAutoColor)
    var marqueeColors by mutableStateOf(initial.marqueeColors)
    var cursorOverlayEnabled by mutableStateOf(initial.cursorOverlayEnabled)
    var cursorClickSync by mutableStateOf(initial.cursorClickSync)
    /** 页面记忆：自动记忆页面热点与路径，屏幕标记 + AI 参考 */
    var pageMemoryEnabled by mutableStateOf(initial.pageMemoryEnabled)
    /** 副屏模式：任务在模拟辅助显示上运行，不抢用户前台 */
    var virtualDisplayEnabled by mutableStateOf(initial.virtualDisplayEnabled)
    /** 主题：无框线模式。开启后卡片 / 面板 / 输入面的装饰性描边一律不画 */
    var borderless by mutableStateOf(initial.borderless)
    /** 主题：配色方案（ThemePalette.id） */
    var palette by mutableStateOf(initial.palette)
    /** 主题：磨砂浓淡微调（-25~25，0 = 色板默认），负更透正更实 */
    var glassTintOffset by mutableIntStateOf(initial.glassTintOffset)
    /** 界面风格预设：classic / workbench，见 [com.phoneagent.ui.theme.UiStyle] */
    var uiStyle by mutableStateOf(initial.uiStyle)
    /** 主题皮肤：legacy / graphite，见 [com.phoneagent.ui.theme.ThemeSkin] */
    var skin by mutableStateOf(initial.skin)
    // 模型库：端点 + 模型条目（列表用 SnapshotStateList，编辑后 Compose 才能感知）
    val endpoints = mutableStateListOf<Endpoint>().apply { addAll(initial.endpoints) }
    val catalog = mutableStateListOf<CatalogModel>().apply { addAll(initial.catalog) }
    var skipVisionDescWhenMainSees by mutableStateOf(initial.skipVisionDescWhenMainSees)
    // 自动更新：服务地址 / 接收频道 / 启动时自动检查
    var updateBaseUrl by mutableStateOf(initial.updateBaseUrl)
    var updateChannel by mutableStateOf(initial.updateChannel)
    var autoCheckUpdate by mutableStateOf(initial.autoCheckUpdate)
    // 云端执行文档：开关 / 服务地址 / 缓存有效期 / 注入预算（同步状态只读，不回写）
    var docSyncEnabled by mutableStateOf(initial.docSyncEnabled)
    var docBaseUrl by mutableStateOf(initial.docBaseUrl)
    var docTtlMinutes by mutableIntStateOf(initial.docTtlMinutes)
    var docMaxChars by mutableIntStateOf(initial.docMaxChars)
    /** 同步状态（只读展示；由 AgentDocRepository 写回 DataStore） */
    var docLastSyncAt by mutableLongStateOf(initial.docLastSyncAt)
    var docCount by mutableIntStateOf(initial.docCount)
    var docLastError by mutableStateOf(initial.docLastError)
    // 云端反馈：默认关闭；开启后任务结束上传去隐私的执行数据
    var feedbackUploadEnabled by mutableStateOf(initial.feedbackUploadEnabled)
    var feedbackBaseUrl by mutableStateOf(initial.feedbackBaseUrl)
    // 对外控制接口：Tasker 等广播下发任务的开关与口令
    var externalControlEnabled by mutableStateOf(initial.externalControlEnabled)
    var externalControlToken by mutableStateOf(initial.externalControlToken)
    var calibrationExpanded by mutableStateOf(false)
    // 编码 agent 审批档位（ask/risky/bypass，Superagent 融合 Phase 6）
    var codingApprovalMode by mutableStateOf(initial.codingApprovalMode)
    // 底部 Tab 顺序与可见性（Tab id 列表，Superagent 融合 Phase 6）
    var tabOrder by mutableStateOf(initial.tabOrder)
    var tabVisible by mutableStateOf(initial.tabVisible)
    // 启动默认页（Tab id；打开软件直接落到该页，隐藏的 Tab 由主界面回落首页）
    var defaultTab by mutableStateOf(initial.defaultTab)
    // 工作台形态：分开显示（操控 / 对话 / 编码各占一个 Tab）或操控+对话合为一个 Agent 页（编码仍是 Coding 页）
    var agentSurface by mutableStateOf(AgentSurface.normalize(initial.agentSurface))

    fun applyFrom(s: AppSettings.Settings) {
        base = s
        // 模型配置整体回填：分配 + 端点 + 模型库一次到位，扁平字段由它们派生
        assignments = s.modelConfig.assignments
        endpoints.clear()
        endpoints.addAll(s.modelConfig.endpoints)
        catalog.clear()
        catalog.addAll(s.modelConfig.catalog)
        mainVisionMode = s.mainVisionMode
        structuredOutputMode = s.structuredOutputMode
        maxSteps = s.maxSteps
        attachScreenshot = s.attachScreenshot
        promptLanguage = s.promptLanguage
        allowCleartext = s.allowCleartext
        systemPrompt = s.systemPrompt
        mainThinking = s.mainThinking
        enableReview = s.enableReview
        visionEnabled = s.visionEnabled
        visionMode = s.visionMode
        // 这两项 toSettings() 里有、applyFrom 原先漏了，导致保存后开关编辑态不回填
        enableExternalVision = s.enableExternalVision
        smartVisionRoute = s.smartVisionRoute
        enableOnDeviceVisionDecision = s.enableOnDeviceVisionDecision
        enableChain = s.enableChain
        chainOrder = s.chainOrder
        edgeInsetTop = s.edgeInsetTop
        edgeInsetBottom = s.edgeInsetBottom
        edgeInsetLeft = s.edgeInsetLeft
        edgeInsetRight = s.edgeInsetRight
        cornerRadius = s.cornerRadius
        edgeLightingWidth = s.edgeLightingWidth
        floatingWindowEnabled = s.floatingWindowEnabled
        executionChannel = s.executionChannel
        actionMode = s.actionMode
        marqueeHeight = s.marqueeHeight
        marqueeAutoColor = s.marqueeAutoColor
        marqueeColors = s.marqueeColors
        cursorOverlayEnabled = s.cursorOverlayEnabled
        cursorClickSync = s.cursorClickSync
        pageMemoryEnabled = s.pageMemoryEnabled
        virtualDisplayEnabled = s.virtualDisplayEnabled
        borderless = s.borderless
        palette = s.palette
        glassTintOffset = s.glassTintOffset
        uiStyle = s.uiStyle
        skin = s.skin
        skipVisionDescWhenMainSees = s.skipVisionDescWhenMainSees
        updateBaseUrl = s.updateBaseUrl
        updateChannel = s.updateChannel
        autoCheckUpdate = s.autoCheckUpdate
        docSyncEnabled = s.docSyncEnabled
        docBaseUrl = s.docBaseUrl
        docTtlMinutes = s.docTtlMinutes
        docMaxChars = s.docMaxChars
        docLastSyncAt = s.docLastSyncAt
        docCount = s.docCount
        docLastError = s.docLastError
        feedbackUploadEnabled = s.feedbackUploadEnabled
        feedbackBaseUrl = s.feedbackBaseUrl
        externalControlEnabled = s.externalControlEnabled
        externalControlToken = s.externalControlToken
        // 审批档位与 Tab 配置同回填：漏了的话任一设置页保存一次就会把它们打回默认值
        codingApprovalMode = s.codingApprovalMode
        tabOrder = s.tabOrder
        tabVisible = s.tabVisible
        defaultTab = s.defaultTab
        agentSurface = AgentSurface.normalize(s.agentSurface)
    }

    /**
     * 端点落库前归一化：id 由地址推导、地址为空的行丢弃、同址去重
     * —— 编辑期允许"地址还没填"的临时行，但它不该被写进设置。
     */
    private fun normalizedEndpoints(): List<Endpoint> = endpoints
        .mapNotNull { ep ->
            val id = ModelCatalogCodec.endpointId(ep.baseUrl)
            if (id.isBlank()) null
            else Endpoint(id = id, baseUrl = ep.baseUrl.trim(), apiKey = ep.apiKey.trim(), protocol = ep.protocol,
                guidedDecoding = ep.guidedDecoding)
        }
        .distinctBy { it.id }

    /** 模型条目只留下指向现存端点的；端点地址改写后条目已随行迁移，这里再兜一次保证无孤儿 */
    private fun normalizedCatalog(): List<CatalogModel> {
        val ids = normalizedEndpoints().map { it.id }.toSet()
        return catalog
            .map { it.copy(endpointId = ModelCatalogCodec.endpointId(it.endpointId), name = it.name.trim()) }
            .filter { it.endpointId in ids && it.name.isNotBlank() }
            .distinctBy { it.endpointId to it.name }
    }

    /** 职责分配落库前归一化：端点 id 归一、模型名去空白、只留指向现存端点的分配 */
    private fun normalizedAssignments(): Map<String, ModelAssignment> {
        val ids = normalizedEndpoints().map { it.id }.toSet()
        return assignments
            .mapValues { (_, a) ->
                a.copy(endpointId = ModelCatalogCodec.endpointId(a.endpointId), model = a.model.trim())
            }
            .filterValues { it.endpointId.isBlank() || it.endpointId in ids }
    }

    // 结构完整、拆分风险高，强行拆分会牵动较多调用方，此处按规则豁免
    @Suppress("LongMethod")
    fun toSettings() = base.copy(
        modelConfig = ModelConfig(
            endpoints = normalizedEndpoints(),
            catalog = normalizedCatalog(),
            assignments = normalizedAssignments(),
        ),
        mainVisionMode = mainVisionMode,
        structuredOutputMode = structuredOutputMode,
        maxSteps = maxSteps,
        attachScreenshot = attachScreenshot,
        promptLanguage = promptLanguage,
        allowCleartext = allowCleartext,
        systemPrompt = systemPrompt,
        mainThinking = mainThinking,
        enableReview = enableReview,
        visionEnabled = visionEnabled,
        visionMode = visionMode,
        enableExternalVision = enableExternalVision,
        smartVisionRoute = smartVisionRoute,
        enableOnDeviceVisionDecision = enableOnDeviceVisionDecision,
        enableChain = enableChain,
        chainOrder = chainOrder,
        edgeInsetTop = edgeInsetTop,
        edgeInsetBottom = edgeInsetBottom,
        edgeInsetLeft = edgeInsetLeft,
        edgeInsetRight = edgeInsetRight,
        cornerRadius = cornerRadius,
        edgeLightingWidth = edgeLightingWidth,
        floatingWindowEnabled = floatingWindowEnabled,
        executionChannel = executionChannel,
        actionMode = actionMode,
        marqueeHeight = marqueeHeight,
        marqueeAutoColor = marqueeAutoColor,
        marqueeColors = marqueeColors,
        cursorOverlayEnabled = cursorOverlayEnabled,
        cursorClickSync = cursorClickSync,
        pageMemoryEnabled = pageMemoryEnabled,
        virtualDisplayEnabled = virtualDisplayEnabled,
        borderless = borderless,
        palette = palette,
        glassTintOffset = glassTintOffset,
        uiStyle = uiStyle,
        skin = skin,
        skipVisionDescWhenMainSees = skipVisionDescWhenMainSees,
        updateBaseUrl = updateBaseUrl,
        updateChannel = updateChannel,
        autoCheckUpdate = autoCheckUpdate,
        docSyncEnabled = docSyncEnabled,
        docBaseUrl = docBaseUrl,
        docTtlMinutes = docTtlMinutes,
        docMaxChars = docMaxChars,
        feedbackUploadEnabled = feedbackUploadEnabled,
        feedbackBaseUrl = feedbackBaseUrl,
        externalControlEnabled = externalControlEnabled,
        externalControlToken = externalControlToken.trim(),
        codingApprovalMode = codingApprovalMode,
        tabOrder = tabOrder,
        tabVisible = tabVisible,
        defaultTab = defaultTab,
        agentSurface = agentSurface,
    )
}