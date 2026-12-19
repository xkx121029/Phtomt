package com.phoneagent.core.ai

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 模型职责：一个职责最终落到「某个端点上的某个模型」。
 *
 * 旧版本把主 / 视觉 / 思考 / 语音四组配置分别存成扁平字段（地址 + Key + 模型名），
 * 与端点表、模型库形成双轨。现在职责只记「指哪个端点上的哪个模型」，
 * 地址与 Key 一律由端点提供，不再重复存储。
 */
enum class ModelRole(val key: String, val label: String) {
    MAIN("main", "主模型"),
    VISION("vision", "视觉模型"),
    REASON("reason", "思考模型"),
    ASR("asr", "语音识别"),
    ;

    companion object {
        /** 脏数据 / 未知职责一律返回 null，由调用方决定回落 */
        fun fromKey(key: String?): ModelRole? = entries.firstOrNull { it.key == key?.trim() }
    }
}

/**
 * 职责分配：端点 id + 模型名。
 *
 * [endpointId] 为空表示该职责未分配（或用户显式清空了地址）；
 * [model] 为空表示未指定模型。两者都非空才算 [configured]。
 */
@Serializable
data class ModelAssignment(
    val endpointId: String = "",
    val model: String = "",
) {
    val configured: Boolean get() = endpointId.isNotBlank() && model.isNotBlank()

    companion object {
        val EMPTY = ModelAssignment()
    }
}

/**
 * 模型配置的唯一真源：端点表 + 模型库 + 职责分配。
 *
 * 落盘只写这一份 JSON（见 [ModelConfigCodec]）；设置页与引擎读到的扁平字段
 * （apiBaseUrl / apiKey / model / vision* / reason* / asr*）全部由它派生，
 * 因此「改端点 Key 不同步到职责槽」「删端点留下孤儿槽」这类双轨漂移不会再出现。
 */
@Serializable
data class ModelConfig(
    val endpoints: List<Endpoint> = emptyList(),
    val catalog: List<CatalogModel> = emptyList(),
    /** role.key → 分配；缺失表示该职责从未配置过（读取时回落默认值） */
    val assignments: Map<String, ModelAssignment> = emptyMap(),
) {
    fun assignmentOf(role: ModelRole): ModelAssignment =
        assignments[role.key] ?: ModelAssignment.EMPTY

    /** 该职责是否被显式配置过（哪怕地址为空，也算「用户动过」） */
    fun hasAssignment(role: ModelRole): Boolean = assignments.containsKey(role.key)

    fun endpointOf(role: ModelRole): Endpoint? {
        val id = assignmentOf(role).endpointId
        return if (id.isBlank()) null else endpoints.firstOrNull { it.id == id }
    }

    fun modelOf(role: ModelRole): String = assignmentOf(role).model

    fun baseUrlOf(role: ModelRole): String = endpointOf(role)?.baseUrl.orEmpty()

    fun apiKeyOf(role: ModelRole): String = endpointOf(role)?.apiKey.orEmpty()

    fun withModel(role: ModelRole, model: String): ModelConfig =
        copy(assignments = assignments + (role.key to assignmentOf(role).copy(model = model)))

    fun withEndpointId(role: ModelRole, endpointId: String): ModelConfig =
        copy(assignments = assignments + (role.key to assignmentOf(role).copy(endpointId = endpointId)))

    /** 端点被删除时，连带清掉指向它的职责分配与模型条目 */
    fun withoutEndpoint(endpointId: String): ModelConfig = copy(
        endpoints = endpoints.filterNot { it.id == endpointId },
        catalog = catalog.filterNot { it.endpointId == endpointId },
        assignments = assignments.filterValues { it.endpointId != endpointId },
    )

    /**
     * 归一化：端点按 id 去重、模型条目只留指向现存端点的、职责分配只留指向现存端点的。
     *
     * 空 endpointId 的分配要保留：它代表「用户显式清空了地址」，
     * 丢掉会让读取侧回落默认值，把用户清空的地址又变回来。
     */
    fun normalized(): ModelConfig {
        val eps = endpoints
            .mapNotNull { ep ->
                val id = ModelCatalogCodec.endpointId(ep.baseUrl)
                if (id.isBlank()) null else ep.copy(id = id, baseUrl = ep.baseUrl.trim())
            }
            .distinctBy { it.id }
        val liveIds = eps.map { it.id }.toSet()
        val models = catalog
            .map { it.copy(endpointId = ModelCatalogCodec.endpointId(it.endpointId), name = it.name.trim()) }
            .filter { it.endpointId in liveIds && it.name.isNotBlank() }
            .distinctBy { it.endpointId to it.name }
        val assigns = assignments
            .mapValues { (_, a) ->
                a.copy(endpointId = ModelCatalogCodec.endpointId(a.endpointId), model = a.model.trim())
            }
            .filterValues { it.endpointId.isBlank() || it.endpointId in liveIds }
        return ModelConfig(endpoints = eps, catalog = models, assignments = assigns)
    }
}

/**
 * [ModelConfig] 的编解码与旧配置迁移。
 *
 * 与 [ModelCatalogCodec] 的分工：后者只管「端点 + 模型」两张表的历史格式，
 * 这里负责把两张表与职责分配合成一份完整配置，并承接旧扁平字段的一次性迁移。
 */
object ModelConfigCodec {

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
    }

    private val configSerializer = ModelConfig.serializer()

    fun encode(config: ModelConfig): String = json.encodeToString(configSerializer, config)

    /** 坏数据（空串 / 历史格式 / 手工改坏）返回 null，由调用方回落到迁移或默认值 */
    fun decode(raw: String): ModelConfig? =
        if (raw.isBlank()) null
        else runCatching { json.decodeFromString(configSerializer, raw) }.getOrNull()

    /**
     * 旧扁平配置 → [ModelConfig]。**纯函数、不写回**。
     *
     * 四组槽位按归一化 URL 分组成端点；视觉 / 思考槽的地址或 Key 为空时回退主槽，
     * 与引擎 visionConfig / reasoningConfig 的取值一致；语音槽没有回退（它本来就是独立端点）。
     * 每个槽位都会写一条分配记录（哪怕地址为空），这样「用户显式清空」不会被读取侧回落成默认值。
     */
    @Suppress("LongParameterList")
    fun migrateFromLegacy(
        apiBaseUrl: String,
        apiKey: String,
        model: String,
        visionBaseUrl: String,
        visionApiKey: String,
        visionModel: String,
        reasonBaseUrl: String,
        reasonApiKey: String,
        reasonModel: String,
        asrBaseUrl: String = "",
        asrApiKey: String = "",
        asrModel: String = "",
        /** 旧版本已落盘的端点表（Key 已解密）；升级时带上，避免模型库整库丢失 */
        legacyEndpoints: List<Endpoint> = emptyList(),
        /** 旧版本已落盘的模型库（含能力徽章）；升级时带上 */
        legacyCatalog: List<CatalogModel> = emptyList(),
    ): ModelConfig {
        val mainUrl = apiBaseUrl.trim()
        val mainKey = apiKey.trim()
        val endpoints = LinkedHashMap<String, Endpoint>()
        val models = LinkedHashMap<String, CatalogModel>()
        val assignments = LinkedHashMap<String, ModelAssignment>()

        // 先铺旧端点表与模型库：槽位只补缺，不覆盖已探测出的能力徽章
        legacyEndpoints.forEach { ep ->
            val id = ModelCatalogCodec.endpointId(ep.baseUrl)
            if (id.isNotBlank()) endpoints.putIfAbsent(id, ep.copy(id = id))
        }
        legacyCatalog.forEach { m ->
            if (m.endpointId.isNotBlank() && m.name.isNotBlank()) {
                models.putIfAbsent("${m.endpointId}/${m.name}", m)
            }
        }

        fun slot(role: ModelRole, url: String, key: String, name: String, fallbackUrl: String, fallbackKey: String) {
            val effectiveUrl = url.trim().ifBlank { fallbackUrl }
            val effectiveKey = key.trim().ifBlank { fallbackKey }
            val id = ModelCatalogCodec.endpointId(effectiveUrl)
            val trimmed = name.trim()
            if (id.isNotBlank()) {
                // 扁平槽的 Key 是引擎真正用过的值，优先于端点表里的旧副本；
                // 协议 / 引导解码只存在端点表里，原样保留
                val existing = endpoints[id]
                endpoints[id] = Endpoint(
                    id = id,
                    baseUrl = effectiveUrl,
                    apiKey = effectiveKey.ifBlank { existing?.apiKey ?: "" },
                    protocol = existing?.protocol ?: "openai",
                    guidedDecoding = existing?.guidedDecoding ?: "OFF",
                )
                if (trimmed.isNotBlank()) {
                    models.putIfAbsent("$id/$trimmed", CatalogModel(endpointId = id, name = trimmed))
                }
            }
            assignments[role.key] = ModelAssignment(endpointId = id, model = trimmed)
        }

        // 主槽不回退：用户显式清空地址时保持空，读取侧才知道「没配」而不是「用默认」
        slot(ModelRole.MAIN, mainUrl, mainKey, model, fallbackUrl = "", fallbackKey = "")
        // 视觉 / 思考槽沿用引擎口径：地址或 Key 为空时回退主槽
        slot(
            ModelRole.VISION, visionBaseUrl, visionApiKey, visionModel,
            fallbackUrl = mainUrl, fallbackKey = mainKey,
        )
        slot(
            ModelRole.REASON, reasonBaseUrl, reasonApiKey, reasonModel,
            fallbackUrl = mainUrl, fallbackKey = mainKey,
        )
        // 语音槽独立：地址为空即未配置，不回退主槽
        slot(ModelRole.ASR, asrBaseUrl, asrApiKey, asrModel, fallbackUrl = "", fallbackKey = "")

        return ModelConfig(
            endpoints = endpoints.values.toList(),
            catalog = models.values.toList(),
            assignments = assignments,
        )
    }
}
