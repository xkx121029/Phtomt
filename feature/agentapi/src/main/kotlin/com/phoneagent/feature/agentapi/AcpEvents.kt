package com.phoneagent.feature.agentapi

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** 一条 ACP 事件：SSE 的 event 名 + JSON 载荷（载荷里的 type 与 event 名一致） */
data class AcpEvent(val eventName: String, val payload: JsonObject)

/**
 * 把 hub 的任务事件翻译成 ACP 0.2.0 事件。
 *
 * 任务事件 → ACP 事件：
 * - task.created → run.created
 * - task.in-progress / task.progress / task.cancelling → run.in-progress
 * - task.completed → message.created + message.completed + run.completed
 * - task.failed → run.failed
 * - task.cancelled → run.cancelled
 */
object AcpEvents {
    fun from(event: ControlEvent): List<AcpEvent> = when (event.type) {
        TaskHub.EVENT_CREATED -> listOf(runEvent("run.created", event.task))
        TaskHub.EVENT_IN_PROGRESS, TaskHub.EVENT_PROGRESS, TaskHub.EVENT_CANCELLING ->
            listOf(runEvent("run.in-progress", event.task))
        TaskHub.EVENT_COMPLETED -> completed(event.task)
        TaskHub.EVENT_FAILED -> listOf(runEvent("run.failed", event.task))
        TaskHub.EVENT_CANCELLED -> listOf(runEvent("run.cancelled", event.task))
        else -> emptyList()
    }

    private fun completed(task: ControlTask): List<AcpEvent> {
        val message = AcpModels.agentMessage(task)
        return listOf(
            AcpEvent(
                "message.created",
                buildJsonObject {
                    put("type", "message.created")
                    put("message", message)
                },
            ),
            AcpEvent(
                "message.completed",
                buildJsonObject {
                    put("type", "message.completed")
                    put("message", message)
                },
            ),
            runEvent("run.completed", task),
        )
    }

    private fun runEvent(name: String, task: ControlTask): AcpEvent =
        AcpEvent(
            name,
            buildJsonObject {
                put("type", name)
                put("run", AcpModels.run(task))
            },
        )
}
