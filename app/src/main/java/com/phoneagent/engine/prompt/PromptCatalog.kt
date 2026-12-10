package com.phoneagent.engine.prompt

/**
 * 提示词区块目录：**全项目提示词正文的唯一清单**。
 *
 * 每个区块 = 一段可独立启停的正文 + 它的装配条件（[PromptBlock.requires] / [PromptBlock.excludes]）。
 * 装配规则由 [PromptAssembler] 执行：按 [PromptBlock.order] 排序后 `prefix + body + sep` 首尾相接，
 * 最后**整组一次性**渲染 `{占位符}`——不做块间额外插空，因此块序与 sep 就是最终的排版。
 *
 * [PromptBlock.sep] 是块与块之间的桥接换行：`body + sep` 直接决定模型看到的段落间距。
 * 改 order 或 sep 等于改提示词，必须同步金样本（PromptSnapshotTest）。
 *
 * 阅读顺序（也是模型看到的顺序）：身份 → 每步循环 → 铁律 → 完成判据 → 页面数据 → 意图表 →
 * 按任务裁剪的网页/打开/助手引导 → 定位 → 路由 → 广告/不可逆 → 速查/字段 → 卡住时怎么办 → 反例。
 */
internal object PromptCatalog {

    // ==================== 系统提示主体 ====================

    private val SYSTEM = listOf(
        PromptBlock(
            id = "sys.role", group = PromptGroup.SYSTEM, order = 0, sep = "\n\n",
            bodyCN = PromptBodies.SYS_ROLE_CN, bodyEN = PromptBodies.SYS_ROLE_EN,
            origin = "身份与心智模型：只看页面证据、只输出一个意图",
        ),
        PromptBlock(
            id = "sys.loop", group = PromptGroup.SYSTEM, order = 1, sep = "\n\n", safe = true,
            bodyCN = PromptBodies.SYS_LOOP_CN, bodyEN = PromptBodies.SYS_LOOP_EN,
            origin = "「# 每步执行循环」：L1 观察 → L2 核对 → L3 比对 → L4 执行 → L5 记录",
        ),
        PromptBlock(
            id = "sys.iron", group = PromptGroup.SYSTEM, order = 2, sep = "\n\n", safe = true,
            bodyCN = PromptBodies.SYS_IRON_CN, bodyEN = PromptBodies.SYS_IRON_EN,
            origin = "「# 铁律」R1~R7：输出形态 / 字段契约 / 单步单动作 / 禁止猜测 / 禁止重复 / 代理边界 / 跨任务隔离",
        ),
        PromptBlock(
            id = "sys.completion", group = PromptGroup.SYSTEM, order = 3, sep = "\n\n", safe = true,
            bodyCN = PromptBodies.SYS_COMPLETION_CN, bodyEN = PromptBodies.SYS_COMPLETION_EN,
            origin = "「# 任务完成」C1~C4：finish 的证据判据",
        ),
        PromptBlock(
            id = "sys.page_data", group = PromptGroup.SYSTEM, order = 4, sep = "\n\n", safe = true,
            bodyCN = PromptBodies.SYS_PAGE_DATA_CN, bodyEN = PromptBodies.SYS_PAGE_DATA_EN,
            origin = "「# 页面数据」：元素行格式与坐标用途",
        ),
        PromptBlock(
            id = "sys.intents", group = PromptGroup.SYSTEM, order = 5, sep = "\n\n", safe = true,
            bodyCN = PromptBodies.SYS_INTENTS_CN, bodyEN = PromptBodies.SYS_INTENTS_EN,
            origin = "「# 意图」：按用途分组的意图表（进入 / 页面 / 产出 / 直连 / 网页入口）",
        ),
        PromptBlock(
            id = "sys.intents_semantic", group = PromptGroup.SYSTEM, order = 6, sep = "\n\n", safe = true,
            bodyCN = PromptBodies.SYS_INTENTS_SEMANTIC_CN, bodyEN = PromptBodies.SYS_INTENTS_SEMANTIC_EN,
            origin = "「# 高层语义意图」",
        ),
        // 按任务裁剪：与上网 / 打开无关时才省掉这两个大块；省下的字符直接降低每步理解负担。
        PromptBlock(
            id = "sys.web_browse", group = PromptGroup.SYSTEM, order = 7, sep = "\n\n",
            bodyCN = PromptBodies.SYS_WEB_BROWSE_CN, bodyEN = PromptBodies.SYS_WEB_BROWSE_EN,
            requires = setOf(PromptFlag.WEB_TASK),
            origin = "「# 网页浏览」（需 WEB_TASK）：browse_* 的完整能力与边界（意图表只留入口）",
        ),
        PromptBlock(
            id = "sys.open_link", group = PromptGroup.SYSTEM, order = 8, sep = "\n\n",
            bodyCN = PromptBodies.SYS_OPEN_LINK_CN, bodyEN = PromptBodies.SYS_OPEN_LINK_EN,
            requires = setOf(PromptFlag.OPEN_TASK),
            origin = "「# 打开链接与文件」（需 OPEN_TASK）",
        ),
        PromptBlock(
            id = "sys.targeting", group = PromptGroup.SYSTEM, order = 9, sep = "\n\n", safe = true,
            bodyCN = PromptBodies.SYS_TARGETING_CN, bodyEN = PromptBodies.SYS_TARGETING_EN,
            origin = "「# 目标定位」T1~T4：id → 屏幕文字 → 语义描述 → 比例坐标兜底",
        ),
        PromptBlock(
            id = "sys.routing", group = PromptGroup.SYSTEM, order = 10, sep = "\n\n", safe = true,
            bodyCN = PromptBodies.SYS_ROUTING_CN, bodyEN = PromptBodies.SYS_ROUTING_EN,
            origin = "「# 独占路由规则」G1~G5：文档 / 打开 / 查设备 / 说话 / 请人过来看各自唯一通道",
        ),
        // 引导块：任务命中语音助手事务（打电话/发消息等系统级指令）时注入，用不用由 AI 判断。
        PromptBlock(
            id = "sys.assistant", group = PromptGroup.SYSTEM, order = 11, sep = "\n\n",
            bodyCN = PromptBodies.SYS_ASSISTANT_CN, bodyEN = PromptBodies.SYS_ASSISTANT_EN,
            requires = setOf(PromptFlag.ASSISTANT_TASK),
            origin = "「# 语音助手直达」（需 ASSISTANT_TASK）",
        ),
        // 引导块：任务命中编码类时注入，如实说明「本页不写代码、编码在编码页下达」。
        PromptBlock(
            id = "sys.coding", group = PromptGroup.SYSTEM, order = 11, sep = "\n\n",
            bodyCN = PromptBodies.SYS_CODING_CN, bodyEN = PromptBodies.SYS_CODING_EN,
            requires = setOf(PromptFlag.CODE_TASK),
            origin = "「# 编码任务」如实版：本页不执行编码，引导用户到编码页（需 CODE_TASK）",
        ),
        // 引导块：纯对话（无任何操作类命中）时注入，说明直答模式。
        PromptBlock(
            id = "sys.chat", group = PromptGroup.SYSTEM, order = 11, sep = "\n\n",
            bodyCN = PromptBodies.SYS_CHAT_CN, bodyEN = PromptBodies.SYS_CHAT_EN,
            requires = setOf(PromptFlag.CHAT_TASK),
            origin = "「# 普通对话（直答模式）」（需 CHAT_TASK）",
        ),
        PromptBlock(
            id = "sys.countdown", group = PromptGroup.SYSTEM, order = 12, sep = "\n\n", safe = true,
            bodyCN = PromptBodies.SYS_COUNTDOWN_CN, bodyEN = PromptBodies.SYS_COUNTDOWN_EN,
            origin = "「# 倒计时广告」",
        ),
        PromptBlock(
            id = "sys.irreversible", group = PromptGroup.SYSTEM, order = 13, sep = "\n\n", safe = true,
            bodyCN = PromptBodies.SYS_IRREVERSIBLE_CN, bodyEN = PromptBodies.SYS_IRREVERSIBLE_EN,
            origin = "「# 不可逆操作」",
        ),
        PromptBlock(
            id = "sys.cn_apps", group = PromptGroup.SYSTEM, order = 14, sep = "\n\n",
            bodyCN = PromptBodies.SYS_CN_APPS_CN, bodyEN = PromptBodies.SYS_CN_APPS_EN,
            origin = "「# 国产应用速查」",
        ),
        PromptBlock(
            id = "sys.fields", group = PromptGroup.SYSTEM, order = 15, sep = "\n\n", safe = true,
            bodyCN = PromptBodies.SYS_FIELDS_CN, bodyEN = PromptBodies.SYS_FIELDS_EN,
            origin = "「# 统一字段」",
        ),
        PromptBlock(
            id = "sys.recovery", group = PromptGroup.SYSTEM, order = 16, sep = "\n\n", safe = true,
            bodyCN = PromptBodies.SYS_RECOVERY_CN, bodyEN = PromptBodies.SYS_RECOVERY_EN,
            origin = "「# 受阻处理」：全流程统一口径（原「决策规则 / 失败路径 / 动作合并」三块合一）",
        ),
        PromptBlock(
            id = "sys.forbidden", group = PromptGroup.SYSTEM, order = 17, sep = "", safe = true,
            bodyCN = PromptBodies.SYS_FORBIDDEN_CN, bodyEN = PromptBodies.SYS_FORBIDDEN_EN,
            origin = "「# 禁止输出」反例清单",
        ),
    )

    // ==================== 动作模式（三档互斥） ====================
    //
    // 原文由 buildString + append 拼装（含三张运行期表格），无法逐行搬迁，故手写在这里。
    // 三块各自带同一段表头，由互斥标志位保证只有一块在场。

    private const val MODE_HEAD_CN =
        "# 动作模式（当前：{mode_label}，{mode_summary}）\n" +
            "端侧按当前档位放行意图：超出档位范围的意图一律被直接拒绝，不会对设备产生任何操作，仅返回一句中文原因。\n"
    private const val MODE_HEAD_EN =
        "# Action Mode (current: {mode_label_en} / {mode_key}) — {mode_summary_en}\n" +
            "The device admits intents according to the current mode: any intent outside it is rejected outright, performs nothing on the device and only returns a short reason.\n"

    private val ACTION_MODE = listOf(
        PromptBlock(
            id = "mode.conservative", group = PromptGroup.ACTION_MODE, order = 0, sep = "\n", safe = true,
            requires = setOf(PromptFlag.ACTION_CONSERVATIVE),
            exclusiveGroup = "action_mode",
            origin = "AgentPrompts.actionModeSection 保守档",
            bodyCN = MODE_HEAD_CN + """
            - 当前档位允许的意图仅为下列清单，只应输出这些意图：{low_risk}。
            - 所需操作不在清单中时禁止强行尝试：端侧会拒绝并返回「此操作需要更改模式」；此时使用 say 告知用户，禁止反复重试同类动作。
            """.trimIndent(),
            bodyEN = MODE_HEAD_EN + """
            - The intents allowed in the current mode are exactly the list below, and only these may be emitted: {low_risk}.
            - When a required operation is absent from the list, never force it: the device rejects it with "this action requires a mode change"; inform the user with say and never retry the same kind of action.
            """.trimIndent(),
        ),
        PromptBlock(
            id = "mode.balanced", group = PromptGroup.ACTION_MODE, order = 1, sep = "\n", safe = true,
            requires = setOf(PromptFlag.ACTION_BALANCED),
            exclusiveGroup = "action_mode",
            origin = "AgentPrompts.actionModeSection 均衡档",
            bodyCN = MODE_HEAD_CN + """
            - 当前档位允许使用上面两张意图表列出的全部意图，即每一项（含点击 / 输入 / 打开 / 搜索 / 发送 / 确认 / 删除，以及全部 browse_* 网页操作）。
            - 操作被端侧拒绝时，说明该操作超出当前档位（此操作需要更改模式）：使用 say 告知用户，禁止反复重试同类动作。
            """.trimIndent(),
            bodyEN = MODE_HEAD_EN + """
            - This mode allows every intent listed in the two tables above, that is, every entry (tap / input / open / search / send / confirm / delete plus all browse_* web operations).
            - When an action is rejected, it lies outside the current mode (the action requires a mode change): inform the user with say and never retry the same kind of action.
            """.trimIndent(),
        ),
        PromptBlock(
            id = "mode.free", group = PromptGroup.ACTION_MODE, order = 2, sep = "\n", safe = true,
            requires = setOf(PromptFlag.ACTION_FREE),
            exclusiveGroup = "action_mode",
            origin = "AgentPrompts.actionModeSection 自由档",
            bodyCN = MODE_HEAD_CN + """
            - 当前档位允许使用上面两张意图表的每一项，并额外开放两类兜底能力：自写命令（intent=shell）与直调无障碍端点（intent=a11y）。
            - 两类能力均为兜底手段：意图表可以表达的事项使用意图表；仅在意图表确实无法表达时使用。
            - 自写命令在本任务首次执行前向用户确认一次：批准后本次任务内不再询问；被拒后禁止重发同一条命令，应更换做法继续。
            - 命令行族（terminal_op op=exec）同属自写命令，适用同一道确认：批准之前不会执行。

            ## 自写命令（intent=shell）
            command 字段填写命令原文；下列友好命令表与裸 shell 命令均可使用：
            {shell_commands}

            裸命令示例（端侧原样交由 shizuku / 无线 ADB / Termux 执行）：
            {"intent":"shell","command":"pm list packages | grep 相机","reasoning":"查相机包名","expected":"列出相机相关包名","confidence":0.9}
            通道由端侧按可用性自动选择（shizuku / 无线 ADB / Termux）；终端输出作为「上一步结果」返回。

            ## 直调无障碍端点（intent=a11y）
            endpoint 填写端点名，参数直接写入 args 对象：
            | 端点 | 参数 | 说明 |
            |---|---|---|
            {a11y_table}

            示例：{"intent":"a11y","endpoint":"click_node","args":{"target":"搜索"},"reasoning":"直点搜索控件","expected":"进入搜索页","confidence":0.9}
            端点名或参数名错误时端侧会直接指出，禁止重试；坐标类端点仅在元素树确实缺少该控件时使用。
            """.trimIndent(),
            bodyEN = MODE_HEAD_EN + """
            - This mode allows every entry of the two tables above, plus two fallback capabilities: self-written commands (intent=shell) and direct accessibility-endpoint calls (intent=a11y).
            - Both are fallbacks: use the intent tables whenever they can express it, and reach for these only when they genuinely cannot.
            - A self-written command is confirmed with the user once before its first execution in a task: after approval it is never asked again within that task; after denial the same command MUST NOT be resent — continue with another approach.
            - The command family (terminal_op op=exec) is a self-written command as well and goes through the same confirmation: nothing runs before approval.

            ## Self-written command (intent=shell)
            Put the raw command in `command`; both the friendly command table below and raw shell commands are accepted:
            {shell_commands}

            Raw command example (executed verbatim via shizuku / wireless ADB / Termux):
            {"intent":"shell","command":"pm list packages | grep camera","reasoning":"find camera package","expected":"camera-related packages listed","confidence":0.9}
            The channel is selected on-device by availability (shizuku / wireless ADB / Termux); terminal output returns as the "Last step result".

            ## Direct accessibility endpoint (intent=a11y)
            Put the endpoint name in `endpoint` and its arguments directly in the `args` object:
            | Endpoint | Args | Description |
            |---|---|---|
            {a11y_table}

            Example: {"intent":"a11y","endpoint":"click_node","args":{"target":"Search"},"reasoning":"click the search control directly","expected":"search page opens","confidence":0.9}
            A wrong endpoint or argument name is reported back immediately and MUST NOT be retried; coordinate endpoints are only for controls the element tree truly lacks.
            """.trimIndent(),
        ),
    )

    // ==================== 功能可用性声明（两版互斥） ====================

    private val CAPABILITIES = listOf(
        PromptBlock(
            id = "cap.vision", group = PromptGroup.CAPABILITIES, order = 0, safe = true,
            requires = setOf(PromptFlag.HAS_VISION),
            exclusiveGroup = "capabilities",
            origin = "AgentPrompts.capabilitiesLang 有视觉版",
            bodyCN = "视觉理解：已启用。本轮附带当前屏幕截图，可直接据此判断元素位置、图标与图表含义；也可随时通过 see 向视觉模型追问。",
            bodyEN = "Vision: enabled. A screenshot of the current screen is attached this turn; judge element positions, icons and charts from it directly, and use see to query the vision model at any time.",
        ),
        PromptBlock(
            id = "cap.novision", group = PromptGroup.CAPABILITIES, order = 1, safe = true,
            excludes = setOf(PromptFlag.HAS_VISION),
            exclusiveGroup = "capabilities",
            origin = "AgentPrompts.capabilitiesLang 无视觉版",
            bodyCN = "视觉理解：未启用，截图不直接下发。完全依赖元素树中的 id / label / 坐标与文本进行操作；需要查看画面时通过 see 向视觉模型追问。",
            bodyEN = "Vision: disabled; screenshots are not delivered to you. Rely entirely on element-tree id / label / coordinates and text; when a picture must be seen, query the vision model with see.",
        ),
    )

    // ==================== 技能区块 ====================
    //
    // 原文由 append 逐行拼装（含运行期 MCP 表），故手写在这里。
    // 每块自带尾随换行；整组装配后由调用方 trimEnd()，与原文 return sb.toString().trimEnd() 一致。

    private val SKILLS = listOf(
        PromptBlock(
            id = "skills.head", group = PromptGroup.SKILLS, order = 0, safe = true,
            origin = "AgentPrompts.skillSection 固定段落",
            bodyCN = """
            # 技能（Skill）
            - 意图表中的能力既可用意图名调用，也可用技能 id 或技能名调用（如 skill_open_app / 打开应用），两者完全等价。
            - 以技能名调用时，参数可放入 args 对象，也可直接写成意图的扁平字段，两种写法等价：
              {"intent":"skill_swipe","args":{"direction":"up"}} 与 {"intent":"swipe","direction":"up"} 效果相同。
            - 已停用的技能不可调用：应改用其他方式完成，或请用户在「技能与能力」页启用。
            """.trimIndent() + "\n",
            bodyEN = """
            # Skills
            - Every capability in the intent tables can be invoked either by intent name or by skill id / skill name (e.g. skill_open_app), fully equivalent.
            - When invoking by skill name, parameters may go in an `args` object or directly as the intent's flat fields; both are equivalent:
              {"intent":"skill_swipe","args":{"direction":"up"}} equals {"intent":"swipe","direction":"up"}.
            - A disabled skill is not callable: complete the task another way, or ask the user to enable it on the Skills page.
            """.trimIndent() + "\n",
        ),
        PromptBlock(
            id = "skills.mcp", group = PromptGroup.SKILLS, order = 1,
            requires = setOf(PromptFlag.MCP_TOOLS),
            origin = "AgentPrompts.skillSection MCP 表（mcpLines 非空）",
            bodyCN = """
            - 调用 MCP 技能：intent 填技能 id，参数放入 args 对象，例如：
              {"intent":"mcp_filesystem_read_file","args":{"path":"/sdcard/a.txt"},"reasoning":"读取文件","expected":"拿到文件内容","confidence":0.9}
            | 技能 id | 名称 | 说明 | 参数 |
            |---|---|---|---|
            {mcp_table}
            MCP 调用结果作为「上一步结果」返回；调用失败按普通步骤失败处理，用中文说明原因，禁止臆造返回内容。
            """.trimIndent() + "\n",
            bodyEN = """
            - To call an MCP skill: put the skill id in `intent` and the arguments in an `args` object, e.g.
              {"intent":"mcp_filesystem_read_file","args":{"path":"/sdcard/a.txt"},"reasoning":"read file","expected":"file content","confidence":0.9}
            | skill id | name | description | params |
            |---|---|---|---|
            {mcp_table}
            MCP results return as the "Last step result"; a failed call is a normal step failure — explain the reason in Chinese and never invent the result.
            """.trimIndent() + "\n",
        ),
        PromptBlock(
            id = "skills.mcp_server_only", group = PromptGroup.SKILLS, order = 1,
            requires = setOf(PromptFlag.MCP_SERVER_ONLY),
            origin = "AgentPrompts.skillSection「已配置但未绑定」",
            bodyCN = "- 已配置 MCP 服务器但尚未绑定技能：当前没有可调用的 MCP 技能（需先在「技能与能力 → MCP」页执行「绑定为技能」）。\n",
            bodyEN = "- MCP servers are configured but no tool is bound as a skill, so no MCP skill is callable (bind them on the Skills → MCP page first).\n",
        ),
        PromptBlock(
            id = "skills.disabled", group = PromptGroup.SKILLS, order = 2,
            requires = setOf(PromptFlag.DISABLED_SKILLS),
            origin = "AgentPrompts.skillSection 停用清单",
            bodyCN = "- 已停用（不可调用）：{disabled_names}\n",
            bodyEN = "- Disabled (not callable): {disabled_names}\n",
        ),
        PromptBlock(
            id = "skills.macro", group = PromptGroup.SKILLS, order = 2,
            requires = setOf(PromptFlag.MACRO_SKILLS),
            origin = "AgentPrompts.skillSection 宏技能表（macroLines 非空）",
            bodyCN = """
            - 调用宏技能：intent 填宏 id，必填入参放入 args 对象，例如：
              {"intent":"skill_macro_xxx","args":{"城市":"上海"},"reasoning":"执行回家模式","expected":"宏按顺序执行完毕","confidence":0.9}
              宏由端侧按步骤顺序自动执行（每步照常通过安全门控）；任一步失败即停止，不执行后续步骤，失败原因回注给你。
            | 宏 id | 名称 | 说明 | 入参 | 步骤 |
            |---|---|---|---|---|
            {macro_table}
            """.trimIndent() + "\n",
            bodyEN = """
            - To call a macro skill: put the macro id in `intent` and the required inputs in an `args` object, e.g.
              {"intent":"skill_macro_xxx","args":{"city":"Shanghai"},"reasoning":"run commute mode","expected":"macro finishes in order","confidence":0.9}
              The device executes the macro step by step (each step still passes the safety gates); any failed step stops the rest, and the reason is reported back to you.
            | macro id | name | description | inputs | steps |
            |---|---|---|---|---|
            {macro_table}
            """.trimIndent() + "\n",
        ),
        PromptBlock(
            id = "skills.history", group = PromptGroup.SKILLS, order = 3,
            requires = setOf(PromptFlag.SKILL_HISTORY),
            origin = "AgentPrompts.skillSection 技能调用教训（SkillCallHistory 最近失败留档）",
            bodyCN = "- 技能调用教训（端侧自动留档，用于规避同类失败，禁止重复已记录的失败做法）：\n{skill_history}\n",
            bodyEN = "- Skill call lessons (auto-recorded on-device to avoid the same failure; never repeat a recorded failing approach):\n{skill_history}\n",
        ),
    )

    // ==================== 任务规划 ====================

    private val PLANNING = listOf(
        PromptBlock(
            id = "plan.header", group = PromptGroup.PLANNING, order = 0, sep = "\n\n",
            bodyCN = PromptBodies.PLAN_HEADER_CN, bodyEN = PromptBodies.PLAN_HEADER_EN,
            origin = "AgentPrompts.planning 开头（模式 + 用户任务 + 偏好 + 已装应用）",
        ),
        PromptBlock(
            id = "plan.device_state", group = PromptGroup.PLANNING, order = 1, sep = "\n\n",
            bodyCN = PromptBodies.PLAN_DEVICE_STATE_CN, bodyEN = PromptBodies.PLAN_DEVICE_STATE_EN,
            origin = "AgentPrompts.planning「# 当前设备状态」",
        ),
        PromptBlock(
            id = "plan.role", group = PromptGroup.PLANNING, order = 2, sep = "\n\n",
            bodyCN = PromptBodies.PLAN_ROLE_CN, bodyEN = PromptBodies.PLAN_ROLE_EN,
            origin = "AgentPrompts.planning「# 角色」",
        ),
        PromptBlock(
            id = "plan.decomposition", group = PromptGroup.PLANNING, order = 3, sep = "\n\n",
            bodyCN = PromptBodies.PLAN_DECOMPOSITION_CN, bodyEN = PromptBodies.PLAN_DECOMPOSITION_EN,
            origin = "AgentPrompts.planning「# 分解规则」",
        ),
        PromptBlock(
            id = "plan.env_intents", group = PromptGroup.PLANNING, order = 4, sep = "\n\n",
            bodyCN = PromptBodies.PLAN_ENV_INTENTS_CN, bodyEN = PromptBodies.PLAN_ENV_INTENTS_EN,
            origin = "AgentPrompts.planning「# 环境与意图」",
        ),
        PromptBlock(
            id = "plan.doc_task", group = PromptGroup.PLANNING, order = 5, sep = "\n\n",
            bodyCN = PromptBodies.PLAN_DOC_TASK_CN, bodyEN = PromptBodies.PLAN_DOC_TASK_EN,
            origin = "AgentPrompts.planning「# 文档类任务」",
        ),
        // 引导块：任务命中语音助手事务时注入，让规划器知道 assistant 这条单步捷径（用不用由 AI 权衡）
        PromptBlock(
            id = "plan.assistant", group = PromptGroup.PLANNING, order = 5, sep = "\n\n",
            bodyCN = PromptBodies.PLAN_ASSISTANT_CN, bodyEN = PromptBodies.PLAN_ASSISTANT_EN,
            requires = setOf(PromptFlag.ASSISTANT_TASK),
            origin = "AgentPrompts.planning「# 语音助手捷径」（需 ASSISTANT_TASK）",
        ),
        PromptBlock(
            id = "plan.ambiguity", group = PromptGroup.PLANNING, order = 6, sep = "\n\n",
            bodyCN = PromptBodies.PLAN_AMBIGUITY_CN, bodyEN = PromptBodies.PLAN_AMBIGUITY_EN,
            origin = "AgentPrompts.planning「# 歧义检测条件」",
        ),
        PromptBlock(
            id = "plan.output_format", group = PromptGroup.PLANNING, order = 7, sep = "",
            bodyCN = PromptBodies.PLAN_OUTPUT_FORMAT_CN, bodyEN = PromptBodies.PLAN_OUTPUT_FORMAT_EN,
            origin = "AgentPrompts.planning「# 输出格式」",
        ),
    )

    // ==================== 每步决策 ====================

    private val DECISION = listOf(
        // 原文里记忆是内联在"页面提示：…"同一行之后追加的，无法块级拼接，
        // 故把 header 原有的桥接空行拆成 header.sep("\n") + tri_state.prefix("\n")，
        // 中间正好留给按需注入的记忆段与经验规则段（两者各自以 "\n" 收尾）。
        PromptBlock(
            id = "dec.header", group = PromptGroup.DECISION, order = 0, sep = "\n", safe = true,
            bodyCN = PromptBodies.DEC_HEADER_CN, bodyEN = PromptBodies.DEC_HEADER_EN,
            origin = "AgentPrompts.decision 开头（任务/步骤/上一步/失败/页面提示）",
        ),
        PromptBlock(
            id = "dec.memory", group = PromptGroup.DECISION, order = 1, sep = "\n",
            requires = setOf(PromptFlag.HAS_MEMORY),
            origin = "AgentPrompts.memoryBlock（原本内联在页面提示行后）",
            bodyCN = "记忆（供参考，与当前页面冲突时以页面为准）：\n{memory}",
            bodyEN = "Memory (reference only; the current page wins on conflict):\n{memory}",
        ),
        PromptBlock(
            id = "dec.evolved_rules", group = PromptGroup.DECISION, order = 2, sep = "\n",
            requires = setOf(PromptFlag.HAS_EVOLVED_RULES),
            origin = "经验规则注入（见 RuleScoper）",
            bodyCN = "经验规则（往次任务提炼，仅在相关时参考；与当前页面冲突时以页面为准）：\n{evolved_rules}",
            bodyEN = "Learned rules (distilled from past tasks; use only when relevant; the current page wins on conflict):\n{evolved_rules}",
        ),
        PromptBlock(
            id = "dec.tri_state", group = PromptGroup.DECISION, order = 3, prefix = "\n", sep = "\n\n",
            bodyCN = PromptBodies.DEC_TRI_STATE_CN, bodyEN = PromptBodies.DEC_TRI_STATE_EN,
            origin = "AgentPrompts.decision「# 上一步结果三态」",
        ),
        PromptBlock(
            id = "dec.failure", group = PromptGroup.DECISION, order = 4, sep = "\n\n",
            bodyCN = PromptBodies.DEC_FAILURE_CN, bodyEN = PromptBodies.DEC_FAILURE_EN,
            origin = "AgentPrompts.decision「# 失败处理」",
        ),
        PromptBlock(
            id = "dec.iron_step", group = PromptGroup.DECISION, order = 5, sep = "\n\n",
            bodyCN = PromptBodies.DEC_IRON_STEP_CN, bodyEN = PromptBodies.DEC_IRON_STEP_EN,
            origin = "AgentPrompts.decision「# 本步要求」",
        ),
        PromptBlock(
            id = "dec.intent_timing", group = PromptGroup.DECISION, order = 6, sep = "\n\n",
            bodyCN = PromptBodies.DEC_INTENT_TIMING_CN, bodyEN = PromptBodies.DEC_INTENT_TIMING_EN,
            origin = "AgentPrompts.decision「# 意图选择时机」",
        ),
        PromptBlock(
            id = "dec.always.head", group = PromptGroup.DECISION, order = 7, sep = "\n",
            bodyCN = PromptBodies.DEC_ALWAYS_HEAD_CN, bodyEN = PromptBodies.DEC_ALWAYS_HEAD_EN,
            origin = "AgentPrompts.decision「# 随时可用的意图」标题行",
        ),
        PromptBlock(
            id = "dec.always.doc", group = PromptGroup.DECISION, order = 8, sep = "\n",
            bodyCN = PromptBodies.DEC_ALWAYS_DOC_CN, bodyEN = PromptBodies.DEC_ALWAYS_DOC_EN,
            origin = "AgentPrompts.decision 随时可用：文档",
        ),
        PromptBlock(
            id = "dec.always.remember", group = PromptGroup.DECISION, order = 9, sep = "\n",
            bodyCN = PromptBodies.DEC_ALWAYS_REMEMBER_CN, bodyEN = PromptBodies.DEC_ALWAYS_REMEMBER_EN,
            origin = "AgentPrompts.decision 随时可用：记忆",
        ),
        PromptBlock(
            id = "dec.always.device_query", group = PromptGroup.DECISION, order = 10, sep = "\n",
            bodyCN = PromptBodies.DEC_ALWAYS_DEVICE_QUERY_CN, bodyEN = PromptBodies.DEC_ALWAYS_DEVICE_QUERY_EN,
            origin = "AgentPrompts.decision 随时可用：查设备",
        ),
        PromptBlock(
            id = "dec.always.web", group = PromptGroup.DECISION, order = 11, sep = "\n",
            bodyCN = PromptBodies.DEC_ALWAYS_WEB_CN, bodyEN = PromptBodies.DEC_ALWAYS_WEB_EN,
            origin = "AgentPrompts.decision 随时可用：网页",
        ),
        PromptBlock(
            id = "dec.always.say", group = PromptGroup.DECISION, order = 12, sep = "\n",
            bodyCN = PromptBodies.DEC_ALWAYS_SAY_CN, bodyEN = PromptBodies.DEC_ALWAYS_SAY_EN,
            origin = "AgentPrompts.decision 随时可用：say",
        ),
        PromptBlock(
            id = "dec.always.show_agent", group = PromptGroup.DECISION, order = 13, sep = "\n",
            bodyCN = PromptBodies.DEC_ALWAYS_SHOW_AGENT_CN, bodyEN = PromptBodies.DEC_ALWAYS_SHOW_AGENT_EN,
            origin = "AgentPrompts.decision 随时可用：show_agent",
        ),
        PromptBlock(
            id = "dec.always.see", group = PromptGroup.DECISION, order = 14, sep = "\n",
            bodyCN = PromptBodies.DEC_ALWAYS_SEE_CN, bodyEN = PromptBodies.DEC_ALWAYS_SEE_EN,
            origin = "AgentPrompts.decision 随时可用：see（看图追问）",
        ),
        PromptBlock(
            // prefix 只补一个空行：让「# 输出」不贴着上一条随时可用意图，正文一字不改
            id = "dec.output", group = PromptGroup.DECISION, order = 15, sep = "", prefix = "\n",
            bodyCN = PromptBodies.DEC_OUTPUT_CN, bodyEN = PromptBodies.DEC_OUTPUT_EN,
            origin = "AgentPrompts.decision「# 输出」",
        ),
    )

    // ==================== 云端执行文档 ====================
    //
    // 命中的文档正文由调用方渲染进 {doc_text}（见 AgentPrompts.docsBlock）。
    // 这一段是「怎么执行」的补充说明，不是能力声明：文档不得扩大意图范围、不得降低确认要求，
    // 因此正文里先把优先级写死——冲突时页面 > 文档，铁律/动作模式 > 文档。
    // requires = DOC_HIT 保证无命中时整块缺席，全开金样本不受影响。

    private val DOCS = listOf(
        PromptBlock(
            id = "docs.exec", group = PromptGroup.DOCS, order = 0, prefix = "\n\n", safe = false,
            requires = setOf(PromptFlag.DOC_HIT),
            origin = "云端执行文档注入（/api/agent-docs）",
            bodyCN = """
            # 执行文档（云端下发，仅本任务命中时注入）
            下列文本为本任务命中的标准操作流程，应按其执行；文档只说明步骤与判据，不扩大可用意图范围，也不降低任何确认要求：
            - 文档与「当前页面」不一致时，以当前页面为准（文档可能基于旧版本应用编写）。
            - 文档与铁律 / 动作模式 / 不可逆操作规则冲突时，一律以铁律与端侧门控为准。
            - 文档中的具体文案与控件名仅作参考；不存在时按「目标定位」的兜底顺序继续，禁止强行套用。
            - 涉及付款、下单、发送、删除等不可逆动作时，仍按规则携带 needs_confirmation，不得因文档写明「自动完成」而跳过确认。

            {doc_text}
            """.trimIndent(),
            bodyEN = """
            # Execution Docs (delivered from the cloud; injected only when this task matches one)
            The text below is the standard operating procedure matched to this task and should be followed. It states steps and decision criteria only; it never widens the allowed intent set and never relaxes any confirmation requirement:
            - When a doc disagrees with the "Current Page", the current page wins (docs may be written against an older app version).
            - When a doc conflicts with the iron rules / action mode / irreversible-action rules, those always win.
            - Concrete wording and control names in a doc are references only; when absent, continue with the "Target Locating" fallbacks instead of forcing them.
            - Irreversible actions (pay, place order, send, delete) still carry needs_confirmation; a doc stating "fully automatic" never removes that.

            {doc_text}
            """.trimIndent(),
        ),
    )

    // ==================== 审核者 ====================

    private val REVIEW = listOf(
        PromptBlock(
            id = "rev.system", group = PromptGroup.REVIEW, order = 0, safe = true,
            bodyCN = PromptBodies.REV_SYSTEM_CN, bodyEN = PromptBodies.REV_SYSTEM_EN,
            origin = "AgentPrompts.reviewSystem",
        ),
    )

    // ==================== 记忆提炼 ====================

    private val DISTILL = listOf(
        PromptBlock(
            id = "dist.memory", group = PromptGroup.DISTILL, order = 0,
            bodyCN = PromptBodies.DIST_MEMORY_CN, bodyEN = PromptBodies.DIST_MEMORY_EN,
            origin = "AgentPrompts.memoryDistill",
        ),
    )

    /** 全部区块（56 块），按组拼接，组内已按 order 排序 */
    val all: List<PromptBlock> =
        SYSTEM + ACTION_MODE + CAPABILITIES + SKILLS + PLANNING + DECISION + DOCS + REVIEW + DISTILL

    init {
        val dup = all.groupBy { it.id }.filterValues { it.size > 1 }.keys
        require(dup.isEmpty()) { "区块 id 重复：$dup" }
    }

    /** 取某组的区块（已按 order 排序；order 相同者按声明顺序，保证结果确定） */
    fun of(group: PromptGroup): List<PromptBlock> = all.filter { it.group == group }
}