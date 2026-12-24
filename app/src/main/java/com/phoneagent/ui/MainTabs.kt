package com.phoneagent.ui

import androidx.compose.ui.graphics.vector.ImageVector
import com.phoneagent.data.prefs.AgentSurface
import com.phoneagent.ui.icons.AppIcons

/**
 * 底部 Tab 的静态定义（Superagent 融合 Phase 5）。
 *
 * id 是跨进程持久化（AppSettings.tab_order / tab_visible）与页面路由的唯一键；
 * title 与图标只在这里决定，导航栏与设置页的选项卡管理共用这一份，改一处全站生效。
 * 图标一律取 [AppIcons] 间接层已有条目，不新引图标库。
 */
data class MainTabSpec(
    val id: String,
    val title: String,
    val icon: ImageVector,
)

object MainTabs {
    const val HOME = "home"
    const val CHAT = "chat"
    const val AGENT = "agent"
    /** 漫游模式：无终点持续运行，随时补充指令 / 提问 */
    const val ROAM = "roam"
    const val MEMORY = "memory"
    const val SETTINGS = "settings"

    /** 不可隐藏的 Tab：主页与设置是出口与入口，可见性开关在设置页禁用，这里再兜一层 */
    val pinned = setOf(HOME, SETTINGS)

    /**
     * 合并形态下并入 Agent 页的 Tab：对话不再单独占位，
     * 由 Agent 页按云端判定的意图自动选择「直接作答 / 操控执行」。
     */
    val mergedIntoAgent = setOf(CHAT)

    /** 全量 Tab 集（默认顺序，与 AppSettings.Settings 的默认值一致） */
    val all = listOf(
        MainTabSpec(HOME, "主页", AppIcons.Home),
        MainTabSpec(CHAT, "对话", AppIcons.Send),
        MainTabSpec(AGENT, "操控", AppIcons.Bolt),
        MainTabSpec(ROAM, "漫游模式", AppIcons.AutoAwesome),
        MainTabSpec(MEMORY, "记忆", AppIcons.Memory),
        MainTabSpec(SETTINGS, "设置", AppIcons.Settings),
    )

    private val byId = all.associateBy { it.id }

    fun specOf(id: String): MainTabSpec? = byId[id]
    fun titleOf(id: String): String = byId[id]?.title ?: id

    /**
     * 由持久化配置合成「可见 Tab 列表」——界面渲染只认这一份。
     *
     * 兜底修正四件事：
     * 1. 配置里出现脏 id / 缺了新 Tab → 用默认顺序补齐尾部；
     * 2. 钉住的 Tab（home/settings）被写成了隐藏 → 强制在场；
     * 3. 顺序串里重复的 id → 去重；
     * 4. 合并形态（[AgentSurface.UNIFIED]）→ 收掉对话 Tab，Agent 页改叫「Agent」
     *    （它现在是操控 + 对话的统一入口，还叫「操控」会误导）。
     *
     * @param surface 工作台形态；默认保持分开形态，调用方按设置显式传入
     */
    fun visibleTabs(
        order: List<String>,
        visible: List<String>,
        surface: String = AgentSurface.SPLIT,
    ): List<MainTabSpec> {
        val unified = AgentSurface.normalize(surface) == AgentSurface.UNIFIED
        val ordered = (order + all.map { it.id }).distinct().filter { byId.containsKey(it) }
        val visibleSet = visible.toSet()
        return ordered.mapNotNull { id ->
            val spec = specOf(id) ?: return@mapNotNull null
            // 老用户的持久化配置里没有新增的漫游 Tab：按默认可见处理，
            // 一旦用户在设置页调整过顺序（order 里出现 roam），隐藏选择就正常生效
            val newTabForExistingConfig = id == ROAM && id !in order
            when {
                // 合并形态：对话并入 Agent 页，不再单独出 Tab
                unified && id in mergedIntoAgent -> null
                // 可见性兜底：钉住的 Tab 强制在场
                id !in pinned && id !in visibleSet && !newTabForExistingConfig -> null
                unified && id == AGENT -> spec.copy(title = "助手")
                else -> spec
            }
        }
    }
}


