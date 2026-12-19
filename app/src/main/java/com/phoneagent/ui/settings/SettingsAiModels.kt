package com.phoneagent.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.phoneagent.core.ai.CatalogModel
import com.phoneagent.core.ai.Endpoint
import com.phoneagent.core.ai.ModelCatalogCodec
import com.phoneagent.core.ai.ProviderPresets
import com.phoneagent.ui.MainViewModel
import com.phoneagent.ui.components.LocalNavClearance
import com.phoneagent.ui.components.rememberHapticClick
import com.phoneagent.ui.icons.AppIcons
import com.phoneagent.ui.theme.AppSpacing
import com.phoneagent.ui.theme.AppTheme
import kotlinx.coroutines.launch

/**
 * AI 模型配置页：端点（地址 + 密钥）→ 模型库入口 → 职责分配（哪个职责用哪个模型）。
 *
 * 填好地址与 Key 点「拉取模型」后立刻弹选择浮层，勾中的才进模型库；
 * 模型库本身收进二级页 [SettingsModelCatalog]——库里动辄几十上百个模型，
 * 平铺在本页会把「端点 / 职责」两件事挤散。职责行只记「模型名」，
 * 地址与 Key 一律由所属端点提供，避免同一个地址在页面里填三遍。
 */
@Composable
internal fun SettingsAiModels(
    vm: MainViewModel,
    st: SettingsState,
    onBack: () -> Unit,
    onOpenCatalog: () -> Unit,
    // 模型选择浮层由 SettingsScreen 在页面根节点上渲染：本页根容器是可滚动的，
    // 浮层挂在这里拿不到「满屏」的高度约束，会被压成 0
    onPickRole: (String) -> Unit,
) {
    // 拉取结果 → 勾选入库浮层。浮层挂在本页自己的满屏 Box 上：主体是可滚动 Column，
    // 直接挂进去同样拿不到高度约束，列表的 weight 会塌成 0
    var fetched by remember { mutableStateOf<FetchedModels?>(null) }
    Box(Modifier.fillMaxSize()) {
        AiModelsPage(
            vm = vm,
            st = st,
            onBack = onBack,
            onOpenCatalog = onOpenCatalog,
            onPickRole = onPickRole,
            onFetched = { fetched = it },
        )
        fetched?.let { f ->
            ModelImportDialog(
                endpointLabel = f.endpointLabel,
                names = f.names,
                existing = st.catalog.filter { it.endpointId == f.endpointId }.map { it.name }.toSet(),
                onConfirm = { picked ->
                    picked.forEach { name ->
                        if (st.catalog.none { it.endpointId == f.endpointId && it.name == name }) {
                            st.catalog.add(CatalogModel(endpointId = f.endpointId, name = name))
                        }
                    }
                    fetched = null
                },
                onDismiss = { fetched = null },
            )
        }
    }
}

/** 一次「拉取模型」的结果：端点 + 服务端返回的模型名，交给根节点浮层勾选入库 */
private data class FetchedModels(val endpointId: String, val endpointLabel: String, val names: List<String>)

/**
 * 模型页顶部的验证结论横幅。
 *
 * 首页的状态条与主卡片只说「未验证 / 验证失败」，用户点进来必须能在第一屏看到同一句话和失败原因，
 * 否则「去修复」只是把人送到一堆输入框前。文案与首页共用同一个四态，不另算一遍。
 */
@Composable
private fun ModelVerificationBanner(trust: com.phoneagent.core.ai.ModelTrust.Snapshot) {
    if (trust.state == com.phoneagent.core.ai.ModelTrust.State.UNCONFIGURED) return
    val tone = when (trust.state) {
        com.phoneagent.core.ai.ModelTrust.State.VERIFIED -> AppTheme.colors.success
        com.phoneagent.core.ai.ModelTrust.State.UNVERIFIED -> AppTheme.colors.warning
        else -> MaterialTheme.colorScheme.error
    }
    val age = com.phoneagent.core.ai.ModelTrust.describeAge(System.currentTimeMillis(), trust.verifiedAt)
        .ifBlank { "" }
    val text = when (trust.state) {
        com.phoneagent.core.ai.ModelTrust.State.VERIFIED -> "已验证 · $age 连接正常，可以放心下达任务"
        com.phoneagent.core.ai.ModelTrust.State.UNVERIFIED ->
            "尚未验证：这份配置还没有测试过连接。填好地址与 Key 后点「测试所有 API」验证一次"
        com.phoneagent.core.ai.ModelTrust.State.FAILED ->
            "上次验证失败${age.takeIf { it.isNotBlank() }?.let { "（$it）" } ?: ""}：${trust.error}"
        com.phoneagent.core.ai.ModelTrust.State.UNCONFIGURED -> ""
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = AppSpacing.Lg, vertical = AppSpacing.Sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AppSpacing.Sm),
    ) {
        Box(Modifier.size(7.dp).clip(CircleShape).background(tone))
        Text(text, style = MaterialTheme.typography.bodySmall, color = tone)
    }
}

@Composable
// 参数已按职责分组，合并成参数对象会牵动较多调用方，此处按规则豁免
@Suppress("LongParameterList", "LongMethod", "CyclomaticComplexMethod")
private fun AiModelsPage(
    vm: MainViewModel,
    st: SettingsState,
    onBack: () -> Unit,
    onOpenCatalog: () -> Unit,
    onPickRole: (String) -> Unit,
    onFetched: (FetchedModels) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val buzz = rememberHapticClick()
    var presetHint by remember { mutableStateOf<String?>(null) }
    // 拉模型：提示只挂在发起的那张端点卡上，避免一份提示串到所有卡片
    var fetchingEndpointId by remember { mutableStateOf<String?>(null) }
    var fetchHintFor by remember { mutableStateOf<String?>(null) }
    var fetchHint by remember { mutableStateOf<String?>(null) }
    // 验证结论取自**已保存**的配置，不是表单：表单改了还没保存时，首页那份结论仍然有效
    val savedSettings by vm.settingsFlow.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            // 键盘弹起时先把滚动**视口**压到键盘之上（UX-14）：imePadding 必须落在
            // verticalScroll 外面。写在滚动内容里（本轮之前的写法）只会给内容末尾加一段
            // 空白，视口照旧铺到屏幕底，获焦的输入框一动不动地停在键盘背后——
            // HAPP-58 的 dump 就是这个现场：IME 顶边 y=1507，API Key 框在 1728–1888 未变
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = SettingsScreenPad)
            // 悬浮导航栏浮在内容之上：滚动视口铺到屏幕底，只给末项让出净空
            .padding(LocalNavClearance.current),
    ) {
        SettingsPageHeader("云端模型", onBack, subtitle = "端点、模型库与职责分配")
        Spacer(Modifier.height(AppTheme.metrics.pagePad))

        // 顶部先说清「上一次验证是什么结论」：首页报「未验证 / 验证失败」时，
        // 用户点进来的第一屏必须能看到同一句话和失败原因，否则「去修复」等于没说（UX-01）
        ModelVerificationBanner(savedSettings.modelTrust)

        // ========== A 端点 ==========
        SettingsSection(
            title = "端点",
            subtitle = "API 地址与密钥；一个端点下可以放多个模型",
            tone = SettingsTone.Brand,
        ) {
            Column(Modifier.padding(horizontal = AppSpacing.Lg, vertical = AppSpacing.Sm)) {
                // 快捷预设：点一下填好地址 + 主/视觉/思考模型，并把它们写进端点与模型库
                Text("快捷预设", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
                Spacer(Modifier.height(AppSpacing.Sm))
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(AppSpacing.Sm),
                ) {
                    ProviderPresets.all.forEach { preset ->
                        FilterChip(
                            selected = st.baseUrl.trim().trimEnd('/') == preset.baseUrl,
                            onClick = {
                                buzz()
                                applyProviderPreset(st, preset)
                                presetHint = "已套用「${preset.name}」：${preset.model}（端点与模型已入库）"
                            },
                            label = {
                                Text(preset.name, style = MaterialTheme.typography.labelMedium, maxLines = 1)
                            },
                        )
                    }
                }
                presetHint?.let { hint ->
                    Spacer(Modifier.height(AppSpacing.Xs))
                    Text(
                        hint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(AppSpacing.Md))
                Text(
                    "https 可直接使用；http:// 默认禁止，需要连接内网/自建服务时在下方打开「允许 http 端点」",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(AppSpacing.Md))

                st.endpoints.toList().forEachIndexed { idx, ep ->
                    if (idx > 0) Spacer(Modifier.height(AppSpacing.Md))
                    EndpointCard(
                        baseUrl = ep.baseUrl,
                        apiKey = ep.apiKey,
                        modelCount = st.catalog.count { it.endpointId == ep.id },
                        fetching = fetchingEndpointId == ep.id,
                        hint = fetchHint.takeIf { fetchHintFor == ep.id },
                        protocol = ep.protocol,
                        onProtocol = { st.endpoints.setProtocol(ep.id, it) },
                        guidedDecoding = ep.guidedDecoding,
                        onGuidedDecoding = { st.endpoints.setGuidedDecoding(ep.id, it) },
                        onBaseUrl = { renameEndpoint(st, ep.id, it) },
                        onApiKey = { st.endpoints.setKey(ep.id, it) },
                        onFetch = {
                            val target = ep
                            fetchHintFor = target.id
                            if (target.baseUrl.isBlank()) {
                                fetchHint = "请先填写 API 地址"
                            } else {
                                scope.launch {
                                    fetchingEndpointId = target.id
                                    fetchHint = "正在获取模型列表…"
                                    val r = vm.listModels(target.baseUrl, target.apiKey, target.protocol)
                                    if (r.isSuccess) {
                                        val clean = r.getOrDefault(emptyList())
                                            .map { it.trim() }
                                            .filter { it.isNotBlank() }
                                            .distinct()
                                        fetchHint = null
                                        // 拉到就直接给勾选浮层：不再静默全量入库——
                                        // 几十上百个模型一次全塞进去，模型库立刻没法挑
                                        onFetched(FetchedModels(target.id, endpointHost(target.baseUrl), clean))
                                    } else {
                                        fetchHint = r.exceptionOrNull()?.message ?: "获取模型列表失败"
                                    }
                                    fetchingEndpointId = null
                                }
                            }
                        },
                        onDelete = {
                            buzz()
                            // 端点、模型条目、指向它的职责分配一起清掉，避免留下孤儿
                            st.removeEndpoint(ep.id)
                            fetchHintFor = null
                            fetchHint = null
                        },
                    )
                }

                Spacer(Modifier.height(AppSpacing.Md))
                val hasBlank = st.endpoints.any { it.baseUrl.isBlank() }
                OutlinedButton(
                    onClick = {
                        buzz()
                        st.endpoints.add(Endpoint(id = "", baseUrl = "", apiKey = ""))
                    },
                    enabled = !hasBlank,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (hasBlank) "请先填写上面新增的端点" else "添加端点") }
            }

            SettingsDivider(inset = false)
            SettingsToggleRow(
                title = "允许 http 端点",
                subtitle = "默认禁止明文。开启后 API Key 与聊天内容会明文经过网络，只建议用于本机或可信内网",
                value = st.allowCleartext,
            ) {
                buzz()
                st.allowCleartext = it
                vm.saveSettings(st.toSettings())
            }
        }

        Spacer(Modifier.height(AppSpacing.Lg))

        // ========== B 模型库（入口） ==========
        // 库里的模型通常几十上百条，平铺在本页会把端点与职责两件事挤散，故收进二级页
        SettingsSection(
            title = "模型库",
            subtitle = "已入库的模型与能力徽章",
            tone = SettingsTone.Brand,
        ) {
            SettingsRow(
                icon = AppIcons.ListTodo,
                title = "已入库模型",
                subtitle = "查看能力徽章 / 重新探测",
                tone = SettingsTone.Brand,
                summary = "${st.catalog.size} 个 · ${st.endpoints.size} 个端点",
                onClick = onOpenCatalog,
            )
        }

        Spacer(Modifier.height(AppSpacing.Lg))

        // ========== C 职责分配 ==========
        SettingsSection(
            title = "职责分配",
            subtitle = "点一行更换该职责使用的模型；长按拖动排序",
            tone = SettingsTone.Brand,
        ) {
            SettingsToggleRow(
                title = "主模型思考",
                subtitle = "主模型支持深度思考时，规划/重规划直接由主模型完成",
                value = st.mainThinking,
            ) { st.mainThinking = it }
            SettingsDivider(inset = false)
            SettingsToggleRow(
                title = "执行审核（审核者）",
                subtitle = "每个动作由审核者 AI 复核是否有页面依据，防止点到不存在的控件",
                value = st.enableReview,
            ) { st.enableReview = it }
            SettingsDivider(inset = false)
            SettingsToggleRow(
                title = "链路聚合（增强）",
                subtitle = "开启后思考模型参与规划/重规划等复杂任务",
                value = st.enableChain,
            ) { st.enableChain = it }

            Column(Modifier.padding(horizontal = AppSpacing.Lg, vertical = AppSpacing.Sm)) {
                val chainItems = remember { mutableStateListOf(*st.chainOrder.takeIf { it.isNotEmpty() }?.toTypedArray() ?: arrayOf("main", "vision", "reason")) }
                ReorderableColumn(items = chainItems) { key, dragHandle ->
                    when (key) {
                        "main" -> RoleRow(
                            dragHandle = dragHandle,
                            title = "主模型",
                            subtitle = "每步执行决策",
                            model = st.model,
                            endpointLabel = endpointLabelOf(st, st.baseUrl),
                            showToggle = false,
                            enabled = true,
                            onToggle = {},
                            onClick = { buzz(); onPickRole("main") },
                        )
                        "vision" -> RoleRow(
                            dragHandle = dragHandle,
                            title = "视觉模型",
                            subtitle = "截图描述 + 定位点击坐标",
                            model = st.visionModel,
                            endpointLabel = endpointLabelOf(st, st.visionBaseUrl),
                            showToggle = true,
                            enabled = st.visionEnabled,
                            onToggle = { st.visionEnabled = it },
                            onClick = { buzz(); onPickRole("vision") },
                        )
                        "reason" -> if (st.enableChain) RoleRow(
                            dragHandle = dragHandle,
                            title = "思考模型",
                            subtitle = "规划 / 重规划（深度思考）",
                            model = st.reasonModel,
                            endpointLabel = endpointLabelOf(st, st.reasonBaseUrl),
                            showToggle = true,
                            enabled = true,
                            onToggle = {},
                            onClick = { buzz(); onPickRole("reason") },
                        )
                    }
                }
                LaunchedEffect(chainItems.size, chainItems.toList()) {
                    st.chainOrder = chainItems.toList()
                }
            }
        }

        Spacer(Modifier.height(AppSpacing.Lg))

        // ========== D 高级选项（默认折叠，保持默认即可正常使用） ==========
        SettingsSection(
            title = "高级选项",
            subtitle = "识图 / 结构化输出 / 截图；保持默认即可正常使用",
            tone = SettingsTone.Neutral,
        ) {
            Column(Modifier.padding(horizontal = AppSpacing.Lg, vertical = AppSpacing.Sm)) {
                ExpandableCard(title = "识图与结构化输出", initiallyExpanded = false) {
                    Text(
                        "主模型识图",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.height(AppSpacing.Xxs))
                    Text(
                        "自动 = 按模型库的探测结果决定：探测出能识图才把截图交给主模型，探测不出按不支持处理；" +
                            "强制开/关是你说了算，探测不参与",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(AppSpacing.Sm))
                    val mainVisionModes = listOf("自动" to "AUTO", "强制开" to "ON", "强制关" to "OFF")
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        mainVisionModes.forEachIndexed { i, (label, key) ->
                            SegmentedButton(
                                selected = st.mainVisionMode == key,
                                onClick = { buzz(); st.mainVisionMode = key },
                                shape = SegmentedButtonDefaults.itemShape(index = i, count = mainVisionModes.size),
                                label = { Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1) },
                            )
                        }
                    }
                    Spacer(Modifier.height(AppSpacing.Sm))
                    Text(
                        "结构化输出",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.height(AppSpacing.Xxs))
                    Text(
                        "自动 = 按模型库探测结果决定：探测出服务端接受 response_format 才带上，没测出就不带；" +
                            "强制开会要求模型必须按 schema 输出 JSON，个别服务端同时开流式会直接 400" +
                            "（遇到时本轮会自动去掉约束重试一次）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(AppSpacing.Sm))
                    val structuredModes = listOf("自动" to "AUTO", "强制开" to "ON", "强制关" to "OFF")
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        structuredModes.forEachIndexed { i, (label, key) ->
                            SegmentedButton(
                                selected = st.structuredOutputMode == key,
                                onClick = { buzz(); st.structuredOutputMode = key },
                                shape = SegmentedButtonDefaults.itemShape(index = i, count = structuredModes.size),
                                label = { Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1) },
                            )
                        }
                    }
                    Spacer(Modifier.height(AppSpacing.Sm))
                    Text(
                        "视觉读图方式",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.height(AppSpacing.Xxs))
                    Text(
                        "自动 = 优先云端，失败回退本地 OCR",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(AppSpacing.Sm))
                    val visionModes = listOf("云端" to "CLOUD", "本地OCR" to "LOCAL", "自动" to "AUTO")
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        visionModes.forEachIndexed { i, (label, key) ->
                            SegmentedButton(
                                selected = st.visionMode == key,
                                onClick = { st.visionMode = key },
                                shape = SegmentedButtonDefaults.itemShape(index = i, count = visionModes.size),
                                label = { Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1) },
                            )
                        }
                    }
                    Spacer(Modifier.height(AppSpacing.Sm))
                    SettingsToggleRow(
                        title = "主模型识图时跳过视觉描述",
                        subtitle = "主模型能直接看图时不再额外调用视觉模型生成文字描述，省一次调用与等待",
                        value = st.skipVisionDescWhenMainSees,
                    ) { st.skipVisionDescWhenMainSees = it }
                    SettingsToggleRow(
                        title = "附送屏幕截图",
                        subtitle = "仅当主模型支持看图时随消息附送截图；文本模型不抓屏，需要时由 AI 主动「看」再现场截一帧",
                        value = st.attachScreenshot,
                    ) { st.attachScreenshot = it }
                    Text(
                        "端侧 3B 视觉模型在「设置 → 端侧视觉」中下载与启用",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        Spacer(Modifier.height(AppSpacing.Lg))

        // ---- 测试所有 API ----
        var testingAll by remember { mutableStateOf(false) }
        val apiResults = remember { mutableStateListOf<ApiTestItemResult>() }
        SettingsSection(
            title = "连接测试",
            subtitle = "按 主模型 / 视觉模型 / 思考模型 逐项验证连接",
            tone = SettingsTone.Brand,
        ) {
            Column(Modifier.padding(horizontal = AppSpacing.Lg, vertical = AppSpacing.Sm)) {
                OutlinedButton(
                    onClick = {
                        buzz()
                        apiResults.clear()
                        testingAll = true
                        scope.launch {
                            buildApiTestTargets(st).forEach { t ->
                                val r = try {
                                    // 只有「主模型」那一次算主模型的验证记录；视觉/思考项失败不该改写首页结论
                                    vm.testConnection(
                                        t.baseUrl,
                                        t.apiKey,
                                        t.model,
                                        st.protocolOf(t.baseUrl),
                                        record = t.label == "主模型",
                                    )
                                } catch (e: Exception) {
                                    Result.failure(e)
                                }
                                apiResults.add(
                                    ApiTestItemResult(
                                        label = t.label,
                                        ok = r.isSuccess,
                                        detail = if (r.isSuccess) "连接正常" else (r.exceptionOrNull()?.message ?: "未知错误"),
                                    )
                                )
                            }
                            testingAll = false
                        }
                    },
                    colors = ButtonDefaults.outlinedButtonColors(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (testingAll) "正在测试所有 API…" else "测试所有 API")
                }
                apiResults.forEach { item ->
                    // 上下排列：错误详情含完整返回正文，需占满整行换行展示，避免被单行布局挤出屏幕
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(top = AppSpacing.Sm),
                    ) {
                        Text(item.label, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            (if (item.ok) "✓ " else "✗ ") + item.detail,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (item.ok) AppTheme.colors.success else MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(AppSpacing.Lg))

        // 保存按钮：收进与分区同语言的中性卡（原先裸露在卡片外，与全页节奏对不上）
        var testing by remember { mutableStateOf(false) }
        var testError by remember { mutableStateOf<String?>(null) }
        SettingsPlainCard {
            Column(Modifier.padding(AppSpacing.Lg)) {
                Button(
                    onClick = {
                        buzz()
                        testError = null
                        scope.launch {
                            testing = true
                            try {
                                val r = vm.testConnection(st.baseUrl, st.apiKey, st.model, st.protocolOf(st.baseUrl))
                                testing = false
                                if (r.isSuccess) {
                                    vm.saveSettings(st.toSettings())
                                } else {
                                    testError = "模型连接失败：${r.exceptionOrNull()?.message ?: "未知错误"}"
                                }
                            } catch (e: Exception) {
                                testing = false
                                testError = "模型连接失败：${e.message}"
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (testing) "正在测试连接…" else "保存 AI 配置")
                }
                testError?.let {
                    Spacer(Modifier.height(AppSpacing.Sm))
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    // 测试失败不堵死保存：部分供应商只在特定模型/地区放行，
                    // 连接测试通不过但配置本身可用，给出「仍要保存」逃生门
                    TextButton(
                        onClick = {
                            testError = null
                            vm.saveSettings(st.toSettings())
                        },
                    ) { Text("仍要保存") }
                }
            }
        }

        Spacer(Modifier.height(AppSpacing.Lg))

        // ========== E 语音输入（默认折叠） ==========
        // OpenAI 兼容 /audio/transcriptions 格式：硅基流动 / Groq / OpenAI / 自建 whisper 都适用
        var asrHint by remember { mutableStateOf<String?>(null) }
        SettingsSection(
            title = "语音输入",
            subtitle = "长按聊天输入框说话后，用这个 API 转文字；留空则回退系统语音识别",
            tone = SettingsTone.Neutral,
        ) {
            Column(Modifier.padding(horizontal = AppSpacing.Lg, vertical = AppSpacing.Sm)) {
                ExpandableCard(
                    title = "语音识别 API",
                    initiallyExpanded = st.asrBaseUrl.isNotBlank(),
                ) {
                    Text(
                        "填到版本号为止（如 https://api.siliconflow.cn/v1），请求会打到其下的 /audio/transcriptions",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(AppSpacing.Md))
                    ImeSafeField(
                        value = st.asrBaseUrl,
                        onValueChange = { st.asrBaseUrl = it },
                        placeholder = "API 地址，如 https://api.siliconflow.cn/v1",
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(AppSpacing.Sm))
                    ImeSafeField(
                        value = st.asrApiKey,
                        onValueChange = { st.asrApiKey = it },
                        placeholder = "API 密钥",
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(AppSpacing.Sm))
                    ImeSafeField(
                        value = st.asrModel,
                        onValueChange = { st.asrModel = it },
                        placeholder = "模型名，如 FunAudioLLM/SenseVoiceSmall",
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(AppSpacing.Md))
                    OutlinedButton(
                        onClick = {
                            buzz()
                            scope.launch {
                                vm.saveSettings(st.toSettings())
                                asrHint = if (st.asrBaseUrl.isBlank()) "已保存：语音输入走系统识别"
                                else "已保存：长按输入框即可语音输入"
                            }
                        },
                    ) { Text("保存语音配置") }
                    asrHint?.let { hint ->
                        Spacer(Modifier.height(AppSpacing.Sm))
                        Text(
                            hint,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(AppSpacing.Xl))
    }
}

/** 改地址时同步推导端点 id，并把该端点下的模型条目一起迁到新 id，避免模型变成孤儿 */
private fun renameEndpoint(st: SettingsState, oldId: String, newUrl: String) {
    val newId = ModelCatalogCodec.endpointId(newUrl)
    val i = st.endpoints.indexOfFirst { it.id == oldId }
    if (i < 0) return
    st.endpoints[i] = st.endpoints[i].copy(id = newId, baseUrl = newUrl)
    if (newId != oldId) {
        for (j in st.catalog.indices) {
            if (st.catalog[j].endpointId == oldId) st.catalog[j] = st.catalog[j].copy(endpointId = newId)
        }
        // 职责分配也要跟着迁：否则改完地址，主/视觉/思考模型会指向一个不存在的端点
        st.renameEndpointId(oldId, newId)
    }
}

/** 改 Key：端点 id 只由地址推导，Key 变了 id 不变，无需迁移 */
private fun androidx.compose.runtime.snapshots.SnapshotStateList<Endpoint>.setKey(id: String, key: String) {
    val i = indexOfFirst { it.id == id }
    if (i >= 0) this[i] = this[i].copy(apiKey = key)
}

/** 改协议档位：同 Key，id 不变 */
private fun androidx.compose.runtime.snapshots.SnapshotStateList<Endpoint>.setProtocol(id: String, protocol: String) {
    val i = indexOfFirst { it.id == id }
    if (i >= 0) this[i] = this[i].copy(protocol = protocol)
}

/** 改引导解码档位：手动档，不参与自动探测 */
private fun androidx.compose.runtime.snapshots.SnapshotStateList<Endpoint>.setGuidedDecoding(
    id: String,
    guided: String,
) {
    val i = indexOfFirst { it.id == id }
    if (i >= 0) this[i] = this[i].copy(guidedDecoding = guided)
}

/** 按归一化地址查端点协议；未入库（如尚未保存的地址）回落 OpenAI 兼容 */
internal fun SettingsState.protocolOf(baseUrl: String): String =
    endpoints.firstOrNull { it.id == ModelCatalogCodec.endpointId(baseUrl) }?.protocol ?: "openai"

/** 端点显示名；地址为空或端点已删则返回空串（职责行会退化成只显示职责说明） */
private fun endpointLabelOf(st: SettingsState, baseUrl: String): String {
    val id = ModelCatalogCodec.endpointId(baseUrl)
    val ep = st.endpoints.firstOrNull { it.id == id } ?: return ""
    return endpointHost(ep.baseUrl)
}

/** 把选中的模型落到对应职责：地址与 Key 跟随端点一起带过去，手填则只改模型名 */
internal fun applyRoleModel(st: SettingsState, role: String, endpointId: String?, name: String) {
    val ep = endpointId?.let { id -> st.endpoints.firstOrNull { it.id == id } }
    // 先落端点再落模型：反过来会先按默认地址建一条分配，挑别的端点时留下一个空 Key 的孤儿端点
    when (role) {
        "main" -> {
            if (ep != null) {
                st.baseUrl = ep.baseUrl
                st.apiKey = ep.apiKey
            }
            st.model = name
        }
        "vision" -> {
            if (ep != null) {
                st.visionBaseUrl = ep.baseUrl
                st.visionApiKey = ep.apiKey
            }
            st.visionModel = name
            st.visionEnabled = true
        }
        else -> {
            if (ep != null) {
                st.reasonBaseUrl = ep.baseUrl
                st.reasonApiKey = ep.apiKey
            }
            st.reasonModel = name
        }
    }
}