package com.phoneagent.engine.runtime

import com.phoneagent.engine.PromptLang
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * 漫游模式的会话级状态：没有终态目标，主循环不主动停止，用户指令随时插入。
 *
 * 设计要点：
 * - 它不是「另一种任务」，而是套在现有观察→决策→执行循环上的一层会话语义：
 *   [active] 决定步数上限是否放开、完成意图是否转成「回合汇报」、收尾是否按失败归档。
 * - [inbox] 是用户随时补充指令的唯一入口：输入栏在当前任务运行中不再排队新任务，
 *   而是把文本投进信箱，由主循环在下一步开头取出并注入对话上下文。这样用户指令
 *   不需要等当前任务结束就能生效，也不会开第二个执行协程破坏「同一时刻一个任务」。
 * - [turns] 统计已产出的漫游回合数（finish / give_up 在漫游下都算一回合，不是结束）。
 */
internal class RoamController {
    @Volatile
    var active: Boolean = false
        private set

    private val inbox = ConcurrentLinkedQueue<String>()
    private val turns = AtomicInteger(0)

    val turnCount: Int get() = turns.get()

    /** 开始漫游：清掉上一次漫游残留的指令与回合计数 */
    fun begin() {
        turns.set(0)
        inbox.clear()
        active = true
    }

    /** 结束漫游：只由用户主动结束（停止键 / 结束漫游）触发 */
    fun end() {
        active = false
        inbox.clear()
    }

    /** 用户随时投一条指令；非漫游态直接丢弃，避免停止后残留指令串进下一任务 */
    fun submit(text: String): Boolean {
        val trimmed = text.trim()
        if (!active || trimmed.isEmpty()) return false
        inbox.add(trimmed)
        return true
    }

    /** 取出当前 accumulation 的全部用户指令（主循环下一步开头调用） */
    fun drain(): List<String> {
        if (inbox.isEmpty()) return emptyList()
        val result = mutableListOf<String>()
        while (true) result.add(inbox.poll() ?: break)
        return result
    }

    /** 一回合产出（finish / give_up）后计数，界面据此显示「已产出 N 轮」 */
    fun markTurn() = turns.incrementAndGet()

    /**
     * 漫游行为约定（系统提示，随任务系统提示一起注入一次）。
     *
     * 与任务模式的根本差别：finish 不再意味着"会话结束"，而是"本回合告一段落"。
     * 必须明确告诉模型不要因为完成就退出循环，否则它会反复输出 finish 而被拦截。
     */
    fun systemPrompt(lang: PromptLang): String = if (lang == PromptLang.CN) {
        """
# 漫游模式（持续运行）
本次会话是漫游，不是一次性任务：没有"做完就结束"的终点。你要持续观察手机、持续做事、持续产出，直到用户明确说结束。

- 一段事情做完（例如发完一条消息、查完一个结果、整理完一页）时，用 say 向用户简要汇报这一段的结果与你的发现，然后继续找下一件值得做的事；不要把 finish 当作退出会话的开关。
- 如果当前路径走不通，换一条路径继续；确实无事可做时，用 say 告诉用户你看到什么、准备做什么，并主动提一个用户可能感兴趣的问题（随时可以提问），不要停下来等待。
- 用户会在运行中随时补充指令或提问。这些指令优先级最高，立即按新指令执行；提问则先用 say 回答，再继续漫游。
- 同一件事不要重复做（已经发过的消息不要重发、已经下过的单不要重下）；用"上一步结果"和页面当前状态判断什么已经做过。
- 不可逆操作（付款、删除、发送、提交等）仍需确认，不因漫游而放宽。
        """.trimIndent()
    } else {
        """
# Roam mode (continuous run)
This session is a roam, not a one-shot task: there is no finish line. Keep observing the phone, keep acting, keep producing until the user explicitly ends it.

- When one piece of work is done (a message sent, a result found, a page tidied), use say to briefly report that piece and what you noticed, then move on to the next worthwhile thing. Do NOT treat finish as a way to exit the session.
- If a path is blocked, take another route. If there is genuinely nothing to do, use say to describe what you see and what you plan to do next, and proactively ask the user a relevant question (you may ask at any time) — do not just stop and wait.
- The user can inject new instructions or questions at any time while you are running. New instructions have top priority: act on them immediately. For questions, answer with say first, then resume roaming.
- Never repeat what is already done (a sent message is not sent again, a placed order is not placed twice); judge from the last-step result and the current page.
- Irreversible actions (payment, deletion, sending, submission) still need confirmation — roaming does not relax that.
        """.trimIndent()
    }

    /** 每回合产出后回注给模型的推进语：明确"继续"而不是"结束" */
    fun nextTurnPrompt(lang: PromptLang, summary: String, blocked: Boolean): String {
        val head = if (lang == PromptLang.CN) {
            if (blocked) "本回合未能推进（$summary），换一条路径继续漫游。" else "本回合产出：$summary。继续漫游：做下一件有价值的事。"
        } else {
            if (blocked) "This turn made no progress ($summary). Take another route and keep roaming."
            else "Turn outcome: $summary. Keep roaming: move on to the next worthwhile thing."
        }
        return "$head\n${if (lang == PromptLang.CN) "不要结束会话；无事可做时用 say 汇报并提问。" else "Do not end the session; if nothing is left, report with say and ask a question."}"
    }
}
