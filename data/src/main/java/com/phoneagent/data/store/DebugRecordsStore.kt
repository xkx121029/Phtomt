package com.phoneagent.data.store

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.phoneagent.domain.model.AgentAction
import com.phoneagent.domain.model.AgentLog
import com.phoneagent.domain.model.ConversationMessage
import com.phoneagent.domain.model.StepRecord
import com.phoneagent.device.vision.StepTiming
import com.phoneagent.device.vision.StepTrace
import com.phoneagent.domain.model.TaskPlan
import com.phoneagent.engine.MemoryEvent
import com.phoneagent.engine.TaskSession
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 调试记录的本地持久化。这些调试数据原本全部是 AgentEngine 的内存 StateFlow，重启即丢。
 * 本类将日志 / 步骤轨迹 / 执行历史 / 对话写入 app 内部目录，AgentEngine 启动时回载，实现"调试记录持久化"。
 *
 * 截图为降内存与磁盘体积统一压缩为小尺寸缩略图落盘；[thumb] 也被 AgentEngine 用于入内存前缩放，
 * 缓解整幅全分辨率截图长期驻留导致的内存溢出闪退。
 */
object DebugRecordsStore {

    private const val DIR_NAME = "hpa_debug_hist"
    private const val BUNDLE_FILE = "records.json"
    /** 缩略图最大宽度（px）：Debug 页复显同一份数据，显著降低单步截图占用 */
    const val THUMB_MAX_WIDTH = 360

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Serializable
    data class LeanLog(
        val timestamp: Long, val level: String, val message: String, val detail: String?,
        val taskId: Long, val taskName: String?,
    )

    @Serializable
    data class LeanTrace(
        val taskId: Long, val taskName: String?, val step: Int,
        val sentText: String, val receivedText: String,
        val promptTokens: Int, val completionTokens: Int, val totalTokens: Int, val latencyMs: Long,
        val visionSource: String, val visionModel: String, val visionDescription: String, val thinking: Boolean,
        val shotFile: String?,
    )

    @Serializable
    data class LeanStepRecord(
        val step: Int, val action: AgentAction?, val sendResult: String, val verificationResult: String,
        val beforeFingerprint: String, val afterFingerprint: String, val durationMs: Long, val isConfirmed: Boolean,
        // 任务归属：旧存档没有这两个字段，给默认值保证向下兼容（旧记录的 -1 会被归到「无归属」）
        val taskId: Long = -1, val taskName: String? = null,
    )

    /** 单步性能埋点（P0 仪表）的落盘形态；旧存档没有该字段，用默认值兼容 */
    @Serializable
    data class LeanTiming(
        val taskId: Long = -1, val taskName: String? = null, val step: Int = 0,
        val observeMs: Long = 0, val captureMs: Long = 0, val preprocessMs: Long = 0,
        val decisionMs: Long = 0, val firstTokenMs: Long = -1,
        val translateMs: Long = 0, val executeMs: Long = 0, val settleMs: Long = 0,
        val totalMs: Long = 0, val retryCount: Int = 0, val localDecision: Boolean = false,
        val visionSource: String = "", val retryReason: String = "", val parseFailed: Boolean = false,
        val settleUnstable: Boolean = false,
    )

    @Serializable
    data class LeanMessage(val role: String, val content: String, val timestamp: Long, val hasImage: Boolean)

    @Serializable
    data class LeanMemoryEvent(
        val id: Long, val content: String, val category: String,
        val updated: Boolean, val runKey: String, val step: Int,
        val createdAt: Long = 0L,
    )

    /** 任务会话归档的落盘形态（Agent 页侧边栏的历史任务要跨重启保留） */
    @Serializable
    data class LeanSession(
        val taskId: Long, val title: String, val startedAt: Long, val endedAt: Long,
        val status: String, val summary: String, val steps: Int, val okSteps: Int,
        /** 已批准计划的 JSON 原文；空串表示该任务没有计划（如从队列直接执行） */
        val planJson: String = "",
        val memoryEvents: List<LeanMemoryEvent> = emptyList(),
    )

    @Serializable
    data class Bundle(
        val logs: List<LeanLog> = emptyList(),
        val traces: List<LeanTrace> = emptyList(),
        val history: List<LeanStepRecord> = emptyList(),
        val conversation: List<LeanMessage> = emptyList(),
        // 旧存档没有该字段，给默认值保证向下兼容
        val sessions: List<LeanSession> = emptyList(),
        // P0 仪表：单步耗时结构化记录（旧存档没有该字段，给默认值保证向下兼容）
        val timings: List<LeanTiming> = emptyList(),
    )

    /** 回载结果，供 AgentEngine 一次性写回内存 StateFlow */
    data class Persisted(
        val logs: List<AgentLog>,
        val traces: List<StepTrace>,
        val history: List<StepRecord>,
        val conversation: List<ConversationMessage>,
        val sessions: List<TaskSession>,
        val timings: List<StepTiming> = emptyList(),
    )

    private fun dir(ctx: Context): File = File(ctx.filesDir, DIR_NAME).apply { mkdirs() }

    /** 等比缩放到宽度不超过 [maxWidth] 的【新】缩略图；不回收原图（原图可能仍被其它引用持有）。
     *  原图已较小或为 null / 已回收时原样返回，避免无谓拷贝与重复回收。 */
    fun thumb(src: Bitmap?, maxWidth: Int = THUMB_MAX_WIDTH): Bitmap? {
        if (src == null || src.isRecycled) return null
        if (src.width <= maxWidth) return src
        val scale = maxWidth.toFloat() / src.width
        return Bitmap.createScaledBitmap(src, maxWidth, (src.height * scale).toInt().coerceAtLeast(1), true)
    }

    @Synchronized
    fun save(
        ctx: Context,
        logs: List<AgentLog>,
        traces: List<StepTrace>,
        history: List<StepRecord>,
        conversation: List<ConversationMessage>,
        sessions: List<TaskSession> = emptyList(),
        timings: List<StepTiming> = emptyList(),
    ) {
        runCatching {
            val dir = dir(ctx)
            // 本次保存的代际标识：截图文件名带上它，新图与旧存档引用的旧图不会互相覆盖。
            // 配合「先写完全部新文件、再原子替换 records.json、最后才清理旧图」，
            // 中途失败（磁盘满/进程被杀）时上一次的存档仍然完整可用。
            val gen = System.nanoTime()
            val keep = mutableSetOf<String>()
            val leanTraces = traces.mapIndexed { i, t ->
                var shotFile: String? = null
                if (t.screenshot != null) {
                    val thumb = thumb(t.screenshot) ?: t.screenshot
                    // 实际按 JPEG 压缩，扩展名跟着改成 .jpg，别再骗系统按 PNG 解
                    val file = File(dir, "shot_${gen}_$i.jpg")
                    file.outputStream().use { thumb.compress(Bitmap.CompressFormat.JPEG, 85, it) }
                    shotFile = file.name
                    keep += file.name
                }
                LeanTrace(
                    t.taskId, t.taskName, t.step, t.sentText, t.receivedText,
                    t.promptTokens, t.completionTokens, t.totalTokens, t.latencyMs,
                    t.visionSource, t.visionModel, t.visionDescription, t.thinking, shotFile,
                )
            }
            val bundle = Bundle(
                logs = logs.map { LeanLog(it.timestamp, it.level.name, it.message, it.detail, it.taskId, it.taskName) },
                traces = leanTraces,
                history = history.map {
                    LeanStepRecord(
                        it.step, it.action, it.sendResult, it.verificationResult,
                        it.beforeFingerprint, it.afterFingerprint, it.durationMs, it.isConfirmed,
                        it.taskId, it.taskName,
                    )
                },
                conversation = conversation.map { LeanMessage(it.role, it.content, it.timestamp, it.hasImage) },
                sessions = sessions.map { s ->
                    LeanSession(
                        taskId = s.taskId, title = s.title, startedAt = s.startedAt, endedAt = s.endedAt,
                        status = s.status.name, summary = s.summary, steps = s.steps, okSteps = s.okSteps,
                        // 计划本身是结构化数据，这里原样存 JSON 文本，回载时再解回来
                        planJson = s.plan?.let { runCatching { json.encodeToString(TaskPlan.serializer(), it) }.getOrNull() }.orEmpty(),
                        memoryEvents = s.memoryEvents.map {
                            LeanMemoryEvent(it.id, it.content, it.category, it.updated, it.runKey, it.step, it.createdAt)
                        },
                    )
                },
                timings = timings.map { t ->
                    LeanTiming(
                        t.taskId, t.taskName, t.step, t.observeMs, t.captureMs, t.preprocessMs,
                        t.decisionMs, t.firstTokenMs, t.translateMs, t.executeMs, t.settleMs,
                        t.totalMs, t.retryCount, t.localDecision, t.visionSource,
                        t.retryReason, t.parseFailed, t.settleUnstable,
                    )
                },
            )
            // 原子替换：先写临时文件再 rename。写到一半被杀（进程/断电）时，
            // 旧存档仍在原位，不会留下半个读不回来的 records.json
            val target = File(dir, BUNDLE_FILE)
            val tmp = File(dir, "$BUNDLE_FILE.tmp")
            tmp.writeText(json.encodeToString(Bundle.serializer(), bundle))
            if (!tmp.renameTo(target)) {
                // rename 失败（极端文件系统差异）时退回覆盖写，语义不变
                target.writeText(json.encodeToString(Bundle.serializer(), bundle))
                tmp.delete()
            }
            // records.json 已经指向新图，现在才可以删旧代截图（含旧版无代际的 shot_N.jpg/.png）。
            // 反过来的「先删后写」在中途失败时会让旧存档引用的图片全部消失。
            pruneShotFiles(dir, keep)
        }
    }

    /**
     * 清理不再被当前存档引用的截图文件。
     *
     * 抽成 internal 是为了能在 JVM 单测里验证（Bitmap 在本地单测中不可用，没法走完整 [save]）。
     */
    internal fun pruneShotFiles(dir: File, keep: Set<String>) {
        dir.listFiles { f ->
            f.isFile && (f.name.endsWith(".jpg") || f.name.endsWith(".png")) && f.name !in keep
        }?.forEach { runCatching { it.delete() } }
    }

    @Synchronized
    fun load(ctx: Context): Persisted? = runCatching {
        val dir = dir(ctx)
        val file = File(dir, BUNDLE_FILE)
        if (!file.exists()) return null
        // 分三段打点：读文件 / 解析 JSON / 解码缩略图。存档随使用时长增长，
        // 需要知道时间花在哪一段，才知道该不该把截图解码再往后挪。
        val raw = com.phoneagent.core.perf.StartupTrace.span("读取 records.json") { file.readText() }
        val bundle = com.phoneagent.core.perf.StartupTrace.span("解析 records.json") {
            json.decodeFromString(Bundle.serializer(), raw)
        }
        val traces = com.phoneagent.core.perf.StartupTrace.span("解码 ${bundle.traces.size} 张缩略图") {
            bundle.traces.map { t ->
                val shot = t.shotFile?.let { name -> BitmapFactory.decodeFile(File(dir, name).absolutePath) }
                StepTrace(
                    taskId = t.taskId, taskName = t.taskName, step = t.step,
                    sentText = t.sentText, receivedText = t.receivedText,
                    promptTokens = t.promptTokens, completionTokens = t.completionTokens, totalTokens = t.totalTokens,
                    latencyMs = t.latencyMs, visionSource = t.visionSource, visionModel = t.visionModel,
                    visionDescription = t.visionDescription, thinking = t.thinking, screenshot = shot,
                )
            }
        }
        Persisted(
            logs = bundle.logs.map {
                // 枚举名认不出来（改过枚举/旧存档）时退回 INFO，不让一条旧日志崩掉整个回载
                val level = runCatching { AgentLog.Level.valueOf(it.level) }
                    .getOrDefault(AgentLog.Level.INFO)
                AgentLog(it.timestamp, level, it.message, it.detail, it.taskId, it.taskName)
            },
            traces = traces,
            history = bundle.history.map {
                StepRecord(
                    it.step, it.taskId, it.taskName, it.action, it.sendResult, it.verificationResult,
                    it.beforeFingerprint, it.afterFingerprint, it.durationMs, it.isConfirmed,
                )
            },
            conversation = bundle.conversation.map { ConversationMessage(it.role, it.content, it.timestamp, it.hasImage) },
            sessions = bundle.sessions.map { s ->
                TaskSession(
                    taskId = s.taskId, title = s.title, startedAt = s.startedAt, endedAt = s.endedAt,
                    // 状态名认不出来（改过枚举）时退回「已结束」，不让旧存档直接崩掉侧边栏
                    status = runCatching { TaskSession.Status.valueOf(s.status) }
                        .getOrDefault(TaskSession.Status.ABORTED),
                    summary = s.summary, steps = s.steps, okSteps = s.okSteps,
                    plan = s.planJson.takeIf { it.isNotBlank() }
                        ?.let { runCatching { json.decodeFromString(TaskPlan.serializer(), it) }.getOrNull() },
                    memoryEvents = s.memoryEvents.map {
                        MemoryEvent(it.id, it.content, it.category, it.updated, it.runKey, it.step, it.createdAt)
                    },
                )
            },
            timings = bundle.timings.map { t ->
                StepTiming(
                    t.taskId, t.taskName, t.step, t.observeMs, t.captureMs, t.preprocessMs,
                    t.decisionMs, t.firstTokenMs, t.translateMs, t.executeMs, t.settleMs,
                    t.totalMs, t.retryCount, t.localDecision, t.visionSource,
                    t.retryReason, t.parseFailed, t.settleUnstable,
                )
            },
        )
    }.getOrNull()

    /** 清空持久化目录（配合调试页"清空"按钮，避免重启后旧记录又被回载） */
    @Synchronized
    fun clear(ctx: Context) {
        runCatching { dir(ctx).listFiles()?.forEach { it.delete() } }
    }
}