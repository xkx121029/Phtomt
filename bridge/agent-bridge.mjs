#!/usr/bin/env node
// Happy Phone Agent — 桌面桥接进程（零第三方依赖，Node 18+）
//
// 两种模式：
//   proxy（默认）：把桌面 127.0.0.1:<port> 的请求原样转发到手机端控制 API / ACP。
//                  手机端只监听回环地址，先做端口映射：
//                    adb forward tcp:18765 tcp:8765
//                  再启动：node agent-bridge.mjs --token <手机端 token>
//   mock：不连手机，内存里模拟任务（用于演示 / 联调客户端 / 跑 smoke-test）。
//
// 鉴权与手机端一致：除 GET /health、GET /ping 外都要带
//   Authorization: Bearer <token>  或  X-API-Key: <token>
// proxy 模式会用同一 token 覆盖上游 Authorization，桌面客户端只需认一个 token。

import http from 'node:http'
import { randomUUID } from 'node:crypto'
import { pathToFileURL } from 'node:url'

const LOOPBACK = '127.0.0.1'
const AGENT_NAME = 'phone-agent'
const API_VERSION = 'v1'
const ACP_VERSION = '0.2.0'
const SYNC_TIMEOUT_MS = 120_000
const SSE_HEADERS = {
  'Content-Type': 'text/event-stream; charset=utf-8',
  'Cache-Control': 'no-cache',
  Connection: 'close',
}
const TERMINAL = new Set(['cancelled', 'completed', 'failed'])
const RUN_MODES = new Set(['sync', 'async', 'stream'])

function isTerminal(status) {
  return TERMINAL.has(status)
}

function iso(ms) {
  return new Date(ms).toISOString()
}

function sendJson(res, status, body) {
  const text = JSON.stringify(body)
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': Buffer.byteLength(text),
    Connection: 'close',
  })
  res.end(text)
}

function sendError(res, status, code, message) {
  sendJson(res, status, { code, message })
}

function readBody(req) {
  return new Promise((resolve) => {
    const chunks = []
    req.on('data', (chunk) => chunks.push(chunk))
    req.on('end', () => resolve(Buffer.concat(chunks).toString('utf8')))
  })
}

async function readJson(req) {
  const text = await readBody(req)
  try {
    const value = JSON.parse(text)
    return value && typeof value === 'object' && !Array.isArray(value) ? value : null
  } catch {
    return null
  }
}

function authorized(req, token) {
  // 与手机端一致 fail-closed：没有配置 token 时一律拒绝，不能因为空 token 放行全部接口
  if (!token) return false
  const header = String(req.headers.authorization ?? '').trim()
  const bearer = header.toLowerCase().startsWith('bearer ') ? header.slice(7).trim() : null
  const apiKey = typeof req.headers['x-api-key'] === 'string' ? req.headers['x-api-key'].trim() : null
  return bearer === token || apiKey === token
}

// ---------------------------------------------------------------------------
// ACP 模型（字段对齐 ACP 0.2.0 OpenAPI）
// ---------------------------------------------------------------------------

function agentMessage(task) {
  const at = iso(task.finishedAt ?? task.createdAt)
  return {
    role: 'agent',
    parts: [{ content_type: 'text/plain', content: task.output ?? task.error ?? task.message ?? '' }],
    created_at: at,
    completed_at: at,
  }
}

function acpRun(task) {
  const run = {
    agent_name: AGENT_NAME,
    run_id: task.taskId,
    status: task.status,
    output: [],
    created_at: iso(task.createdAt),
  }
  if (task.sessionId) run.session_id = task.sessionId
  if (isTerminal(task.status)) run.output.push(agentMessage(task))
  if (task.status === 'failed') {
    run.error = { code: 'server_error', message: task.error ?? '任务执行失败' }
  }
  if (task.finishedAt) run.finished_at = iso(task.finishedAt)
  return run
}

function manifest() {
  return {
    name: AGENT_NAME,
    description: 'Happy Phone Agent：用自然语言驱动 Android 设备完成手机操控任务的智能体',
    input_content_types: ['text/plain'],
    output_content_types: ['text/plain'],
    metadata: {
      programming_language: 'Kotlin',
      framework: 'Happy Phone Agent',
      tags: ['Android', 'Automation'],
      capabilities: [{ name: '手机操控', description: '按自然语言指令读取屏幕、点击、输入并验证结果' }],
    },
  }
}

function acpEvents(event) {
  switch (event.type) {
    case 'task.created':
      return [{ name: 'run.created', payload: { type: 'run.created', run: acpRun(event.task) } }]
    case 'task.in-progress':
    case 'task.progress':
    case 'task.cancelling':
      return [{ name: 'run.in-progress', payload: { type: 'run.in-progress', run: acpRun(event.task) } }]
    case 'task.completed': {
      const message = agentMessage(event.task)
      return [
        { name: 'message.created', payload: { type: 'message.created', message } },
        { name: 'message.completed', payload: { type: 'message.completed', message } },
        { name: 'run.completed', payload: { type: 'run.completed', run: acpRun(event.task) } },
      ]
    }
    case 'task.failed':
      return [{ name: 'run.failed', payload: { type: 'run.failed', run: acpRun(event.task) } }]
    case 'task.cancelled':
      return [{ name: 'run.cancelled', payload: { type: 'run.cancelled', run: acpRun(event.task) } }]
    default:
      return []
  }
}

function writeSse(res, name, payload) {
  if (res.writableEnded) return false
  res.write(`event: ${name}\ndata: ${JSON.stringify(payload)}\n\n`)
  return true
}

// ---------------------------------------------------------------------------
// mock 后端：与 Kotlin 侧 TaskHub 同语义（单任务串行、事件日志、可取消）
// ---------------------------------------------------------------------------

export function createMockHub() {
  const tasks = new Map()
  const logs = new Map()
  const queue = []
  const listeners = new Set()
  let activeId = null
  let seq = 0

  function publish(task, type) {
    const event = { seq: ++seq, taskId: task.taskId, type, at: Date.now(), task: { ...task } }
    logs.get(task.taskId).push(event)
    for (const listener of [...listeners]) listener(event)
  }

  function update(taskId, patch, eventType) {
    const current = tasks.get(taskId)
    if (!current) return null
    const next = { ...current, ...patch }
    tasks.set(taskId, next)
    if (eventType) publish(next, eventType)
    return next
  }

  function finish(taskId, status, extra, eventType) {
    update(taskId, { ...extra, status, finishedAt: Date.now() }, eventType)
    if (activeId === taskId) {
      activeId = null
      setTimeout(startNext, 30)
    }
  }

  function startNext() {
    if (activeId || queue.length === 0) return
    const id = queue.shift()
    activeId = id
    update(id, { status: 'in-progress', phase: 'observing', startedAt: Date.now(), message: '开始执行' }, 'task.in-progress')
    let step = 0
    const timer = setInterval(() => {
      const current = tasks.get(id)
      if (!current || current.status !== 'in-progress') {
        clearInterval(timer)
        return
      }
      step += 1
      if (step <= 3) {
        update(id, { phase: 'acting', stepCount: step, message: `第 ${step} 步：模拟操作` }, 'task.progress')
      } else {
        clearInterval(timer)
        finish(id, 'completed', { phase: 'done', stepCount: 3, output: `已完成：${current.prompt}` }, 'task.completed')
      }
    }, 120)
  }

  function submit(prompt, sessionId) {
    const id = randomUUID()
    const task = {
      taskId: id,
      prompt,
      status: 'created',
      phase: 'idle',
      stepCount: 0,
      message: '',
      createdAt: Date.now(),
      sessionId: sessionId || '',
    }
    tasks.set(id, task)
    logs.set(id, [])
    publish(task, 'task.created')
    queue.push(id)
    if (!activeId) setTimeout(startNext, 20)
    return { ...task }
  }

  function cancel(taskId) {
    const task = tasks.get(taskId)
    if (!task) return null
    if (isTerminal(task.status)) return { ...task }
    if (activeId !== taskId) {
      const index = queue.indexOf(taskId)
      if (index >= 0) queue.splice(index, 1)
      update(taskId, { status: 'cancelled', output: '任务在排队时被取消', finishedAt: Date.now() }, 'task.cancelled')
      return { ...tasks.get(taskId) }
    }
    update(taskId, { status: 'cancelling', phase: 'idle', message: '正在停止' }, 'task.cancelling')
    setTimeout(() => {
      if (tasks.get(taskId)?.status === 'cancelling') {
        finish(taskId, 'cancelled', { phase: 'idle', output: '已按你的要求停止任务' }, 'task.cancelled')
      }
    }, 60)
    return { ...tasks.get(taskId) }
  }

  function waitTerminal(taskId, timeoutMs) {
    return new Promise((resolve) => {
      const current = tasks.get(taskId)
      if (!current || isTerminal(current.status)) {
        resolve(current ? { ...current } : null)
        return
      }
      let timer = null
      const listener = (event) => {
        if (event.taskId === taskId && isTerminal(event.task.status)) {
          clearTimeout(timer)
          listeners.delete(listener)
          resolve({ ...event.task })
        }
      }
      timer = setTimeout(() => {
        listeners.delete(listener)
        resolve({ ...(tasks.get(taskId) ?? current) })
      }, timeoutMs)
      listeners.add(listener)
    })
  }

  function stream(taskId, afterSeq, onEvent) {
    return new Promise((resolve) => {
      const log = logs.get(taskId)
      if (!log) {
        resolve()
        return
      }
      let cursor = afterSeq
      let done = false
      const stop = () => {
        if (done) return
        done = true
        listeners.delete(listener)
        resolve()
      }
      const emit = (event) => {
        if (done || event.seq <= cursor) return
        cursor = event.seq
        if (onEvent(event) === false) stop()
      }
      const listener = (event) => {
        if (event.taskId !== taskId) return
        emit(event)
        if (isTerminal(event.task.status)) stop()
      }
      listeners.add(listener)
      for (const event of [...log]) emit(event)
      const task = tasks.get(taskId)
      if (task && isTerminal(task.status)) stop()
    })
  }

  return {
    submit,
    cancel,
    waitTerminal,
    stream,
    get: (id) => (tasks.has(id) ? { ...tasks.get(id) } : null),
    list: (limit) => [...tasks.values()].slice(-limit),
    events: (id, afterSeq = 0) => (logs.get(id) ?? []).filter((e) => e.seq > afterSeq),
    activeTaskId: () => activeId,
    tasks,
  }
}

// ---------------------------------------------------------------------------
// mock 模式路由（控制 API + ACP）
// ---------------------------------------------------------------------------

async function handleControlMock(hub, req, res, url) {
  const method = req.method
  const path = url.pathname
  if (method === 'GET' && path === '/v1/status') {
    const active = hub.activeTaskId()
    const task = active ? hub.get(active) : null
    sendJson(res, 200, {
      ok: true,
      service: 'happy-phone-agent',
      apiVersion: API_VERSION,
      activeTaskId: active,
      running: Boolean(task && task.status === 'in-progress'),
      phase: task?.phase ?? 'idle',
      stepCount: task?.stepCount ?? 0,
      message: task?.message ?? '',
    })
    return
  }
  if (method === 'POST' && path === '/v1/tasks') {
    const body = await readJson(req)
    const prompt = typeof body?.prompt === 'string' ? body.prompt.trim() : ''
    if (!prompt) {
      sendError(res, 400, 'invalid_input', '缺少 prompt（非空字符串）')
      return
    }
    const sessionId = typeof body.sessionId === 'string' && body.sessionId.trim() ? body.sessionId.trim() : ''
    sendJson(res, 201, hub.submit(prompt, sessionId))
    return
  }
  if (method === 'GET' && path === '/v1/tasks') {
    const limit = Number(url.searchParams.get('limit') ?? 50)
    sendJson(res, 200, { tasks: hub.list(Number.isFinite(limit) ? Math.min(Math.max(limit, 1), 200) : 50) })
    return
  }
  const match = /^\/v1\/tasks\/([^/]+)(?:\/(cancel|events))?$/.exec(path)
  const taskId = match?.[1]
  const tail = match?.[2]
  if (!taskId) {
    sendError(res, 404, 'not_found', `未知接口：${method} ${path}`)
    return
  }
  if (tail === undefined && method === 'GET') {
    const task = hub.get(taskId)
    if (!task) return sendError(res, 404, 'not_found', `任务不存在：${taskId}`)
    sendJson(res, 200, task)
    return
  }
  if (tail === 'cancel' && method === 'POST') {
    const task = hub.cancel(taskId)
    if (!task) return sendError(res, 404, 'not_found', `任务不存在：${taskId}`)
    sendJson(res, 202, task)
    return
  }
  if (tail === 'events' && method === 'GET') {
    if (!hub.get(taskId)) return sendError(res, 404, 'not_found', `任务不存在：${taskId}`)
    const afterSeq = Number(url.searchParams.get('after') ?? 0) || 0
    res.writeHead(200, SSE_HEADERS)
    await hub.stream(taskId, afterSeq, (event) => writeSse(res, event.type, event))
    res.end()
    return
  }
  sendError(res, 404, 'not_found', `未知接口：${method} ${path}`)
}

function parseRunBody(body) {
  const agent = typeof body?.agent_name === 'string' ? body.agent_name.trim() : ''
  if (agent !== AGENT_NAME) return { error: [404, 'not_found', `未知 agent：${agent || '(缺失)'}`] }
  const parts = []
  if (Array.isArray(body.input)) {
    for (const message of body.input) {
      if (!message || !Array.isArray(message.parts)) continue
      for (const part of message.parts) {
        const contentType = typeof part?.content_type === 'string' ? part.content_type : 'text/plain'
        if (contentType.startsWith('text/') && typeof part?.content === 'string') parts.push(part.content)
      }
    }
  }
  const prompt = parts.join('\n').trim()
  if (!prompt) return { error: [400, 'invalid_input', 'input 里没有可用的 text/plain 文本'] }
  const mode = typeof body.mode === 'string' && body.mode.trim() ? body.mode.trim() : 'sync'
  if (!RUN_MODES.has(mode)) return { error: [400, 'invalid_input', 'mode 只能是 sync / async / stream'] }
  const sessionId = typeof body.session_id === 'string' && body.session_id.trim() ? body.session_id.trim() : randomUUID()
  return { prompt, mode, sessionId }
}

async function handleAcpMock(hub, req, res, url) {
  const method = req.method
  const path = url.pathname
  if (method === 'GET' && path === '/agents') {
    const limit = Number(url.searchParams.get('limit') ?? 10)
    const offset = Number(url.searchParams.get('offset') ?? 0)
    const agents = [manifest()].slice(Math.max(offset, 0)).slice(0, Math.min(Math.max(limit, 1), 100))
    sendJson(res, 200, { agents })
    return
  }
  if (method === 'GET' && path.startsWith('/agents/')) {
    const name = decodeURIComponent(path.slice('/agents/'.length))
    if (name === AGENT_NAME) sendJson(res, 200, manifest())
    else sendError(res, 404, 'not_found', `未知 agent：${name}`)
    return
  }
  if (method === 'POST' && path === '/runs') {
    const parsed = parseRunBody(await readJson(req))
    if (parsed.error) {
      sendError(res, parsed.error[0], parsed.error[1], parsed.error[2])
      return
    }
    const task = hub.submit(parsed.prompt, parsed.sessionId)
    if (parsed.mode === 'async') {
      sendJson(res, 202, acpRun(hub.get(task.taskId) ?? task))
      return
    }
    if (parsed.mode === 'stream') {
      res.writeHead(200, SSE_HEADERS)
      await hub.stream(task.taskId, 0, (event) => {
        let ok = true
        for (const item of acpEvents(event)) ok = writeSse(res, item.name, item.payload) && ok
        return ok
      })
      res.end()
      return
    }
    const done = await hub.waitTerminal(task.taskId, SYNC_TIMEOUT_MS)
    sendJson(res, 200, acpRun(done ?? task))
    return
  }
  const match = /^\/runs\/([^/]+)(?:\/(cancel|events))?$/.exec(path)
  const runId = match?.[1]
  const tail = match?.[2]
  if (!runId) {
    sendError(res, 404, 'not_found', `未知接口：${method} ${path}`)
    return
  }
  if (tail === undefined && method === 'GET') {
    const task = hub.get(runId)
    if (!task) return sendError(res, 404, 'not_found', `run 不存在：${runId}`)
    sendJson(res, 200, acpRun(task))
    return
  }
  if (tail === undefined && method === 'POST') {
    sendError(res, 501, 'server_error', `最小实现暂不支持：${method} ${path}`)
    return
  }
  if (tail === 'cancel' && method === 'POST') {
    const task = hub.cancel(runId)
    if (!task) return sendError(res, 404, 'not_found', `run 不存在：${runId}`)
    sendJson(res, 202, acpRun(task))
    return
  }
  if (tail === 'events' && method === 'GET') {
    if (!hub.get(runId)) return sendError(res, 404, 'not_found', `run 不存在：${runId}`)
    const events = hub.events(runId).flatMap(acpEvents).map((item) => item.payload)
    sendJson(res, 200, { events })
    return
  }
  sendError(res, 404, 'not_found', `未知接口：${method} ${path}`)
}

export function createMockBridge({ token = '' } = {}) {
  const hub = createMockHub()
  return http.createServer((req, res) => {
    const url = new URL(req.url ?? '/', 'http://127.0.0.1')
    const path = url.pathname
    const route = async () => {
      if (req.method === 'GET' && path === '/health') {
        sendJson(res, 200, {
          ok: true,
          service: 'happy-phone-agent',
          apiVersion: API_VERSION,
          acp: ACP_VERSION,
          mode: 'mock',
        })
        return
      }
      if (req.method === 'GET' && path === '/ping') {
        sendJson(res, 200, {})
        return
      }
      if (!authorized(req, token)) {
        sendError(res, 401, 'unauthorized', '缺少或错误的访问令牌')
        return
      }
      if (path.startsWith('/v1/')) await handleControlMock(hub, req, res, url)
      else await handleAcpMock(hub, req, res, url)
    }
    route().catch((err) => {
      if (!res.headersSent) sendError(res, 500, 'server_error', String(err?.message ?? err))
      else res.end()
    })
  })
}

// ---------------------------------------------------------------------------
// proxy 模式：原样转发到手机端（含 SSE 流式响应）
// ---------------------------------------------------------------------------

export function createProxyBridge({ phoneUrl, token = '' }) {
  const base = new URL(phoneUrl)
  return http.createServer((req, res) => {
    const url = new URL(req.url ?? '/', 'http://127.0.0.1')
    if (url.pathname !== '/health' && url.pathname !== '/ping' && !authorized(req, token)) {
      sendError(res, 401, 'unauthorized', '缺少或错误的访问令牌')
      return
    }
    const headers = { ...req.headers, host: base.host }
    if (token) headers.authorization = `Bearer ${token}`
    const upstream = http.request(
      {
        hostname: base.hostname,
        port: base.port || 80,
        path: url.pathname + url.search,
        method: req.method,
        headers,
      },
      (up) => {
        res.writeHead(up.statusCode ?? 502, up.headers)
        if (up.headers['content-type']?.startsWith('text/event-stream')) res.flushHeaders?.()
        up.pipe(res)
      },
    )
    upstream.on('error', (err) => {
      if (!res.headersSent) {
        sendError(res, 502, 'server_error', `无法连接手机端 ${phoneUrl}：${err.message}`)
      } else {
        res.end()
      }
    })
    req.pipe(upstream)
  })
}

// ---------------------------------------------------------------------------
// CLI
// ---------------------------------------------------------------------------

function parseArgs(argv) {
  const args = { mock: false, help: false }
  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i]
    if (arg === '--mock') args.mock = true
    else if (arg === '--help' || arg === '-h') args.help = true
    else if (arg === '--port') args.port = Number(argv[++i])
    else if (arg === '--token') args.token = argv[++i]
    else if (arg === '--phone') args.phone = argv[++i]
  }
  return args
}

function usage() {
  console.log(`用法：node agent-bridge.mjs [选项]

  --mock            不连手机，内存模拟任务（演示 / 联调）
  --port <n>        桌面监听端口，默认 8765（或环境变量 HPA_BRIDGE_PORT）
  --token <token>   访问令牌（或环境变量 HPA_TOKEN）；mock 模式默认 dev-token
  --phone <url>     手机端地址，默认 http://127.0.0.1:18765（或 HPA_PHONE_URL）
  --help            显示本帮助

proxy 模式典型用法：
  adb forward tcp:18765 tcp:8765
  node agent-bridge.mjs --token <手机端 AgentApiHost 的 token>

  curl http://127.0.0.1:8765/health
  curl -H "Authorization: Bearer <token>" http://127.0.0.1:8765/agents`)
}

async function main() {
  const args = parseArgs(process.argv.slice(2))
  if (args.help) {
    usage()
    return
  }
  const port = Number.isFinite(args.port) ? args.port : Number(process.env.HPA_BRIDGE_PORT ?? 8765)
  const token = args.token ?? process.env.HPA_TOKEN ?? (args.mock ? 'dev-token' : '')
  const phoneUrl = args.phone ?? process.env.HPA_PHONE_URL ?? 'http://127.0.0.1:18765'
  if (!args.mock && !token) {
    console.error('[agent-bridge] proxy 模式需要 --token 或环境变量 HPA_TOKEN（手机端 AgentApiHost 的 token）')
    process.exit(2)
  }
  const server = args.mock ? createMockBridge({ token }) : createProxyBridge({ phoneUrl, token })
  server.listen(port, LOOPBACK, () => {
    const address = server.address()
    const target = args.mock ? 'mock' : `proxy → ${phoneUrl}`
    console.log(`[agent-bridge] ${target} 已监听 http://${LOOPBACK}:${address.port}  token=${token || '(无)'}`)
  })
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? '').href) {
  main()
}
