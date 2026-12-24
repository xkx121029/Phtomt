// 本文件里的数字多为设备指令码、位数与毫秒阈值，语义已在紧邻上下文标注，整文件豁免 MagicNumber
@file:Suppress("MagicNumber")
package com.phoneagent.engine.execution

import com.phoneagent.core.log.AppLog
import com.phoneagent.core.overlay.ScreenAnnotation
// 助手探测实现与 Provider 共用同一份（见 provider-api 的同名类），避免两端候选名单漂移
import com.phoneagent.provider.a11y.VoiceAssistantDetector
import com.phoneagent.engine.execution.CapabilityManager.Mode
import com.phoneagent.domain.model.ActionTarget
import com.phoneagent.domain.model.ActionType
import com.phoneagent.domain.model.AgentAction
import com.phoneagent.domain.model.AgentIntent
import com.phoneagent.domain.model.AlarmDays
import com.phoneagent.domain.model.AlarmParseResult
import com.phoneagent.domain.model.AlarmTimeParser
import com.phoneagent.domain.model.AgentIntentTarget
import com.phoneagent.domain.model.CapabilityParam
import com.phoneagent.domain.model.CapabilityRegistry
import com.phoneagent.domain.model.IntentType
import com.phoneagent.domain.model.ScreenSnapshot
import com.phoneagent.domain.rules.EngineRules

private const val TAG = "IntentTranslator"

/**
 * 单条意图的转译策略：输入"意图 + [TranslationContext]" → 输出端侧命令或失败原因。
 *
 * 每个意图类型对应一颗独立策略，职责单一、可单独测试；新增意图只需实现此接口并注册进策略表。
 */
private fun interface IntentTranslationStrategy {
    fun translate(intent: AgentIntent, ctx: TranslationContext): IntentTranslator.TranslationResult
}

/**
 * 一次转译所需上下文：通道模式、页面快照、视觉坐标 hint、以及预填的公共动作基线。
 * 公共基线已含 reasoning/expected/confidence/needsConfirmation/pageFingerprint，
 * 各策略只关心"动作类型 + 专属字段 + reason"。
 */
internal class TranslationContext(
    val mode: Mode,
    val snapshot: ScreenSnapshot,
    val visualCoordinate: Pair<Int, Int>?,
    val base: AgentAction,
)

/** 给命令补充人话 reason：reasoning 优先，其次 reason */
private fun reasonOf(intent: AgentIntent): String? = intent.reasoning ?: intent.reason

/** 通用透传策略：动作类型 + 可选专属字段填充；用于无需定位目标（OPEN/SWIPE/PRESS/WAIT/WRITE_DOC/FINISH/GIVE_UP）的意图 */
private fun passthrough(
    actionType: String,
    enrich: (AgentIntent, AgentAction) -> AgentAction = { _, a -> a },
): IntentTranslationStrategy = IntentTranslationStrategy { intent, ctx ->
    val action = ctx.base.copy(type = actionType, reason = reasonOf(intent))
    IntentTranslator.TranslationResult.Command(enrich(intent, action))
}

/** 目标定位结果整理：元素索引 + 像素坐标 + 动作目标（id/label） */
internal data class ResolvedIntentTarget(
    val elementIndex: Int?,
    val x: Int?,
    val y: Int?,
    val target: ActionTarget?,
)

/** 定位目标并整理成可执行字段；未命中（既无元素也无坐标）返回 null */
private fun resolveTarget(
    intent: AgentIntent,
    ctx: TranslationContext,
    intentResolver: IntentResolver,
): ResolvedIntentTarget? {
    val target = intent.target ?: return null
    val r = intentResolver.resolve(target, ctx.snapshot, ctx.visualCoordinate)
    val elem = r.element
    val actionTarget = when (target.by) {
        "id" -> ActionTarget(method = "id", value = target.value)
        else -> elem?.let { ActionTarget(method = "label", value = target.value) }
    }
    return if (elem != null || (r.x != null && r.y != null)) {
        ResolvedIntentTarget(elementIndex = elem?.index, x = r.x, y = r.y, target = actionTarget)
    } else null
}

private fun targetFailReason(target: AgentIntentTarget?): String {
    val by = target?.by ?: "unknown"
    val value = target?.value ?: ""
    return "目标定位失败: by=$by, value=$value"
}

/**
 * 按优先级在元素树中查找端侧已标注的语义控件（semantic_id）。
 * 命中则返回其索引与中心坐标；全部未命中返回 null（此时应降级为 tap+target 或换操作）。
 */
private fun resolveSemantic(semanticIds: List<String>, snapshot: ScreenSnapshot): ResolvedIntentTarget? {
    val elems = snapshot.elements
    for (id in semanticIds) {
        val e = elems.firstOrNull { it.semanticId == id } ?: continue
        return ResolvedIntentTarget(
            elementIndex = e.index,
            x = e.x,
            y = e.y,
            target = ActionTarget(method = "label", value = e.text?.takeIf { it.isNotBlank() } ?: id),
        )
    }
    return null
}

private fun semanticFailReason(semanticId: String): String =
    "当前页面未找到「$semanticId」语义控件，请改用 tap+target 精确定位或换一个可执行的操作"

/**
 * input 的 text 是能力注册表里的必填参数，转译层此前只校验 target：
 * 缺 text 会退化成 `TYPE_TEXT + text=null`，执行层 `action.text ?: ""` 再把它变成
 * `ACTION_SET_TEXT("")`——整段覆写为空，用户已写好的内容被抹掉，回执却报「已向输入框填充文本」。
 * 缺 text / 只有空白一律按缺参追问补全，不下发任何输入动作；确实要清空输入框走 clear_input 意图。
 */
private fun requireInputText(intent: AgentIntent): IntentTranslator.TranslationResult.MissingParam? =
    if (intent.text.isNullOrBlank()) {
        IntentTranslator.TranslationResult.MissingParam(
            field = "text",
            reason = "AI 输出了 input 但未提供要输入的文字 text（缺 text 会把输入框整段覆写为空）。" +
                "请补全 text 字段，例如 {\"text\":\"要输入的字\"}；要清空输入框请改用 clear_input。",
        )
    } else null

/** press 按键归一化：宽松匹配到 executeWithVerify 支持的字面量 */
private fun normalizeKey(key: String?): String = when (key?.trim()?.uppercase()) {
    "BACK" -> "BACK"
    "HOME" -> "HOME"
    "ENTER", "OK", "CONFIRM" -> "ENTER"
    "RECENTS", "RECENT", "APP_SWITCH", "RECENT_TASKS" -> "RECENTS"
    else -> key?.trim()?.uppercase() ?: "BACK"
}

/** 应用启动策略：应用名/包名 → 端侧解析包名，按通道决定启动命令 */
internal class OpenAppStrategy(private val appNameResolver: AppNameResolver) : IntentTranslationStrategy {
    override fun translate(intent: AgentIntent, ctx: TranslationContext): IntentTranslator.TranslationResult {
        if (intent.app == null) {
            return IntentTranslator.TranslationResult.MissingParam(
                field = "app",
                reason = "AI 输出了 open_app 但未提供 app（应用名或包名）。请补全 app 字段，例如 {\"app\":\"美团\"} 或 {\"app\":\"com.sankuai.meituan\"}。",
            )
        }
        val pkg = appNameResolver.resolve(intent.app)
            ?: return IntentTranslator.TranslationResult.Failed(
                "无法解析应用「${intent.app}」的包名（未匹配到已安装应用）。请确认该应用已安装，或直接在 app 字段填包名，例如 \"com.tencent.mm\"",
            )
        AppLog.d(TAG, "open_app 解析成功: app=${intent.app} → pkg=$pkg mode=${ctx.mode}")
        return when (ctx.mode) {
            Mode.SHIZUKU -> IntentTranslator.TranslationResult.Command(
                ctx.base.copy(
                    type = ActionType.SHELL,
                    command = "launch $pkg",
                    packageName = pkg,
                    // 命令文字由端侧拼装（包名还是本机解析出来的），不是 AI 写的，不走首次确认
                    aiAuthored = false,
                    reason = intent.reasoning ?: intent.reason,
                ),
            )
            else -> IntentTranslator.TranslationResult.Command(
                ctx.base.copy(type = ActionType.LAUNCH, packageName = pkg, reason = intent.reasoning ?: intent.reason),
            )
        }
    }
}

/**
 * 语音助手策略：assistant → 唤起系统语音助手（可选传话）。
 *
 * 通道判据以"无障碍服务是否在线"为第一判据（而非模式二分）：
 * - 无障碍在线 → LAUNCH_ASSISTANT，端侧拉起并尽力传话（传话只能靠无障碍，SHIZUKU+无障碍双开时走此路不丢传话能力）；
 * - 无障碍离线且 SHIZUKU → 端侧拼 shell 命令仅拉起（fetch 先例，AI 无感知），传话降级；
 * - 本机探测不到助手 → Failed 给出中文原因，AI 可即时换方案。
 * text 可选，无 MissingParam 分支。
 */
internal class AssistantStrategy(
    private val assistantProbe: () -> VoiceAssistantDetector.Target?,
    private val a11yReady: () -> Boolean,
) : IntentTranslationStrategy {
    override fun translate(intent: AgentIntent, ctx: TranslationContext): IntentTranslator.TranslationResult {
        val target = assistantProbe()
            ?: return IntentTranslator.TranslationResult.Failed(
                "本机没有可用的系统语音助手（助理角色、系统默认助理、语音交互服务、ASSIST 与 VOICE_COMMAND 入口均未探测到）。" +
                    "请改用本地直达能力：定闹钟/设倒计时用 set_alarm / set_timer，打开应用用 open_app，" +
                    "或在当前页面上直接操作；确实做不到再 give_up 说明原因",
            )
        val reason = reasonOf(intent)
        if (a11yReady()) {
            return IntentTranslator.TranslationResult.Command(
                ctx.base.copy(
                    type = ActionType.LAUNCH_ASSISTANT,
                    packageName = target.packageName,
                    text = intent.text,
                    reason = reason,
                ),
            )
        }
        // 无障碍离线的降级通道：SHIZUKU 下用 shell 仅拉起（传不了话）
        if (ctx.mode == Mode.SHIZUKU) {
            val command = when (target.via) {
                VoiceAssistantDetector.Via.VOICE_COMMAND -> "raw am start -a android.intent.action.VOICE_COMMAND"
                VoiceAssistantDetector.Via.ASSIST -> "raw am start -a android.intent.action.ASSIST"
                VoiceAssistantDetector.Via.ROLE,
                VoiceAssistantDetector.Via.SETTINGS,
                VoiceAssistantDetector.Via.VOICE_INTERACTION,
                VoiceAssistantDetector.Via.VENDOR,
                -> "launch ${target.packageName}"
            }
            return IntentTranslator.TranslationResult.Command(
                ctx.base.copy(
                    type = ActionType.SHELL,
                    command = command,
                    packageName = target.packageName,
                    // 命令文字是端侧按探测结果选的固定串，不是 AI 写的
                    aiAuthored = false,
                    reason = reason,
                ),
            )
        }
        return IntentTranslator.TranslationResult.Failed(
            "当前通道无法唤起语音助手（无障碍未开启且非 Shizuku 模式）；请开启无障碍或 Shizuku 后重试",
        )
    }
}

/**
 * 时钟策略：set_alarm / set_timer → AlarmClock 直达动作。
 *
 * 时间来源优先级：口语 [AgentIntent.timeText]（「7点半」「半小时后」「明天早上6点」）→ 结构化 hour/minute。
 * 解析失败不回退到 assistant/模拟点击，直接给出中文原因让 AI 换参数或 give_up。
 */
internal class ClockStrategy(
    private val type: String,
    private val now: () -> java.time.LocalDateTime = { java.time.LocalDateTime.now() },
) : IntentTranslationStrategy {
    // 分派逻辑集中在一处，扁平化拆分会破坏原有可读性，此处按规则豁免
    @Suppress("CyclomaticComplexMethod", "ReturnCount")
    override fun translate(intent: AgentIntent, ctx: TranslationContext): IntentTranslator.TranslationResult {
        if (type == ActionType.SET_TIMER) {
            val seconds = intent.durationSeconds ?: intent.durationMs?.let { it / 1000 }
            if (seconds == null || seconds <= 0L) {
                return IntentTranslator.TranslationResult.MissingParam(
                    field = "duration_seconds",
                    reason = "AI 输出了 set_timer 但未给出有效时长。请补全 duration_seconds（秒，如 1800 = 30 分钟）。",
                )
            }
            return IntentTranslator.TranslationResult.Command(
                ctx.base.copy(
                    type = type,
                    durationMs = seconds * 1000,
                    text = intent.text,
                    reason = reasonOf(intent),
                ),
            )
        }

        val explicitDays = AlarmDays.fromField(intent.repeatDays)
        // 只取一次"现在"：解析与目标时刻换算必须基于同一时刻，否则跨分钟会得到两套日期
        val now = now()
        val parsed = if (!intent.timeText.isNullOrBlank()) {
            AlarmTimeParser.parse(intent.timeText, now)
        } else {
            AlarmTimeParser.parseNumbers(intent.hour, intent.minute, explicitDays ?: emptySet(), now)
        }
        return when (parsed) {
            is AlarmParseResult.Failure -> {
                if (intent.hour == null && intent.timeText.isNullOrBlank()) {
                    IntentTranslator.TranslationResult.MissingParam(
                        field = "when",
                        reason = "AI 输出了 set_alarm 但未给出时间。请补全 when（「7点半」/「半小时后」/「明天早上6点」）或 hour+minute。",
                    )
                } else {
                    IntentTranslator.TranslationResult.Failed(parsed.message)
                }
            }
            is AlarmParseResult.Success -> {
                val time = parsed.time
                val repeatDays = when {
                    time.repeatDays.isNotEmpty() -> AlarmDays.toCalendarDays(time.repeatDays)
                    explicitDays != null -> AlarmDays.toCalendarDays(explicitDays)
                    else -> null
                }
                IntentTranslator.TranslationResult.Command(
                    ctx.base.copy(
                        type = type,
                        hour = time.hour,
                        minute = time.minute,
                        repeatDays = repeatDays,
                        // 把相对日期带到执行层：AlarmClock 只认 HH:mm，"明天下午三点"不带日期会落到今天
                        alarmAtMillis = time.targetEpochMillis(now),
                        text = intent.text,
                        reason = reasonOf(intent),
                    ),
                )
            }
        }
    }
}

/**
 * 通知读取/清理策略：notif_read / notif_clear → 本地动作。
 * 无参数；权限是否具备由执行层（NotificationFeed.connected）判定并给出中文原因。
 */
internal class NotifStrategy(private val type: String) : IntentTranslationStrategy {
    override fun translate(intent: AgentIntent, ctx: TranslationContext): IntentTranslator.TranslationResult =
        IntentTranslator.TranslationResult.Command(ctx.base.copy(type = type, reason = reasonOf(intent)))
}

/**
 * 目标型定位策略（tap / long_press / input 共用）：定位目标控件 → 组装带 elementIndex/x/y/target 的动作。
 * @param withDepth 命中后填充该意图的专属字段（long_press 时长 / input 文本）
 */
internal class TargetLocationStrategy(
    private val intentResolver: IntentResolver,
    private val type: String,
    private val withDepth: (AgentAction, AgentIntent) -> AgentAction = { a, _ -> a },
    /**
     * target 之外的本类型必需参数校验（能力注册表标了 required 的那些）。
     * 返回非空即按「缺参可追问补全」处理，绝不把缺参的动作下发。
     */
    private val requireParam: (AgentIntent) -> IntentTranslator.TranslationResult.MissingParam? = { null },
) : IntentTranslationStrategy {
    override fun translate(intent: AgentIntent, ctx: TranslationContext): IntentTranslator.TranslationResult {
        if (intent.target == null) {
            // 缺 target：可追问补全（如"AI 只输出 tap 但没说点哪里"）
            return IntentTranslator.TranslationResult.MissingParam(
                field = "target",
                reason = "AI 输出了 $type 但未提供 target（缺少操作目标控件）。请补全 target:{\"by\":\"text\",\"value\":\"控件文字\"}。",
            )
        }
        requireParam(intent)?.let { return it }
        val r = resolveTarget(intent, ctx, intentResolver)
            ?: return IntentTranslator.TranslationResult.Failed(targetFailReason(intent.target))
        val action = ctx.base.copy(
            type = type,
            elementIndex = r.elementIndex,
            x = r.x,
            y = r.y,
            target = r.target,
            reason = reasonOf(intent),
        )
        return IntentTranslator.TranslationResult.Command(withDepth(action, intent))
    }
}

/**
 * 滑动策略：direction 是能力注册表里的必填参数，转译层此前原样下传。
 * 缺方向或方向写错时终点计算落到 `else -> sx to sy`（起终点相同），
 * 400ms 的零长手势在系统侧就是一次定点按压——在长按菜单类界面上是纯副作用。
 * 方向接受大小写与中文写法；认不出来就明确失败，不产出零长手势。
 */
internal class SwipeStrategy : IntentTranslationStrategy {
    // 缺方向、方向认不出、转译失败是三种不同的缺参形态，各自早退才能给出各自的提示
    @Suppress("ReturnCount")
    override fun translate(intent: AgentIntent, ctx: TranslationContext): IntentTranslator.TranslationResult {
        val raw = intent.direction?.trim()
        if (raw.isNullOrEmpty()) {
            return IntentTranslator.TranslationResult.MissingParam(
                field = "direction",
                reason = "AI 输出了 swipe 但未提供 direction（滑动方向）。请补全 direction，取值 up/down/left/right。",
            )
        }
        val direction = EngineRules.normalizeSwipeDirection(raw)
            ?: return IntentTranslator.TranslationResult.Failed(
                "swipe 的方向「$raw」无法识别：direction 只能是 up/down/left/right（也接受向上/向下/向左/向右）。",
            )
        return IntentTranslator.TranslationResult.Command(
            ctx.base.copy(
                type = ActionType.SWIPE,
                direction = direction,
                distancePx = intent.distancePx,
                reason = reasonOf(intent),
            ),
        )
    }
}

/** 滚动查找策略：不要求目标已可见，以屏幕中心滚动查找，text 作为查找方向兜底 */
internal class ScrollToStrategy(private val intentResolver: IntentResolver) : IntentTranslationStrategy {
    override fun translate(intent: AgentIntent, ctx: TranslationContext): IntentTranslator.TranslationResult {
        if (intent.target == null) {
            return IntentTranslator.TranslationResult.MissingParam(
                field = "target",
                reason = "AI 输出了 scroll_to 但未提供 target（缺少要滚动查找的目标）。请补全 target:{\"by\":\"text\",\"value\":\"控件文字\"}。",
            )
        }
        val r = intentResolver.resolve(intent.target, ctx.snapshot, null)
        val elem = r.element
        // 确定滚动方向：目标在下方 → 向上滚（swipe up，把下方内容翻出来）；目标在上方 → 向下滚（swipe down）；
        // 默认向上滚查找（目标多半在当前视口之下）
        // target 是 :domain 的 public 属性：跨模块不能智能转换，先捕获
        val target = intent.target
        val direction = when {
            target?.by == "text" && target.value.contains("上方") -> "down"
            target?.by == "text" && target.value.contains("下方") -> "up"
            else -> "up"
        }
        return IntentTranslator.TranslationResult.Command(
            ctx.base.copy(
                type = ActionType.SCROLL,
                elementIndex = elem?.index,
                text = if (target?.by == "text") target.value else null,
                direction = direction,
                reason = reasonOf(intent),
            ),
        )
    }
}

/**
 * 高层语义接口策略：把"端侧已识别语义控件"的高级意图转译为对该控件的点击命令。
 * AI 只需说"做什么"（refresh/confirm/close/share...），端侧按语义ID优先级定位并落地执行。
 * @param semanticIds 语义ID按优先级列表（端侧 PageAnnotator 标注的 semantic_id）
 * @param actionType 落地动作类型（默认点击语义控件）
 * @param intentResolver 语义控件未命中但 AI 同时给出 target 时，回退到 target 一次定位（减少 AI 重试）
 *
 * 不可逆确认不在这里判：策略只负责「怎么落地这一下」，「这一下要不要问用户」统一由
 * [IntentTranslator] 出口处的注册表判定叠加（见 CapabilityRegistry.needsConfirmation）。
 */
internal class SemanticActionStrategy(
    private val semanticIds: List<String>,
    private val actionType: String,
    private val intentResolver: IntentResolver? = null,
) : IntentTranslationStrategy {
    override fun translate(intent: AgentIntent, ctx: TranslationContext): IntentTranslator.TranslationResult {
        // 语义优先；语义未命中且 AI 给了 target 时用 target 兜底；两者都无则转译失败
        val semantic = resolveSemantic(semanticIds, ctx.snapshot)
        val r = semantic
            ?: intentResolver?.takeIf { intent.target != null }?.let { resolveTarget(intent, ctx, it) }
            ?: return IntentTranslator.TranslationResult.Failed(semanticFailReason(semanticIds.first()))
        val action = ctx.base.copy(
            type = actionType,
            elementIndex = r.elementIndex,
            x = r.x,
            y = r.y,
            target = r.target,
            reason = reasonOf(intent),
        )
        return IntentTranslator.TranslationResult.Command(action)
    }
}

/** 返回策略：优先点击语义返回按钮；找不到则退化为系统返回键（无需命中元素） */
internal class BackStrategy : IntentTranslationStrategy {
    override fun translate(intent: AgentIntent, ctx: TranslationContext): IntentTranslator.TranslationResult {
        val r = resolveSemantic(listOf("back_btn"), ctx.snapshot)
        val action = if (r != null) {
            ctx.base.copy(
                type = ActionType.TAP,
                elementIndex = r.elementIndex,
                x = r.x, y = r.y, target = r.target,
                reason = reasonOf(intent),
            )
        } else {
            ctx.base.copy(type = ActionType.KEY, keycode = "BACK", reason = reasonOf(intent))
        }
        return IntentTranslator.TranslationResult.Command(action)
    }
}

/** 回到桌面策略：系统性 HOME 键 */
internal class HomeStrategy : IntentTranslationStrategy {
    override fun translate(intent: AgentIntent, ctx: TranslationContext): IntentTranslator.TranslationResult =
        IntentTranslator.TranslationResult.Command(
            ctx.base.copy(type = ActionType.KEY, keycode = "HOME", reason = reasonOf(intent)),
        )
}

/**
 * 记忆写入策略：AI 表达"这条信息值得长期记住"，端侧落到本地记忆库。
 *
 * 与 WAIT / WRITE_DOC 同类——不触碰设备、不需要通道与坐标，故在只读模式下同样放行。
 * 内容放在 text、分类放在 summary，无需新增意图字段（序列化天然兼容）。
 */
internal class RememberStrategy : IntentTranslationStrategy {
    override fun translate(intent: AgentIntent, ctx: TranslationContext): IntentTranslator.TranslationResult {
        val content = intent.text?.trim().orEmpty()
        if (content.isBlank()) {
            return IntentTranslator.TranslationResult.MissingParam(
                field = "text",
                reason = "AI 输出了 remember 但未提供 text（要记住的内容）。请补全 text，" +
                    "例如 {\"text\":\"用户偏好简洁的界面\",\"summary\":\"preference\"}。",
            )
        }
        return IntentTranslator.TranslationResult.Command(
            ctx.base.copy(
                type = ActionType.REMEMBER,
                text = content,
                summary = intent.summary?.trim()?.takeIf { it.isNotBlank() } ?: "general",
                reason = reasonOf(intent),
            ),
        )
    }
}

/**
 * 说话策略：AI 表达"要对用户说一句人话，而不是操作手机"。
 * 内容放 text，正文支持 Markdown；不需要 target / 通道 / 坐标。
 *
 * 与 REMEMBER / WAIT / WRITE_DOC 同类——不触碰设备、不需要通道与坐标，故在只读模式下同样放行。
 */
internal class SayStrategy : IntentTranslationStrategy {
    override fun translate(intent: AgentIntent, ctx: TranslationContext): IntentTranslator.TranslationResult {
        val text = intent.text?.trim().orEmpty()
        if (text.isBlank()) {
            return IntentTranslator.TranslationResult.MissingParam(
                field = "text",
                reason = "AI 输出了 say 但未提供 text（要说的话）。请补全 text，" +
                    "例如 {\"intent\":\"say\",\"text\":\"我准备先打开设置，再定位到显示项\"}。",
            )
        }
        return IntentTranslator.TranslationResult.Command(
            ctx.base.copy(type = ActionType.SAY, text = text, reason = reasonOf(intent)),
        )
    }
}

/**
 * 屏幕标注策略：定位目标控件并带上 shape / text / durationMs，
 * 由执行核心调用覆盖层在目标控件上画圈 / 箭头 / 文字。
 *
 * 纯视觉提示：不点击、不拦截触摸，只读模式下同样放行。
 * 形状写错直接失败；shape=text 缺标注文字按「缺参可追问补全」处理。
 */
internal class AnnotateStrategy(
    private val intentResolver: IntentResolver,
) : IntentTranslationStrategy {
    // 缺 target / 缺 text / 形状非法是三种不同形态，各自早退才能给出各自的提示
    @Suppress("ReturnCount")
    override fun translate(intent: AgentIntent, ctx: TranslationContext): IntentTranslator.TranslationResult {
        if (intent.target == null) {
            return IntentTranslator.TranslationResult.MissingParam(
                field = "target",
                reason = "AI 输出了 annotate 但未提供 target（要标注的目标控件）。请补全 target:{\"by\":\"text\",\"value\":\"控件文字\"}。",
            )
        }
        val shapeRaw = intent.shape?.trim()
        val shape = ScreenAnnotation.normalizeShape(shapeRaw)
            ?: return IntentTranslator.TranslationResult.Failed(
                "annotate 的 shape「$shapeRaw」无法识别：只能是 circle（画圈）/ arrow（箭头指向）/ text（文字标注）。",
            )
        val text = intent.text?.trim().orEmpty()
        if (shape == ScreenAnnotation.SHAPE_TEXT && text.isBlank()) {
            return IntentTranslator.TranslationResult.MissingParam(
                field = "text",
                reason = "AI 输出了 annotate（shape=text）但未提供 text（标注文字）。请补全 text，例如「先点这里」。",
            )
        }
        val r = resolveTarget(intent, ctx, intentResolver)
            ?: return IntentTranslator.TranslationResult.Failed(targetFailReason(intent.target))
        val action = ctx.base.copy(
            type = ActionType.ANNOTATE,
            elementIndex = r.elementIndex,
            x = r.x,
            y = r.y,
            target = r.target,
            text = text.ifBlank { null },
            shape = shape,
            durationMs = intent.durationMs,
            reason = reasonOf(intent),
        )
        return IntentTranslator.TranslationResult.Command(action)
    }
}

/**
 * 本机信息查询策略：AI 想知道"装了哪些应用 / 现在几点 / 电量网络如何 / 存储还剩多少"时，
 * 不必靠猜，也不必用一连串点击去翻设置页。
 *
 * 与 REMEMBER 同类——纯本地读取、不触碰设备、不需要通道与坐标，故只读模式下同样放行。
 * 类别放 kind、过滤词放 filter；可选值由端侧白名单收口，AI 写错即失败并回报可选值。
 */
internal class DeviceQueryStrategy : IntentTranslationStrategy {
    override fun translate(intent: AgentIntent, ctx: TranslationContext): IntentTranslator.TranslationResult {
        val kind = intent.kind?.trim()?.lowercase().orEmpty().ifBlank { KIND_ALL }
        if (kind !in DEVICE_QUERY_KINDS) {
            return IntentTranslator.TranslationResult.Failed(
                "device_query 不支持 kind=$kind；可选值：${DEVICE_QUERY_KINDS.joinToString("/")}。",
            )
        }
        return IntentTranslator.TranslationResult.Command(
            ctx.base.copy(
                type = ActionType.DEVICE_QUERY,
                text = kind,
                summary = intent.filter?.trim()?.take(40),
                reason = reasonOf(intent),
            ),
        )
    }

    companion object {
        const val KIND_ALL = "all"
        /** 可查询的信息类别：应用清单 / 时间 / 电量 / 网络 / 存储 / 全部 */
        val DEVICE_QUERY_KINDS = setOf("apps", "time", "battery", "network", "storage", KIND_ALL)
    }
}

/** 布尔参数的合法写法（与 DeviceOpsChannel.boolArg 接受的形态保持一致） */
private val BOOLEAN_TEXTS = setOf("true", "false", "1", "0", "on", "off", "yes", "no")

/** 数值展示：整数去掉小数尾巴（5.0 → 5） */
private fun numText(d: Double): String = if (d == d.toLong().toDouble()) d.toLong().toString() else d.toString()

/**
 * 单项参数约束校验（能力注册表的 [CapabilityParam] 是唯一事实来源）：
 * - number：必须能解析成数字，且落在 [min, max]；
 * - select：必须在候选值里（忽略大小写，执行层同样按小写比对）；
 * - boolean：必须是 true/false（兼容 1/0、on/off、yes/no）；
 * - text 且声明了 pattern：必须整串匹配。
 *
 * 返回 null 表示通过，否则是给人看的中文原因（含合法范围/候选值，便于 AI 一次改对）。
 */
// 分派逻辑集中在一处，扁平化拆分会破坏原有可读性，此处按规则豁免
@Suppress("CyclomaticComplexMethod")
private fun paramError(p: CapabilityParam, raw: String): String? = when (p.type) {
    "number" -> {
        val v = raw.toDoubleOrNull()
        // min / max 是 :domain 的 public 属性：跨模块不能智能转换，先捕获
        val min = p.min
        val max = p.max
        when {
            v == null -> "「${p.label}」需要数字，收到「$raw」。"
            min != null && v < min -> "「${p.label}」不能小于 ${numText(min)}，收到 $raw。"
            max != null && v > max -> "「${p.label}」不能大于 ${numText(max)}，收到 $raw。"
            else -> null
        }
    }
    "select" -> if (p.options.isNotEmpty() && p.options.none { it.equals(raw, ignoreCase = true) }) {
        "「${p.label}」只能是 ${p.options.joinToString("/")}，收到「$raw」。"
    } else {
        null
    }
    "boolean" -> if (raw.lowercase() !in BOOLEAN_TEXTS) {
        "「${p.label}」需要 true/false，收到「$raw」。"
    } else {
        null
    }
    else -> p.pattern?.takeIf { it.isNotBlank() }?.let { pat ->
        if (runCatching { Regex(pat).matches(raw) }.getOrDefault(false)) null
        else "「${p.label}」格式不合法：$raw（需匹配 $pat）。"
    }
}

/**
 * 系统直连策略：把 device_info / device_control / settings_op / clipboard / alarm_manage /
 * virtual_display / memory_get 这些"不操控 GUI"的能力统一翻译成一条 [ActionType.DEVICE_OPS]。
 *
 * 与 shell 的区别：AI 只选 op 与参数，命令/API 由端侧拼装，不需要自由模式确认；
 * 参数白名单来自能力注册表的 `op` 选项，写错 op 直接回可选值。
 *
 * 参数约束前移：op 之外的参数按注册表声明在**转译层**就校验（类型/候选值/范围/正则），
 * 不合规立即回中文原因，不让错误的参数流到执行层才失败（省一轮模型往返）。
 * 顶层 text/app/uri 与 args 里同名参数等价（AI 两种写法都会出现），这里统一补进 args 再校验。
 */
internal class DeviceOpsStrategy(private val family: String) : IntentTranslationStrategy {
    // 分派逻辑集中在一处，扁平化拆分会破坏原有可读性，此处按规则豁免
    @Suppress("CyclomaticComplexMethod", "ReturnCount")
    override fun translate(intent: AgentIntent, ctx: TranslationContext): IntentTranslator.TranslationResult {
        val spec = CapabilityRegistry.specOf(family)
        val opParam = spec?.params?.firstOrNull { it.name == "op" }
        val rawOp = intent.op?.trim()?.lowercase()?.takeIf { it.isNotBlank() } ?: opParam?.defaultValue
        if (opParam != null) {
            if (rawOp == null) {
                return IntentTranslator.TranslationResult.MissingParam(
                    field = "op",
                    reason = "$family 需要 op 字段；可选值：${opParam.options.joinToString("/")}。",
                )
            }
            if (opParam.options.isNotEmpty() && rawOp !in opParam.options) {
                return IntentTranslator.TranslationResult.Failed(
                    "$family 不支持 op=$rawOp；可选值：${opParam.options.joinToString("/")}。",
                )
            }
        }
        // 参数契约：所有子参数放在 args 对象里（键名见能力说明），值统一按字符串传
        var args = intent.args.orEmpty()
            .mapKeys { it.key.trim().lowercase() }
            .filterKeys { it.isNotEmpty() }
        // 顶层 text/app/uri 补齐到同名参数：执行器只读 args，避免"明明给了却报缺参"
        spec?.params?.forEach { p ->
            if (args.containsKey(p.name)) return@forEach
            val top = when (p.name) {
                "text" -> intent.text
                "app" -> intent.app
                "uri" -> intent.uri
                else -> null
            }?.trim()?.takeIf { it.isNotEmpty() } ?: return@forEach
            args = args + (p.name to top)
        }
        // 参数约束前移：不合规立即回中文原因，不把错误留到执行层
        spec?.params?.forEach { p ->
            if (p.name == "op") return@forEach
            val raw = args[p.name]?.trim()?.takeIf { it.isNotEmpty() } ?: return@forEach
            paramError(p, raw)?.let { return IntentTranslator.TranslationResult.Failed(it) }
        }
        return IntentTranslator.TranslationResult.Command(
            ctx.base.copy(
                type = ActionType.DEVICE_OPS,
                endpoint = family,
                op = rawOp,
                args = args.takeIf { it.isNotEmpty() },
                text = intent.text,
                app = intent.app,
                uri = intent.uri,
                summary = intent.summary ?: intent.target?.let { it.toString() },
                reason = reasonOf(intent),
            ),
        )
    }
}

/**
 * Termux 命令行取数策略：把"取网页 / 接口正文"这类**图形界面做不到或很笨拙**的事，
 * 落到 Termux 的 curl 上。
 *
 * 这是"把 Termux 命令纳入转译层"的落点：新增能力对 AI 的暴露面仅是一个意图名 + uri 字段，
 * AI 依旧只表达"做什么"（要哪个地址的内容），命令由端侧拼装、通道由端侧决定，
 * AI 既不写命令也不选通道（与铁律 9 一致）。
 */
internal class TermuxFetchStrategy(
    private val termuxAvailable: () -> Boolean,
) : IntentTranslationStrategy {
    override fun translate(intent: AgentIntent, ctx: TranslationContext): IntentTranslator.TranslationResult {
        val uri = intent.uri?.trim().orEmpty()
        if (uri.isBlank()) {
            return IntentTranslator.TranslationResult.MissingParam(
                field = "uri",
                reason = "AI 输出了 fetch 但未提供 uri（要获取的网页/接口地址）。请补全 uri，例如 {\"uri\":\"https://example.com\"}。",
            )
        }
        if (!uri.startsWith("http://") && !uri.startsWith("https://")) {
            return IntentTranslator.TranslationResult.Failed("fetch 仅支持 http/https 地址：$uri")
        }
        if (!termuxAvailable()) {
            return IntentTranslator.TranslationResult.Failed(
                "本机未安装或未授权 Termux，无法用命令行取数；请改用 UI 意图在当前页面完成。",
            )
        }
        // 白名单过滤地址字符，杜绝把引号 / 反引号 / 命令替换符拼进命令；
        // 分号可拼接第二条命令（如 "http://x; rm -rf /"），同样禁止
        val safe = uri.filter { it.isLetterOrDigit() || it in ":/?&=#%._-+~@[]!*," }
        return IntentTranslator.TranslationResult.Command(
            ctx.base.copy(
                type = ActionType.SHELL,
                // raw 前缀：跳过 AI 友好命令解析，原样交给通道执行
                // （执行层按命令名判定 curl 属 Termux 工具链，自动走 Termux 通道）
                command = "raw curl -sL --max-time 20 -- \"$safe\"",
                // 命令由端侧按意图拼装（AI 只给 uri），不是 AI 写的，不走首次确认
                aiAuthored = false,
                // 带上原始网址：执行层拿 curl 回来的 HTML 转 Markdown 时，要用它把相对链接绝对化
                // （translate() 构造的 base 不含 uri，这里必须显式补）
                uri = uri,
                reason = reasonOf(intent),
            ),
        )
    }
}

/**
 * 自由模式：AI 自写命令策略（仅自由模式）。
 *
 * 与 [TermuxFetchStrategy] 的区别很关键：那条链路的命令由**端侧拼装**（AI 只给 uri），
 * 这里则是 AI 亲自写命令原文 —— 因此产物打上 [AgentAction.aiAuthored]，
 * 执行层据此在本任务首次执行前向用户确认一次（用户既然选了自由模式，就由用户把最后一道关）。
 *
 * 本策略不选通道：内置 Shizuku / Termux 由执行层的既有通道决策负责，AI 无感知
 * （无线调试会话只用于拉起 Shizuku，不是可执行通道）。
 */
internal class ShellCommandStrategy(
    private val actionMode: () -> ActionMode,
) : IntentTranslationStrategy {
    override fun translate(intent: AgentIntent, ctx: TranslationContext): IntentTranslator.TranslationResult {
        // 纵深防御：主门控在 AgentEngine，这里再自检一次，防止绕过门控直接调转译层
        val verdict = ActionPolicy.allows(actionMode(), IntentType.SHELL)
        if (verdict is ActionPolicy.Verdict.Denied) return IntentTranslator.TranslationResult.Failed(verdict.reason)
        val cmd = intent.command?.trim().orEmpty()
        if (cmd.isBlank()) {
            return IntentTranslator.TranslationResult.MissingParam(
                field = "command",
                reason = "AI 输出了 shell 但未提供 command（要执行的命令原文）。请补全 command，" +
                    "例如 {\"intent\":\"shell\",\"command\":\"pm list packages | grep 相机\"}。",
            )
        }
        return IntentTranslator.TranslationResult.Command(
            ctx.base.copy(
                type = ActionType.SHELL,
                command = cmd,
                // AI 亲自书写 → 本任务首次执行前需用户确认一次
                aiAuthored = true,
                reason = reasonOf(intent),
            ),
        )
    }
}

/**
 * 自由模式：无障碍端点直调策略（仅自由模式）。
 *
 * 这是"转译层够不着时的最后手段"——AI 直接点名一个 [A11yEndpoint] 并给出参数。
 * 端点名与参数键都必须在 [ActionPolicy.a11yEndpoints] 白名单内，越界即失败并回报可选清单，
 * 杜绝"AI 凭印象写一个端点名"这种无处可查的调用。
 */
internal class A11yEndpointStrategy(
    private val actionMode: () -> ActionMode,
) : IntentTranslationStrategy {
    override fun translate(intent: AgentIntent, ctx: TranslationContext): IntentTranslator.TranslationResult {
        val verdict = ActionPolicy.allows(actionMode(), IntentType.A11Y)
        if (verdict is ActionPolicy.Verdict.Denied) return IntentTranslator.TranslationResult.Failed(verdict.reason)

        val name = intent.endpoint?.trim()?.lowercase().orEmpty()
        if (name.isBlank()) {
            return IntentTranslator.TranslationResult.MissingParam(
                field = "endpoint",
                reason = "AI 输出了 a11y 但未提供 endpoint（要调用的无障碍端点名）。可选端点：" +
                    ActionPolicy.a11yEndpoints.joinToString("/") { it.name } + "。",
            )
        }
        val endpoint = ActionPolicy.endpointOf(name)
            ?: return IntentTranslator.TranslationResult.Failed(
                "无障碍端点「$name」不存在；可选端点：" +
                    ActionPolicy.a11yEndpoints.joinToString("/") { it.name } + "。",
            )
        // 参数键不设白名单（部分端点的参数本就随场景变化），但必填项必须给全
        val args = intent.args.orEmpty().filterKeys { it != "endpoint" }
        val missing = endpoint.requiredArgs.filter { args[it].isNullOrBlank() }
        if (missing.isNotEmpty()) {
            return IntentTranslator.TranslationResult.MissingParam(
                field = "args.${missing.first()}",
                reason = "端点「${endpoint.name}」缺少必填参数：${missing.joinToString("、")}；" +
                    "它需要 ${endpoint.argsText()}（${endpoint.description}）。请把参数写进 args 对象，" +
                    "例如 {\"intent\":\"a11y\",\"endpoint\":\"${endpoint.name}\",\"args\":{...}}。",
            )
        }
        return IntentTranslator.TranslationResult.Command(
            ctx.base.copy(
                type = ActionType.A11Y_CALL,
                endpoint = endpoint.name,
                args = args.ifEmpty { null },
                reason = reasonOf(intent),
                // 不可逆确认门与 device_ops / 语义意图同源：能力注册表标了 needsConfirmation 的
                // 必须问用户，不能只信模型自己填的 needs_confirmation。端点直调是自由模式里
                // 最容易绕过门的一条路（既不走语义意图，也不必留 tap 的标签），这里与注册表
                // 保持同一行判据；注册表当前对 A11Y 标的是 false——落点的危险词由运行期
                // 按 args 兜底（见 ExecutionPhase.hazardWordOf），两者互补而非重复。
                needsUserConfirmation = intent.needsConfirmation ||
                    CapabilityRegistry.specOf(IntentType.A11Y)?.needsConfirmation == true,
            ),
        )
    }
}

/**
 * 意图转译器（对应 HPA动作执行逻辑优化文档 v2.1 四、IntentTranslator）。
 *
 * 策略化拆分：把 AI 的"意图"（做什么）转译为端侧可执行的"命令"（怎么做）。
 * - [translate] 只负责「意图类型 → 策略」分派，并收口只读守卫；
 * - 每个意图类型由一颗独立的 [IntentTranslationStrategy] 处理，便于扩展与单测；
 * - 目标定位交由 [IntentResolver]，应用名→包名交由 [AppNameResolver]；AI 对通道选择与坐标完全无感知。
 * - 只读（READONLY）模式作为横切约束统一拦截，不在各策略里各自实现。
 * - 动作模式（[ActionMode]）的**主门控在 AgentEngine**（它同时覆盖 browse_* 这条不走转译层的通道）；
 *   这里传入 [actionMode] 仅供自由模式专属策略做纵深防御自检。
 */
class IntentTranslator(
    private val capabilityManager: CapabilityManager,
    private val appNameResolver: AppNameResolver,
    private val intentResolver: IntentResolver,
    /** 当前是否具备 Termux 命令行通道（普通应用权限）；由调用方注入，转译层据此决定 fetch 能否落地 */
    private val termuxAvailable: () -> Boolean = { false },
    /** 本机语音助手探测结果；由调用方注入，assistant 意图据此决定能否拉起 */
    private val assistantProbe: () -> VoiceAssistantDetector.Target? = { null },
    /** 无障碍服务是否在线；assistant 意图据此选择"拉起+传话"还是"仅拉起"通道 */
    private val a11yReady: () -> Boolean = { false },
    /** 当前动作模式（自由模式专属意图的纵深防御自检；主门控在 AgentEngine） */
    private val actionMode: () -> ActionMode = { ActionMode.DEFAULT },
) {

    /** 转译结果 */
    sealed class TranslationResult {
        /** 转译成功：得到一条内部执行命令 */
        data class Command(val action: AgentAction) : TranslationResult()
        /** 转译失败：给出人话原因（不执行） */
        data class Failed(val reason: String) : TranslationResult()
        /**
         * 参数缺失：AI 输出的意图缺少执行所必需的参数（如 tap 无 target、open_app 无 app）。
         * 与 [Failed] 的区别：这是"可追问补全"而非"页面问题"。调用方（如 AgentEngine）应向 AI
         * 发起一次补充请求拿到缺失字段后重新转译，而不是直接放弃。
         * @param field 缺失的意图字段名（如 target / app）
         * @param reason 人话说明 + 引导 AI 补全的提示
         */
        data class MissingParam(val field: String, val reason: String) : TranslationResult()
    }

    /** 意图类型 → 转译策略 的分派表（集中注册，新增意图只在此登记） */
    private val strategies: Map<String, IntentTranslationStrategy> = buildMap {
        // 深链/协议直达
        put(IntentType.OPEN, passthrough(ActionType.OPEN) { i, a -> a.copy(uri = i.uri, app = i.app, page = i.page) })
        // 无需定位的交互
        put(IntentType.SWIPE, SwipeStrategy())
        put(IntentType.PRESS, passthrough(ActionType.KEY) { i, a -> a.copy(keycode = normalizeKey(i.key)) })
        put(IntentType.WAIT, passthrough(ActionType.WAIT) { i, a -> a.copy(timeoutMs = i.waitMs ?: i.durationMs) })
        // 目标型交互
        put(IntentType.TAP, TargetLocationStrategy(intentResolver, ActionType.TAP))
        put(
            IntentType.LONG_PRESS,
            TargetLocationStrategy(
                intentResolver, ActionType.LONG_CLICK,
                { a, i -> a.copy(durationMs = i.durationMs) },
            ),
        )
        put(
            IntentType.INPUT,
            TargetLocationStrategy(
                intentResolver, ActionType.TYPE_TEXT,
                { a, i -> a.copy(text = i.text) }, ::requireInputText,
            ),
        )
        put(IntentType.SCROLL_TO, ScrollToStrategy(intentResolver))
        // 应用启动
        put(IntentType.OPEN_APP, OpenAppStrategy(appNameResolver))
        // 语音助手（系统探测优先、厂商兜底；无障碍在线可传话）
        put(IntentType.ASSISTANT, AssistantStrategy(assistantProbe, a11yReady))
        // 文档写入
        put(IntentType.WRITE_DOC, passthrough(ActionType.WRITE_DOC) { i, a -> a.copy(text = i.text, summary = i.summary) })
        // 记忆写入（本地写库，不触碰设备）
        put(IntentType.REMEMBER, RememberStrategy())

        // 说话（对用户输出一句人话，不触碰设备）
        put(IntentType.SAY, SayStrategy())

        // 把用户引导回 Agent 页看结果（拉起本应用 + 切页，不触碰设备）
        put(IntentType.SHOW_AGENT, passthrough(ActionType.SHOW_AGENT) { i, a -> a.copy(text = i.text, summary = i.summary) })

        // 屏幕标注：在目标控件上画圈 / 箭头 / 文字（纯浮层提示，不触碰设备）
        put(IntentType.ANNOTATE, AnnotateStrategy(intentResolver))

        put(IntentType.DEVICE_QUERY, DeviceQueryStrategy())
        // 通知读取/清理（数据来自通知监听缓存，纯本地，不触碰设备）
        put(IntentType.NOTIF_READ, NotifStrategy(ActionType.READ_NOTIFS))
        put(IntentType.NOTIF_CLEAR, NotifStrategy(ActionType.CLEAR_NOTIFS))
        // 时钟直达（AlarmClock 意图，不经语音助手、不模拟点击；LOW 风险，保守档也放行）
        put(IntentType.SET_ALARM, ClockStrategy(ActionType.SET_ALARM))
        put(IntentType.SET_TIMER, ClockStrategy(ActionType.SET_TIMER))
        // 可验证等待（等到文字/应用出现再继续，避免盲等）
        put(IntentType.WAIT_FOR, passthrough(ActionType.WAIT_FOR) { i, a ->
            a.copy(text = i.text, packageName = i.app, timeoutMs = i.waitMs ?: i.durationMs)
        })
        // 系统直连（不经过 GUI；AI 只选 op，参数走 args，端侧拼装 API/命令）
        put(IntentType.DEVICE_INFO, DeviceOpsStrategy(IntentType.DEVICE_INFO))
        put(IntentType.DEVICE_CONTROL, DeviceOpsStrategy(IntentType.DEVICE_CONTROL))
        put(IntentType.SYSTEM_SETTINGS, DeviceOpsStrategy(IntentType.SYSTEM_SETTINGS))
        put(IntentType.CLIPBOARD, DeviceOpsStrategy(IntentType.CLIPBOARD))
        put(IntentType.ALARM_MANAGE, DeviceOpsStrategy(IntentType.ALARM_MANAGE))
        put(IntentType.CALENDAR_OP, DeviceOpsStrategy(IntentType.CALENDAR_OP))
        put(IntentType.VIRTUAL_DISPLAY, DeviceOpsStrategy(IntentType.VIRTUAL_DISPLAY))
        put(IntentType.MEMORY_GET, DeviceOpsStrategy(IntentType.MEMORY_GET))
        put(IntentType.MEMORY_WRITE, DeviceOpsStrategy(IntentType.MEMORY_WRITE))
        put(IntentType.FILE_READ, DeviceOpsStrategy(IntentType.FILE_READ))
        put(IntentType.FILE_WRITE, DeviceOpsStrategy(IntentType.FILE_WRITE))
        put(IntentType.APP_MANAGE, DeviceOpsStrategy(IntentType.APP_MANAGE))
        put(IntentType.TERMINAL_OP, DeviceOpsStrategy(IntentType.TERMINAL_OP))
        put(IntentType.PERSONAL_READ, DeviceOpsStrategy(IntentType.PERSONAL_READ))
        // 命令行取数（Termux）：图形界面做不到的事落到 Linux 工具链，命令由端侧拼装
        put(IntentType.FETCH, TermuxFetchStrategy(termuxAvailable))
        // 内置浏览器（WebView 可见页）不在此表：browse_* 由 BrowserChannel 这条独立通道处理，
        // 不依赖无障碍/Shizuku/Termux，也不产生 ActionType。
        // see（看图追问）同理：由引擎就地调用视觉模型，不产生设备动作，故不在此表。
        // 收尾
        put(IntentType.FINISH, passthrough(ActionType.TASK_DONE) { i, a -> a.copy(summary = i.summary ?: "任务完成") })
        put(IntentType.GIVE_UP, passthrough(ActionType.TASK_DONE) { i, a -> a.copy(summary = i.reason ?: "已放弃任务") })
        // ---- 高层语义接口（端侧 PageAnnotator 已标注 semantic_id，AI 只表达"做什么"，端侧定位）----
        put(IntentType.BACK, BackStrategy())
        put(IntentType.HOME, HomeStrategy())
        put(IntentType.REFRESH, SemanticActionStrategy(listOf("refresh_btn"), ActionType.TAP, intentResolver = intentResolver))
        put(IntentType.SEARCH, SemanticActionStrategy(listOf("search_box", "search_btn"), ActionType.TAP, intentResolver = intentResolver))
        put(IntentType.SEND, SemanticActionStrategy(listOf("send_btn"), ActionType.TAP, intentResolver = intentResolver))
        put(IntentType.CONFIRM, SemanticActionStrategy(listOf("dlg_allow", "confirm_btn", "checkout_btn"), ActionType.TAP, intentResolver = intentResolver))
        put(IntentType.CLOSE, SemanticActionStrategy(listOf("close_btn", "dlg_dismiss", "ad_skip"), ActionType.TAP, intentResolver = intentResolver))
        put(IntentType.SHARE, SemanticActionStrategy(listOf("share_btn"), ActionType.TAP, intentResolver = intentResolver))
        put(IntentType.COLLECT, SemanticActionStrategy(listOf("collect_btn"), ActionType.TAP, intentResolver = intentResolver))
        put(IntentType.COPY, SemanticActionStrategy(listOf("copy_btn"), ActionType.TAP, intentResolver = intentResolver))
        put(IntentType.DOWNLOAD, SemanticActionStrategy(listOf("download_btn"), ActionType.TAP, intentResolver = intentResolver))
        put(IntentType.ADD, SemanticActionStrategy(listOf("add_btn"), ActionType.TAP, intentResolver = intentResolver))
        put(IntentType.SWITCH, SemanticActionStrategy(listOf("switch_toggle"), ActionType.TAP, intentResolver = intentResolver))
        put(IntentType.CLEAR_INPUT, SemanticActionStrategy(listOf("clear_input"), ActionType.TAP, intentResolver = intentResolver))
        put(
            IntentType.DELETE,
            SemanticActionStrategy(listOf("delete_btn"), ActionType.TAP, intentResolver = intentResolver),
        )
        // ---- 自由模式专属（保守/均衡一律拒绝，见 ActionPolicy.freeOnly）----
        put(IntentType.SHELL, ShellCommandStrategy(actionMode))
        put(IntentType.A11Y, A11yEndpointStrategy(actionMode))
    }

    /** 已接入转译层的意图（供覆盖度自检：与 [IntentType.ALL] 应等于 [IntentType.VIA_OTHER_CHANNELS] 的补集） */
    internal val handledIntents: Set<String> get() = strategies.keys

    /**
     * 把意图转译为内部执行命令。
     * @param intent AI 输出的意图
     * @param snapshot 当前页面（目标定位 + 坐标换算用）
     * @param visualCoordinate hint 目标经视觉定位得到的像素坐标（decision 阶段已算出）
     */
    fun translate(
        intent: AgentIntent,
        snapshot: ScreenSnapshot,
        visualCoordinate: Pair<Int, Int>? = null,
    ): TranslationResult {
        val mode = capabilityManager.currentMode()
        // 公共基线：意图类型占位（各策略覆写），统一透传 AI 级别的公共字段
        val base = AgentAction(
            type = intent.intent,
            reasoning = intent.reasoning,
            expected = intent.expected,
            confidence = intent.confidence,
            needsUserConfirmation = intent.needsConfirmation,
            pageFingerprint = intent.pageFingerprint,
        )
        val ctx = TranslationContext(mode, snapshot, visualCoordinate, base)

        AppLog.d(TAG, "translate: intent=${intent.intent} app=${intent.app} target=${intent.target} mode=$mode")

        val strategy = strategies[intent.intent]
        val result = if (strategy != null) {
            strategy.translate(intent, ctx)
        } else {
            TranslationResult.Failed("未知意图：${intent.intent}")
        }
        return applyConfirmationGate(applyReadOnly(result, mode), intent.intent)
    }

    /** 只读模式横切约束：除等待/文档写入/记忆写入/本机查询/说话/引导回 Agent 页/收尾（TASK_DONE）外，拒绝自动执行（AI 仍在分析，只是手换成用户） */
    private fun applyReadOnly(result: TranslationResult, mode: Mode): TranslationResult = when {
        result !is TranslationResult.Command -> result
        mode != Mode.READONLY -> result
        // WAIT / WRITE_DOC / REMEMBER / DEVICE_QUERY / SAY / SHOW_AGENT / ANNOTATE / TASK_DONE 都不触碰设备
        // （等待、本地生成文档、本地写记忆库、本地读设备信息、直接对用户说话、把用户拉回本应用看结果、
        // 在屏幕上做纯视觉标注、收尾汇报），只读模式下同样放行。FINISH 与 GIVE_UP 都产出 TASK_DONE——
        // 收尾不是设备操作，只读模式下必须放行，否则任务永远无法正常结束。
        result.action.type == ActionType.WAIT ||
            result.action.type == ActionType.WRITE_DOC ||
            result.action.type == ActionType.REMEMBER ||
            result.action.type == ActionType.DEVICE_QUERY ||
            result.action.type == ActionType.SAY ||
            result.action.type == ActionType.SHOW_AGENT ||
            result.action.type == ActionType.ANNOTATE ||
            result.action.type == ActionType.TASK_DONE -> result
        else -> TranslationResult.Failed(
            "当前为只读模式（无 Shizuku 且无障碍未开启），无法自动执行「${result.action.type}」；请手动操作后告诉 AI 继续。",
        )
    }

    /**
     * 确认门统一出口：能力注册表是唯一权威。
     *
     * 此前「这一下要不要问用户」由个别策略各自判定（DELETE 从注册表读，FILE_WRITE/APP_MANAGE
     * 在 DeviceOpsStrategy 里读，SEND/CONFIRM/NOTIF_CLEAR 谁都没读），注册表标了 needsConfirmation
     * 的动作仍被静默执行。现在收敛到这一个出口：不论走哪颗策略、不论模型自己填了什么，
     * 只要 CapabilityRegistry 声明该意图 needsConfirmation=true，产物一律置 needsUserConfirmation。
     * 新增能力只需在 CapabilitySpec 里标一句，常规路径与引导恢复路径同时生效。
     *
     * 只对转译成功的命令生效；失败/缺参不涉及执行，原样返回。
     */
    // 三道"不用问"的前置条件与一个置位出口，逐条早退就是这个判据表的原样写法
    @Suppress("ReturnCount")
    private fun applyConfirmationGate(result: TranslationResult, intentType: String): TranslationResult {
        if (result !is TranslationResult.Command) return result
        if (result.action.needsUserConfirmation) return result
        if (CapabilityRegistry.specOf(intentType)?.needsConfirmation != true) return result
        return TranslationResult.Command(result.action.copy(needsUserConfirmation = true))
    }
}