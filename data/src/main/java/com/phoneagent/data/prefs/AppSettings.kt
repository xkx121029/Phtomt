// 本文件里的数字多为设备指令码、位数与毫秒阈值，语义已在紧邻上下文标注，整文件豁免 MagicNumber
@file:Suppress("MagicNumber")
package com.phoneagent.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.phoneagent.core.ai.CatalogModel
import com.phoneagent.core.ai.Endpoint
import com.phoneagent.core.ai.GlmDefaults
import com.phoneagent.core.ai.ModelCatalogCodec
import com.phoneagent.core.ai.ModelConfig
import com.phoneagent.core.ai.ModelConfigCodec
import com.phoneagent.core.ai.ModelRole
import com.phoneagent.core.security.SecretCodec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first

/**
 * 设置存储。
 *
 * 必须带 corruptionHandler：DataStore 读到损坏/截断的 protobuf 会抛 CorruptionException，
 * 默认会沿 Flow 冒到未捕获的协程而**直接杀进程**（实测：写入一个坏文件后冷启动必闪退，
 * 用户看到的就是「点了图标就消失」）。这里改为丢弃坏档、回到默认值——
 * 代价只是丢设置，用户还能重新配置，不会连应用都进不去。
 */
private val Context.agentStore: DataStore<Preferences> by preferencesDataStore(
    name = "agent_settings",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * 工作台形态（[AppSettings.Settings.agentSurface] 的取值）。
 *
 * unified：操控与对话合成为一个 Agent 页——两者收成一个入口，
 *          提交后由云端判定意图，自动选择「直接作答 / 操控执行」；编码仍是独立 Coding 页；
 * split：  三种能力各占一个页面（操控 / 对话 / 编码 Tab 并列）。
 */
object AgentSurface {
    const val UNIFIED = "unified"
    const val SPLIT = "split"

    /** 脏数据归一：只认这两个值，其余按合并形态 */
    fun normalize(raw: String?): String = if (raw == SPLIT) SPLIT else UNIFIED
}

/**
 * 应用设置：AI API 配置与 Agent 运行参数。
 * 使用 DataStore 持久化，配置后无需重新编译即可切换任意 OpenAI 兼容 API。
 */
class AppSettings(private val context: Context) {

    /**
     * 启动门控镜像：只镜像 `onboarding_done`（见 [OnboardingMirror]）。
     *
     * lazy 是为了别在 AppSettings 构造时就去碰 SharedPreferences：构造点通常仍在首帧路径上，
     * 真正需要它的只有门控与 `markOnboardingDone` 两处。
     */
    private val onboardingMirror by lazy { OnboardingMirror(context) }

    /**
     * 解码缓存的持有域：本类是 Koin 单例，生命周期等于进程，无需取消。
     * 收集点放在这里而不是各个调用方，是因为「一份配置只解码一次」正是本缓存的目的。
     */
    private val cacheScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * 全进程共用一份解码结果：读配置从「解密 6 次 + JSON 解析 2 次」退化成「读一个算好的快照」。
     * 引擎每步有 2~4 处 `settings.first()`，冷 Flow 时每处都要重跑一遍解码（见 [SettingsCache]）。
     */
    private val cache = SettingsCache(context.agentStore.data, ::decode, cacheScope)

    data class Settings(
        /**
         * 模型配置的唯一真源：端点表 + 模型库 + 职责分配。
         *
         * 下面的 apiBaseUrl / apiKey / model / vision* / reason* / asr* / endpoints / catalog
         * 全部由它派生，不再单独落盘——旧版本那套「扁平槽 + 端点表」双轨正是漂移的来源。
         */
        val modelConfig: ModelConfig = ModelConfig(),
        // ---- 主模型的验证记录：填了 Key 不等于能用，具体状态见 [modelTrust] ----
        /** 最近一次连接验证所对应的配置指纹（[com.phoneagent.core.ai.ModelTrust.fingerprint]），空 = 从未验证 */
        val modelVerifyTarget: String = "",
        /** 最近一次连接验证（不论成败）的时间，0 = 从未验证；由验证动作写入，设置表单不回写 */
        val modelVerifyAt: Long = 0L,
        /** 最近一次连接验证是否通过 */
        val modelVerifyOk: Boolean = false,
        /** 最近一次连接验证失败的原因摘要，空 = 没有失败记录 */
        val modelVerifyError: String = "",
        /**
         * 「未验证也照跑」时已提示过的那份配置指纹（空 = 还没提示过）。
         *
         * 允许跳过验证是有意的（用户可能先离线配好），所以未验证不硬拦；但第一次起跑前要说一句
         * 「还没测试过连接」。同一份配置只提醒一次——换 Key / 模型 / 地址后指纹变了，会重新提醒一次。
         */
        val modelUnverifiedWarned: String = "",
        /**
         * 主模型「能不能直接读图」的三态：AUTO=按模型库的真实探测结果决定（探测不出即不发图）；
         * ON/OFF=用户强制覆盖，探测不参与。判定收口在 [com.phoneagent.core.ai.VisionRouting]。
         */
        val mainVisionMode: String = "AUTO",
        /**
         * 决策请求是否带结构化输出约束（`response_format=json_schema`）的三态：
         * AUTO=按模型库探测结果决定（没测出就不发，与旧行为一致）；ON/OFF=强制覆盖。
         * 判定收口在 [com.phoneagent.core.ai.StructuredOutputRouting]。
         */
        val structuredOutputMode: String = "AUTO",
        val temperature: Double = 0.4,
        /** 最大运行步数，0 表示不设限 */
        val maxSteps: Int = 0,
        val attachScreenshot: Boolean = true,
        val systemPrompt: String = "",
        /** 提示词语言：CN / EN */
        val promptLanguage: String = "CN",
        // ---- 视觉模型：主模型不支持图片时，用此模型描述截图 + 定位点击坐标 ----
        val visionEnabled: Boolean = true,
        /** 视觉读图模式：CLOUD=仅云端 | LOCAL=仅本地OCR | AUTO=优先云端失败回退本地 */
        val visionMode: String = "AUTO",
        /** 启用端侧视觉（进程内 3B 模型）：启用后视觉链优先走端侧，不可用再回落云端/本地 */
        val enableExternalVision: Boolean = true,
        /** 混合路由：启用后按任务复杂度分流——简单任务（元素树可读）用端侧 3B，复杂任务（元素稀疏/需理解）走云端视觉 */
        val smartVisionRoute: Boolean = true,
        /** 链路聚合：启用后思考模型参与规划等复杂任务（可选增强，默认关闭） */
        val enableChain: Boolean = false,
        /** 主模型是否支持思考能力：开启后规划等复杂任务直接用主模型 + thinking，无需独立思考模型 */
        val mainThinking: Boolean = false,
        /** 模型链路顺序：main / vision / reason（图形化拖动自定义） */
        val chainOrder: List<String> = listOf("main", "vision", "reason"),
        // ---- 跑马光效标定 ----
        val edgeInsetTop: Int = 0,
        val edgeInsetBottom: Int = 0,
        val edgeInsetLeft: Int = 0,
        val edgeInsetRight: Int = 0,
        val cornerRadius: Int = 0,
        /** 屏幕边缘跑马光效光带粗细（dp，基准 20） */
        val edgeLightingWidth: Int = 20,
        val edgeLightingEnabled: Boolean = true,
        /** 是否启用桌面悬浮窗（可选能力：关闭后任务进度只在 App 内展示，不影响任务执行） */
        val floatingWindowEnabled: Boolean = true,
        /**
         * 【已废弃，保留键只为不丢旧配置】历史上的独立「Shizuku shell 开关」。
         *
         * 它从未在界面暴露，引擎也不读取它——真正的通道选择由 [executionChannel] 决定
         * （AUTO / SHIZUKU / TERMUX），见 [com.phoneagent.engine.execution.ChannelPolicy]。
         * 这里保留字段与读写，是为了整体回写时不丢老用户的键值；界面与判定一律不要再用它。
         */
        val shizukuEnabled: Boolean = true,
        /** 执行通道偏好：AUTO=内置 Shizuku（binder 优先，ADB 引导会话其次） | SHIZUKU=仅 Shizuku | TERMUX=仅 Termux。
         *  旧「无线ADB」独立通道已砍；历史遗留的 "ADB" 值读取时归一为 AUTO */
        val executionChannel: String = "AUTO",
        /**
         * 动作模式（授权范围，与执行通道正交）：CONSERVATIVE=仅低风险意图 | BALANCED=转译层全部意图 | FREE=额外允许自写命令与直调无障碍端点。
         * 见 [com.phoneagent.engine.execution.ActionMode]；存字符串而非枚举，避免脏数据反序列化失败。
         */
        val actionMode: String = "BALANCED",
        /** 底部跑马灯的上下内边距（dp）：面板长宽自适应，厚度由它决定 */
        val marqueeHeight: Int = 8,
        /** 跑马灯跟随状态变色：开启后底色由当前阶段决定，用户不必自定义配色 */
        val marqueeAutoColor: Boolean = true,
        /** 悬浮窗跑马灯渐变颜色（ARGB 列表，按顺序组成渐变）；[marqueeAutoColor] 开启时不生效 */
        val marqueeColors: List<Long> = listOf(0xFF4FA3FF, 0xFF9B5CFF, 0xFFFF6B9D),
        /** 执行审核：用独立的审核者 AI 复核执行者每一步动作是否基于当前页面证据，防止脑补（非链路聚合时用同主模型） */
        val enableReview: Boolean = true,
        /** 运行时显示点击光标：让用户看到 AI 正在点哪里 */
        val cursorOverlayEnabled: Boolean = true,
        /** 光标先到位再执行点击（默认关闭=并行，避免每步额外等待） */
        val cursorClickSync: Boolean = false,
        /**
         * 页面记忆：任务执行遇到页面时自动记忆页面热点与跳转路径，
         * 屏幕淡色圆环标记记忆控件（不挡触摸），后续任务决策与规划可参考。
         */
        val pageMemoryEnabled: Boolean = true,
        /**
         * 动手前是否先出计划让用户确认。
         *
         * 默认 false：大多数日常任务（打开应用、点几下、输入一句话）先规划反而更慢，
         * 用户看到的是"还要点一下确认才开始"。关闭时**只跳过规划阶段**——任务上下文注入、
         * 方法文档检索、权限检查、会话承接照常进行，第一步决策所需的信息由执行链自己取。
         */
        val planBeforeAct: Boolean = false,
        /**
         * 允许 http:// 明文端点。默认 false（release 包不含全局明文许可）。
         * 打开后 API Key 与聊天内容会明文经过网络，仅用于本地自建服务/内网调试。
         */
        val allowCleartext: Boolean = false,
        /**
         * 副屏模式：任务在模拟辅助显示（overlay_display_devices）上运行，不抢占用户前台。
         * 开启后截图改走 `screencap -d`、点击输入改走 `input -d`；读不到无障碍元素树，决策只能依赖视觉。
         * 需要 Shizuku 通道，且设备未禁用系统「模拟辅助显示」。
         */
        val virtualDisplayEnabled: Boolean = false,
        /** 主题：无框线模式。开启后卡片 / 面板 / 输入面的装饰性描边一律不画，层次只靠底色差 */
        val borderless: Boolean = false,
        /** 主题：配色方案（[com.phoneagent.ui.theme.ThemePalette.id]，存字符串避免脏数据反序列化失败） */
        val palette: String = "ink_green",
        /**
         * 主题：磨砂浓淡微调（百分比点数，-25 ~ +25，0 = 色板默认）。
         * 负值更透、正值更实，叠加在浅/深色色板各自的 glassTint 基准 alpha 上；
         * 高对比度色板与 Android 12 以下的模糊降级底色不受影响
         */
        val glassTintOffset: Int = 0,
        /**
         * 界面风格预设（[com.phoneagent.ui.theme.UiStyle.id]）：classic = 原有主题，
         * workbench = 工作台。存字符串避免脏数据反序列化失败，读取时由主题层归一。
         */
        val uiStyle: String = "classic",
        /**
         * 主题皮肤（[com.phoneagent.ui.theme.ThemeSkin.id]）：legacy = 现有主题，
         * graphite = 全新「石墨」主题。与 [palette]、[uiStyle] 独立：切到石墨后配色不参与，
         * 切回 legacy 时原有配色 / 框线 / 工作台风格原样恢复。存字符串，读取时由主题层归一。
         */
        val skin: String = "legacy",
        /** 工作台风格下的工作视图（agent / coding，见 [WorkbenchView]），切换即落盘 */
        val workbenchView: String = WorkbenchView.AGENT,
        /**
         * 启动默认页（Tab id，见 [com.phoneagent.ui.MainTabs]）。
         * 冷启动 / 从后台彻底退出后重开时落到该 Tab；被隐藏的 Tab 由 UI 层回落首页。
         */
        val defaultTab: String = "home",
        /** 主模型自身能识图时，跳过"视觉模型把截图转成文字描述"这一步（只省描述，不影响坐标框选） */
        val skipVisionDescWhenMainSees: Boolean = true,
        // ---- 自动更新：向官网查询新版本，频道决定可接收的发布档位 ----
        /** 更新服务地址（官网）。留空时由更新模块回落到官方默认站点 */
        val updateBaseUrl: String = "https://hpa.linshuxu.us.kg",
        /** 接收更新的频道：stable / beta / dev / nightly（见 com.phoneagent.feature.update.UpdateChannel） */
        val updateChannel: String = "stable",
        /** 启动时自动检查更新 */
        val autoCheckUpdate: Boolean = true,
        // ---- 执行文档：云端下发的操作手册，任务命中时注入规划与每步决策（见 feature/agentdoc）----
        /** 是否启用云端执行文档（关闭后不再同步也不再注入） */
        val docSyncEnabled: Boolean = true,
        /** 文档服务地址（官网），默认与更新服务同域 */
        val docBaseUrl: String = "https://hpa.linshuxu.us.kg",
        /** 索引缓存有效期（分钟）：超过后下一次规划/决策会重新拉索引（支持 304，不会重复下载） */
        val docTtlMinutes: Int = 30,
        /** 单次注入文档正文的总预算（字符），防止超长手册挤爆上下文 */
        val docMaxChars: Int = 1200,
        /** 最近一次成功同步时间（毫秒），0 = 从未同步；由仓库写入，设置页只读 */
        val docLastSyncAt: Long = 0L,
        /** 最近一次同步失败原因，空 = 无错误；由仓库写入，设置页只读 */
        val docLastError: String = "",
        /** 上次成功同步到的文档篇数；由仓库写入，设置页只读 */
        val docCount: Int = 0,
        // ---- 云端反馈：任务结束后上传去隐私的执行数据（默认关闭） ----
        /**
         * 是否上传任务执行数据。默认关闭；开启后每次任务结束向 [feedbackBaseUrl] 发一条
         * 脱敏记录（动作类型 / 结果 / 耗时 / token 用量），不含任务内容、输入文字、截图、
         * 应用包名与设备标识。见 [com.phoneagent.engine.network.FeedbackReporter]。
         */
        val feedbackUploadEnabled: Boolean = false,
        /** 反馈接收服务地址，默认与官网同域（自建部署时可改） */
        val feedbackBaseUrl: String = "https://hpa.linshuxu.us.kg",
        // ---- 对外控制接口（Tasker / MacroDroid / 自动化工具广播下发任务） ----
        /** 是否接受外部广播下发任务（默认关闭；开启后任何应用都能按 [externalControlToken] 校验驱动本应用） */
        val externalControlEnabled: Boolean = false,
        /** 外部控制口令：调用方广播里带 token 字段与之全等才放行；空串表示仅靠开关（不推荐） */
        val externalControlToken: String = "",
        /** 首次进入的新手引导是否已完成（完成前主界面被引导页整体覆盖） */
        val onboardingDone: Boolean = false,
        /**
         * 编码 agent 审批档位：ask / risky / bypass（见 agent-core 三档审批，Superagent 融合 Phase 4）。
         * 经 CodingAgentBridge 注入 agent-core 环境变量；存字符串避免脏数据反序列化失败。
         */
        val codingApprovalMode: String = "risky",
        /**
         * 底部 Tab 顺序（Tab id 分号分隔，见 [com.phoneagent.ui.MainTabs]，Superagent 融合 Phase 5）。
         * 与 chainOrder 同构：存分号串避免 List 直落库；脏 id 由 UI 层合成可见列表时兜底滤掉。
         */
        val tabOrder: List<String> = listOf("home", "chat", "agent", "roam", "memory", "settings"),
        /** 底部 Tab 可见性（可见 Tab 的 id 列表；home 与 settings 不可隐藏，UI 层保证） */
        val tabVisible: List<String> = listOf("home", "chat", "agent", "roam", "memory", "settings"),
        /**
         * 工作台形态：unified = 操控与对话合为一个 Agent 页（对话 Tab 收起，
         * 由云端判定用户意图后选择作答或操控，编码仍在 Coding 页）；split = 三个独立页面并列。
         * 合并形态下三种能力仍全部可达，只是入口收成两个。
         */
        val agentSurface: String = AgentSurface.UNIFIED,
        /**
         * 端侧 3B 视觉决策（Qwen2.5-VL-3B 看图 + 任务 + GBNF 输出带 target 的意图）。
         * 默认关闭：须先在真机离线评测集上达标（见 OnDeviceVisionDecider.evaluate 门槛）再开启；
         * 开启后仅在本地规则未命中、且截图可用时作为云端决策前的补充，失败静默回退云端。
         */
        val enableOnDeviceVisionDecision: Boolean = false,
    ) {
        // ==================== 模型配置派生视图 ====================
        // 下面这些字段不再单独落盘，全部从 [modelConfig] 派生。
        // 「有没有显式配置过」决定是否回落默认值：从未配置 → 用 GlmDefaults；
        // 用户显式清空（分配存在但地址为空）→ 保持空，让 configProblem 能如实报「没填」。

        /** 主模型 API 地址；从未配置过时回落默认端点 */
        val apiBaseUrl: String
            get() = if (modelConfig.hasAssignment(ModelRole.MAIN)) modelConfig.baseUrlOf(ModelRole.MAIN)
            else GlmDefaults.BASE_URL

        /** 主模型 API Key；由主模型所属端点提供 */
        val apiKey: String get() = modelConfig.apiKeyOf(ModelRole.MAIN)

        /** 主模型名；从未配置过时回落默认模型 */
        val model: String
            get() = if (modelConfig.hasAssignment(ModelRole.MAIN)) modelConfig.modelOf(ModelRole.MAIN)
            else GlmDefaults.MODEL

        /** 视觉模型 API 地址；从未配置过时回落默认端点 */
        val visionBaseUrl: String
            get() = if (modelConfig.hasAssignment(ModelRole.VISION)) modelConfig.baseUrlOf(ModelRole.VISION)
            else GlmDefaults.BASE_URL

        /** 视觉模型名；从未配置过时回落默认视觉模型 */
        val visionModel: String
            get() = if (modelConfig.hasAssignment(ModelRole.VISION)) modelConfig.modelOf(ModelRole.VISION)
            else GlmDefaults.VISION_MODEL

        /** 视觉模型 API Key；由视觉模型所属端点提供 */
        val visionApiKey: String get() = modelConfig.apiKeyOf(ModelRole.VISION)

        /** 思考模型 API 地址；从未配置过时回落默认端点 */
        val reasonBaseUrl: String
            get() = if (modelConfig.hasAssignment(ModelRole.REASON)) modelConfig.baseUrlOf(ModelRole.REASON)
            else GlmDefaults.BASE_URL

        /** 思考模型名；从未配置过时回落默认思考模型 */
        val reasonModel: String
            get() = if (modelConfig.hasAssignment(ModelRole.REASON)) modelConfig.modelOf(ModelRole.REASON)
            else GlmDefaults.REASON_MODEL

        /** 思考模型 API Key；由思考模型所属端点提供 */
        val reasonApiKey: String get() = modelConfig.apiKeyOf(ModelRole.REASON)

        /** 语音识别 API 地址；空 = 未配置，回退系统识别 */
        val asrBaseUrl: String get() = modelConfig.baseUrlOf(ModelRole.ASR)

        /** 语音识别模型名 */
        val asrModel: String get() = modelConfig.modelOf(ModelRole.ASR)

        /** 语音识别 API Key */
        val asrApiKey: String get() = modelConfig.apiKeyOf(ModelRole.ASR)

        /** 已配置的 API 端点（模型库第一层） */
        val endpoints: List<Endpoint> get() = modelConfig.endpoints

        /** 模型库（能力徽章来自真实请求探测） */
        val catalog: List<CatalogModel> get() = modelConfig.catalog

        /**
         * 主模型配置的可信度四态（未配置 / 未验证 / 已验证 / 验证失败）。
         *
         * 首页、状态条、设置页都从这里取结论，不再各自判断「Key 非空就算配好」。
         */
        val modelTrust: com.phoneagent.core.ai.ModelTrust.Snapshot
            get() = com.phoneagent.core.ai.ModelTrust.resolve(
                baseUrl = apiBaseUrl,
                apiKey = apiKey,
                model = model,
                verifiedTarget = modelVerifyTarget,
                verifiedAt = modelVerifyAt,
                verifiedOk = modelVerifyOk,
                verifyError = modelVerifyError,
            )

        /**
         * 模型配置是否可用；返回阻断原因（null = 可以执行）。
         *
         * 执行与规划两条入口共用这一份判定：两处各写一遍迟早会漂移，
         * 出现「规划拦住了、执行照跑」这种前后不一致。
         */
        val configProblem: String?
            get() = when {
                model.isBlank() -> "还没有选择模型。请到「设置 → 模型与接入」选择主模型后再下达任务。"
                apiKey.isBlank() -> "还没有填写 API Key。请到「设置 → 模型与接入」填写后再下达任务。"
                apiBaseUrl.isBlank() -> "还没有填写接口地址。请到「设置 → 模型与接入」填写后再下达任务。"
                // 默认禁止明文：http 端点必须先由用户显式打开「允许 http 端点」，否则一律拦下并说明风险
                !allowCleartext && apiBaseUrl.trim().startsWith("http://", ignoreCase = true) ->
                    "接口地址是 http 明文，默认禁止。请改用 https://；" +
                        "若确需连接自建/内网服务，请到「设置 → 模型与接入」打开「允许 http 端点」——" +
                        "开启后 API Key 与聊天内容会明文经过网络，只建议用于本机或可信内网。"
                // 公网 + http 会把 Key 明文发出去：拦下来并说清怎么改，比静默泄露强
                // 验证过一次且失败：起跑前就拦，别让用户等 45 秒才看到「决策链路异常」，
                // 那会把「Key 无效」这个可修复的原因藏起来（UX-01 的原始复现路径）
                modelTrust.state == com.phoneagent.core.ai.ModelTrust.State.FAILED ->
                    "上次连接测试失败：${modelTrust.error}。" +
                        "请到「设置 → 云端模型」修好 Key / 地址后重新「测试连接」再下达任务。"
                else -> com.phoneagent.core.ai.AiEndpoints.cleartextProblem(apiBaseUrl)
            }
    }

    private object Keys {
        /**
         * 模型配置唯一真源（端点 + 模型库 + 职责分配，整份 JSON）。
         *
         * 下面的 BASE_URL / API_KEY / MODEL / VISION_* / REASON_* / ASR_* / ENDPOINTS / CATALOG
         * 只作为**降级镜像**继续写入：读取侧优先本键，旧版本回退时仍能读到配置。
         */
        val MODEL_CONFIG = stringPreferencesKey("model_config")
        val BASE_URL = stringPreferencesKey("api_base_url")
        val API_KEY = stringPreferencesKey("api_key")
        val MODEL = stringPreferencesKey("model")
        /** 主模型识图三态（AUTO/ON/OFF），见 [Settings.mainVisionMode] */
        val MAIN_VISION_MODE = stringPreferencesKey("main_vision_mode")
        /** 主模型验证记录：配置指纹 / 时间 / 是否通过 / 失败原因，见 [Settings.modelVerifyTarget] */
        val MODEL_VERIFY_TARGET = stringPreferencesKey("model_verify_target")
        val MODEL_VERIFY_AT = longPreferencesKey("model_verify_at")
        val MODEL_VERIFY_OK = booleanPreferencesKey("model_verify_ok")
        val MODEL_VERIFY_ERROR = stringPreferencesKey("model_verify_error")
        /** 已经提醒过「未验证也照跑」的那份配置指纹，见 [Settings.modelUnverifiedWarned] */
        val MODEL_UNVERIFIED_WARNED = stringPreferencesKey("model_unverified_warned")
        /** 结构化输出三态（AUTO/ON/OFF），见 [Settings.structuredOutputMode] */
        val STRUCTURED_OUTPUT_MODE = stringPreferencesKey("structured_output_mode")
        /** 旧版手填布尔「启用视觉理解」——**仅用于迁移**（true→ON，false/未写→AUTO），不再写入 */
        val HAS_VISION = booleanPreferencesKey("has_vision")
        val TEMPERATURE = doublePreferencesKey("temperature")
        val MAX_STEPS = intPreferencesKey("max_steps")
        val SCREENSHOT = booleanPreferencesKey("attach_screenshot")
        val SYSTEM_PROMPT = stringPreferencesKey("system_prompt")
        val PROMPT_LANGUAGE = stringPreferencesKey("prompt_language")
        val VISION_BASE_URL = stringPreferencesKey("vision_base_url")
        val VISION_MODEL = stringPreferencesKey("vision_model")
        val VISION_API_KEY = stringPreferencesKey("vision_api_key")
        val VISION_ENABLED = booleanPreferencesKey("vision_enabled")
        val VISION_MODE = stringPreferencesKey("vision_mode")
        val EXTERNAL_VISION = booleanPreferencesKey("external_vision_enabled")
        val SMART_ROUTE = booleanPreferencesKey("smart_vision_route")
        val ON_DEVICE_VISION_DECISION = booleanPreferencesKey("on_device_vision_decision")
        val REASON_BASE_URL = stringPreferencesKey("reason_base_url")
        val REASON_MODEL = stringPreferencesKey("reason_model")
        val REASON_API_KEY = stringPreferencesKey("reason_api_key")
        val ASR_BASE_URL = stringPreferencesKey("asr_base_url")
        val ASR_MODEL = stringPreferencesKey("asr_model")
        val ASR_API_KEY = stringPreferencesKey("asr_api_key")
        val ENABLE_CHAIN = booleanPreferencesKey("enable_chain")
        val MAIN_THINKING = booleanPreferencesKey("main_thinking")
        val CHAIN_ORDER = stringPreferencesKey("chain_order")
        // 跑马光效标定
        val EDGE_INSET_TOP = intPreferencesKey("edge_inset_top")
        val EDGE_INSET_BOTTOM = intPreferencesKey("edge_inset_bottom")
        val EDGE_INSET_LEFT = intPreferencesKey("edge_inset_left")
        val EDGE_INSET_RIGHT = intPreferencesKey("edge_inset_right")
        val CORNER_RADIUS = intPreferencesKey("corner_radius")
        val EDGE_LIGHTING_WIDTH = intPreferencesKey("edge_lighting_width")
        val EDGE_LIGHTING_ENABLED = booleanPreferencesKey("edge_lighting_enabled")
        val FLOATING_WINDOW_ENABLED = booleanPreferencesKey("floating_window_enabled")
        /** 旧「Shizuku shell 开关」：已废弃，仅读回保留，通道以 [EXECUTION_CHANNEL] 为准 */
        val SHIZUKU_ENABLED = booleanPreferencesKey("shizuku_enabled")
        val EXECUTION_CHANNEL = stringPreferencesKey("execution_channel")
        val ACTION_MODE = stringPreferencesKey("action_mode")
        val MARQUEE_HEIGHT = intPreferencesKey("marquee_height")
        val MARQUEE_AUTO_COLOR = booleanPreferencesKey("marquee_auto_color")
        val MARQUEE_COLORS = stringPreferencesKey("marquee_colors")
        val ENABLE_REVIEW = booleanPreferencesKey("enable_review")
        val CURSOR_OVERLAY_ENABLED = booleanPreferencesKey("cursor_overlay_enabled")
        val CURSOR_CLICK_SYNC = booleanPreferencesKey("cursor_click_sync")
        /** 页面记忆总开关，见 [Settings.pageMemoryEnabled] */
        val PAGE_MEMORY_ENABLED = booleanPreferencesKey("page_memory_enabled")
        /** 动手前是否先出计划，见 [Settings.planBeforeAct] */
        val PLAN_BEFORE_ACT = booleanPreferencesKey("plan_before_act")
        /** 是否允许 http 明文端点，见 [Settings.allowCleartext] */
        val ALLOW_CLEARTEXT = booleanPreferencesKey("allow_cleartext")
        /** 副屏模式开关，见 [Settings.virtualDisplayEnabled] */
        val VIRTUAL_DISPLAY_ENABLED = booleanPreferencesKey("virtual_display_enabled")
        /** 主题：无框线模式，见 [Settings.borderless] */
        val BORDERLESS = booleanPreferencesKey("theme_borderless")
        /** 主题：配色方案，见 [Settings.palette] */
        val PALETTE = stringPreferencesKey("theme_palette")

        /** 主题：磨砂浓淡微调（-25~25），见 [Settings.glassTintOffset] */
        val GLASS_TINT_OFFSET = intPreferencesKey("theme_glass_tint_offset")
        /** 主题：界面风格预设，见 [Settings.uiStyle] */
        val UI_STYLE = stringPreferencesKey("theme_ui_style")
        /** 主题皮肤（legacy / graphite），见 [Settings.skin] */
        val THEME_SKIN = stringPreferencesKey("theme_skin")
        /** 工作台工作视图（agent / coding），见 [Settings.workbenchView] */
        val WORKBENCH_VIEW = stringPreferencesKey("workbench_view")
        /** 启动默认页（Tab id），见 [Settings.defaultTab] */
        val DEFAULT_TAB = stringPreferencesKey("default_tab")
        val ENDPOINTS = stringPreferencesKey("model_endpoints")
        val CATALOG = stringPreferencesKey("model_catalog")
        val SKIP_VISION_DESC = booleanPreferencesKey("skip_vision_desc_when_main_sees")
        /** 自动更新：服务地址 / 接收频道 / 启动时自动检查 */
        val UPDATE_BASE_URL = stringPreferencesKey("update_base_url")
        val UPDATE_CHANNEL = stringPreferencesKey("update_channel")
        val AUTO_CHECK_UPDATE = booleanPreferencesKey("auto_check_update")
        /** 执行文档：开关 / 服务地址 / 缓存有效期 / 注入预算 */
        val DOC_SYNC_ENABLED = booleanPreferencesKey("doc_sync_enabled")
        val DOC_BASE_URL = stringPreferencesKey("doc_base_url")
        val DOC_TTL_MINUTES = intPreferencesKey("doc_ttl_minutes")
        val DOC_MAX_CHARS = intPreferencesKey("doc_max_chars")
        /** 执行文档：同步状态（由仓库写入，设置页只读展示） */
        val DOC_LAST_SYNC_AT = longPreferencesKey("doc_last_sync_at")
        val DOC_LAST_ERROR = stringPreferencesKey("doc_last_error")
        val DOC_COUNT = intPreferencesKey("doc_count")
        /** 云端反馈：开关与服务地址，见 [Settings.feedbackUploadEnabled] */
        val FEEDBACK_UPLOAD_ENABLED = booleanPreferencesKey("feedback_upload_enabled")
        val FEEDBACK_BASE_URL = stringPreferencesKey("feedback_base_url")
        /** 对外控制：开关与口令，见 [Settings.externalControlEnabled] */
        val EXTERNAL_CONTROL_ENABLED = booleanPreferencesKey("external_control_enabled")
        val EXTERNAL_CONTROL_TOKEN = stringPreferencesKey("external_control_token")
        /**
         * 宿主桥共享密钥（每装机随机生成，见 [com.phoneagent.coding.device.HostBridgeToken]）。
         * 加密落盘，读写只走 [readHostBridgeToken] / [writeHostBridgeToken]。
         */
        val HOST_BRIDGE_TOKEN = stringPreferencesKey("host_bridge_token")
        /** 新手引导完成标记，见 [Settings.onboardingDone] */
        val ONBOARDING_DONE = booleanPreferencesKey("onboarding_done")
        /** 编码 agent 审批档位（ask/risky/bypass），见 [Settings.codingApprovalMode] */
        val CODING_APPROVAL_MODE = stringPreferencesKey("coding_approval_mode")
        /** 底部 Tab 顺序 / 可见性（分号分隔 Tab id），见 [Settings.tabOrder] */
        val TAB_ORDER = stringPreferencesKey("tab_order")
        val TAB_VISIBLE = stringPreferencesKey("tab_visible")
        /** 工作台形态（unified / split），见 [Settings.agentSurface] */
        val AGENT_SURFACE = stringPreferencesKey("agent_surface")
    }

    /**
     * 当前设置（共享缓存的快照流）。
     *
     * 这里原来是 `context.agentStore.data.map { ... }` 的**冷 Flow**：每次收集都重跑整段解码
     * （6 次 [SecretCodec] 解密 + 端点表/模型库两次 JSON 解码）。引擎每步要读 2~4 次配置，
     * 那份开销就成了「每走一步都要付一次」的固定前置成本。
     *
     * 现在由 [SettingsCache] 共享一份算好的快照：`.first()` 命中缓存即返回；
     * 配置真的变了（DataStore 发射新快照）才重算一次，且写路径会同步刷新缓存。
     */
    val settings: Flow<Settings> = cache.settings

    // 逐字段取值 + 解密 + 两处 JSON 解码，字段数决定了它拆不小也不该拆：
    // 这段是**原样搬迁**自 `agentStore.data.map {}` 的 lambda 体（行为未改，只换了存放位置），
    // 因此按仓库惯例对「长/复杂」定点豁免，避免为过闸门把 Settings 的一个个字段拆成八个 helper
    @Suppress("LongMethod", "CyclomaticComplexMethod")
    private fun decode(prefs: Preferences): Settings {
        // 旧扁平字段仍读出来：只在「没有 model_config」时用于一次性迁移。
        // 敏感字段统一过 SecretCodec.decrypt：老版本写下的明文没有前缀，会原样返回，升级不失效
        val legacyApiBaseUrl = prefs[Keys.BASE_URL] ?: GlmDefaults.BASE_URL
        val legacyApiKey = SecretCodec.decrypt(prefs[Keys.API_KEY] ?: "")
        val legacyModel = prefs[Keys.MODEL] ?: GlmDefaults.MODEL
        val legacyVisionBaseUrl = prefs[Keys.VISION_BASE_URL] ?: GlmDefaults.BASE_URL
        val legacyVisionModel = prefs[Keys.VISION_MODEL] ?: GlmDefaults.VISION_MODEL
        val legacyVisionApiKey = SecretCodec.decrypt(prefs[Keys.VISION_API_KEY] ?: "")
        val legacyReasonBaseUrl = prefs[Keys.REASON_BASE_URL] ?: GlmDefaults.BASE_URL
        val legacyReasonModel = prefs[Keys.REASON_MODEL] ?: GlmDefaults.REASON_MODEL
        val legacyReasonApiKey = SecretCodec.decrypt(prefs[Keys.REASON_API_KEY] ?: "")
        val legacyAsrBaseUrl = prefs[Keys.ASR_BASE_URL] ?: ""
        val legacyAsrModel = prefs[Keys.ASR_MODEL] ?: ""
        val legacyAsrApiKey = SecretCodec.decrypt(prefs[Keys.ASR_API_KEY] ?: "")

        // 旧端点表 / 模型库：升级到本版本时它们还在，迁移必须带上，
        // 否则用户已探测出的能力徽章会在第一次读取时整库丢失
        val legacyEndpointsRaw = prefs[Keys.ENDPOINTS]
        val legacyEndpoints = if (legacyEndpointsRaw.isNullOrBlank()) {
            emptyList()
        } else {
            ModelCatalogCodec.decodeEndpoints(legacyEndpointsRaw).map { ep ->
                ep.copy(apiKey = SecretCodec.decrypt(ep.apiKey))
            }
        }
        val legacyCatalog = ModelCatalogCodec.decodeModels(prefs[Keys.CATALOG] ?: "")

        // 唯一真源优先；没有（首次升级到本版本）才由旧扁平槽 + 旧端点表合成
        val modelConfig = prefs[Keys.MODEL_CONFIG]?.let { raw ->
            ModelConfigCodec.decode(raw)?.let { cfg ->
                cfg.copy(endpoints = cfg.endpoints.map { it.copy(apiKey = SecretCodec.decrypt(it.apiKey)) })
            }
        } ?: ModelConfigCodec.migrateFromLegacy(
            apiBaseUrl = legacyApiBaseUrl,
            apiKey = legacyApiKey,
            model = legacyModel,
            visionBaseUrl = legacyVisionBaseUrl,
            visionApiKey = legacyVisionApiKey,
            visionModel = legacyVisionModel,
            reasonBaseUrl = legacyReasonBaseUrl,
            reasonApiKey = legacyReasonApiKey,
            reasonModel = legacyReasonModel,
            asrBaseUrl = legacyAsrBaseUrl,
            asrApiKey = legacyAsrApiKey,
            asrModel = legacyAsrModel,
            legacyEndpoints = legacyEndpoints,
            legacyCatalog = legacyCatalog,
        )

        return Settings(
            modelConfig = modelConfig,
            modelVerifyTarget = prefs[Keys.MODEL_VERIFY_TARGET] ?: "",
            modelVerifyAt = prefs[Keys.MODEL_VERIFY_AT] ?: 0L,
            modelVerifyOk = prefs[Keys.MODEL_VERIFY_OK] ?: false,
            modelVerifyError = prefs[Keys.MODEL_VERIFY_ERROR] ?: "",
            modelUnverifiedWarned = prefs[Keys.MODEL_UNVERIFIED_WARNED] ?: "",
            // 迁移：老用户勾过「启用视觉理解」的迁到 ON（明确覆盖）；没勾过的落到 AUTO，改由模型库探测结果决定
            mainVisionMode = prefs[Keys.MAIN_VISION_MODE]
                ?: if (prefs[Keys.HAS_VISION] == true) "ON" else "AUTO",
            structuredOutputMode = prefs[Keys.STRUCTURED_OUTPUT_MODE] ?: "AUTO",
            temperature = prefs[Keys.TEMPERATURE] ?: 0.4,
            maxSteps = prefs[Keys.MAX_STEPS] ?: 0,
            attachScreenshot = prefs[Keys.SCREENSHOT] ?: true,
            systemPrompt = prefs[Keys.SYSTEM_PROMPT] ?: "",
            promptLanguage = prefs[Keys.PROMPT_LANGUAGE] ?: "CN",
            visionEnabled = prefs[Keys.VISION_ENABLED] ?: true,
            visionMode = prefs[Keys.VISION_MODE] ?: "AUTO",
            enableExternalVision = prefs[Keys.EXTERNAL_VISION] ?: true,
            smartVisionRoute = prefs[Keys.SMART_ROUTE] ?: true,
            enableOnDeviceVisionDecision = prefs[Keys.ON_DEVICE_VISION_DECISION] ?: false,
            enableChain = prefs[Keys.ENABLE_CHAIN] ?: false,
            mainThinking = prefs[Keys.MAIN_THINKING] ?: false,
            chainOrder = (prefs[Keys.CHAIN_ORDER] ?: "main;vision;reason")
                .split(";").map { it.trim() }.filter { it.isNotEmpty() },
            shizukuEnabled = prefs[Keys.SHIZUKU_ENABLED] ?: true,
            // 旧「仅无线 ADB」通道已砍：历史遗留值按 AUTO 归一，避免设置页选中项落空
            executionChannel = (prefs[Keys.EXECUTION_CHANNEL] ?: "AUTO").let { if (it == "ADB") "AUTO" else it },
            actionMode = prefs[Keys.ACTION_MODE] ?: "BALANCED",
            edgeInsetTop = prefs[Keys.EDGE_INSET_TOP] ?: 0,
            edgeInsetBottom = prefs[Keys.EDGE_INSET_BOTTOM] ?: 0,
            edgeInsetLeft = prefs[Keys.EDGE_INSET_LEFT] ?: 0,
            edgeInsetRight = prefs[Keys.EDGE_INSET_RIGHT] ?: 0,
            cornerRadius = prefs[Keys.CORNER_RADIUS] ?: 0,
            edgeLightingWidth = prefs[Keys.EDGE_LIGHTING_WIDTH] ?: 20,
            edgeLightingEnabled = prefs[Keys.EDGE_LIGHTING_ENABLED] ?: true,
            floatingWindowEnabled = prefs[Keys.FLOATING_WINDOW_ENABLED] ?: true,
            // 旧版本存的是"色带厚度"（8~120），现在语义变成内边距，夹到新范围避免面板过厚
            marqueeHeight = (prefs[Keys.MARQUEE_HEIGHT] ?: 8).coerceIn(4, 28),
            marqueeAutoColor = prefs[Keys.MARQUEE_AUTO_COLOR] ?: true,
            marqueeColors = (prefs[Keys.MARQUEE_COLORS]
                ?: "FF4FA3FF;FF9B5CFF;FFFF6B9D").split(";")
                .mapNotNull { it.trim().toLongOrNull(16) },
            enableReview = prefs[Keys.ENABLE_REVIEW] ?: true,
            cursorOverlayEnabled = prefs[Keys.CURSOR_OVERLAY_ENABLED] ?: true,
            cursorClickSync = prefs[Keys.CURSOR_CLICK_SYNC] ?: false,
            pageMemoryEnabled = prefs[Keys.PAGE_MEMORY_ENABLED] ?: true,
            planBeforeAct = prefs[Keys.PLAN_BEFORE_ACT] ?: false,
            allowCleartext = prefs[Keys.ALLOW_CLEARTEXT] ?: false,
            virtualDisplayEnabled = prefs[Keys.VIRTUAL_DISPLAY_ENABLED] ?: false,
            borderless = prefs[Keys.BORDERLESS] ?: false,
            palette = prefs[Keys.PALETTE] ?: "ink_green",
            glassTintOffset = prefs[Keys.GLASS_TINT_OFFSET] ?: 0,
            uiStyle = prefs[Keys.UI_STYLE] ?: "classic",
            skin = prefs[Keys.THEME_SKIN] ?: "legacy",
            workbenchView = WorkbenchView.normalize(prefs[Keys.WORKBENCH_VIEW]),
            defaultTab = prefs[Keys.DEFAULT_TAB] ?: "home",
            skipVisionDescWhenMainSees = prefs[Keys.SKIP_VISION_DESC] ?: true,
            updateBaseUrl = prefs[Keys.UPDATE_BASE_URL] ?: "https://hpa.linshuxu.us.kg",
            updateChannel = prefs[Keys.UPDATE_CHANNEL] ?: "stable",
            autoCheckUpdate = prefs[Keys.AUTO_CHECK_UPDATE] ?: true,
            docSyncEnabled = prefs[Keys.DOC_SYNC_ENABLED] ?: true,
            docBaseUrl = prefs[Keys.DOC_BASE_URL] ?: "https://hpa.linshuxu.us.kg",
            docTtlMinutes = prefs[Keys.DOC_TTL_MINUTES] ?: 30,
            docMaxChars = prefs[Keys.DOC_MAX_CHARS] ?: 1200,
            docLastSyncAt = prefs[Keys.DOC_LAST_SYNC_AT] ?: 0L,
            docLastError = prefs[Keys.DOC_LAST_ERROR] ?: "",
            docCount = prefs[Keys.DOC_COUNT] ?: 0,
            feedbackUploadEnabled = prefs[Keys.FEEDBACK_UPLOAD_ENABLED] ?: false,
            feedbackBaseUrl = prefs[Keys.FEEDBACK_BASE_URL] ?: "https://hpa.linshuxu.us.kg",
            externalControlEnabled = prefs[Keys.EXTERNAL_CONTROL_ENABLED] ?: false,
            externalControlToken = SecretCodec.decrypt(prefs[Keys.EXTERNAL_CONTROL_TOKEN] ?: ""),
            onboardingDone = prefs[Keys.ONBOARDING_DONE] ?: false,
            codingApprovalMode = prefs[Keys.CODING_APPROVAL_MODE] ?: "risky",
            tabOrder = TabPrefsCodec.decode(prefs[Keys.TAB_ORDER]),
            tabVisible = TabPrefsCodec.decode(prefs[Keys.TAB_VISIBLE]),
            agentSurface = AgentSurface.normalize(prefs[Keys.AGENT_SURFACE]),
        )
    }

    /**
     * 只落盘「新手引导已完成」这一个键：设置表单整体回写时不带该字段，
     * 若也参与回写就会把 true 覆盖成 false，教程因此反复弹出。
     */
    suspend fun markOnboardingDone() {
        cache.refreshFrom(context.agentStore.edit { prefs -> prefs[Keys.ONBOARDING_DONE] = true })
        // 权威源写成功之后再同步镜像：顺序反过来会出现「镜像说做完了、DataStore 说没有」
        onboardingMirror.write(true)
    }

    /**
     * 启动门控用的同步读：镜像里的 `onboarding_done`。
     *
     * null = 镜像还没写过（首次安装 / 首次升级到带镜像的版本），调用方回落到 DataStore。
     * 这个值只用于「要不要等 DataStore」，真正生效的配置一律仍从 [settings] 取。
     */
    fun onboardingGate(): Boolean? = onboardingMirror.read()

    /**
     * 以 DataStore 为准修复镜像。
     *
     * @return true 表示两边本来不一致、镜像已被改写（启动打点用）
     */
    fun syncOnboardingMirror(done: Boolean): Boolean = onboardingMirror.reconcile(done)

    /**
     * 只落盘执行文档的同步状态（时间 / 篇数 / 失败原因）。
     *
     * 与 onboardingDone 同理：这些字段由仓库在后台写，设置表单整体回写时不带它们，
     * 走 [update] 会把刚同步到的状态打回默认值，所以单独开一个只写这三个键的入口。
     */
    /**
     * 读宿主桥共享密钥（密文落盘，经 [SecretCodec] 解密）。
     *
     * 独立于 [Settings] 与 [update]：它不是用户可配项，设置表单整体回写时不带它，
     * 混进表单快照会被旧值覆盖（与 [markOnboardingDone] 同一个理由）。
     * 读不到/解不出时返回空串，由 [com.phoneagent.coding.device.HostBridgeTokenProvider]
     * 决定重新生成——绝不在这里补一个默认常量。
     */
    suspend fun readHostBridgeToken(): String =
        SecretCodec.decrypt(context.agentStore.data.first()[Keys.HOST_BRIDGE_TOKEN] ?: "")

    suspend fun writeHostBridgeToken(token: String) {
        cache.refreshFrom(
            context.agentStore.edit { prefs -> prefs[Keys.HOST_BRIDGE_TOKEN] = SecretCodec.encrypt(token) },
        )
    }

    suspend fun updateDocStatus(lastSyncAt: Long, count: Int, error: String) {
        cache.refreshFrom(
            context.agentStore.edit { prefs ->
                if (lastSyncAt > 0) prefs[Keys.DOC_LAST_SYNC_AT] = lastSyncAt
                prefs[Keys.DOC_COUNT] = count
                prefs[Keys.DOC_LAST_ERROR] = error.take(200)
            },
        )
    }

    /**
     * 记录一次主模型连接验证（成败都记）。
     *
     * 与 [updateDocStatus] 同理：验证记录由「测试连接」这一动作写入，设置表单整体回写时不带
     * 这四个键，走 [update] 会把刚测出来的结论打回「从未验证」。所以单独开一个只写这四个键的入口。
     *
     * 指纹按**被测的那份配置**计算：测试的是表单里还没保存的新 Key 时，指纹与已保存配置不符，
     * 首页照样报「未验证」——这正是我们要的，没落盘的配置不能算已接入。
     */
    suspend fun recordModelVerification(
        baseUrl: String,
        apiKey: String,
        model: String,
        ok: Boolean,
        error: String = "",
    ) {
        val target = com.phoneagent.core.ai.ModelTrust.fingerprint(baseUrl, model, apiKey)
        cache.refreshFrom(
            context.agentStore.edit { prefs ->
                prefs[Keys.MODEL_VERIFY_TARGET] = target
                prefs[Keys.MODEL_VERIFY_AT] = System.currentTimeMillis()
                prefs[Keys.MODEL_VERIFY_OK] = ok
                prefs[Keys.MODEL_VERIFY_ERROR] = if (ok) "" else error.take(160)
            },
        )
    }

    /**
     * 记下「这份配置已经提醒过未验证」：同一份配置只提醒一次，不每次起跑都唠叨。
     *
     * 与验证记录分开写：提醒是「说过一次」，不是「验证结果」，混在一起会让首页分不清两者。
     */
    suspend fun markModelUnverifiedWarned(baseUrl: String, apiKey: String, model: String) {
        val target = com.phoneagent.core.ai.ModelTrust.fingerprint(baseUrl, model, apiKey)
        cache.refreshFrom(context.agentStore.edit { prefs -> prefs[Keys.MODEL_UNVERIFIED_WARNED] = target })
    }

    suspend fun update(settings: Settings) {
        // 归一化后再落盘：端点去重、孤儿模型条目与职责分配一并清掉
        val cfg = settings.modelConfig.normalized()
        val written = context.agentStore.edit { prefs ->
            // 唯一真源：整份模型配置落一个键（端点 Key 逐条加密，地址/模型名保持可读）
            prefs[Keys.MODEL_CONFIG] = ModelConfigCodec.encode(
                cfg.copy(endpoints = cfg.endpoints.map { ep -> ep.copy(apiKey = SecretCodec.encrypt(ep.apiKey)) }),
            )
            // 旧键继续写一份镜像：降级回旧版本时仍能读到配置（读取侧优先 MODEL_CONFIG）。
            // 凭据类字段落盘前加密（AES-GCM，密钥由系统 Keystore 托管）：
            // 读路径对应 SecretCodec.decrypt，老明文没有前缀会被原样读出，升级不失效
            prefs[Keys.BASE_URL] = settings.apiBaseUrl.trim().trimEnd('/')
            prefs[Keys.API_KEY] = SecretCodec.encrypt(settings.apiKey.trim())
            prefs[Keys.MODEL] = settings.model.trim()
            prefs[Keys.VISION_BASE_URL] = settings.visionBaseUrl.trim().trimEnd('/')
            prefs[Keys.VISION_MODEL] = settings.visionModel.trim()
            prefs[Keys.VISION_API_KEY] = SecretCodec.encrypt(settings.visionApiKey.trim())
            prefs[Keys.REASON_BASE_URL] = settings.reasonBaseUrl.trim().trimEnd('/')
            prefs[Keys.REASON_MODEL] = settings.reasonModel.trim()
            prefs[Keys.REASON_API_KEY] = SecretCodec.encrypt(settings.reasonApiKey.trim())
            prefs[Keys.ASR_BASE_URL] = settings.asrBaseUrl.trim().trimEnd('/')
            prefs[Keys.ASR_MODEL] = settings.asrModel.trim()
            prefs[Keys.ASR_API_KEY] = SecretCodec.encrypt(settings.asrApiKey.trim())
            prefs[Keys.MAIN_VISION_MODE] = settings.mainVisionMode
            prefs[Keys.STRUCTURED_OUTPUT_MODE] = settings.structuredOutputMode
            prefs[Keys.TEMPERATURE] = settings.temperature
            prefs[Keys.MAX_STEPS] = settings.maxSteps
            prefs[Keys.SCREENSHOT] = settings.attachScreenshot
            prefs[Keys.SYSTEM_PROMPT] = settings.systemPrompt
            prefs[Keys.PROMPT_LANGUAGE] = settings.promptLanguage
            prefs[Keys.VISION_ENABLED] = settings.visionEnabled
            prefs[Keys.VISION_MODE] = settings.visionMode
            prefs[Keys.EXTERNAL_VISION] = settings.enableExternalVision
            prefs[Keys.SMART_ROUTE] = settings.smartVisionRoute
            prefs[Keys.ON_DEVICE_VISION_DECISION] = settings.enableOnDeviceVisionDecision
            prefs[Keys.ENABLE_CHAIN] = settings.enableChain
            prefs[Keys.MAIN_THINKING] = settings.mainThinking
            prefs[Keys.CHAIN_ORDER] = settings.chainOrder.joinToString(";")
            prefs[Keys.SHIZUKU_ENABLED] = settings.shizukuEnabled
            prefs[Keys.EXECUTION_CHANNEL] = settings.executionChannel
            prefs[Keys.ACTION_MODE] = settings.actionMode
            prefs[Keys.EDGE_INSET_TOP] = settings.edgeInsetTop
            prefs[Keys.EDGE_INSET_BOTTOM] = settings.edgeInsetBottom
            prefs[Keys.EDGE_INSET_LEFT] = settings.edgeInsetLeft
            prefs[Keys.EDGE_INSET_RIGHT] = settings.edgeInsetRight
            prefs[Keys.CORNER_RADIUS] = settings.cornerRadius
            prefs[Keys.EDGE_LIGHTING_WIDTH] = settings.edgeLightingWidth
            prefs[Keys.EDGE_LIGHTING_ENABLED] = settings.edgeLightingEnabled
            prefs[Keys.FLOATING_WINDOW_ENABLED] = settings.floatingWindowEnabled
            prefs[Keys.MARQUEE_HEIGHT] = settings.marqueeHeight
            prefs[Keys.MARQUEE_AUTO_COLOR] = settings.marqueeAutoColor
            prefs[Keys.MARQUEE_COLORS] = settings.marqueeColors.joinToString(";") { it.toString(16) }
            prefs[Keys.ENABLE_REVIEW] = settings.enableReview
            prefs[Keys.CURSOR_OVERLAY_ENABLED] = settings.cursorOverlayEnabled
            prefs[Keys.CURSOR_CLICK_SYNC] = settings.cursorClickSync
            prefs[Keys.PAGE_MEMORY_ENABLED] = settings.pageMemoryEnabled
            prefs[Keys.PLAN_BEFORE_ACT] = settings.planBeforeAct
            prefs[Keys.ALLOW_CLEARTEXT] = settings.allowCleartext
            prefs[Keys.VIRTUAL_DISPLAY_ENABLED] = settings.virtualDisplayEnabled
            prefs[Keys.BORDERLESS] = settings.borderless
            prefs[Keys.PALETTE] = settings.palette
            prefs[Keys.GLASS_TINT_OFFSET] = settings.glassTintOffset.coerceIn(-25, 25)
            prefs[Keys.UI_STYLE] = settings.uiStyle
            prefs[Keys.THEME_SKIN] = settings.skin
            prefs[Keys.WORKBENCH_VIEW] = WorkbenchView.normalize(settings.workbenchView)
            prefs[Keys.DEFAULT_TAB] = settings.defaultTab.ifBlank { "home" }
            // 旧端点表 / 模型库镜像（与 MODEL_CONFIG 同源，供降级读取）
            prefs[Keys.ENDPOINTS] = ModelCatalogCodec.encodeEndpoints(
                cfg.endpoints.map { ep -> ep.copy(apiKey = SecretCodec.encrypt(ep.apiKey)) },
            )
            prefs[Keys.CATALOG] = ModelCatalogCodec.encodeModels(cfg.catalog)
            prefs[Keys.SKIP_VISION_DESC] = settings.skipVisionDescWhenMainSees
            prefs[Keys.UPDATE_BASE_URL] = settings.updateBaseUrl.trim().trimEnd('/')
            prefs[Keys.UPDATE_CHANNEL] = settings.updateChannel
            prefs[Keys.AUTO_CHECK_UPDATE] = settings.autoCheckUpdate
            prefs[Keys.DOC_SYNC_ENABLED] = settings.docSyncEnabled
            prefs[Keys.DOC_BASE_URL] = settings.docBaseUrl.trim().trimEnd('/')
            prefs[Keys.DOC_TTL_MINUTES] = settings.docTtlMinutes.coerceIn(5, 24 * 60)
            prefs[Keys.DOC_MAX_CHARS] = settings.docMaxChars.coerceIn(200, 4000)
            // 同步状态（DOC_LAST_SYNC_AT / DOC_LAST_ERROR / DOC_COUNT）不在这里整体回写：
            // 设置页表单没有这三个字段，写了会把仓库刚记下的状态打回默认值
            // 主模型验证记录（MODEL_VERIFY_*）同理不在这里写：只由 recordModelVerification 落盘，
            // 否则一次「保存设置」就会把「已验证」打回「从未验证」
            prefs[Keys.FEEDBACK_UPLOAD_ENABLED] = settings.feedbackUploadEnabled
            prefs[Keys.FEEDBACK_BASE_URL] = settings.feedbackBaseUrl.trim().trimEnd('/')
            prefs[Keys.EXTERNAL_CONTROL_ENABLED] = settings.externalControlEnabled
            prefs[Keys.EXTERNAL_CONTROL_TOKEN] = SecretCodec.encrypt(settings.externalControlToken)
            // onboardingDone 不在这里整体回写：设置表单没有该字段，会把 true 覆盖成 false
            prefs[Keys.CODING_APPROVAL_MODE] = settings.codingApprovalMode
            prefs[Keys.TAB_ORDER] = TabPrefsCodec.encode(settings.tabOrder)
            prefs[Keys.TAB_VISIBLE] = TabPrefsCodec.encode(settings.tabVisible)
            prefs[Keys.AGENT_SURFACE] = AgentSurface.normalize(settings.agentSurface)
        }
        // edit() 的返回值就是写完后的整份快照：同步刷新缓存，
        // 否则「刚保存设置、紧接着读配置」这段窗口里会读到旧值——缓存化最危险的失效方式
        cache.refreshFrom(written)
    }
}