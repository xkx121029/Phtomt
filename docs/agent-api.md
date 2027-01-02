# 手机控制 API 与 ACP（最小实现）

> 状态：最小可用版本（v1）。协议层在 `:feature:agentapi`（纯 Kotlin JVM 模块），
> Android 接线在 `:app` 的 `com.phoneagent.feature.agentapi`，桌面桥接在 `bridge/`。

外部脚本 / Tasker / 桌面客户端可以通过本机 HTTP 接口驱动 Happy Phone Agent 执行手机操控任务。
一套后端同时提供两种接口：

| 接口 | 前缀 | 用途 |
|---|---|---|
| 控制 API | `/v1/*` | 极简自定义接口：提交任务、查状态、取消、SSE 进度 |
| ACP | `/agents`、`/runs`、`/ping` | [Agent Communication Protocol 0.2.0](https://agentcommunicationprotocol.dev/spec/openapi) 的 REST 子集 |

## 1. 启用与鉴权

- 应用启动时由 `AgentApiHost.ensureStarted()` 自动启动（`PhoneAgentApp.onCreate`），**只监听 `127.0.0.1:8765`**。
- 首次启动生成 32 位十六进制 Bearer token，持久化在 `SharedPreferences("agent_api")` 的 `token` 键；
  启动日志（tag `AgentApiHost`）会打印 `http://127.0.0.1:8765  token=...`，可用 `adb logcat -s AgentApiHost` 查看。
- 除 `GET /health`、`GET /ping` 外，所有请求必须带下列任一请求头，否则返回 `401`：

```
Authorization: Bearer <token>
X-API-Key: <token>
```

- 手机端只绑回环，电脑访问需先做端口映射（USB 或无线调试均可）：

```bash
adb forward tcp:18765 tcp:8765
curl http://127.0.0.1:18765/health
```

## 2. 控制 API（`/v1/*`）

任务状态与控制 API / ACP 共用一套词汇：`created` / `in-progress` / `cancelling` / `cancelled` / `completed` / `failed`。
同一时刻只执行一个任务，其余在 hub 内排队（队列在应用内，取消排队任务会立即作废，不会落到引擎）。

### `GET /v1/status`

当前引擎与活动任务快照：

```json
{
  "ok": true,
  "service": "happy-phone-agent",
  "apiVersion": "v1",
  "activeTaskId": "…或 null",
  "running": true,
  "phase": "observing",
  "stepCount": 3,
  "message": "正在观察屏幕"
}
```

### `POST /v1/tasks`

提交任务。请求体：`{"prompt": "把微信消息全部标为已读"}`（可选 `sessionId` 字符串）。
返回 `201` + 任务快照：

```json
{
  "taskId": "6f1c…",
  "prompt": "把微信消息全部标为已读",
  "status": "created",
  "phase": "idle",
  "stepCount": 0,
  "message": "",
  "createdAt": 1798770000000
}
```

终态时快照会带 `output`（成功/取消摘要）或 `error`（失败原因）、`startedAt`、`finishedAt`。

### `GET /v1/tasks?limit=50`

最近任务列表：`{"tasks": [任务快照…]}`（`limit` 1–200，默认 50）。

### `GET /v1/tasks/{taskId}`

任务详情；不存在返回 `404 {"code":"not_found","message":"任务不存在：…"}`。

### `POST /v1/tasks/{taskId}/cancel`

取消任务，返回 `202` + 快照。执行中的任务先置 `cancelling` 并调用引擎停止，随后落 `cancelled`；
排队中的任务直接 `cancelled`。

### `GET /v1/tasks/{taskId}/events`

SSE（`text/event-stream`）事件流：先回放历史，再实时推送，任务进入终态后关闭连接。
支持 `?after=<seq>` 断点续读（`after` 已追平终态时立即关闭连接）。每条事件：

```
event: task.progress
data: {"seq":4,"taskId":"6f1c…","type":"task.progress","at":1798770001234,"task":{…}}
```

事件类型：`task.created`、`task.in-progress`、`task.progress`、`task.cancelling`、`task.completed`、
`task.failed`、`task.cancelled`。

### curl 示例

```bash
TOKEN=<手机端 token>
BASE=http://127.0.0.1:18765
H="Authorization: Bearer $TOKEN"

curl -s -H "$H" -H "Content-Type: application/json" \
  -d '{"prompt":"打开设置"}' $BASE/v1/tasks
curl -s -H "$H" $BASE/v1/tasks/<taskId>
curl -N -H "$H" $BASE/v1/tasks/<taskId>/events
curl -s -X POST -H "$H" $BASE/v1/tasks/<taskId>/cancel
```

## 3. ACP（Agent Communication Protocol 0.2.0 子集）

字段严格对齐官方 OpenAPI（Run / Message / MessagePart / AgentManifest / Error）。
Agent 名固定为 `phone-agent`，仅声明 `text/plain` 输入输出。

| 方法 | 路径 | 说明 | 状态码 |
|---|---|---|---|
| GET | `/ping` | 存活探针（免鉴权），返回 `{}` | 200 |
| GET | `/agents?limit=&offset=` | 列出 agent：`{"agents":[AgentManifest]}` | 200 |
| GET | `/agents/{name}` | agent manifest；未知 agent | 200 / 404 `not_found` |
| POST | `/runs` | 创建 run，`mode` = `sync`（默认）/ `async` / `stream` | 见下 |
| GET | `/runs/{run_id}` | run 状态（Run） | 200 / 404 |
| POST | `/runs/{run_id}/cancel` | 取消 run | 202 / 404 |
| GET | `/runs/{run_id}/events` | 事件列表：`{"events":[Event]}` | 200 / 404 |
| POST | `/runs/{run_id}` | resume（awaiting 暂停恢复） | 501（最小实现未覆盖） |

### `POST /runs`

请求体：

```json
{
  "agent_name": "phone-agent",
  "session_id": "可选，缺省生成 UUID",
  "mode": "sync",
  "input": [
    {"role": "user", "parts": [{"content_type": "text/plain", "content": "打开设置"}]}
  ]
}
```

- 校验失败返回 ACP 错误对象：`{"code":"invalid_input|not_found|server_error","message":"…"}`
  （未知 agent → 404 `not_found`；无文本 / mode 非法 → 400 `invalid_input`）。
- `mode=sync`：阻塞到终态，返回 `200` + 终态 Run（默认最多等 120s，超时返回当前快照，可凭 `run_id` 继续轮询）。
- `mode=async`：立即返回 `202` + Run，客户端轮询 `GET /runs/{run_id}`。
- `mode=stream`：返回 `200 text/event-stream`，依次推送 `run.created`、`run.in-progress`、
  `message.created`、`message.completed`、`run.completed`（失败为 `run.failed`，取消为 `run.cancelled`）后关闭。

Run 响应示例（终态）：

```json
{
  "agent_name": "phone-agent",
  "session_id": "…",
  "run_id": "…",
  "status": "completed",
  "output": [
    {"role": "agent", "parts": [{"content_type": "text/plain", "content": "已打开设置"}],
     "created_at": "2027-01-01T04:00:01Z", "completed_at": "2027-01-01T04:00:01Z"}
  ],
  "created_at": "2027-01-01T04:00:00Z",
  "finished_at": "2027-01-01T04:00:01Z"
}
```

失败时带 `"error": {"code":"server_error","message":"…"}`。

### 最小实现未覆盖

- `POST /runs/{run_id}`（await / resume 暂停恢复）→ 返回 501；
- threads / sessions 查询、离线 agent 发现、`text/plain` 以外的内容类型、鉴权发现（ACP 规范不含鉴权，本实现加了 Bearer token）。

## 4. 桌面桥接进程（`bridge/agent-bridge.mjs`）

零依赖 Node 18+ 进程，两种模式：

```bash
# 转发到手机（先 adb forward tcp:18765 tcp:8765）
node bridge/agent-bridge.mjs --token <手机端 token>
# 或 --phone http://127.0.0.1:18765 --port 8765

# 不连手机，内存模拟任务（演示 / 联调客户端）
node bridge/agent-bridge.mjs --mock
node bridge/smoke-test.mjs     # 冒烟测试
```

proxy 模式把桌面 `127.0.0.1:<port>` 的请求原样转发到手机端（含 SSE 流式响应），
并用同一 token 覆盖上游 `Authorization`；mock 模式实现同一套路由与事件语义，用于离线联调。

## 5. 代码位置

| 文件 | 职责 |
|---|---|
| `feature/agentapi/src/main/kotlin/.../ControlModels.kt` | `ControlStatus` / `ControlTask` / `ControlEvent` |
| `.../AgentControlBackend.kt` | 后端抽象（submit / cancel / snapshot） |
| `.../TaskHub.kt` | 任务状态机：登记、串行调度、事件日志、终态翻译、SSE 等待 |
| `.../MiniHttpServer.kt` + `HttpParsing.kt` + `HttpModels.kt` | 手写极简 HTTP/1.1 服务（回环、短连接、SSE） |
| `.../ControlApiRouter.kt` | `/v1/*` 控制 API |
| `.../AcpModels.kt` / `AcpEvents.kt` / `AcpRunParser.kt` / `AcpRunHandler.kt` / `AcpRouter.kt` | ACP 0.2.0 模型、事件映射、run 端点 |
| `.../AgentApiRouter.kt` | 统一鉴权与路由分发 |
| `app/.../feature/agentapi/EngineControlBackend.kt` | 适配 `AgentEngine`（只读 `state` / `lastOutcome` / `lastChatCompletion`） |
| `app/.../feature/agentapi/AgentApiHost.kt` | token 持久化、启动/停止、端口 |
| `bridge/agent-bridge.mjs` | 桌面桥接（proxy / mock） |

## 6. 已知边界

- 引擎是单任务模型：同一时刻只执行一个任务，其余在 `TaskHub` 排队。`TaskHub` 只在引擎空闲（快照 `running=false`）
  时才把任务提交给引擎——用户在手机上手动发起的任务执行期间，API 任务保持 `created` 等待，不抢跑、不打断。
- 任务归属依赖引擎快照里的 `task` 原文匹配：若用户手动发起的任务与 API 任务提示词完全相同，两者在快照上不可区分
  （极端情况下终态可能记到 API 任务头上）。
- 取消：尚未提交给后端的任务（排队中 / 等引擎空闲）直接 `cancelled`，不调用引擎；已提交的任务置 `cancelling`
  并调用 `AgentEngine.stop()`，若取消恰好发生在提交过程中，提交返回后会补一次停止。引擎正在跑别的（用户手动发起的）
  任务时不会误停它，等它让出后再停我们的（引擎既有队列语义未改）。
- 纯对话直答：引擎会把闲聊类任务路由到直答（不走 ReAct 主循环、不写 `state` / `lastOutcome`），由引擎的
  `lastChatCompletion` 完成记录收尾：任务终态 `completed`，`output` 为回答文本；被用户停止时为 `cancelled`。
- 极快结束的任务（两次轮询之间就跑完、从未被观测到 `running`）也能凭「任务创建之后产生的」新终态正常收尾；
  终态与错误快照都做归属（`task` 原文）与时间校验，上一轮残留不会误判到新任务。
- 轮询线程在「无活动任务且队列为空」时自行退出，下次提交再拉起；任务进度事件粒度为引擎的 phase / stepCount / message 变化。
- 任务记录与事件日志保存在内存（进程重启即清空），上限未做淘汰（列表接口默认只取最近 50 条）。
