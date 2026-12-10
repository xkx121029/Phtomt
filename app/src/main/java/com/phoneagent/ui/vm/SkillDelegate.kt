package com.phoneagent.ui.vm

import com.phoneagent.feature.skill.Skill
import com.phoneagent.feature.skill.SkillRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 技能域：内置技能库。
 *
 * 协程全部跑在传进来的 [scope]（即 `viewModelScope`）。
 */
@Suppress("TooManyFunctions")
class SkillDelegate(
    private val skillRegistry: SkillRegistry,
    private val scope: CoroutineScope,
) {

    // ---- Skill 列表快照（UI 观察；每次变更后刷新） ----
    private val _skills = MutableStateFlow<List<Skill>>(skillRegistry.all())
    val skills: StateFlow<List<Skill>> = _skills.asStateFlow()

    fun skillAll(): List<Skill> = skillRegistry.all()

    internal fun refreshSkills() { _skills.value = skillRegistry.all() }

    /** 在新增时自动分配一个未占用的 id */
    fun nextSkillId(prefix: String = "skill_user"): String {
        var i = 1
        while (skillRegistry.byId("${prefix}_$i") != null) i++
        return "${prefix}_$i"
    }

    fun addSkill(skill: Skill) {
        scope.launch { skillRegistry.add(skill); refreshSkills() }
    }

    fun updateSkill(skill: Skill) {
        scope.launch { skillRegistry.edit(skill); refreshSkills() }
    }

    fun removeSkill(id: String) {
        scope.launch { skillRegistry.remove(id); refreshSkills() }
    }

    /**
     * 批量删除：解析与删除在 Default 线程执行（含持久化 IO），结果回主线程后再刷新快照。
     * @param onResult 主线程回调，参数为成功删除的数量
     */
    fun removeSkills(ids: Set<String>, onResult: (Int) -> Unit = {}) {
        scope.launch {
            val n = withContext(Dispatchers.Default) {
                skillRegistry.removeAll(ids)
            }
            refreshSkills()
            onResult(n)
        }
    }

    fun setSkillEnabled(id: String, enabled: Boolean) {
        scope.launch { skillRegistry.setEnabled(id, enabled); refreshSkills() }
    }

    /**
     * 导入技能清单（JSON 文本）：JSON 解析在 Default 线程执行，结果回主线程刷新快照。
     * @param onResult 主线程回调，参数为导入数量（解析失败按 0 处理，不抛到主线程）
     */
    fun importSkills(text: String, onResult: (Int) -> Unit = {}) {
        scope.launch {
            val imported = withContext(Dispatchers.Default) {
                runCatching { skillRegistry.importJson(text).imported }.getOrDefault(0)
            }
            refreshSkills()
            onResult(imported)
        }
    }

    fun exportSkills(): String = skillRegistry.exportJson()
}
