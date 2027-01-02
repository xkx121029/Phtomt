#!/usr/bin/env node
// bridge 冒烟测试：起一个 mock 桥接（随机端口），跑一遍控制 API 与 ACP 的关键路径。
// 用法：node bridge/smoke-test.mjs

import { createMockBridge } from './agent-bridge.mjs'

const TOKEN = 'smoke-token'
const failures = []

function check(name, condition, detail = '') {
  if (condition) {
    console.log(`  ok  ${name}`)
  } else {
    failures.push(name)
    console.log(`FAIL  ${name} ${detail}`)
  }
}

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms))
}

async function waitFor(fn, timeoutMs = 6000) {
  const deadline = Date.now() + timeoutMs
  let last
  while (Date.now() < deadline) {
    last = await fn()
    if (last) return last
    await sleep(40)
  }
  return last
}

async function main() {
  const server = createMockBridge({ token: TOKEN })
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve))
  const base = `http://127.0.0.1:${server.address().port}`
  const auth = { Authorization: `Bearer ${TOKEN}` }
  const postJson = (path, body, headers = auth) =>
    fetch(base + path, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', ...headers },
      body: JSON.stringify(body),
    })

  try {
    console.log(`mock bridge: ${base}`)

    const health = await fetch(`${base}/health`).then((r) => r.json())
    check('health 无需鉴权且返回 ok', health.ok === true && health.mode === 'mock')

    const ping = await fetch(`${base}/ping`).then((r) => r.json())
    check('ping 返回空对象', Object.keys(ping).length === 0)

    const denied = await fetch(`${base}/v1/status`)
    check('无 token 访问被 401 拒绝', denied.status === 401)

    // ---- 控制 API ----
    const created = await postJson('/v1/tasks', { prompt: '打开设置' })
    const task = await created.json()
    check('POST /v1/tasks 返回 201', created.status === 201 && typeof task.taskId === 'string')

    const done = await waitFor(async () => {
      const current = await fetch(`${base}/v1/tasks/${task.taskId}`, { headers: auth }).then((r) => r.json())
      return current.status === 'completed' ? current : null
    })
    check('任务最终 completed 且带 output', Boolean(done) && done.output.includes('打开设置'), JSON.stringify(done))

    const sse = await fetch(`${base}/v1/tasks/${task.taskId}/events`, { headers: auth }).then((r) => r.text())
    check('任务事件 SSE 含 task.created 与 task.completed',
      sse.includes('event: task.created') && sse.includes('event: task.completed'))

    const status = await fetch(`${base}/v1/status`, { headers: auth }).then((r) => r.json())
    check('GET /v1/status 返回 service', status.ok === true && status.service === 'happy-phone-agent')

    // ---- ACP ----
    const agents = await fetch(`${base}/agents`, { headers: auth }).then((r) => r.json())
    check('GET /agents 返回 phone-agent', agents.agents?.[0]?.name === 'phone-agent')

    const manifest = await fetch(`${base}/agents/phone-agent`, { headers: auth }).then((r) => r.json())
    check('GET /agents/{name} 返回 manifest',
      manifest.input_content_types?.[0] === 'text/plain' && manifest.output_content_types?.[0] === 'text/plain')

    const unknown = await postJson('/runs', {
      agent_name: 'nobody',
      input: [{ role: 'user', parts: [{ content_type: 'text/plain', content: 'hi' }] }],
    })
    check('未知 agent 返回 404 not_found', unknown.status === 404 && (await unknown.json()).code === 'not_found')

    const syncResp = await postJson('/runs', {
      agent_name: 'phone-agent',
      mode: 'sync',
      input: [{ role: 'user', parts: [{ content_type: 'text/plain', content: '查天气' }] }],
    })
    const syncRun = await syncResp.json()
    check('POST /runs (sync) 返回 200 completed',
      syncResp.status === 200 && syncRun.status === 'completed' &&
        syncRun.output?.[0]?.parts?.[0]?.content?.includes('查天气'),
      JSON.stringify(syncRun))

    const asyncResp = await postJson('/runs', {
      agent_name: 'phone-agent',
      mode: 'async',
      input: [{ role: 'user', parts: [{ content_type: 'text/plain', content: '取消我' }] }],
    })
    const asyncRun = await asyncResp.json()
    check('POST /runs (async) 返回 202', asyncResp.status === 202 && typeof asyncRun.run_id === 'string')
    const cancelResp = await fetch(`${base}/runs/${asyncRun.run_id}/cancel`, { method: 'POST', headers: auth })
    const cancelledRun = await cancelResp.json()
    check('POST /runs/{id}/cancel 返回 202', cancelResp.status === 202 &&
      ['cancelling', 'cancelled'].includes(cancelledRun.status))
    const cancelledFinal = await waitFor(async () => {
      const current = await fetch(`${base}/runs/${asyncRun.run_id}`, { headers: auth }).then((r) => r.json())
      return current.status === 'cancelled' ? current : null
    })
    check('取消后 run 最终 cancelled', Boolean(cancelledFinal))

    const events = await fetch(`${base}/runs/${asyncRun.run_id}/events`, { headers: auth }).then((r) => r.json())
    const eventTypes = (events.events ?? []).map((e) => e.type)
    check('GET /runs/{id}/events 含 run.created 与 run.cancelled',
      eventTypes.includes('run.created') && eventTypes.includes('run.cancelled'), JSON.stringify(eventTypes))

    const streamResp = await postJson('/runs', {
      agent_name: 'phone-agent',
      mode: 'stream',
      input: [{ role: 'user', parts: [{ content_type: 'text/plain', content: '开灯' }] }],
    })
    const streamText = await streamResp.text()
    check('POST /runs (stream) 返回 SSE 事件流',
      streamResp.status === 200 &&
        streamText.includes('event: run.created') &&
        streamText.includes('event: message.completed') &&
        streamText.includes('event: run.completed'))

    const resumeResp = await fetch(`${base}/runs/${asyncRun.run_id}`, { method: 'POST', headers: auth })
    check('resume 未实现返回 501', resumeResp.status === 501)

    // 空 token 的 mock 桥接必须 fail-closed：除 /health、/ping 外一律 401
    const noTokenServer = createMockBridge({ token: '' })
    await new Promise((resolve) => noTokenServer.listen(0, '127.0.0.1', resolve))
    try {
      const noTokenBase = `http://127.0.0.1:${noTokenServer.address().port}`
      const deniedNoToken = await fetch(`${noTokenBase}/v1/status`)
      const healthNoToken = await fetch(`${noTokenBase}/health`)
      check('空 token 时 mock 桥接 fail-closed（业务接口 401，/health 仍 200）',
        deniedNoToken.status === 401 && healthNoToken.status === 200)
    } finally {
      await new Promise((resolve) => noTokenServer.close(resolve))
    }
  } finally {
    await new Promise((resolve) => server.close(resolve))
  }

  if (failures.length > 0) {
    console.error(`\n${failures.length} 项失败：${failures.join('；')}`)
    process.exit(1)
  }
  console.log('\n全部通过')
}

main().catch((err) => {
  console.error(err)
  process.exit(1)
})
