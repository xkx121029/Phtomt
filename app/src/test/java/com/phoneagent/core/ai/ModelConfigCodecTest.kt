package com.phoneagent.core.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 统一模型配置的编解码与旧配置迁移。
 *
 * 这组测试守的是「双轨漂移」这条老毛病：旧版本把主 / 视觉 / 思考 / 语音四组地址、Key、模型名
 * 分别存成扁平字段，与端点表、模型库各存一份；改端点 Key 不同步到职责槽，删端点留下孤儿槽。
 * 现在职责只记「指哪个端点上的哪个模型」，地址与 Key 一律由端点提供。
 */
class ModelConfigCodecTest {

    private val mainUrl = "https://open.bigmodel.cn/api/paas/v4"
    private val mainKey = "sk-main"
    private val mainModel = "glm-4.7-flash"

    @Test
    fun `编解码往返保留端点、模型库与职责分配`() {
        val config = ModelConfig(
            endpoints = listOf(
                Endpoint(id = ModelCatalogCodec.endpointId(mainUrl), baseUrl = mainUrl, apiKey = mainKey),
            ),
            catalog = listOf(
                CatalogModel(
                    endpointId = ModelCatalogCodec.endpointId(mainUrl),
                    name = mainModel,
                    vision = true,
                    tools = false,
                    jsonSchema = null,
                    note = "识图：HTTP 200",
                    probedAt = 1_766_000_000_000L,
                ),
            ),
            assignments = mapOf(
                ModelRole.MAIN.key to ModelAssignment(ModelCatalogCodec.endpointId(mainUrl), mainModel),
            ),
        )

        val decoded = ModelConfigCodec.decode(ModelConfigCodec.encode(config))
        assertNotNull("合法 JSON 必须能解回来", decoded)
        assertEquals(config, decoded)
    }

    @Test
    fun `坏数据解码返回 null，由调用方回落迁移或默认值`() {
        assertNull(ModelConfigCodec.decode(""))
        assertNull(ModelConfigCodec.decode("not-json"))
    }

    @Test
    fun `旧扁平配置迁移：四组槽位按地址分组成端点并写分配`() {
        val config = ModelConfigCodec.migrateFromLegacy(
            apiBaseUrl = mainUrl,
            apiKey = mainKey,
            model = mainModel,
            visionBaseUrl = "",
            visionApiKey = "",
            visionModel = "glm-4.6v-flash",
            reasonBaseUrl = "",
            reasonApiKey = "",
            reasonModel = "glm-4.7-flash",
            asrBaseUrl = "https://api.siliconflow.cn/v1",
            asrApiKey = "sk-asr",
            asrModel = "FunAudioLLM/SenseVoiceSmall",
        )

        val mainId = ModelCatalogCodec.endpointId(mainUrl)
        val asrId = ModelCatalogCodec.endpointId("https://api.siliconflow.cn/v1")

        // 视觉 / 思考槽地址为空 → 回退主槽（与引擎 visionConfig / reasoningConfig 口径一致）
        assertEquals(mainId, config.assignmentOf(ModelRole.MAIN).endpointId)
        assertEquals(mainId, config.assignmentOf(ModelRole.VISION).endpointId)
        assertEquals(mainId, config.assignmentOf(ModelRole.REASON).endpointId)
        assertEquals(mainModel, config.modelOf(ModelRole.MAIN))
        assertEquals("glm-4.6v-flash", config.modelOf(ModelRole.VISION))
        assertEquals("glm-4.7-flash", config.modelOf(ModelRole.REASON))

        // 语音槽独立，不回退主槽
        assertEquals(asrId, config.assignmentOf(ModelRole.ASR).endpointId)
        assertEquals("FunAudioLLM/SenseVoiceSmall", config.modelOf(ModelRole.ASR))
        assertEquals("sk-asr", config.apiKeyOf(ModelRole.ASR))

        // 端点按归一化 URL 去重：主 / 视觉 / 思考共用一个端点，语音单独一个
        assertEquals(2, config.endpoints.size)
        assertEquals(mainKey, config.apiKeyOf(ModelRole.MAIN))
        assertEquals(mainKey, config.apiKeyOf(ModelRole.VISION))
    }

    @Test
    fun `迁移保留旧端点表与模型库的能力徽章`() {
        val mainId = ModelCatalogCodec.endpointId(mainUrl)
        // 端点表里的 Key 是旧副本（stale）：扁平槽的 Key 才是引擎真正用过的值，必须优先
        val legacyEndpoints = listOf(Endpoint(id = mainId, baseUrl = mainUrl, apiKey = "sk-stale"))
        val legacyCatalog = listOf(
            CatalogModel(endpointId = mainId, name = mainModel, vision = true, tools = true, jsonSchema = false),
        )

        val config = ModelConfigCodec.migrateFromLegacy(
            apiBaseUrl = mainUrl,
            apiKey = mainKey,
            model = mainModel,
            visionBaseUrl = "",
            visionApiKey = "",
            visionModel = "",
            reasonBaseUrl = "",
            reasonApiKey = "",
            reasonModel = "",
            legacyEndpoints = legacyEndpoints,
            legacyCatalog = legacyCatalog,
        )

        val migrated = config.catalog.firstOrNull { it.name == mainModel }
        assertNotNull("旧模型库必须带过来，否则能力徽章整库丢失", migrated)
        assertEquals(true, migrated!!.vision)
        assertEquals(true, migrated.tools)
        assertEquals(false, migrated.jsonSchema)
        assertEquals("扁平槽的 Key 必须覆盖端点表里的旧副本", mainKey, config.apiKeyOf(ModelRole.MAIN))
    }

    @Test
    fun `归一化清掉孤儿模型与孤儿分配，但保留显式清空的分配`() {
        val mainId = ModelCatalogCodec.endpointId(mainUrl)
        val config = ModelConfig(
            endpoints = listOf(Endpoint(id = mainId, baseUrl = mainUrl, apiKey = mainKey)),
            catalog = listOf(
                CatalogModel(endpointId = mainId, name = mainModel),
                CatalogModel(endpointId = "gone", name = "orphan"),
            ),
            assignments = mapOf(
                ModelRole.MAIN.key to ModelAssignment(mainId, mainModel),
                ModelRole.VISION.key to ModelAssignment("gone", "orphan"),
                // 用户显式清空地址：分配存在但 endpointId 为空，必须保留
                ModelRole.REASON.key to ModelAssignment("", "glm-4.7-flash"),
            ),
        )

        val normalized = config.normalized()
        assertEquals(1, normalized.endpoints.size)
        assertEquals(1, normalized.catalog.size)
        assertTrue(normalized.hasAssignment(ModelRole.MAIN))
        assertFalse("指向已删端点的分配要清掉", normalized.hasAssignment(ModelRole.VISION))
        assertTrue("显式清空的分配要保留", normalized.hasAssignment(ModelRole.REASON))
        assertEquals("", normalized.baseUrlOf(ModelRole.REASON))
    }

    @Test
    fun `删除端点连带清掉模型条目与职责分配`() {
        val mainId = ModelCatalogCodec.endpointId(mainUrl)
        val config = ModelConfig(
            endpoints = listOf(Endpoint(id = mainId, baseUrl = mainUrl, apiKey = mainKey)),
            catalog = listOf(CatalogModel(endpointId = mainId, name = mainModel)),
            assignments = mapOf(ModelRole.MAIN.key to ModelAssignment(mainId, mainModel)),
        )

        val removed = config.withoutEndpoint(mainId)
        assertTrue(removed.endpoints.isEmpty())
        assertTrue(removed.catalog.isEmpty())
        assertFalse(removed.hasAssignment(ModelRole.MAIN))
    }
}
