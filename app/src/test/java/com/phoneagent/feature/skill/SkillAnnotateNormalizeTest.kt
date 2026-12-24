package com.phoneagent.feature.skill

import com.phoneagent.domain.model.AgentIntent
import com.phoneagent.domain.model.AgentIntentTarget
import com.phoneagent.domain.model.IntentType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「屏幕标注」（annotate）技能归一化的回归用例：
 * 1. 技能目录里有 skill_annotate（名称「屏幕标注」）；
 * 2. 技能参数写法（args）与扁平字段写法都能拿到 target/shape/text/duration_ms；
 * 3. 形状默认 circle。
 */
class SkillAnnotateNormalizeTest {

    private fun registry() = SkillRegistry(SkillCatalog.builtins())

    @Test
    fun annotate_内置技能可见() {
        val skill = registry().byId("skill_annotate")
        assertNotNull("应派生内置技能 skill_annotate", skill)
        assertEquals("屏幕标注", skill!!.name)
        assertEquals(IntentType.ANNOTATE, skill.legacyIntent)
    }

    @Test
    fun annotate_技能args写法_参数全部回填() {
        val intent = AgentIntent(
            intent = "skill_annotate",
            args = mapOf(
                "target" to "确认按钮",
                "shape" to "arrow",
                "text" to "点这里",
                "duration_ms" to "4000",
            ),
        )
        val r = SkillCompat.normalize(intent, registry())
        assertTrue("应归一化为标准意图：$r", r is SkillCompat.Normalized.Intent)
        val out = (r as SkillCompat.Normalized.Intent).intent
        assertEquals(IntentType.ANNOTATE, out.intent)
        assertEquals(AgentIntentTarget(by = "text", value = "确认按钮"), out.target)
        assertEquals("arrow", out.shape)
        assertEquals("点这里", out.text)
        assertEquals(4000L, out.durationMs)
    }

    @Test
    fun annotate_扁平字段写法_原样保留() {
        val intent = AgentIntent(
            intent = IntentType.ANNOTATE,
            target = AgentIntentTarget(by = "id", value = "ctl_3"),
            shape = "circle",
            text = "先点这个",
        )
        val r = SkillCompat.normalize(intent, registry())
        val out = (r as SkillCompat.Normalized.Intent).intent
        assertEquals(IntentType.ANNOTATE, out.intent)
        assertEquals("ctl_3", out.target?.value)
        assertEquals("circle", out.shape)
        assertEquals("先点这个", out.text)
    }
}
