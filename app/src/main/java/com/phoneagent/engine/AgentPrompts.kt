package com.phoneagent.engine

import com.phoneagent.domain.model.AppPageIndex
import com.phoneagent.domain.rules.ShellCommands
import com.phoneagent.data.store.PageMemoryEntry
import com.phoneagent.engine.execution.ActionMode
import com.phoneagent.engine.execution.ActionPolicy
import com.phoneagent.engine.prompt.PromptAssembler
import com.phoneagent.engine.prompt.PromptBodies
import com.phoneagent.engine.prompt.PromptContext
import com.phoneagent.engine.prompt.PromptFlag
import com.phoneagent.engine.prompt.PromptGroup
import com.phoneagent.engine.prompt.PromptVars
import com.phoneagent.feature.browser.BrowserGuard

/**
 * 提示词语言。用户可在设置中手动切换。
 */
enum class PromptLang(val label: String) {
    CN("中文"),
    EN("English"),
}

/** 注入给 AI 的环境事实（端侧采集，已是本地化后的可读结论） */
data class EnvFacts(
    /** 日期时间，如「2026-09-20 周六 15:04」 */
    val dateTime: String = "",
    /** 网络，如「Wi-Fi」 */
    val network: String = "",
    /** 电量，如「62%（充电中）」 */
    val battery: String = "",
    /** 前台应用，如「微信(com.tencent.mm)」 */
    val foreground: String = "",
    /** 已安装可启动应用数量 */
    val installedCount: Int = 0,
)

/** 会话承接用的上一轮任务要点（端侧从任务记忆里抽取） */
data class PreviousTask(
    val goal: String,
    val statusLabel: String,
    /** 任务结论（完成说明），未完成时为空 */
    val conclusion: String = "",
)

/**
 * HPA 动作执行逻辑的双语提示词入口。
 *
 * **本类只是门面**：正文全部住在 [com.phoneagent.engine.prompt.PromptCatalog]（区块清单）与
 * 其中的 `PromptBodies`（正文），由 [PromptAssembler] 按"语言 + 条件标志 + 变量"现场装配。
 * 这里不再有任何硬编码文案，只做三件事：把形参翻译成标志位与变量、调装配器、按历史结构拼出最终文本。
 *
 * 这样做的收益是**按任务裁块**：与当下无关的大块（如非网页任务里的「网页浏览」27 行说明）
 * 默认自动缺席，而铁律 / 授权范围 / 禁止输出 / 能力声明等安全块永不缺席
 * （由 PromptCropTest 穷举断言）。全开时输出与重构前逐字节相同，由 PromptSnapshotTest 金样本锁定。
 */
object AgentPrompts {

    /**
     * 页面记忆可去路径提示：动作文案 + 出发控件标识（semanticId 优先，可为空）+ 下一页标题。
     * 控件标识让 AI 能按 id 精确复用入口，而不是只靠动作文案模糊匹配。
     */
    data class PagePathHint(
        val action: String,
        val fromControl: String,
        val toTitle: String,
    )

    // ==================== 共享常量 ====================

    /** 国产应用速查（中文名=英文名/包名）。open_app 的 app 字段可直接写中文名，端侧负责转包名。 */
    // 此处是面向模型/用户的中文长文案或命令模板，硬折行会切断语义，故按规则豁免行长限制
    @Suppress("MaxLineLength")
    private const val COMMON_CN_APPS =
        "微信=WeChat(com.tencent.mm)、QQ=QQ(com.tencent.mobileqq)、支付宝=Alipay(com.eg.android.AlipayGphone)、" +
            "淘宝=Taobao(com.taobao.taobao)、京东=JD(com.jingdong.app.mall)、拼多多=Pinduoduo(com.xunmeng.pinduoduo)、" +
            "抖音=Douyin(com.ss.android.ugc.aweme)、快手=Kuaishou(com.smile.gifmaker)、哔哩哔哩=Bilibili(tv.danmaku.bili)、" +
            "微博=Weibo(com.sina.weibo)、小红书=Xiaohongshu/RED(com.xingin.xhs)、美团=Meituan(com.sankuai.meituan)、" +
            "饿了么=Ele.me(me.ele)、滴滴出行=DiDi(com.sdu.didi.psnger)、高德地图=Amap(com.autonavi.minimap)、百度地图=Baidu Maps(com.baidu.BaiduMap)、" +
            "百度=Baidu(com.baidu.searchbox)、网易云音乐=NetEase Cloud Music(com.netease.cloudmusic)、腾讯视频=Tencent Video(com.tencent.qqlive)、" +
            "爱奇艺=iQIYI(com.qiyi.video)、优酷=Youku(com.youku.phone)、钉钉=DingTalk(com.alibaba.android.rimet)、企业微信=WeCom(com.tencent.wework)"

    // ==================== 装配上下文 ====================

    /** 当前语言下不可逆操作词表（与端侧门控 [BrowserGuard] 同源，杜绝提示词与判定漂移） */
    private fun irreversibleWords(lang: PromptLang): String =
        if (lang == PromptLang.CN) BrowserGuard.promptWords() else BrowserGuard.promptWordsEn()

    /**
     * 系统提示主体的装配上下文。
     *
     * [task] 决定裁不裁「网页浏览」「打开链接与文件」两个大块、以及注不注入「语音助手直达」
     * 引导块（见 [TaskKindDetector.flagsOf]）；
     * 任务文本为空（拿不到任务时的等价性回归 / 预热）一律不裁、也不注入引导块，宁可少说不错说。
     */
    private fun systemCtx(lang: PromptLang, actionMode: ActionMode, task: String): PromptContext =
        PromptContext(
            lang = lang,
            flags = TaskKindDetector.flagsOf(lang, task),
            vars = PromptVars(
                ironRule2 = if (lang == PromptLang.CN) ironRule2CN(actionMode) else ironRule2EN(actionMode),
                commonCnApps = COMMON_CN_APPS,
                irreversibleWords = irreversibleWords(lang),
            ),
        )

    /**
     * 能力可用性投影（对齐 Eta 的 availability 投影）：把「本轮实测能用的能力」压成两行注入系统提示。
     *
     * 只投影两个会影响整族能力的硬条件：本轮是否带截图、注入通道（内置 Shizuku）是否可用；
     * 缺失时直接写"别调用 + 怎么换路线"，比让 AI 逐个试错、每步撞一次必然失败的墙便宜得多。
     */
    // 此处是面向模型/用户的中文长文案或命令模板，硬折行会切断语义，故按规则豁免行长限制
    @Suppress("MaxLineLength")
    private fun availabilityHeader(lang: PromptLang): String =
        if (lang == PromptLang.CN) {
            "# 本机可用性（按当前设备实测）\n以下结论来自端侧实测快照；标记为不可用的能力本轮禁止调用，应按说明更换路径或告知用户。"
        } else {
            "# Device availability (measured on this device)\nThese conclusions come from a runtime snapshot. Anything marked unavailable MUST NOT be called this run — take another route or tell the user."
        }

    // 此处是面向模型/用户的中文长文案或命令模板，硬折行会切断语义，故按规则豁免行长限制
    @Suppress("MaxLineLength")
    private fun availabilityText(lang: PromptLang, hasVision: Boolean, shizukuAvailable: Boolean): String =
        if (lang == PromptLang.CN) {
            listOf(
                if (hasVision) "- 视觉：本轮附带截图，可依据截图判断（see 会返回图像）"
                else "- 视觉：本轮无截图 → 禁止依据画面判断页面，应改用 read 文本 / a11y 元素树 / device_info",
                if (shizukuAvailable) "- 系统直连：注入通道可用 → shell、terminal_op、app_manage、personal_read 与 a11y 端点均可调用"
                else "- 系统直连：注入通道不可用（内置 Shizuku 未就绪）→ 禁止调用 terminal_op、app_manage、personal_read 与 intent=shell；需要这些能力时使用 say 请用户先启用 Shizuku（无线调试会话仅用于启动内置 Shizuku，其本身不能执行命令）",
            ).joinToString("\n")
        } else {
            listOf(
                if (hasVision) "- Vision: a screenshot is attached this run — judge from it (see returns the image)"
                else "- Vision: no screenshot this run → do NOT judge the page visually; use read text / the a11y tree / device_info",
                if (shizukuAvailable) "- Device direct: injection channel available → shell, terminal_op, app_manage, personal_read and a11y endpoints are all callable"
                else "- Device direct: injection channel UNAVAILABLE (built-in Shizuku not ready) → do NOT call terminal_op, app_manage, personal_read or intent=shell; use say to ask the user to enable Shizuku (a wireless-debugging session only starts the built-in Shizuku and cannot run commands itself)",
            ).joinToString("\n")
        }

    /** 授权范围段落的装配上下文：三档互斥，天然只命中一块 */
    // 此处是面向模型/用户的中文长文案或命令模板，硬折行会切断语义，故按规则豁免行长限制
    @Suppress("MaxLineLength")
    private fun modeCtx(lang: PromptLang, mode: ActionMode): PromptContext =
        PromptContext(
            lang = lang,
            flags = setOf(
                when (mode) {
                    ActionMode.CONSERVATIVE -> PromptFlag.ACTION_CONSERVATIVE
                    ActionMode.BALANCED -> PromptFlag.ACTION_BALANCED
                    ActionMode.FREE -> PromptFlag.ACTION_FREE
                },
            ),
            vars = PromptVars(
                modeLabel = mode.label,
                modeSummary = mode.summary,
                modeLabelEn = mode.labelEn,
                modeKey = mode.key,
                modeSummaryEn = mode.summaryEn,
                lowRisk = ActionPolicy.lowRisk.joinToString("/"),
                shellCommands = ShellCommands.promptDoc(if (lang == PromptLang.CN) "CN" else "EN"),
                a11yTable = ActionPolicy.a11yEndpoints.joinToString("\n") {
                    "| ${it.name} | ${it.argsText()} | ${if (lang == PromptLang.CN) it.description else it.descriptionEn} |"
                },
            ),
        )

    // ==================== 一、系统 Prompt ====================

    /**
     * @param skills 技能区块（见 [skillSection]），追加在系统提示末尾；为空则不加，不增加 AI 负担
     * @param actionMode 本次任务生效的动作模式（保守/均衡/自由），决定授权范围那一段怎么写、铁律 2 是否放开
     * @param task 用户任务原文，仅用于**裁剪与当下无关的大块**（不参与正文渲染，正文里的任务文本由各阶段各自注入）
     */
    fun system(
        lang: PromptLang,
        custom: String,
        hasVision: Boolean,
        shizukuAvailable: Boolean,
        skills: String = "",
        actionMode: ActionMode = ActionMode.DEFAULT,
        task: String = "",
    ): String {
        // hasVision / shizukuAvailable 用于「本机可用性」投影（见 availabilityText）：
        // 缺视觉或缺注入通道时，直接在系统提示里划掉对应能力，避免 AI 每步撞墙。
        // 视觉能力声明另有 capabilitiesLang 独立 system 消息，两者不冲突。
        val base = custom.ifBlank {
            PromptAssembler.assemble(PromptGroup.SYSTEM, systemCtx(lang, actionMode, task))
        }
        // 可用性投影紧跟主体：它是端侧实测结论，和意图表一起构成"这次能做什么"的事实基础
        val withAvailability = "$base\n\n" + availabilityHeader(lang) + "\n" + availabilityText(lang, hasVision,
            shizukuAvailable)
        // 授权范围一段无论用户是否自定义提示词都必须追加：它是端侧真实拒绝逻辑的说明书，
        // 缺了它 AI 会按自己的想象发请求，然后在门控那里反复撞墙
        val withMode = "$withAvailability\n\n${actionModeSection(lang, actionMode)}"
        return if (skills.isBlank()) withMode else "$withMode\n\n$skills"
    }

    /**
     * 纯对话直答的系统提示（Superagent 融合 Phase 4 修正）：**不携带任何操控语义**。
     *
     * 直答不走感知循环、端侧不解析意图，模型输出原样展示给用户——
     * 操控链路的铁律 / 意图表 / 动作模式 / 技能表在这里全是噪声，
     * 注入了反而会把直答模型带偏去输出意图 JSON 而不是回答本身
     * （此前 chatDirectAnswer 复用 [system]，正是"对话模式仍注入操控提示词"的根源）。
     *
     * @param custom 用户自定义系统提示：非空时完全以它为准（只去掉操控附录，不叠加内置正文）
     */
    fun chatSystem(lang: PromptLang, custom: String): String =
        custom.ifBlank {
            if (lang == PromptLang.CN) PromptBodies.CHAT_DIRECT_CN else PromptBodies.CHAT_DIRECT_EN
        }

    /**
     * 动作模式（授权范围）区块：三档各写一份，与 [ActionPolicy] 的判定逐条对应。
     *
     * 这是"提示词 ↔ 端侧门控"的同源点：AI 在这一段看到的可用意图清单，
     * 就是 [ActionPolicy] 真实放行的那一批，不会出现"说了能用其实被拒"。
     */
    fun actionModeSection(lang: PromptLang, mode: ActionMode): String =
        PromptAssembler.assemble(PromptGroup.ACTION_MODE, modeCtx(lang, mode))

    /** 铁律 2：默认禁止输出命令/坐标；只有自由档才放开"自写命令 + 直调端点"，其余约束不变 */
    private fun ironRule2CN(mode: ActionMode): String = if (mode == ActionMode.FREE) {
        "字段名只能为 intent（禁止 type/action）；禁止输出像素坐标，定位与坐标计算仍由端侧完成。" +
            "当前模式额外允许 intent=shell（自写命令，写入 command）与 intent=a11y（直调无障碍端点）；" +
            "两类均为兜底手段：意图表可表达的一律使用意图表，且禁止输出无障碍实现细节（如 performAction、节点对象）。"
    } else {
        "字段名只能为 intent（禁止 type/action）；禁止输出 shell 命令、无障碍指令与像素坐标；" +
            "「怎么做」（选择通道、定位、计算坐标、转换命令）全部由端侧本地完成，你无需看到，也无需知道命令的具体形态。"
    }

    // 此处是面向模型/用户的中文长文案或命令模板，硬折行会切断语义，故按规则豁免行长限制
    @Suppress("MaxLineLength")
    private fun ironRule2EN(mode: ActionMode): String = if (mode == ActionMode.FREE) {
        "The field name MUST be \"intent\" (NOT type/action); NEVER output pixel coordinates — locating and coordinate computing stay on-device. " +
            "The current mode additionally allows intent=shell (a self-written command in `command`) and intent=a11y (a direct accessibility-endpoint call); " +
            "both are fallbacks: use the intent tables whenever they can express it, and never emit accessibility implementation details (performAction, node objects)."
    } else {
        "The field name MUST be \"intent\" (NOT type/action); NEVER output shell commands, accessibility instructions or pixel coordinates; " +
            "\"how\" (channel selection, locating, coordinate computing, command translation) is done locally on-device — you never see it and never need to know the command form."
    }

    /**
     * 技能区块：告诉 AI「技能名/id 也能表达做什么」以及「哪些 MCP 技能可以调用、怎么传参」。
     *
     * 内置技能与上表意图一一对应，故不重复罗列（只说明等价关系），避免提示词翻倍、AI 理解负担上升；
     * 真正需要额外说明的是 MCP 技能（参数名 AI 猜不到）与"已停用技能"（避免 AI 白试一轮）。
     *
     * @param mcpLines 已启用 MCP 技能的一行式说明（由 [com.phoneagent.feature.skill.SkillExecutionGateway.mcpSkillLine] 生成）
     * @param disabledNames 已被用户停用的技能名
     * @param hasMcpServer 是否已配置并启用 MCP 服务器（用于提示"已配置但未绑定技能"）
     * @param historyHint 技能调用教训摘要（最近失败留档，来自 SkillCallHistory；空串则整块不出现）
     */
    fun skillSection(
        lang: PromptLang,
        mcpLines: List<String>,
        disabledNames: List<String>,
        hasMcpServer: Boolean,
        historyHint: String = "",
        macroLines: List<String> = emptyList(),
    ): String {
        val flags = buildSet {
            if (mcpLines.isNotEmpty()) add(PromptFlag.MCP_TOOLS)
            // 只在"配了服务器却一个工具都没绑定"时提示，避免和 MCP 表同时出现
            if (mcpLines.isEmpty() && hasMcpServer) add(PromptFlag.MCP_SERVER_ONLY)
            if (disabledNames.isNotEmpty()) add(PromptFlag.DISABLED_SKILLS)
            if (historyHint.isNotBlank()) add(PromptFlag.SKILL_HISTORY)
            if (macroLines.isNotEmpty()) add(PromptFlag.MACRO_SKILLS)
        }
        // 此处是面向模型/用户的中文长文案或命令模板，硬折行会切断语义，故按规则豁免行长限制
        @Suppress("MaxLineLength")
        val vars = PromptVars(
            // 每行原文是 "| $line |"，行间以换行相接、末尾不带换行（表尾空行留在正文里）
            mcpTable = mcpLines.joinToString("\n") { "| $it |" },
            macroTable = macroLines.joinToString("\n") { "| $it |" },
            disabledNames = if (lang == PromptLang.CN) disabledNames.joinToString("、") else disabledNames.joinToString(", "),
            skillHistory = historyHint,
        )
        // 每块自带尾随换行，整组装配后统一裁掉，与原文 sb.toString().trimEnd() 一致
        return PromptAssembler.assemble(PromptGroup.SKILLS, PromptContext(lang, flags, vars)).trimEnd()
    }

    /** 功能可用性说明（双语）：视觉声明是独立的一条 system 消息，故单独成组 */
    fun capabilitiesLang(lang: PromptLang, hasVision: Boolean): String =
        PromptAssembler.assemble(
            PromptGroup.CAPABILITIES,
            PromptContext(lang, if (hasVision) setOf(PromptFlag.HAS_VISION) else emptySet()),
        )

    /**
     * 云端执行文档块：任务命中文档时注入标准操作流程。
     *
     * 文档正文来自云端（/api/agent-docs），这里只做拼装与优先级说明；
     * 没有命中（空列表）时整块缺席，不占上下文。文档不能扩大意图范围，
     * 这一点在 [PromptGroup.DOCS] 的固定开头里已写死。
     */
    fun docsBlock(lang: PromptLang, docs: List<com.phoneagent.feature.agentdoc.AgentDoc>): String {
        if (docs.isEmpty()) return ""
        val text = docs.joinToString("\n\n") { doc -> "## ${doc.title}\n\n${doc.body.trim()}" }
        return PromptAssembler.assemble(
            PromptGroup.DOCS,
            PromptContext(lang, setOf(PromptFlag.DOC_HIT), PromptVars(docText = text)),
        )
    }

    /**
     * 方法文档块（动手前固定动作）：端侧已按任务描述检索过「这件事怎么做成」的方法文档。
     *
     * 与 [docsBlock] 的区别：这里是训练线约定的结构化字段——前提 / 成功判断点 / 易错点 / 收尾校验，
     * actions 只作参考。命中时按这些判断点做；没命中也要**明确告诉模型"按常规判断继续"**，
     * 否则模型会把"没查到方法"误读成"这件事做不了"而停下。
     */
    fun methodDocsBlock(
        lang: PromptLang,
        docs: List<com.phoneagent.engine.docs.MethodDoc>,
        maxChars: Int = com.phoneagent.engine.docs.METHOD_DOC_PLAN_BUDGET,
    ): String {
        val cn = lang == PromptLang.CN
        if (docs.isEmpty()) {
            return if (cn) {
                "\n\n# 方法文档（动手前查阅结果）\n" +
                    "没有对应方法：未检索到与本任务对应的方法文档。应按常规判断继续执行，不得因此停止，也不得反复查询。"
            } else {
                "\n\n# Method docs (looked up before acting)\n" +
                    "No method: no method doc matches this task. Proceed with normal judgement — do not stop and do not look it up repeatedly."
            }
        }
        val text = buildString {
            append(if (cn) "\n\n# 方法文档（动手前查阅结果）" else "\n\n# Method docs (looked up before acting)")
            append(
                if (cn) {
                    "\n下列内容为「该事项如何完成」的判断依据：先核对前提，按成功判断点确认结果，注意易错点，收尾按校验项核对。" +
                        "它不是「点哪里」的操作录像：页面与文档冲突时以当前页面为准，actions 仅作参考，禁止照抄。"
                } else {
                    "\nThe following are the judgement criteria for getting this done: check the preconditions first, verify with the success checks, " +
                        "watch the pitfalls, and confirm with the wrap-up checks. This is NOT a tap-by-tap recording — when the page disagrees, the page wins. " +
                        "actions are reference only; never copy them."
                },
            )
            docs.forEach { doc ->
                append("\n\n## ").append(doc.summary.take(160).ifBlank { if (cn) "未命名方法" else "Untitled method" })
                if (doc.evidenceStatus == "unproven") {
                    append(if (cn) "（仅参考思路，未验证）" else " (reference only, unproven)")
                }
                if (doc.preconditions.isNotEmpty()) {
                    append(if (cn) "\n- 前提：" else "\n- Preconditions: ").append(doc.preconditions.joinToString("；"))
                }
                if (doc.successChecks.isNotEmpty()) {
                    append(if (cn) "\n- 成功判断点：" else "\n- Success checks: ").append(doc.successChecks.joinToString("；"))
                }
                if (doc.notDoneWhen.isNotEmpty()) {
                    append(if (cn) "\n- 未完成信号：" else "\n- Not done when: ").append(doc.notDoneWhen.joinToString("；"))
                }
                if (doc.pitfalls.isNotEmpty()) {
                    append(if (cn) "\n- 易错点：" else "\n- Pitfalls: ").append(doc.pitfalls.joinToString("；"))
                }
                if (doc.wrapUpChecks.isNotEmpty()) {
                    append(if (cn) "\n- 收尾校验：" else "\n- Wrap-up checks: ").append(doc.wrapUpChecks.joinToString("；"))
                }
                if (doc.actions.isNotEmpty()) {
                    append(if (cn) "\n- 参考轨迹（仅参考）：" else "\n- Reference trace (reference only): ")
                        .append(doc.actions.take(8).joinToString(" → "))
                }
            }
        }
        return truncateBlock(text, maxChars, cn)
    }

    /**
     * 执行阶段每步的方法文档块（紧凑版）。
     *
     * 与 [methodDocsBlock] 的分工：规划看的是一整件事怎么做成，这里只放**当前这步用得上**的判断依据
     * （未完成信号 / 判断点 / 易错点），并且**没命中就返回空串**——执行期不重复刷「没有方法文档」，
     * 那句话每个任务说一次就够了（见 [methodDocNoMatchBlock]）。
     */
    fun methodDocStepBlock(
        lang: PromptLang,
        docs: List<com.phoneagent.engine.docs.MethodDoc>,
        maxChars: Int = com.phoneagent.engine.docs.METHOD_DOC_STEP_BUDGET,
    ): String {
        if (docs.isEmpty()) return ""
        val cn = lang == PromptLang.CN
        val text = buildString {
            append(if (cn) "\n\n# 方法文档（当前步骤参考）" else "\n\n# Method doc (current step reference)")
            docs.take(2).forEach { doc ->
                append("\n- ").append(doc.summary.take(80).ifBlank { if (cn) "未命名方法" else "Untitled method" })
                if (doc.notDoneWhen.isNotEmpty()) {
                    append(if (cn) "\n  未完成信号：" else "\n  Not done when: ")
                        .append(doc.notDoneWhen.take(2).joinToString("；") { it.take(60) })
                }
                doc.decisionPoints.take(2).forEach { p ->
                    if (p.trigger.isNotBlank() || p.thinking.isNotBlank()) {
                        append(if (cn) "\n  判断点：" else "\n  Decision point: ")
                            .append(p.trigger.take(40))
                        if (p.thinking.isNotBlank()) append(" → ").append(p.thinking.take(60))
                        if (p.options.isNotEmpty()) {
                            append(if (cn) "；可选：" else "; options: ")
                                .append(p.options.take(2).joinToString("/") { it.take(30) })
                        }
                    }
                }
                if (doc.pitfalls.isNotEmpty()) {
                    append(if (cn) "\n  易错点：" else "\n  Pitfalls: ")
                        .append(doc.pitfalls.take(2).joinToString("；") { it.take(60) })
                }
                if (doc.successChecks.isNotEmpty()) {
                    append(if (cn) "\n  成功判断：" else "\n  Success checks: ")
                        .append(doc.successChecks.take(2).joinToString("；") { it.take(60) })
                }
            }
        }
        return truncateBlock(text, maxChars, cn)
    }

    /** 整个任务都没检索到方法文档时的一句话（只在第一步注入一次，避免每步重复） */
    fun methodDocNoMatchBlock(lang: PromptLang): String = if (lang == PromptLang.CN) {
        "\n\n# 方法文档\n未检索到与本任务对应的方法文档。按常规方式执行：先读取当前页面，再确定下一步；不得因此停止，也不得反复查询。"
    } else {
        "\n\n# Method docs\nNo method doc matches this task. Proceed normally: read the current page first, then decide the next step. Do not stop and do not look it up repeatedly."
    }

    /** 块级预算：超出就截尾并标注省略，避免把提示词堆成几 KB */
    private fun truncateBlock(text: String, maxChars: Int, cn: Boolean): String {
        if (maxChars <= 0 || text.length <= maxChars) return text
        val head = text.take(maxChars - 1).trimEnd()
        return head + if (cn) "…（已省略）" else "… (truncated)"
    }

    // ==================== 环境上下文（每步/规划都会注入） ====================

    /**
     * 环境上下文：告诉 AI「现在几点、在哪个应用、网络电量如何、装了多少应用」。
     *
     * 这些是页面元素树里读不到的事实（日期决定"明天"是哪天，前台应用决定它面前这一页属于谁），
     * 缺了它们 AI 只能靠猜。完整应用清单刻意不给——体积大、绝大多数步骤用不上，
     * 需要时由 AI 自己用 device_query 查（见系统提示的独占路由规则 3）。
     */
    // 此处是面向模型/用户的中文长文案或命令模板，硬折行会切断语义，故按规则豁免行长限制
    @Suppress("MaxLineLength")
    fun environment(lang: PromptLang, env: EnvFacts): String = when (lang) {
        PromptLang.CN -> buildString {
            append("\n\n# 环境上下文（端侧实时采集）")
            if (env.dateTime.isNotBlank()) append("\n- 当前时间：${env.dateTime}")
            if (env.foreground.isNotBlank()) append("\n- 前台应用：${env.foreground}")
            val net = env.network.ifBlank { "未知" }
            val bat = env.battery.ifBlank { "未知" }
            append("\n- 网络：$net；电量：$bat")
            append("\n- 已安装应用：${env.installedCount} 个（清单体积过大，不随上下文下发；需要某个应用时使用 device_query kind=apps 配合 filter，如 filter=\"微信\"，结果以「上一步结果」文本返回）")
        }
        PromptLang.EN -> buildString {
            append("\n\n# Environment (collected on-device, live)")
            if (env.dateTime.isNotBlank()) append("\n- Current time: ${env.dateTime}")
            if (env.foreground.isNotBlank()) append("\n- Foreground app: ${env.foreground}")
            val net = env.network.ifBlank { "unknown" }
            val bat = env.battery.ifBlank { "unknown" }
            append("\n- Network: $net; battery: $bat")
            append("\n- Installed apps: ${env.installedCount} (the list is too large to ship in the context; query the one you need with device_query kind=apps + filter, e.g. filter=\"WeChat\" — the result returns as text in the \"Last step result\")")
        }
    }

    // ==================== 会话承接（连续对话的上一轮任务） ====================

    /**
     * 会话承接块：把**本对话内**更早的往来摆给 AI，让"再改一下"这类追问有据可依。
     * 素材由引擎按对话边界筛选后传入（跨对话的记录不会出现在这里）。
     *
     * 只在确有往来时注入；[followUp] 为真（用户这轮用了指代词）时额外强调"本轮说的是上一轮"。
     */
    fun sessionContext(lang: PromptLang, previous: List<PreviousTask>, followUp: Boolean): String {
        if (previous.isEmpty()) return ""
        // 此处是面向模型/用户的中文长文案或命令模板，硬折行会切断语义，故按规则豁免行长限制
        @Suppress("MaxLineLength")
        val sb = StringBuilder()
        when (lang) {
            PromptLang.CN -> {
                sb.append("\n\n# 会话承接（本对话中更早的往来，作为本轮的理解背景）")
                previous.forEachIndexed { i, p ->
                    val head = if (i == 0) "上一轮" else "更早的第 ${i} 轮"
                    sb.append("\n- $head：${p.goal.take(120)} —— ${p.statusLabel}")
                    if (p.conclusion.isNotBlank()) sb.append("；结论：${p.conclusion.take(120)}")
                }
                sb.append("\n- 「上一轮」指最近一轮。「已完成」的唯一含义是：**那一轮的步骤无需重复执行**（已下单则不得再次下单）。")
                if (followUp) {
                    sb.append("\n⚠️ 本轮输入包含指代词（再 / 接着 / 刚才 / 这个 / 还有等），判定为对「上一轮」事项的追问：")
                    sb.append("目标即该轮事项，应在其已产生的结果上继续修改（例如「再辣一点」表示将上一轮订单改为加辣，不重新下单），不得将整件事从头重做。")
                    sb.append("「已产生的结果」包含该轮结论与其留在屏幕上的状态；屏幕当前状态见随附的「当前页面」（本条消息附带截图时一并参考）。")
                } else {
                    sb.append("\n本轮为新输入：与上述往来相关时承接其结果继续，无关时作为独立任务处理。")
                }
            }
            PromptLang.EN -> {
                sb.append("\n\n# Conversation Carry-over (earlier exchanges in this conversation — background for this turn)")
                previous.forEachIndexed { i, p ->
                    val head = if (i == 0) "Previous turn" else "Earlier turn $i"
                    sb.append("\n- $head: ${p.goal.take(120)} — ${statusLabelEn(p.statusLabel)}")
                    if (p.conclusion.isNotBlank()) sb.append("; outcome: ${p.conclusion.take(120)}")
                }
                sb.append("\n- \"Previous turn\" means the most recent one. \"Done\" has exactly one meaning: **that turn's steps must not be repeated** (an order already placed must not be placed again).")
                if (followUp) {
                    sb.append("\n⚠️ This input contains a referring expression (again / still / just now / this one / also…), so it is a follow-up on the \"Previous turn\":")
                    sb.append(" the target is that same matter — keep modifying what it already produced (e.g. \"make it spicier\" adjusts that order rather than placing a new one); never redo the whole thing from scratch.")
                    sb.append(" \"What it already produced\" covers that turn's outcome plus the state it left on screen; the screen's current state is in the attached \"Current Page\" (and the screenshot too, when this message carries one).")
                } else {
                    sb.append("\nThis is a new input: when it relates to the above, continue on top of its result; otherwise treat it as an independent task.")
                }
            }
        }
        return sb.toString()
    }

    /**
     * 承接块里的状态标签由端侧给出，是中文枚举（见 MemoryStore.statusLabel）；
     * 英文提示词下换成英文，避免英文上下文里冒出「已完成」这种中英混排。
     */
    private fun statusLabelEn(label: String): String = when (label) {
        "已完成" -> "done"
        "未完成" -> "unfinished"
        "已中断" -> "aborted"
        "进行中" -> "in progress"
        "对话" -> "chat"
        else -> label
    }

    // ==================== 二、歧义检测 + 规划 ====================

    fun planning(lang: PromptLang, task: String, profile: String, installedApps: String): String =
        PromptAssembler.assemble(
            PromptGroup.PLANNING,
            PromptContext(
                lang = lang,
                // 规划组不裁块：flags 只用于注入「语音助手捷径」等任务引导块（见 TaskKindDetector.flagsOf）
                flags = TaskKindDetector.flagsOf(lang, task),
                vars = PromptVars(
                    task = task,
                    profile = profile.ifBlank { if (lang == PromptLang.CN) "无" else "none" },
                    installedApps = installedApps.ifBlank { if (lang == PromptLang.CN) "未知" else "unknown" },
                    commonCnApps = COMMON_CN_APPS,
                    irreversibleWords = irreversibleWords(lang),
                ),
            ),
        )

    // ==================== 三、每步决策 ====================

    /** 审核者系统提示：独立 AI 复核执行者意图是否基于当前页面真实证据，防止脑补现状 */
    fun reviewSystem(lang: PromptLang): String =
        PromptAssembler.assemble(PromptGroup.REVIEW, PromptContext(lang))

    fun decision(
        lang: PromptLang,
        task: String,
        stepIndex: Int,
        totalSteps: Int,
        currentStep: String,
        lastStepResult: String,
        consecutiveFailures: Int,
        contextHint: String,
        /** 记忆简报（见 MemoryBrief），空串表示无记忆可注入 */
        memory: String = "",
        /** 本次命中的经验规则（见 RuleScoper），空串表示无命中 */
        evolvedRules: String = "",
    ): String {
        val flags = buildSet {
            if (memory.isNotBlank()) add(PromptFlag.HAS_MEMORY)
            if (evolvedRules.isNotBlank()) add(PromptFlag.HAS_EVOLVED_RULES)
        }
        return PromptAssembler.assemble(
            PromptGroup.DECISION,
            PromptContext(
                lang = lang,
                flags = flags,
                vars = PromptVars(
                    task = task,
                    stepIndex = "$stepIndex",
                    totalSteps = "$totalSteps",
                    currentStep = currentStep,
                    lastResult = lastStepResult.ifBlank { if (lang == PromptLang.CN) "无" else "none" },
                    failures = "$consecutiveFailures",
                    contextHint = contextHint,
                    memory = memory,
                    evolvedRules = evolvedRules,
                ),
            ),
        )
    }

    // ==================== 三·五、页面记忆提示块 ====================

    /**
     * 每步决策的页面记忆块：当前页面命中已记忆页面时注入已知热点与可去路径。
     * 空内容返回空串（不占上下文）；文案中英双语，随 [lang] 切换。
     * @param hotspots 已记忆热点（label to semanticId，semanticId 可为空）
     * @param paths 可去路径（动作文案 + 出发控件标识 + 下一页标题）
     */
    fun pageMemoryBlock(
        lang: PromptLang,
        page: PageMemoryEntry,
        hotspots: List<Pair<String, String>>,
        paths: List<PagePathHint>,
    ): String {
        if (hotspots.isEmpty() && paths.isEmpty()) return ""
        // 此处是面向模型/用户的中文长文案或命令模板，硬折行会切断语义，故按规则豁免行长限制
        @Suppress("MaxLineLength")
        val sb = StringBuilder()
        if (lang == PromptLang.CN) {
            sb.append("\n\n## 页面记忆\n当前页面在既往任务中已有记忆（访问 ${page.visitCount} 次），应优先复用已知入口：")
            if (hotspots.isNotEmpty()) {
                sb.append("\n- 已知控件：")
                // 不截断：控件与路径都是 AI 复用入口的直接依据，裁掉就只能重新探索
                sb.append(hotspots.joinToString("、") { (label, sid) ->
                    if (sid.isBlank()) "「$label」" else "「$label」(id=$sid)"
                })
            }
            if (paths.isNotEmpty()) {
                sb.append("\n- 可去路径：")
                sb.append(paths.joinToString("；") { p ->
                    // 控件标识让 AI 能按 id 精确复用入口；无标识（早期数据）退化为纯动作文案
                    if (p.fromControl.isBlank()) "${p.action} → ${p.toTitle}" else "${p.action}(id=${p.fromControl}) → ${p.toTitle}"
                })
            }
        } else {
            sb.append("\n\n## Page Memory\nThis page is memorized from earlier task runs (visited ${page.visitCount}x); prefer the known entries:")
            if (hotspots.isNotEmpty()) {
                sb.append("\n- Known controls: ")
                sb.append(hotspots.joinToString(", ") { (label, sid) ->
                    if (sid.isBlank()) "\"$label\"" else "\"$label\" (id=$sid)"
                })
            }
            if (paths.isNotEmpty()) {
                sb.append("\n- Known paths: ")
                sb.append(paths.joinToString("; ") { p ->
                    if (p.fromControl.isBlank()) "${p.action} -> ${p.toTitle}" else "${p.action} (id=${p.fromControl}) -> ${p.toTitle}"
                })
            }
        }
        return sb.toString()
    }

    /**
     * 规划阶段的页面记忆块：按应用汇总历史走过的路径，规划时优先复用。
     * @param lines 每行一条「应用：路径摘要」，由引擎侧组装
     */
    // 此处是面向模型/用户的中文长文案或命令模板，硬折行会切断语义，故按规则豁免行长限制
    @Suppress("MaxLineLength")
    fun pageMemoryPlanningBlock(lang: PromptLang, lines: List<String>): String {
        if (lines.isEmpty()) return ""
        return if (lang == PromptLang.CN) {
            "\n\n# 页面记忆（规划可参考）\n下列页面与路径来自本机历史任务；规划时应优先复用已知入口：\n" +
                lines.joinToString("\n") { "- $it" }
        } else {
            "\n\n# Page Memory (available to the plan)\nThe following pages and paths come from earlier local task runs; prefer these known entries when planning:\n" +
                lines.joinToString("\n") { "- $it" }
        }
    }

    // ==================== 三·五、记忆提炼 ====================

    /**
     * 任务结束后的记忆提炼：独立于主决策上下文，只回传任务与执行摘要，不喂原始提示词。
     * 要求极简输出，宁缺勿滥——没有值得长期保留的就返回空数组。
     */
    fun memoryDistill(lang: PromptLang, task: String, outcome: String, stepsSummary: String): String =
        PromptAssembler.assemble(
            PromptGroup.DISTILL,
            PromptContext(
                lang = lang,
                vars = PromptVars(
                    task = task,
                    outcome = outcome,
                    stepsSummary = stepsSummary.ifBlank { if (lang == PromptLang.CN) "无" else "none" },
                ),
            ),
        )

    // ==================== 九、按需附加指导（动态增减提示词） ====================
    /**
     * 根据当前任务命中情况，动态追加完整模板/索引，避免把与任务无关的长段落全量塞给 AI。
     * 未命中任何场景时返回空串，不增加任何负担。
     * - 文档类任务（周报/清单/总结/报告/笔记等）→ 注入 write_doc 完整模板 + 铁律
     * - 直达/开启类任务（打开网页/应用/搜索/导航）→ 注入 open 直达说明 + 软件页面索引
     * - 上网类任务（网页/网址/查资料/资讯等）→ 注入 browse_* 用法 + 边界（内置浏览器常驻可用，不依赖 Termux）
     * - 取数类任务（纯文本接口/汇率/天气等）且本机有 Termux 通道 → 注入 fetch 用法 + 边界（网页界面一律走 browse_*）
     *
     * 判定一律走 [TaskKindDetector]，与系统提示的裁块判定同源：否则会出现
     * "提示词按网页任务裁了块、附加指导却按普通任务注入"的错位。
     */
    fun situationalExtras(
        lang: PromptLang,
        task: String,
        termuxAvailable: Boolean = false,
    ): String {
        val kind = TaskKindDetector.detect(lang, task, termuxAvailable)
        val docHit = kind.docHit && !kind.openTargetHit
        val openHit = kind.openHit
        val browseHit = kind.browseHit
        val fetchHit = kind.fetchHit

        // 此处是面向模型/用户的中文长文案或命令模板，硬折行会切断语义，故按规则豁免行长限制
        @Suppress("MaxLineLength")
        val sb = StringBuilder()
        if (docHit) {
            sb.append("\n\n## 当前任务附加指导 · 文档生成\n")
            if (lang == PromptLang.CN) {
                sb.append("检测到本任务需要生成或整理文档。素材齐备时在本步直接输出 write_doc；禁止在屏幕上打字、打开记事本或便签、使用 shell 写文件。模板：\n")
                sb.append("""{"intent":"write_doc","text":"完整文档内容（Markdown）","summary":"给这份文档起的文件名.md（按内容命名，不要照抄本示例）","reasoning":"生成文档并在 Agent 页预览","expected":"文档已生成","confidence":0.95}""")
                sb.append("\n正文（text）由你撰写：按用户要求组织内容，禁止反问用户「素材在哪里」。内容需要外部事实（天气、汇率、搜索结果、设备信息）时，先用一步取回（browse_read / fetch / device_query），结果返回后使用 write_doc 成文（成文不必紧接取回那一步，中间可间隔若干步）；因此本步取回还是撰写，取决于素材是否在手；关键信息缺失且无法获取时才 give_up 并说明缺失内容。")
            } else {
                sb.append("This task requires generating or compiling a document. When the material is at hand, output write_doc in this step; do NOT type on screen, open a notes app, or write files with shell. Template:\n")
                sb.append("""{"intent":"write_doc","text":"full document content (Markdown)","summary":"a filename for the document.md (name it by content; do not copy this example)","reasoning":"generate document, preview on the Agent page","expected":"document generated","confidence":0.95}""")
                sb.append("\nYou write the body (text) yourself: organize the content per the user request; never ask the user where the material is. When the content needs external facts (weather, exchange rate, search results, device info), spend one step fetching them first (browse_read / fetch / device_query) and write once that result is back (write_doc need not be the very next step — several steps in between are acceptable); so whether this step fetches or writes depends on whether the material is already at hand; give_up with the missing item only when a key fact is genuinely missing and unobtainable.")
            }
        }
        if (openHit) {
            sb.append("\n\n## 当前任务附加指导 · 页面直达(open)\n")
            if (lang == PromptLang.CN) {
                sb.append("目标页面存在稳定直达方式时，优先使用 open 一步直达，减少逐步点击。")
                sb.append("\n填写方式只有一个判据：**用户提供的是「网址 / 文件路径」还是「某个应用内的页面」**，两种形态不会同时出现：")
                sb.append("\n- 网址 / 文件 → 填 uri（网址交给系统浏览器，本地文件 /sdcard/… 交给系统文档 / 图片 / 播放器，类型由端侧自动补全）；app 仅表示「用哪个应用打开」，可以省略：泛指类目（「用文档软件打开」）省略，端侧优先系统内置应用；用户点名具体应用（「用 WPS 打开」）时才填。")
                sb.append("\n- 应用内页面 → 使用 app + page 两个字段（page 填下列列表页面名前的数字，app 填应用名），不含 uri。列表覆盖时应一律优先使用，稳定性高于逐步点击；列表未覆盖该页面时才退回 uri / scheme。")
                sb.append("\n应用内页面与系统页面若官方公开了深链（scheme），按官方写法使用；**禁止自行拼接 scheme**，无法确定时改用 app+page 或 open_app 逐步操作。封闭应用（如微信聊天页）没有公开深链，直接使用 open_app 逐步操作。")
                sb.append("""\n模板：{"intent":"open","uri":"/sdcard/Download/季度汇报.ppt","reasoning":"用文档软件打开PPT","expected":"文档应用显示该PPT","confidence":0.9}""")
                sb.append("\n需要读取网页内容时仍使用 browse_*；uri 必须是用户提供的或「上一步结果」中真实出现的，禁止编造路径。")
                sb.append("下列应用页面可直接打开，使用 open 的 **app + page 两个字段**（app 填应用名，page 填下列页面名前的数字）：\n")
                sb.append(AppPageIndex.indexText())
                sb.append("\n例如 ")
                sb.append("""{"intent":"open","app":"高德地图","page":"1","reasoning":"直达高德搜索页","expected":"高德搜索页打开","confidence":0.9}""")
                sb.append(" 表示直达高德那一行中序号 1 的页面。")
                sb.append("\n列表中的「浏览器」一行指**启动浏览器应用本身**（索引中的「网页」为浏览器主页 / 新标签页，不是用户提供的网址）：仅在用户要求「打开该应用」时使用。打开具体网址时不使用该行——需要读取或操作网页内容时使用 browse_*，仅向用户展示网址时使用 open + uri。三者禁止混用。")
            } else {
                sb.append("When a target page has a stable direct open, prefer open to jump there in one step and avoid tapping through.")
                sb.append("\nThere is only one criterion for what to fill in: **is the user giving a URL / file path, or a page inside an app?** The two forms never occur together:")
                sb.append("\n- A URL / file → fill uri (URLs go to the system browser, local files /sdcard/… to the system document / image / player app, with the type filled in on-device); app only means \"which app opens it\" and may be omitted: omit it for a generic category (\"open it with a document app\") and the device prefers a system app; fill it only when a specific app is named (\"open it with WPS\").")
                sb.append("\n- A page inside an app → use app + page (page = the number in front of a page name in the list below, app = app name) with no uri. When the list covers it, always prefer this — it is more reliable than tapping through; fall back to uri / scheme only for pages the list does not cover.")
                sb.append("\nFor in-app and system pages, use the officially published deep link (scheme) when one exists; **never invent a scheme** — when unsure, use app+page or open_app step by step. Closed apps (e.g. a WeChat chat page) have no public deep link, so use open_app step by step.")
                sb.append("""\nTemplate: {"intent":"open","uri":"/sdcard/Download/report.ppt","reasoning":"open the PPT with a document app","expected":"document app shows the PPT","confidence":0.9}""")
                sb.append("\nReading page content still goes through browse_*; uri MUST be provided by the user or genuinely appear in the \"Last step result\" — never invent a path.")
                sb.append("The following app pages can be opened directly with open's **two fields app + page** (app = app name, page = the number in front of a page name below):\n")
                sb.append(AppPageIndex.indexText())
                sb.append("\nE.g. ")
                sb.append("""{"intent":"open","app":"Amap","page":"1","reasoning":"jump to the Amap search page","expected":"Amap search page opens","confidence":0.9}""")
                sb.append(" jumps to item 1 in the Amap line.")
                sb.append("\nA \"browser\" row in the list means **launching the browser app itself** (the \"web page\" in the index is the browser's own home / new-tab page, not the URL the user gave): use it only when launching that app is exactly what the user asks. To open a specific URL, ignore that row — use browse_* to read or operate page content, and open + uri to merely show a URL. Never mix the three.")
            }
        }
        if (browseHit) {
            sb.append("\n\n## 当前任务附加指导 · 上网与网页操作(browse_*)\n")
            if (lang == PromptLang.CN) {
                sb.append("分流规则、通道权限、元素边界与回传口径见系统提示「网页浏览」章节；此处仅列可直接照抄的形态。\n")
                sb.append("""打开网址：{"intent":"browse_open","uri":"https://www.bing.com/search?q=今天的汇率","reasoning":"打开网页查汇率","expected":"网页在后台静默加载完成","confidence":0.9}""")
                sb.append("\n网址不明确时使用搜索引擎直达页（关键词做 URL 编码）。")
                sb.append("""\n读取正文：{"intent":"browse_read","reasoning":"读取网页内容","expected":"返回 Markdown 正文与可操作元素清单","confidence":0.9}""")
                sb.append("""\n操作网页：{"intent":"browse_click","target":{"by":"text","value":"下一页"}} / {"intent":"browse_input","target":{"by":"text","value":"搜索"},"text":"关键词"} / {"intent":"browse_scroll","direction":"down"} / {"intent":"browse_back"}""")
            } else {
                sb.append("Routing rules, channel privilege, element boundaries and the return format are in the system \"Web Browsing\" section; only copy-ready forms are given here.\n")
                sb.append("""Open a URL: {"intent":"browse_open","uri":"https://www.bing.com/search?q=USD+to+CNY","reasoning":"open a page to check the exchange rate","expected":"page loaded silently in the background","confidence":0.9}""")
                sb.append("\nWhen the URL is unknown, use a search-engine results URL (URL-encode the keyword).")
                sb.append("""\nRead the page: {"intent":"browse_read","reasoning":"read the page content","expected":"Markdown body and actionable element list returned","confidence":0.9}""")
                sb.append("""\nAct on the page: {"intent":"browse_click","target":{"by":"text","value":"Next"}} / {"intent":"browse_input","target":{"by":"text","value":"Search"},"text":"keyword"} / {"intent":"browse_scroll","direction":"down"} / {"intent":"browse_back"}""")
            }
        }
        if (fetchHit) {
            sb.append("\n\n## 当前任务附加指导 · 正文取回(fetch)\n")
            if (lang == PromptLang.CN) {
                sb.append("本机已安装并授权 Termux：端侧可直接取回**纯文本正文**（JSON / 纯文本接口），可靠性高于在界面中翻页查找。本条仅适用于纯文本接口；网页界面一律使用 browse_*。")
                sb.append("""\n模板：{"intent":"fetch","uri":"https://api.example.com/exchange-rate.json","reasoning":"取接口返回的汇率数据","expected":"返回正文文本","confidence":0.9}""")
                sb.append("\n取回内容作为「上一步结果」返回；你只提供 uri，命令由端侧拼装，禁止输出任何命令。")
            } else {
                sb.append("Termux is installed and authorized: the device can fetch **plain-text bodies** directly (JSON / plain-text APIs), which is more reliable than paging through the UI. This applies to plain-text APIs only — any web UI goes through browse_*.")
                sb.append("""\nTemplate: {"intent":"fetch","uri":"https://api.example.com/exchange-rate.json","reasoning":"get the exchange rate JSON","expected":"body text returned","confidence":0.9}""")
                sb.append("\nThe body returns as the \"Last step result\"; you only supply uri — the command is assembled on-device, so never output any command.")
            }
        }
        return sb.toString()
    }
}