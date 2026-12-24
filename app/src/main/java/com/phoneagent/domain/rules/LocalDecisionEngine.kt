package com.phoneagent.domain.rules

import com.phoneagent.domain.model.AgentIntent
import com.phoneagent.domain.model.AgentIntentTarget
import com.phoneagent.domain.model.IntentType
import com.phoneagent.domain.model.ScreenSnapshot
import com.phoneagent.domain.model.UiElement
import com.phoneagent.domain.rules.effectiveLabel

/**
 * 端侧决策引擎：对弹窗/加载/异常/完成四类场景直接给出意图，不消耗云端调用。
 * 只有非本地可处理的页面才返回 null，交由云端决策。
 * 对应文档"第 5 层 端侧决策引擎"。
 *
 * 本地动作输出与 AI 一致的"意图"格式，由转译层统一转译执行。
 * 带回环保护：连续 N 次本地决策后强制走云端，避免死循环。
 */
// 该类按页面级规则 + R4 反射规则分片组织，方法数量多但各自独立，此处按规则豁免
@Suppress("TooManyFunctions")
class LocalDecisionEngine(
    /**
     * 本应用自身的包名：Agent 自己的界面（时间线卡片里的"失败/重试"等文案）绝不能被当作
     * "异常页/弹窗"来本地处理——真机实测（BUG 21）Agent 页横幅与卡片文字命中 errorWords，
     * 端侧决策在自家页面上反复输出"按返回"，形成原地打转的盲循环。
     */
    private val selfPackage: String? = null,
) {

    /** 连续本地决策达到该次数后强制走云端（与引擎侧"连续 5 次端侧决策"的死循环提醒错开一档，避免互相打死） */
    private val maxConsecutiveLocal = 6
    private var consecutiveLocal = 0

    /** 元素树为空时每次等的时长；和 loading 页的等待保持同一个量级 */
    private val emptyTreeWaitMs = 1200L

    /**
     * 空元素树最多连等几拍（见 [decide] 的空树分支）。
     * 3 拍≈3.6s，够覆盖「加载/白屏/首帧」这类短暂空页；再多就该怀疑这页根本不暴露元素了。
     */
    private val maxEmptyTreeWaits = 3

    /** 当前这串空树已经等了几拍；只在读到非空元素树或新任务开始时清零 */
    private var emptyTreeWaits = 0

    /**
     * 新任务开始时调用：清零连续本地决策计数。
     * 不清的话，上一个任务结尾的高计数会让新任务开头被强制走一次云端（防死循环计数跨任务残留）。
     */
    fun reset() {
        consecutiveLocal = 0
        emptyTreeWaits = 0
        lastSnapshotFp = null
        pageChangedSinceLast = true
        lastIntent = null
        scrollStuckRetries = 0
        bounceRetries = 0
        lastBatchTargetKey = null
        batchNoChangeStreak = 0
    }

    // ---- R4 规则/模板吸收的跨步状态（由 [observe] / [onIntentDecided] 维护，reset 归零） ----
    /** 上一步观察到的页面指纹 */
    private var lastSnapshotFp: String? = null
    /** 本步页面相对上一步是否发生了变化 */
    private var pageChangedSinceLast: Boolean = true
    /** 上一步最终决定的意图（端侧或云端，由 [onIntentDecided] 写入） */
    private var lastIntent: AgentIntent? = null
    /** 滚动无进展后的反向重试已用次数（换页即清零） */
    private var scrollStuckRetries = 0
    /** 导航被回弹后的重试已用次数（换页即清零） */
    private var bounceRetries = 0
    /** 上一次本地连续点击的批量目标标识（用于识别"点了没变化"的死循环） */
    private var lastBatchTargetKey: String? = null
    /** 同一批量目标在页面未变化的情况下已连续点击的次数 */
    private var batchNoChangeStreak = 0

    /**
     * 本步页面相对上一步是否发生了变化（页面推进信号；[decide] 内 [observe] 后更新）。
     * 决策阶段据此给 LoopGuard 的端侧连续计数续期：页面在变说明在往前走，不该被次数上限推给云端。
     */
    val pageChangedThisStep: Boolean get() = pageChangedSinceLast

    /**
     * 记录一次页面观察（每步观察段结束后调用一次；[decide] 内部也会自行调用）。
     * 只维护"页面相对上一步有没有变化"与据此清零的重试计数，不改任何既有决策逻辑。
     */
    fun observe(snapshot: ScreenSnapshot) {
        val fp = fingerprint(snapshot)
        val prev = lastSnapshotFp
        pageChangedSinceLast = prev == null || prev != fp
        if (pageChangedSinceLast) {
            scrollStuckRetries = 0
            bounceRetries = 0
            lastBatchTargetKey = null
            batchNoChangeStreak = 0
        }
        lastSnapshotFp = fp
    }

    /**
     * 记录上一步最终下发的意图（端侧与云端都要记）：用于识别"滚动无进展"与"页面回弹"。
     */
    fun onIntentDecided(intent: AgentIntent) {
        lastIntent = intent
    }

    /** 轻量页面指纹：包名 + 各元素的可读语义（不依赖 engine 层的 PageFingerprint） */
    private fun fingerprint(snapshot: ScreenSnapshot): String = buildString {
        append(snapshot.packageName.orEmpty())
        snapshot.elements.forEach { e ->
            append('|').append(e.className).append(',')
            append(e.viewId.orEmpty()).append(',')
            append(e.effectiveLabel().orEmpty()).append(',')
            append(e.currentValue.orEmpty())
        }
    }

    /**
     * 返回本地生成的意图 [AgentIntent]；若无法本地处理返回 null（走云端）。
     */
    fun decide(snapshot: ScreenSnapshot): AgentIntent? = decide(snapshot, null)

    /**
     * 同上，但复用观察段已推断出的页面类型。
     *
     * 观察段每步都会调 [PageTypeRules.inferPageType]，这里再算一次等于把同一份标签全量扫描两遍；
     * [pageType] 为 null 时保持原行为自行推断，因此老调用点的行为完全不变。
     */
    // 三处前置守卫（自家页面 / 空元素树 / 规则分派）都是早退，结构比合并成嵌套 if 更清楚
    @Suppress("ReturnCount", "CyclomaticComplexMethod")
    fun decide(snapshot: ScreenSnapshot, pageType: String?): AgentIntent? {
        // 本应用自己的界面不做本地决策：时间线/横幅里的"失败、重试、无法"等文案是 UI 词汇不是页面证据
        if (selfPackage != null && snapshot.packageName == selfPackage) return null
        // 先记观察：空树早退前也要让跨步状态（页面是否变化）保持最新
        observe(snapshot)
        // 元素树为空时不能在空树上动手（真机 BUG 21/22 的教训），但**也不该立刻升级到视觉链**：
        // 空树最常见的原因是页面还没画完（加载 / 白屏 / 首帧），下一秒控件就出来了，
        // 而升级之后这一步要付「截图 + 云端视觉 + 端侧 3B」（视觉看门狗逐层到 25s）。
        // 所以先等一拍：WAIT 不触任何控件，天然没有盲点风险，代价只有 [emptyTreeWaitMs]。
        // 防死等：连等满 [maxEmptyTreeWaits] 拍仍为空，说明这页根本不暴露元素（WebView / 自绘 / 游戏），
        // 交还云端走视觉链（= 旧行为）。计数只在下一次读到非空元素树或 [reset] 时清零，
        // 因此持续空树的页面只会在每串空树的开头多等几拍，不会"每四步才前进一步"。
        if (snapshot.elements.isEmpty()) return waitOrGiveUpOnEmptyTree()
        emptyTreeWaits = 0
        val type = pageType ?: PageTypeRules.inferPageType(snapshot)
        val pageAction: AgentIntent? = when (type) {
            "dialog_overlay" -> handleDialog(snapshot)
            "ad_with_countdown" -> handleAd(snapshot)
            "loading" -> AgentIntent(intent = IntentType.WAIT, waitMs = 1200, reasoning = "页面加载中")
            "error" -> handleError(snapshot)
            // 完成页需元素稀疏（≤5）才直接结束；否则交还 AI 判断，避免误判普通页面
            "completion" -> if (snapshot.elements.size <= 5) {
                AgentIntent(intent = IntentType.FINISH, summary = "页面显示完成/成功状态", reasoning = "检测到完成页")
            } else null
            else -> null
        }
        // R4 规则吸收：页面级规则未命中时，端侧按跨步状态处理"连续同类 tap / 页面回弹 / 滚动无进展"，
        // 这些模式不需要云端推理；连续端侧决策仍受 maxConsecutiveLocal 上限约束（到顶强制云端复核）。
        val action = pageAction ?: reflexAction(snapshot)

        // 页面推进续期：页面相对上一步变了说明在往前走（例如关掉一个弹窗后又出现下一个），
        // 连续计数重新开始，不因「连续次数」把可本地处理的步骤推给云端排队；
        // 只有页面没变、还在原地打转时才累计，到顶仍交还云端复核（防死循环）。
        if (pageChangedSinceLast) consecutiveLocal = 0
        return if (action != null) {
            consecutiveLocal++
            if (consecutiveLocal >= maxConsecutiveLocal) {
                // 防死循环：连续多次本地决策且页面无推进，强制走云端
                consecutiveLocal = 0
                null
            } else action
        } else {
            consecutiveLocal = 0
            null
        }
    }

    // ---- R4 端侧反射规则（按风险从低到高排布，全部可被连续决策上限拦回云端） ----

    /**
     * 端侧反射入口：连续同类 tap（如"标为已读/全部标为已读"）、导航被回弹重试一次、
     * 滚动无进展反向滚一次。每条规则都有单次上限与页面变化重置，避免端侧自己打转。
     */
    private fun reflexAction(snapshot: ScreenSnapshot): AgentIntent? =
        batchTapIntent(snapshot)
            ?: bounceRetryIntent()
            ?: scrollStuckIntent()

    /**
     * 连续同类 tap：页面出现"标为已读/全部标为已读"这类可安全重复的批量操作时，端侧直接点。
     *
     * 安全护栏：
     * - 只认语义明确、幂等或可安全重复的已读类词条（不做删除/支付这类不可逆操作）；
     * - 优先点带"全部/一键"的批量按钮，没有才点第一条；
     * - 同一目标在页面未变化的情况下最多连续点 [MAX_BATCH_NO_CHANGE_STREAK] 次，之后交还云端。
     */
    // 多条安全守卫逐项检查、早退交还云端，比嵌套 if 更清楚，此处按规则豁免
    @Suppress("ReturnCount")
    private fun batchTapIntent(snapshot: ScreenSnapshot): AgentIntent? {
        val candidates = snapshot.elements.filter { elem ->
            val label = elem.effectiveLabel().orEmpty()
            label.isNotBlank() && BATCH_TAP_WORDS.any { label.contains(it, ignoreCase = true) }
        }
        if (candidates.isEmpty()) return null
        val target = candidates.firstOrNull { elem ->
            val label = elem.effectiveLabel().orEmpty()
            label.contains("全部") || label.contains("一键")
        } ?: candidates.first()
        val key = buildString {
            append(snapshot.packageName.orEmpty()).append(':').append(target.viewId.orEmpty())
            append(':').append(target.effectiveLabel().orEmpty()).append(':').append(target.index)
        }
        if (key == lastBatchTargetKey) {
            batchNoChangeStreak++
            if (batchNoChangeStreak >= MAX_BATCH_NO_CHANGE_STREAK) return null
        } else {
            lastBatchTargetKey = key
            batchNoChangeStreak = 0
        }
        return tapIntent(target, "端侧：连续同类点击「${target.effectiveLabel()}」")
    }

    /**
     * 页面回弹：上一步是幂等的导航类意图（open_app / open），但本步页面指纹与上一步完全一致
     * （打开后被弹回/未跳转）→ 端侧重发一次同样的导航意图；仍无效则交还云端换方案。
     */
    @Suppress("ReturnCount")
    private fun bounceRetryIntent(): AgentIntent? {
        val last = lastIntent ?: return null
        if (pageChangedSinceLast) return null
        if (bounceRetries >= MAX_BOUNCE_RETRIES) return null
        if (last.intent != IntentType.OPEN_APP && last.intent != IntentType.OPEN) return null
        bounceRetries++
        return last.copy(reasoning = "端侧：导航后被回弹，原样重试一次")
    }

    /**
     * 滚动无进展：上一步是滚动类意图（swipe / scroll_to）但页面指纹未变 → 端侧反向滚动一次
     * 探路；反向仍无变化则交还云端（可能已到边界或页面不可滚动）。
     */
    @Suppress("ReturnCount")
    private fun scrollStuckIntent(): AgentIntent? {
        val last = lastIntent ?: return null
        if (pageChangedSinceLast) return null
        if (scrollStuckRetries >= MAX_SCROLL_STUCK_RETRIES) return null
        if (last.intent != IntentType.SWIPE && last.intent != IntentType.SCROLL_TO) return null
        scrollStuckRetries++
        val reverse = when (last.direction?.lowercase()) {
            "down" -> "up"
            "up" -> "down"
            "left" -> "right"
            "right" -> "left"
            else -> "up"
        }
        return AgentIntent(
            intent = IntentType.SWIPE,
            direction = reverse,
            reasoning = "端侧：上一步滚动无进展，反向滚动一次",
        )
    }

    private companion object {
        /** 可安全重复的批量操作词条（只收"已读"这类幂等操作，不碰删除/支付等不可逆动作） */
        val BATCH_TAP_WORDS = listOf(
            "全部标为已读", "全部标记已读", "全部设为已读", "全部已读", "一键已读",
            "标为已读", "标记已读", "标记为已读",
        )

        /** 同一批量目标在页面不变时最多连续点击次数（超过交还云端） */
        const val MAX_BATCH_NO_CHANGE_STREAK = 2

        /** 导航回弹最多由端侧重试的次数 */
        const val MAX_BOUNCE_RETRIES = 1

        /** 滚动无进展最多由端侧反向探路的次数 */
        const val MAX_SCROLL_STUCK_RETRIES = 1
    }

    /**
     * 空元素树时的处置：先等一拍，等满预算才交还云端。
     *
     * 为什么不立刻弃权：空树最常见的原因是页面还没画完（加载 / 白屏 / 首帧），下一秒控件就出来了，
     * 而弃权之后这一步要付「截图 + 云端视觉 + 端侧 3B」（视觉看门狗逐层到 25s）。
     * WAIT 不触任何控件，天然没有「空树上盲点」的风险（BUG 21/22 的教训是不要在空树上动手，不是不能在空树上等）。
     *
     * 为什么不一直等：连等满 [maxEmptyTreeWaits] 拍仍为空，说明这页根本不暴露元素
     * （WebView / 自绘 / 游戏），交还云端走视觉链（= 旧行为）。计数只在下一次读到非空元素树
     * 或 [reset] 时清零，**等满之后不重置**——所以持续空树的页面只在每串空树开头多等几拍，
     * 不会变成「每四步才前进一步」。
     */
    private fun waitOrGiveUpOnEmptyTree(): AgentIntent? {
        if (emptyTreeWaits >= maxEmptyTreeWaits) return null
        emptyTreeWaits++
        return AgentIntent(
            intent = IntentType.WAIT,
            waitMs = emptyTreeWaitMs,
            reasoning = "页面控件还没出现，先等一拍（第 $emptyTreeWaits 拍）",
        )
    }

    private fun handleDialog(snapshot: ScreenSnapshot): AgentIntent? {
        // 否定守卫：「不允许」「不同意」是拒绝表达，只是子串里含正向词，绝不能当正向按钮点
        val negativeWords = listOf("不允许", "不同意")
        val positive = snapshot.elements.firstOrNull {
            val label = it.effectiveLabel() ?: ""
            listOf("允许", "同意", "始终允许", "授权").any { k -> label.contains(k, ignoreCase = true) } &&
                negativeWords.none { k -> label.contains(k) }
        }
        // 优先点正向按钮（允许/同意），否则点关闭按钮。
        // 裸「确定」「ok」「continue」语义太泛（普通页确认按钮也会命中）移出正向词表；
        // 「知道了」是知晓类关闭，归入关闭词表
        // 裸「x」只允许整 label 精确命中：子串匹配会把 "exit"/"next"/"Max"/"text" 全误判成关闭按钮
        val dismissSubstrings = listOf("关闭", "取消", "以后再说", "跳过", "稍后", "知道了", "no", "cancel", "✕")
        val dismissExact = listOf("x", "X")
        val target = positive ?: snapshot.elements.firstOrNull {
            val label = it.effectiveLabel()?.trim() ?: ""
            dismissSubstrings.any { k -> label.contains(k, ignoreCase = true) } ||
                dismissExact.any { k -> label.equals(k, ignoreCase = true) }
        }
        val reason = if (positive != null && positive.index == target?.index) "点击允许/同意按钮" else "关闭弹窗"
        return target?.let { tapIntent(it, reason) }
    }

    private fun handleAd(snapshot: ScreenSnapshot): AgentIntent? {
        val skip = snapshot.elements.firstOrNull {
            (it.effectiveLabel() ?: "").contains("跳过")
        } ?: return null
        return tapIntent(skip, "跳过倒计时广告")
    }

    private fun handleError(snapshot: ScreenSnapshot): AgentIntent? {
        val retry = snapshot.elements.firstOrNull {
            (it.effectiveLabel() ?: "").contains("重试")
        }
        return retry?.let { tapIntent(it, "点击重试") }
            ?: AgentIntent(intent = IntentType.PRESS, key = "BACK", reasoning = "异常页，尝试返回")
    }

    /** 把命中的元素构造成一个"点击"意图（本地已经定位到控件，用最精确的 by 方式描述） */
    private fun tapIntent(elem: UiElement, reason: String): AgentIntent? {
        val target = when {
            !elem.semanticId.isNullOrBlank() -> AgentIntentTarget(by = "id", value = elem.semanticId!!)
            !elem.viewId.isNullOrBlank() -> AgentIntentTarget(by = "id", value = elem.viewId!!)
            !(elem.effectiveLabel() ?: "").isBlank() -> AgentIntentTarget(by = "text", value = elem.effectiveLabel()!!)
            // 无 id 也无文字：本地无法精确定位，交还云端做视觉定位
            else -> return null
        }
        return AgentIntent(intent = IntentType.TAP, target = target, reasoning = reason)
    }
}