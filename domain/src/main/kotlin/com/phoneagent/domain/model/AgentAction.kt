package com.phoneagent.domain.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * AI 决策后需要执行的动作。
 *
 * 通过 [type] + 结构化字段描述一次屏幕操作，ActionExecutor 负责实际执行。
 * 序列化格式与 AI 的 JSON 输出保持一致，便于直接反序列化。
 */
@Serializable
data class AgentAction(
    /** 动作类型，见 [ActionType] 常量 */
    val type: String,
    /** 目标坐标 x（屏幕像素） */
    val x: Int? = null,
    /** 目标坐标 y（屏幕像素） */
    val y: Int? = null,
    /** 滑动终点 x */
    val endX: Int? = null,
    /** 滑动终点 y */
    val endY: Int? = null,
    /** 需要输入、或点击元素展示的文本 */
    val text: String? = null,
    /** 元素索引（引用元素树中的编号，便于 AI 精确定位） */
    val elementIndex: Int? = null,
    /** 滑动/按压持续时长（毫秒） */
    val durationMs: Long? = null,
    /** 等待时长（毫秒），AI 的 wait 动作输出，对应 timeout_ms */
    @SerialName("timeout_ms")
    val timeoutMs: Long? = null,
    /** 任务完成描述，当 type=TASK_DONE 时给出 */
    val summary: String? = null,
    /** 附加说明/理由 */
    val reason: String? = null,
    // ---- 以下字段对齐 HPA 提示词文档 v2.0 动作契约 ----

    /** 动作目标：{method: id|label|coordinate, value} */
    val target: ActionTarget? = null,
    /** 滑动方向：up|down|left|right */
    val direction: String? = null,
    /** 系统按键：BACK|HOME|ENTER|RECENT */
    val keycode: String? = null,
    /** 启动应用包名 */
    val packageName: String? = null,
    /** 滑动像素距离 */
    val distancePx: Int? = null,
    /** 页面指纹（一字不差回传） */
    val pageFingerprint: String? = null,
    /** 给用户看的跑马灯文字（≤20 字） */
    val reasoning: String? = null,
    /** 执行后预期 */
    val expected: String? = null,
    /** 决策置信度 0~1 */
    val confidence: Double? = null,
    /** 不可逆操作（支付/删除/发送）需用户确认 */
    val needsUserConfirmation: Boolean = false,
    /** shell 命令字符串（type=shell 时使用） */
    val command: String? = null,
    /**
     * 该命令是否由 AI 亲自书写（自由模式 shell 意图）→ 本任务首次执行前需用户确认一次。
     *
     * 默认 true 是刻意的 fail-closed：漏标（新加的 SHELL 产线忘了声明来源）只会让用户
     * 多确认一次，绝不会静默跳过审批。端侧自己拼装的命令（launch / am / monkey / curl）
     * 必须显式写 `aiAuthored = false`——那一行就是「这条命令的文字不是 AI 给的」的声明。
     */
    val aiAuthored: Boolean = true,
    /** a11y_call：要调用的无障碍端点名（见 ActionPolicy.a11yEndpoints） */
    val endpoint: String? = null,
    /** a11y_call：端点参数（参数名 → 值） */
    val args: Map<String, String>? = null,
    /** device_ops：子操作名（如 flashlight_on / list / get）；family 由 [endpoint] 携带 */
    val op: String? = null,
    /** 深链/协议直达（type=open 时使用），如 https:// 链接或应用私有 scheme */
    val uri: String? = null,
    /** open 动作：目标软件名或包名（配合 [page] 走软件页面直达索引） */
    val app: String? = null,
    /** open 动作：目标软件内的页面索引序号（见软件页面直达索引表） */
    val page: Int? = null,
    /** set_alarm：小时（0~23） */
    val hour: Int? = null,
    /** set_alarm：分钟（0~59） */
    val minute: Int? = null,
    /** set_alarm：重复星期（Android Calendar 常量，周日=1…周六=7；空=一次性） */
    val repeatDays: List<Int>? = null,
    /**
     * set_alarm：端侧从口语时间换算出的目标触发时刻（毫秒）。
     *
     * AI 不需要填写：由 [com.phoneagent.engine.execution.IntentTranslator] 在转译时统一算出，
     * 用来把「明天下午三点」「三天后早上七点」这类相对日期带到执行层——
     * AlarmClock 意图本身只能按 HH:mm 排"下一次"，不带日期就会被排到今天。
     */
    val alarmAtMillis: Long? = null,
    /** annotate：标注形状 circle|arrow|text（缺省 circle） */
    val shape: String? = null,
) {
    /**
     * 动作**作用对象的标签**：危险词确认门与幂等键的唯一取数口径。
     *
     * 两条路各把落点放在不同字段：
     * - 语义意图（tap/long_press/type）→ [target] 的 `value` 就是屏幕上的控件文字；
     * - 自由模式的无障碍端点直调（[ActionType.A11Y_CALL]）→ 落点在 `args` 里，
     *   `click_node` 的 `target` 既是控件文字也可以是 `id:资源名`（见 `A11yEndpoints`）。
     *
     * 只取**标识操作对象**的参数（`target`/`label`/`name`）：`text`/`uri`/`package` 是载荷，
     * 不是"点下去会怎样"的那颗控件。把载荷也塞进词表判定，会让"往搜索框里输入『删除』"
     * 这类纯输入平白弹一次确认，等于把门的可信度耗在误伤上。
     */
    val operatedLabel: String?
        get() {
            target?.value?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
            if ((ActionType.ALIAS[type] ?: type) != ActionType.A11Y_CALL) return null
            return A11Y_TARGET_KEYS.firstNotNullOfOrNull { key ->
                args?.get(key)?.trim()?.takeIf { it.isNotEmpty() }
            }
        }

    private companion object {
        /** a11y 端点里标识"操作对象"的参数名（按优先级取第一个非空） */
        val A11Y_TARGET_KEYS = listOf("target", "label", "name")
    }
}

/** 动作目标 */
@Serializable
data class ActionTarget(
    val method: String = "coordinate",
    val value: String = "",
)

/**
 * 动作类型常量。AI 在 JSON 中通过 type 字段引用。
 */
object ActionType {
    const val CLICK = "click"
    const val LONG_CLICK = "long_click"
    const val SWIPE = "swipe"
    const val SWIPE_UP = "swipe_up"
    const val SWIPE_DOWN = "swipe_down"
    const val SWIPE_LEFT = "swipe_left"
    const val SWIPE_RIGHT = "swipe_right"
    const val TYPE_TEXT = "type"
    const val BACK = "back"
    const val HOME = "home"
    const val RECENTS = "recents"
    const val SCROLL = "scroll"
    const val WAIT = "wait"
    const val TASK_DONE = "task_done"
    const val REFRESH = "refresh"

    // ---- HPA 提示词文档 v2.0 动作词汇（保持向后兼容的别名） ----
    const val TAP = "tap"
    const val LONG_PRESS = "long_press"
    const val KEY = "key"
    const val LAUNCH = "launch"
    const val SCROLL_TO = "scroll_to"
    const val ABORT = "abort"
    const val TASK_COMPLETE = "task_complete"

    /** Shizuku ADB shell 命令 */
    const val SHELL = "shell"

    /** 调用无障碍端点（自由模式专属；endpoint=端点名，args=参数） */
    const val A11Y_CALL = "a11y_call"

    /** 生成文档（text=内容，summary=文件名，可选），结果在 Agent 页预览 */
    const val WRITE_DOC = "write_doc"

    /** 记住长期信息（text=内容, summary=分类），纯本地写库、不操作设备 */
    const val REMEMBER = "remember"

    /** 查询本机信息（text=kind, summary=filter），纯本地读取、不操作设备 */
    const val DEVICE_QUERY = "device_query"

    /** 对用户说一句话（text=要说的话），纯端侧呈现、不操作设备、支持 Markdown */
    const val SAY = "say"

    /**
     * 把用户引导回 Agent 页看结果（拉起本应用并切到 Agent 页，纯端侧、不操作屏幕）。
     * text=要全屏展示的 Markdown（可选，给了就先落成文档），summary=标题（可选）
     */
    const val SHOW_AGENT = "show_agent"

    /** 调用 MCP 技能（不操作设备，直接向 MCP 服务器发 JSON-RPC 请求） */
    const val MCP_CALL = "mcp_call"

    /** 屏幕标注：用全屏浮层在目标控件上画圈/箭头/文字（纯视觉提示，不点击、不拦截触摸） */
    const val ANNOTATE = "annotate"

    /** 深链/协议直达页面（uri=链接或 scheme），直接调出目标应用页面 */
    const val OPEN = "open"

    /** 唤起系统语音助手（packageName=探测到的助手包名，可为空；text=要传的话，可选） */
    const val LAUNCH_ASSISTANT = "launch_assistant"
    const val READ_NOTIFS = "read_notifs"
    const val CLEAR_NOTIFS = "clear_notifs"

    /** 定闹钟（AlarmClock.ACTION_SET_ALARM 直达）：hour/minute + repeatDays(Calendar 常量) + text=标签 */
    const val SET_ALARM = "set_alarm"

    /** 设倒计时（AlarmClock.ACTION_SET_TIMER 直达）：durationMs=时长 + text=标签 */
    const val SET_TIMER = "set_timer"

    /** 可验证等待：等到目标文字/应用出现或超时（text=文字，packageName=包名，timeoutMs=上限） */
    const val WAIT_FOR = "wait_for"

    /** 系统直连子操作（endpoint=能力族，op=子操作，args=参数）；纯端侧落地，不操控屏幕 */
    const val DEVICE_OPS = "device_ops"

    /**
     * 文档动作别名 → 引擎动作的映射。
     *
     * 只放**改过名**的动作，不是全量表：查不到就按原值使用（见 ExecutionCore 的 `ALIAS[type] ?: type`）。
     * 因此 `KEY`、`LAUNCH`、`OPEN` 这类同名项不要写进来——自映射既无意义，又会让人误以为它们改过名。
     */
    val ALIAS: Map<String, String> = mapOf(
        TAP to CLICK,
        LONG_PRESS to LONG_CLICK,
        SCROLL_TO to SCROLL,
        ABORT to TASK_DONE,
        TASK_COMPLETE to TASK_DONE,
    )
}
