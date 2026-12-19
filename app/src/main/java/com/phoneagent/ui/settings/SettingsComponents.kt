package com.phoneagent.ui.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import com.phoneagent.core.ai.ApiProtocol
import com.phoneagent.core.ai.CatalogModel
import com.phoneagent.core.ai.Endpoint
import com.phoneagent.core.ai.GlmDefaults
import com.phoneagent.core.ai.GuidedDecoding
import com.phoneagent.core.ai.ModelCatalogCodec
import com.phoneagent.core.ai.ProviderPreset
import com.phoneagent.data.prefs.AppSettings
import com.phoneagent.overlay.FloatingUi
import com.phoneagent.ui.components.AppCardBorder
import com.phoneagent.ui.components.AppCardContainer
import com.phoneagent.ui.components.AppSurfaceMuted
import com.phoneagent.ui.components.InlineOverlay
import com.phoneagent.ui.components.rememberHapticClick
import com.phoneagent.ui.theme.AppTheme
import com.phoneagent.ui.theme.AppSpacing
import com.phoneagent.ui.theme.appBorderStroke
import com.phoneagent.ui.icons.AppIcons
import kotlinx.coroutines.delay

// ========== 共享数据模型 ==========

internal data class ApiTestItemResult(val label: String, val ok: Boolean, val detail: String)

internal data class ApiTestTarget(val label: String, val baseUrl: String, val apiKey: String, val model: String)

internal fun buildApiTestTargets(st: SettingsState): List<ApiTestTarget> {
    val targets = mutableListOf<ApiTestTarget>()
    if (st.apiKey.isNotBlank()) {
        targets.add(
            ApiTestTarget(
                label = "主模型",
                baseUrl = st.baseUrl.trim().ifBlank { GlmDefaults.BASE_URL },
                apiKey = st.apiKey.trim(),
                model = st.model.trim().ifBlank { GlmDefaults.MODEL },
            )
        )
    }
    if (st.visionEnabled && st.visionModel.isNotBlank()) {
        targets.add(
            ApiTestTarget(
                label = "视觉模型",
                baseUrl = st.visionBaseUrl.trim().ifBlank { GlmDefaults.BASE_URL },
                apiKey = st.visionApiKey.trim().ifBlank { st.apiKey },
                model = st.visionModel.trim(),
            )
        )
    }
    if (!st.mainThinking) {
        if (st.enableChain && st.reasonModel.isNotBlank()) {
            targets.add(
                ApiTestTarget(
                    label = "思考模型",
                    baseUrl = st.reasonBaseUrl.trim().ifBlank { GlmDefaults.BASE_URL },
                    apiKey = st.reasonApiKey.trim().ifBlank { st.apiKey },
                    model = st.reasonModel.trim(),
                )
            )
        }
    }
    return targets
}

/**
 * 套用服务商预设：填好 API 地址与主模型，并在该服务商确实提供对应模型时同步视觉/思考模型。
 * 未提供视觉模型的服务商（如 DeepSeek）不动原有视觉配置，保留用户既有的云端视觉或本地 OCR 选择。
 * 同时把该服务商作为一个端点、把三个模型写进模型库 —— 预设本身就是"组合配置"，不该只填三处输入框。
 */
internal fun applyProviderPreset(st: SettingsState, preset: ProviderPreset) {
    st.baseUrl = preset.baseUrl
    st.model = preset.model
    if (preset.visionModel.isNotBlank()) {
        st.visionBaseUrl = preset.baseUrl
        st.visionModel = preset.visionModel
    }
    if (preset.reasonModel.isNotBlank()) {
        st.reasonBaseUrl = preset.baseUrl
        st.reasonModel = preset.reasonModel
    }
    ensureEndpoint(st, preset.baseUrl, st.apiKey, preset.protocol)?.let { id ->
        // 端点已存在时也要把协议刷成预设值：用户先手填过该地址、后点预设，协议不能停在 OpenAI 兼容
        val i = st.endpoints.indexOfFirst { it.id == id }
        if (i >= 0 && st.endpoints[i].protocol != preset.protocol) {
            st.endpoints[i] = st.endpoints[i].copy(protocol = preset.protocol)
        }
    }
    listOf(preset.model, preset.visionModel, preset.reasonModel).forEach {
        ensureCatalogModel(st, preset.baseUrl, it)
    }
}

/** 端点按归一化 URL 去重入库（地址为空则不建），返回端点 id 供调用方继续用；已存在的端点协议保持不变 */
internal fun ensureEndpoint(st: SettingsState, baseUrl: String, apiKey: String, protocol: String = "openai"): String? {
    val id = ModelCatalogCodec.endpointId(baseUrl)
    if (id.isBlank()) return null
    val existing = st.endpoints.firstOrNull { it.id == id }
    if (existing == null) {
        st.endpoints.add(Endpoint(id = id, baseUrl = baseUrl.trim(), apiKey = apiKey.trim(), protocol = protocol))
    }
    return id
}

/** 模型条目按「端点 + 模型名」去重入库；能力徽章留给真实探测填 */
internal fun ensureCatalogModel(st: SettingsState, baseUrl: String, name: String) {
    val id = ModelCatalogCodec.endpointId(baseUrl)
    val trimmed = name.trim()
    if (id.isBlank() || trimmed.isBlank()) return
    if (st.catalog.none { it.endpointId == id && it.name == trimmed }) {
        st.catalog.add(CatalogModel(endpointId = id, name = trimmed))
    }
}

/**
 * 主模型是否已填齐：地址 / Key / 模型名三件齐全才算能跑。
 *
 * 「快速开始」与开屏引导都按这一条判定，避免一边只看 Key、一边还要求模型名。
 */
internal fun SettingsState.modelReady(): Boolean =
    apiKey.isNotBlank() && model.isNotBlank() && baseUrl.isNotBlank()

/**
 * 把当前表单里的「主模型配置」写进模型库（端点 + 端点 Key + 模型条目）。
 *
 * 落库前的对齐动作只有这一份实现：「快速开始」与开屏向导都调它，
 * 否则两条冷启动路径很容易一边同步端点、一边忘了同步模型库，
 * 出现"模型能跑但模型库里找不到"的割裂状态。调用方负责随后的保存。
 */
internal fun commitModelConfig(st: SettingsState) {
    if (st.baseUrl.isBlank()) return
    // 先补主模型分配：只填了地址、没碰模型名时，落库后主模型不该回落默认值
    st.ensureMainAssignment()
    val id = ensureEndpoint(st, st.baseUrl, st.apiKey, st.protocolOf(st.baseUrl)) ?: return
    val i = st.endpoints.indexOfFirst { it.id == id }
    if (i >= 0 && st.endpoints[i].apiKey != st.apiKey.trim()) {
        st.endpoints[i] = st.endpoints[i].copy(apiKey = st.apiKey.trim())
    }
    ensureCatalogModel(st, st.baseUrl, st.model)
}

// ========== 共享 UI 组件 ==========

// 说明：二级页页头 / 分区容器 / 导航条目 / 开关行 / 标签字段已迁移到 SettingsDesign.kt，
// 由全设置流程统一引用（Material 3 Expressive 设计语言）。

/** 只读状态行：左侧名称，右侧取值。运行时状态、设备信息、编码环境的清单共用。 */
@Composable
internal fun SettingsStatusRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 可折叠卡片 */
@Composable
internal fun ExpandableCard(
    title: String,
    enabled: Boolean = true,
    initiallyExpanded: Boolean = false,
    expanded: Boolean? = null,
    onExpandedChange: ((Boolean) -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    var internalExpanded by remember { mutableStateOf(initiallyExpanded) }
    val isExpanded = expanded ?: internalExpanded

    Surface(
        shape = RoundedCornerShape(AppTheme.metrics.itemRadius),
        color = if (enabled) AppSurfaceMuted
                else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = enabled) {
                        val newState = !isExpanded
                        if (expanded == null) {
                            internalExpanded = newState
                        }
                        onExpandedChange?.invoke(newState)
                    }
                    .padding(horizontal = AppSpacing.Lg, vertical = AppSpacing.Md),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AppSpacing.Sm),
            ) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f),
                    color = if (enabled) MaterialTheme.colorScheme.onSurface
                           else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                )
                Icon(
                    imageVector = if (isExpanded) AppIcons.ChevronUp else AppIcons.ChevronDown,
                    contentDescription = if (isExpanded) "收起" else "展开",
                    tint = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant
                           else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                )
            }
            AnimatedVisibility(
                visible = isExpanded && enabled,
                enter = expandVertically(expandFrom = Alignment.Top),
                exit = shrinkVertically(shrinkTowards = Alignment.Top),
            ) {
                Column(modifier = Modifier.padding(horizontal = AppSpacing.Lg, vertical = AppSpacing.Md)) {
                    content()
                }
            }
        }
    }
}

/** 可拖拽排序列表 */
@Composable
internal fun <T> ReorderableColumn(
    items: SnapshotStateList<T>,
    itemThreshold: Dp = 56.dp,
    itemContent: @Composable (item: T, dragHandle: @Composable () -> Unit) -> Unit,
) {
    val density = LocalDensity.current
    val thresholdPx = with(density) { itemThreshold.toPx() }
    Column(modifier = Modifier.fillMaxWidth()) {
        items.forEachIndexed { index, item ->
            var dragAcc by remember(item) { mutableStateOf(0f) }
            val handle: @Composable () -> Unit = {
                Icon(
                    imageVector = AppIcons.Reorder,
                    contentDescription = "长按拖动排序",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .padding(end = AppSpacing.Sm)
                        .pointerInput(item) {
                            detectDragGesturesAfterLongPress(
                                onDragStart = { dragAcc = 0f },
                                onDragEnd = { dragAcc = 0f },
                                onDragCancel = { dragAcc = 0f },
                                onDrag = { change, amount ->
                                    change.consume()
                                    dragAcc += amount.y
                                    val cur = items.indexOf(item)
                                    if (dragAcc > thresholdPx && cur < items.lastIndex) {
                                        items.removeAt(cur)
                                        items.add(cur + 1, item)
                                        dragAcc = 0f
                                    } else if (dragAcc < -thresholdPx && cur > 0) {
                                        items.removeAt(cur)
                                        items.add(cur - 1, item)
                                        dragAcc = 0f
                                    }
                                },
                            )
                        },
                )
            }
            itemContent(item, handle)
        }
    }
}

/**
 * 标定滑块：拖动中只经 [onChange] 更新本地编辑态（界面即时跟手），
 * 松手触发 [onCommit] 才真正落盘——否则拖一次滑杆就是几十次 DataStore 写入。
 */
@Composable
internal fun CalibrationSlider(
    label: String,
    value: Int,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Int) -> Unit,
    onCommit: () -> Unit = {},
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AppSpacing.Md),
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.width(70.dp),
        )
        androidx.compose.material3.Slider(
            value = value.toFloat(),
            onValueChange = { onChange(it.toInt()) },
            onValueChangeFinished = onCommit,
            valueRange = range,
            modifier = Modifier.weight(1f),
        )
        Text(
            "$value dp",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(50.dp),
        )
    }
}

/** 跑马灯渐变默认颜色 */
internal val marqueeDefaultColors = listOf(0xFF4FA3FF.toLong(), 0xFF9B5CFF.toLong(), 0xFFFF6B9D.toLong())

/**
 * 预览里的示意文案：真实跑马灯显示的也是这种单行 AI 动作简述。
 *
 * 刻意写得接近真实长度（任务里的简述多在十几字），而不是一句四五个字的短词：
 * 胶囊宽度随文字走，渐变色是横跨整块胶囊铺开的——文案太短，几个颜色就会被压成一团，
 * 预览看上去和实际任务里"铺满半屏"的渐变完全对不上。
 */
private const val marqueePreviewText = "正在打开设置页面并连接调试端口"

/**
 * 跟随状态时的阶段色清单（顺序即任务推进顺序），色值一律取自 FloatingUi，不在这里另抄一套。
 *
 * 只列真正会被用到的这五个阶段色：面板同时只有一种颜色，多列一个兜底色只会让人以为跑马灯是多彩的。
 */
private val marqueePhases = listOf(
    "OBSERVING" to "观察",
    "THINKING" to "思考",
    "ACTING" to "执行",
    "DONE" to "完成",
    "ERROR" to "出错",
)

/**
 * 跑马灯的文字样式：必须与悬浮窗 `MarqueeView` 里的 `TextPaint` 一字不差
 * （14sp、常规字重、零字距、不设行高）。
 *
 * 这里原先用的是 `typography.labelLarge`——它是 14sp/Medium/0.1sp 字距、且带 20sp 行高，
 * 同一个「内边距」值下，预览的胶囊比实际厚 4dp 左右、字也更粗，用户当场就看出了两处不同。
 */
private val marqueePreviewTextStyle = TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontWeight = FontWeight.Normal,
    fontSize = 14.sp,
    letterSpacing = 0.sp,
    // 不设 lineHeight：留空才会按字体 ascent/descent 量高，与 MarqueeView 的算法同源
)

/**
 * 跑马灯胶囊的等比预览：半高圆角、左右 16dp / 上下 [padV] 内边距、距底边 12dp 留白，
 * 与悬浮窗里的 `MarqueeView` 对齐——预览一旦与实际各写一套，用户看到的和拿到的就不是同一个东西。
 */
@Composable
private fun MarqueeCapsuleMock(background: Brush, padV: Int) {
    // 屏幕底边示意：胶囊浮在底边之上，一眼看出「隆起」的观感与厚度
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(AppTheme.metrics.itemRadius))
            .background(AppSurfaceMuted)
            .padding(top = AppTheme.metrics.pagePad, bottom = AppSpacing.Md),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .background(background)
                .padding(horizontal = AppSpacing.Lg, vertical = padV.dp),
        ) {
            Text(
                marqueePreviewText,
                style = marqueePreviewTextStyle,
                // 胶囊底色是主题品牌色（跑马灯阶段色），前景必须跟着主题走：
                // 深色主题下 onBrand 是近黑，写死白色会糊成一团
                color = AppTheme.colors.onBrand,
                maxLines = 1,
            )
        }
    }
}

/**
 * 「跟随状态变色」的预览：胶囊底色示意当前阶段（以最常见的执行中为例），
 * 下方列出五个阶段各自的底色，让用户一眼知道跑马灯会怎么变色。
 */
@Composable
internal fun MarqueePhasePreview(padV: Int) {
    Column {
        MarqueeCapsuleMock(SolidColor(Color(FloatingUi.phaseColor("ACTING"))), padV)
        Spacer(Modifier.height(AppSpacing.Md))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(AppSpacing.Sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            marqueePhases.forEach { (id, label) ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AppSpacing.Xs),
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(Color(FloatingUi.phaseColor(id))),
                    )
                    Text(
                        label,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        Spacer(Modifier.height(AppSpacing.Sm))
        Text(
            "跑马灯底色随阶段切换，无需自定义配色",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * 跑马灯渐变颜色选择器（自定义配色模式）。
 *
 * 顶部是照实际渲染的预览：底色取用户配色原色、胶囊圆角、内边距、贴底留白都与 `MarqueeView` 对齐。
 */
@Composable
internal fun MarqueeColorPicker(selected: List<Long>, padV: Int, onSelect: (List<Long>) -> Unit) {
    val buzz = rememberHapticClick()
    // 跑马灯色板是「用户挑选的内容色」（等同画笔颜料），本身就是被选的颜色，
    // 不是界面语义色，所以直写 ARGB、不随主题色板变
    val presets = listOf(
        0xFF4FA3FF.toInt(), 0xFF9B5CFF.toInt(), 0xFFFF6B9D.toInt(), 0xFF00C2A8.toInt(),
        0xFFFF8A3D.toInt(), 0xFF6BD968.toInt(), 0xFFFFD600.toInt(), 0xFFE74C5C.toInt(),
    )
    Column {
        // 与 MarqueeView.setColors 同一条规则：不足 2 色就是单色实心（不铺渐变），2 色以上才走横向渐变
        val colors = (if (selected.isNotEmpty()) selected else marqueeDefaultColors).map { Color(it.toInt()) }
        val brush = if (colors.size < 2) {
            SolidColor(colors.first())
        } else {
            // 与 MarqueeView.buildBgGradient 同构：首色补到末尾，渐变首尾同色接缝处才不断开
            Brush.horizontalGradient(colors + colors.first())
        }
        MarqueeCapsuleMock(brush, padV)
        Spacer(Modifier.height(AppSpacing.Md))
        Text(
            when {
                selected.size >= 2 -> "已选 ${selected.size} 色（按选择顺序渐变，最多 6 色）"
                selected.size == 1 -> "已选 1 色（单色实心底色）"
                else -> "当前为默认渐变，可点击下方颜色自定义"
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(AppSpacing.Md))
        Column(verticalArrangement = Arrangement.spacedBy(AppSpacing.Sm)) {
            presets.chunked(4).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(AppSpacing.Sm)) {
                    row.forEach { c ->
                        val idx = selected.indexOf(c.toLong())
                        val isSel = idx >= 0
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .clip(RoundedCornerShape(AppTheme.metrics.chipRadius))
                                .background(Color(c))
                                .then(
                                    if (isSel) {
                                        Modifier.border(
                                            3.dp,
                                            MaterialTheme.colorScheme.primary,
                                            RoundedCornerShape(AppTheme.metrics.chipRadius),
                                        )
                                    } else {
                                        // 未选中的色块描边走主题分隔线色：深色主题下黑色描边等于没画，浅色下又偏重
                                        Modifier.border(
                                            1.dp,
                                            MaterialTheme.colorScheme.outlineVariant,
                                            RoundedCornerShape(AppTheme.metrics.chipRadius),
                                        )
                                    }
                                )
                                .clickable {
                                    buzz()
                                    val list = selected.toMutableList()
                                    if (isSel) {
                                        list.removeAt(idx)
                                    } else {
                                        if (list.size >= 6) list.removeAt(0)
                                        list.add(c.toLong())
                                    }
                                    onSelect(list)
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            if (isSel) {
                                Text(
                                    "${idx + 1}",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Bold,
                                    // 选中序号压在品牌色圆点上，前景随主题
                                    color = AppTheme.colors.onBrand,
                                )
                            }
                        }
                    }
                    repeat(4 - row.size) { Spacer(Modifier.size(44.dp)) }
                }
            }
        }
        Spacer(Modifier.height(AppSpacing.Sm))
        androidx.compose.material3.TextButton(
            onClick = {
                buzz()
                onSelect(marqueeDefaultColors)
            },
        ) {
            Text("重置为默认渐变")
        }
    }
}

// ========== 模型库与职责分配 ==========

/** 端点显示名：去掉协议头，够短且能区分同名服务（如 open.bigmodel.cn/api/paas/v4） */
internal fun endpointHost(baseUrl: String): String =
    baseUrl.trim().removePrefix("https://").removePrefix("http://").trimEnd('/')

/** 审批档位中文短名：编码页选择器、设置页与状态摘要共用同一份文案，避免两处漂移 */
internal fun approvalModeLabel(mode: String): String = when (mode) {
    "ask" -> "询问"
    "bypass" -> "全自动"
    else -> "默认放行"
}

/** 审批档位说明：三档各自含义，选择后显示在控件下方 */
internal fun approvalModeHint(mode: String): String = when (mode) {
    "ask" -> "每个敏感工具都先在编码页的审批卡里等你确认"
    "bypass" -> "所有工具直接执行，不再询问（谨慎使用）"
    else -> "多数工具自动执行，高危动作仍会请求确认"
}

/**
 * 审批档位三选一分段控件：ask / risky / bypass。
 * 设置页与编码页共用（编码页直接切换档位，宿主侧热更新即时生效）。
 */
@Composable
internal fun ApprovalModeSegment(current: String, onSelect: (String) -> Unit) {
    val modes = listOf("ask", "risky", "bypass")
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(AppTheme.metrics.chipRadius))
            .background(AppTheme.colors.surfaceRaised)
            .padding(AppSpacing.Xs),
        horizontalArrangement = Arrangement.spacedBy(AppSpacing.Xs),
    ) {
        modes.forEach { id ->
            val selected = current == id
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(AppTheme.metrics.chipRadius))
                    .background(if (selected) MaterialTheme.colorScheme.primary else Color.Transparent)
                    .clickable { onSelect(id) }
                    .padding(vertical = AppSpacing.Sm),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    approvalModeLabel(id),
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    color = if (selected) MaterialTheme.colorScheme.onPrimary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** 能力徽章：识图 / 纯文字 / 工具 / 结构化输出。null = 未测出，与"不支持"分开显示 */
@Composable
internal fun AbilityBadges(vision: Boolean?, tools: Boolean?, jsonSchema: Boolean? = null) {
    Row(horizontalArrangement = Arrangement.spacedBy(AppSpacing.Sm), verticalAlignment = Alignment.CenterVertically) {
        when (vision) {
            true -> CapChip("识图 ✓", true)
            false -> CapChip("纯文字", false)
            null -> CapChip("识图 ?", null)
        }
        when (tools) {
            true -> CapChip("工具 ✓", true)
            false -> CapChip("无工具", false)
            null -> CapChip("工具 ?", null)
        }
        when (jsonSchema) {
            true -> CapChip("结构化 ✓", true)
            false -> CapChip("无结构化", false)
            null -> CapChip("结构化 ?", null)
        }
    }
}

@Composable
private fun CapChip(text: String, state: Boolean?) {
    val bg = when (state) {
        true -> MaterialTheme.colorScheme.primaryContainer
        false -> MaterialTheme.colorScheme.surfaceVariant
        null -> Color.Transparent
    }
    val fg = when (state) {
        true -> MaterialTheme.colorScheme.onPrimaryContainer
        false -> MaterialTheme.colorScheme.onSurfaceVariant
        null -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
    }
    Surface(
        shape = RoundedCornerShape(AppTheme.metrics.chipRadius),
        color = bg,
        border = if (state == null) appBorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant) else null,
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelSmall,
            color = fg,
            modifier = Modifier.padding(horizontal = AppSpacing.Sm, vertical = AppSpacing.Xs),
        )
    }
}

/** 键盘动画期间视口还在变：稍微等一下再要一次位置，否则按旧视口算出来的滚动仍会被盖住 */
private const val KEYBOARD_SETTLE_MS = 320L

/**
 * 设置页里的单行文本输入框：键盘弹起时把自己滚进可见区（UX-14）。
 *
 * 页面级 `imePadding()` 只把滚动**视口**压到键盘之上，滚动位置不会自己变——
 * 停在下半屏的输入框获焦后仍可能落在视口之外，用户打字时看不见自己输的内容
 * （HAPP-58 在 1080×2340 上实测：IME 顶边 y=1507，获焦的 API Key 框在 y=1728–1888）。
 * 这里在框上挂 [BringIntoViewRequester]，聚焦时与键盘高度变化时各请一次，
 * 由外层 `verticalScroll` 的 bring-into-view responder 完成滚动。
 */
@Composable
internal fun ImeSafeField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
) {
    val requester = remember { BringIntoViewRequester() }
    var focused by remember { mutableStateOf(false) }
    // 键盘高度一变就说明视口正在动：监听它，就是为了在动画落定后补要一次位置
    val imeBottom = WindowInsets.ime.getBottom(LocalDensity.current)
    LaunchedEffect(focused, imeBottom) {
        if (!focused) return@LaunchedEffect
        requester.bringIntoView()
        delay(KEYBOARD_SETTLE_MS)
        requester.bringIntoView()
    }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = true,
        placeholder = placeholder?.let { { Text(it) } },
        modifier = modifier
            .bringIntoViewRequester(requester)
            .onFocusChanged { focused = it.isFocused },
    )
}

/**
 * 端点卡片：一行一个 API 端点。
 * 「拉取模型」拉 /models 后弹勾选浮层，勾中的才进模型库；删除端点会连带清掉它的模型条目（在页面侧级联）。
 */
@Composable
internal fun EndpointCard(
    baseUrl: String,
    apiKey: String,
    modelCount: Int,
    fetching: Boolean,
    hint: String?,
    protocol: String = "openai",
    onProtocol: ((String) -> Unit)? = null,
    guidedDecoding: String = "OFF",
    onGuidedDecoding: ((String) -> Unit)? = null,
    onBaseUrl: (String) -> Unit,
    onApiKey: (String) -> Unit,
    onFetch: () -> Unit,
    onDelete: () -> Unit,
) {
    val buzz = rememberHapticClick()
    var confirmDelete by remember { mutableStateOf(false) }
    // 确认态 3 秒后自动复位：确认按钮不会一直挂着，避免之后误点直接删掉端点
    LaunchedEffect(confirmDelete) {
        if (confirmDelete) {
            kotlinx.coroutines.delay(3000)
            confirmDelete = false
        }
    }
    Surface(
        shape = RoundedCornerShape(AppTheme.metrics.itemRadius),
        color = AppSurfaceMuted,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(AppSpacing.Lg)) {
            LabeledField("API 地址") {
                ImeSafeField(
                    value = baseUrl,
                    onValueChange = onBaseUrl,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Spacer(Modifier.height(AppSpacing.Sm))
            LabeledField("API Key") {
                ImeSafeField(
                    value = apiKey,
                    onValueChange = onApiKey,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (onProtocol != null) {
                Spacer(Modifier.height(AppSpacing.Sm))
                LabeledField("接口协议") {
                    Row(horizontalArrangement = Arrangement.spacedBy(AppSpacing.Sm)) {
                        ApiProtocol.entries.forEach { p ->
                            FilterChip(
                                selected = protocol == p.id,
                                onClick = { buzz(); onProtocol(p.id) },
                                label = { Text(p.label, style = MaterialTheme.typography.labelMedium, maxLines = 1) },
                            )
                        }
                    }
                }
            }
            if (onGuidedDecoding != null) {
                Spacer(Modifier.height(AppSpacing.Sm))
                LabeledField("引导解码（自建服务）") {
                    Column {
                        Row(horizontalArrangement = Arrangement.spacedBy(AppSpacing.Sm)) {
                            GuidedDecoding.entries.forEach { g ->
                                FilterChip(
                                    selected = GuidedDecoding.fromKey(guidedDecoding) == g,
                                    onClick = { buzz(); onGuidedDecoding(g.key) },
                                    label = { Text(g.label, style = MaterialTheme.typography.labelMedium, maxLines = 1) },
                                )
                            }
                        }
                        Spacer(Modifier.height(AppSpacing.Xxs))
                        Text(
                            "把动作 schema 直接交给采样器：vLLM 用 guided_json、SGLang 用 json_schema。" +
                                "开启后不再下发 response_format，避免两套约束打架",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            Spacer(Modifier.height(AppSpacing.Md))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(AppSpacing.Sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedButton(
                    onClick = { buzz(); onFetch() },
                    enabled = !fetching && apiKey.isNotBlank(),
                ) { Text(if (fetching) "拉取中…" else "拉取模型") }
                Text(
                    "已入库 $modelCount 个",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                androidx.compose.material3.TextButton(
                    onClick = {
                        buzz()
                        if (confirmDelete) onDelete() else confirmDelete = true
                    },
                ) {
                    Text(
                        if (confirmDelete) "确认删除" else "删除",
                        color = if (confirmDelete) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            hint?.let {
                Spacer(Modifier.height(AppSpacing.Xs))
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/**
 * 职责行：只表达"这个职责用哪个模型"，地址与 Key 都由所属端点提供（不再重复填）。
 * 点击整行打开模型选择弹层；视觉/思考职责带启用开关。
 */
@Composable
internal fun RoleRow(
    dragHandle: @Composable () -> Unit,
    title: String,
    subtitle: String,
    model: String,
    endpointLabel: String,
    showToggle: Boolean,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
    onClick: () -> Unit,
) {
    val buzz = rememberHapticClick()
    Surface(
        shape = RoundedCornerShape(AppTheme.metrics.itemRadius),
        // 与端点卡/模型行同一块「下沉面」：职责行也是设置页的列表行，底色统一走 AppSurfaceMuted
        color = AppSurfaceMuted,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            dragHandle()
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clickable { buzz(); onClick() }
                    .padding(vertical = AppSpacing.Lg, horizontal = AppSpacing.Xs),
            ) {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(AppSpacing.Xxs))
                Text(
                    model.ifBlank { "未指定模型" },
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (model.isBlank()) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    if (endpointLabel.isBlank()) subtitle else "$subtitle · $endpointLabel",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (showToggle) {
                Switch(checked = enabled, onCheckedChange = onToggle, modifier = Modifier.padding(end = AppSpacing.Md))
            } else {
                Icon(
                    AppIcons.ChevronRight,
                    contentDescription = "更换模型",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                    modifier = Modifier
                        .padding(end = AppSpacing.Md)
                        .size(20.dp),
                )
            }
        }
    }
}

/**
 * 拉取结果入库浮层：「拉取模型」拿到服务端模型列表后立刻弹出，勾中的才写进模型库。
 *
 * 不做静默全量入库：一个端点动辄几十上百个模型，一次全塞进去，模型库就挑不动了。
 * 已入库的条目置灰不可选，避免重复追加。
 * 页内浮层（非系统 Dialog），列表用 weight 撑开所以面板要 fillHeight。
 */
@Composable
// 结构完整、拆分风险高，强行拆分会牵动较多调用方，此处按规则豁免
@Suppress("LongMethod")
internal fun ModelImportDialog(
    endpointLabel: String,
    names: List<String>,
    existing: Set<String>,
    onConfirm: (List<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    val buzz = rememberHapticClick()
    var query by remember { mutableStateOf("") }
    // 默认勾选所有「新增」模型；键只用 names，existing 每次重组都会重建，不能当键
    val picked = remember(names) {
        mutableStateListOf<String>().apply { addAll(names.filter { it !in existing }) }
    }
    val fresh = names.filter { it !in existing }
    val filtered = names.filter { query.isBlank() || it.contains(query, ignoreCase = true) }

    InlineOverlay(onDismiss = onDismiss, fillHeight = true) {
        Text("拉取到 ${names.size} 个模型", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        Text(
            "$endpointLabel · 勾选要加入模型库的模型（已入库的不再重复添加）",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            singleLine = true,
            placeholder = { Text("筛选模型名") },
            modifier = Modifier.fillMaxWidth(),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AppSpacing.Xs),
        ) {
            androidx.compose.material3.TextButton(
                onClick = {
                    buzz()
                    val add = fresh.filter { it !in picked }
                    picked.addAll(add)
                },
                enabled = picked.size < fresh.size,
            ) { Text("全选新增") }
            androidx.compose.material3.TextButton(
                onClick = { buzz(); picked.clear() },
                enabled = picked.isNotEmpty(),
            ) { Text("清空") }
            Text(
                "已选 ${picked.size} 个",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
        }
        // 一个端点拉回几十上百个模型是常态：这里同样走懒加载，
        // 勾选时只重组被点的那一行，不会把整张列表重新量一遍
        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(AppSpacing.Xs),
        ) {
            if (filtered.isEmpty()) {
                item(key = "import-empty") {
                    Text(
                        if (names.isEmpty()) "服务端没有返回任何模型" else "没有匹配的模型",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            items(items = filtered, key = { it }) { name ->
                val already = name in existing
                val checked = name in picked
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = !already) {
                            buzz()
                            if (checked) picked.remove(name) else picked.add(name)
                        }
                        .padding(vertical = AppSpacing.Xs, horizontal = AppSpacing.Xs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            name,
                            style = MaterialTheme.typography.bodyLarge,
                            color = if (already) MaterialTheme.colorScheme.onSurfaceVariant
                                    else MaterialTheme.colorScheme.onSurface,
                        )
                        if (already) {
                            Text(
                                "已入库",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                            )
                        }
                    }
                    Checkbox(
                        checked = already || checked,
                        onCheckedChange = if (already) {
                            null
                        } else {
                            { on -> if (on) picked.add(name) else picked.remove(name) }
                        },
                        enabled = !already,
                    )
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(AppSpacing.Sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            androidx.compose.material3.TextButton(
                onClick = { buzz(); onDismiss() },
                modifier = Modifier.weight(1f),
            ) { Text("取消") }
            Button(
                onClick = { buzz(); onConfirm(picked.toList()) },
                enabled = picked.isNotEmpty(),
                modifier = Modifier.weight(1f),
            ) { Text("入库选中（${picked.size}）") }
        }
    }
}