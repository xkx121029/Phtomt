# bridge —— 桌面桥接进程

把 Happy Phone Agent 手机端的**本机控制 API + ACP** 暴露给桌面脚本 / 客户端，零第三方依赖（Node 18+）。

## 两种模式

| 模式 | 说明 |
|---|---|
| `proxy`（默认） | 监听桌面 `127.0.0.1:<port>`，把请求原样转发到手机端（经 `adb forward`），并用同一 token 覆盖上游 `Authorization` |
| `mock` | 不连手机，内存里模拟任务（演示 / 联调客户端 / 跑冒烟测试） |

## 用法

```bash
# 1) 手机端：应用启动后自动监听 127.0.0.1:8765，token 见 logcat（tag: AgentApiHost）
adb logcat -s AgentApiHost

# 2) 端口映射：桌面 18765 → 手机 8765
adb forward tcp:18765 tcp:8765

# 3) 启动桥接（桌面 8765 → 手机 18765）
node bridge/agent-bridge.mjs --token <手机端 token>

# 或者不连手机，直接跑 mock 演示
node bridge/agent-bridge.mjs --mock
```

参数：

| 参数 | 默认 | 说明 |
|---|---|---|
| `--mock` | 关 | 启用内存模拟后端 |
| `--port <n>` | `8765`（或 `HPA_BRIDGE_PORT`） | 桌面监听端口（只绑 `127.0.0.1`） |
| `--token <token>` | `HPA_TOKEN`；mock 默认 `dev-token` | 访问令牌；proxy 模式必填 |
| `--phone <url>` | `http://127.0.0.1:18765`（或 `HPA_PHONE_URL`） | 手机端地址 |
| `--help` | — | 帮助 |

## 快速验证

```bash
# mock 模式冒烟测试（随机端口，跑完自动退出）
node bridge/smoke-test.mjs

# 手动 curl（mock 默认 token = dev-token）
curl http://127.0.0.1:8765/health
curl -H "Authorization: Bearer dev-token" http://127.0.0.1:8765/agents
curl -H "Authorization: Bearer dev-token" -H "Content-Type: application/json" \
  -d '{"agent_name":"phone-agent","mode":"sync","input":[{"role":"user","parts":[{"content_type":"text/plain","content":"打开设置"}]}]}' \
  http://127.0.0.1:8765/runs
```

接口字段、事件类型与限制见 [docs/agent-api.md](../docs/agent-api.md)。
