import { readJSON } from './content.js'
import { buildOf, channelDetail, compareVersion, humanSize, normalizeVersion, sortByTime } from './helpers.js'

/**
 * 构建期版本数据源：以 GitHub Releases 为准，本地 `content/releases.json` 只在拉不到时兜底。
 *
 * 官网没有常驻后端，所以这里只在构建时跑一次：
 *  - 静态快照（scripts/snapshot.mjs）与 Worker 数据（worker/scripts/build-data.mjs）共用；
 *  - 判据与运行时 Worker 完全一致，避免同一个仓库产出两个「最新版本」。
 *
 * 无 token 的 GitHub API 限额是 60 次/小时；CI 里可注入 GITHUB_TOKEN 提到 5000 次/小时。
 */

const API = 'https://api.github.com'
const FETCH_TIMEOUT = 8000
const PER_PAGE = 30

const state = {
  list: [],
  /** 'github' = 实时数据；'local' = 降级到 releases.json */
  source: 'local',
  fetchedAt: null,
  degraded: true,
  error: '',
  inflight: null
}

/** 从站点外链里取 GitHub 仓库；换了仓库不用改代码 */
function repo() {
  const url = String(readJSON('site', {})?.links?.github || '')
  const m = url.match(/github\.com\/([^/]+)\/([^/?#]+)/)
  return m ? `${m[1]}/${m[2].replace(/\.git$/, '')}` : ''
}

/** 把 GitHub 的正文压成一句摘要：去掉 Markdown 标记，取第一段有效文字 */
function summaryOf(body) {
  const line = String(body || '')
    .split(/\r?\n/)
    .map((s) => s.replace(/^[#>\-*\s]+/, '').replace(/\*\*/g, '').trim())
    .find((s) => s && !/^版本/.test(s) && !/^versionCode/i.test(s))
  return line || ''
}

function fromGithub(item) {
  const tag = String(item.tag_name || '')
  const asset = (item.assets || []).find((a) => /\.apk$/i.test(a.name || ''))
  const ch = channelDetail(tag, item.name)
  return {
    version: normalizeVersion(tag),
    build: buildOf(tag),
    channel: ch.channel,
    channelResolved: ch.resolved,
    date: String(item.published_at || item.created_at || '').slice(0, 10),
    publishedAt: item.published_at || item.created_at || null,
    published: true,
    title: item.name || tag,
    summary: summaryOf(item.body),
    apk: asset
      ? {
          file: asset.name,
          size: asset.size,
          sizeText: humanSize(asset.size),
          url: asset.browser_download_url,
          updatedAt: asset.updated_at || item.published_at || null
        }
      : null,
    notes: [],
    source: 'github'
  }
}

/** 本地记录只用来补「手写摘要 / 校验值 / 更新说明」，不再决定「哪个是最新」 */
function mergeLocal(list) {
  const local = new Map((readJSON('releases', []) || []).map((r) => [normalizeVersion(r.version), r]))
  return list.map((r) => {
    const hit = local.get(normalizeVersion(r.version))
    if (!hit) return r
    return {
      ...r,
      summary: hit.summary || r.summary,
      title: hit.title || r.title,
      notes: Array.isArray(hit.notes) ? hit.notes : r.notes,
      apk: r.apk
        ? {
            ...r.apk,
            sha256: hit.apk?.sha256 || r.apk.sha256,
            sizeText: hit.apk?.sizeText || r.apk.sizeText
          }
        : hit.apk || null
    }
  })
}

/** 回退用：releases.json 是手工维护的数据，只取展示字段，不拿它判断版本先后 */
function localList() {
  return sortByTime(
    (readJSON('releases', []) || [])
      .filter((r) => r.published !== false)
      .map((r) => ({
        ...r,
        version: normalizeVersion(r.version),
        channel: r.channel || 'stable',
        publishedAt: r.publishedAt || (r.apk?.updatedAt ?? null) || `${r.date || ''}T00:00:00Z`,
        source: 'local'
      }))
      .filter((r) => r.apk && r.apk.file)
  )
}

async function fetchGithub() {
  const target = repo()
  if (!target) throw new Error('站点外链里没有 GitHub 仓库地址')
  const headers = {
    Accept: 'application/vnd.github+json',
    'User-Agent': 'phtomt-site'
  }
  const token = (process.env.GITHUB_TOKEN || process.env.GH_TOKEN || '').trim()
  if (token) headers.Authorization = `Bearer ${token}`
  const res = await fetch(`${API}/repos/${target}/releases?per_page=${PER_PAGE}`, {
    headers,
    signal: AbortSignal.timeout(FETCH_TIMEOUT)
  })
  if (!res.ok) {
    const left = res.headers.get('x-ratelimit-remaining')
    throw new Error(`GitHub API ${res.status}${left === '0' ? '（限额已用尽）' : ''}`)
  }
  const items = await res.json()
  const list = sortByTime(
    (Array.isArray(items) ? items : [])
      .filter((i) => !i.draft)
      .map(fromGithub)
      .filter((r) => r.apk && r.apk.file)
  )
  if (!list.length) throw new Error('GitHub 上没有带 APK 资产的 Release')
  return mergeLocal(list)
}

/** 拉一次并把结果写进内存；并发调用共用同一个请求 */
export async function refresh({ force = false } = {}) {
  if (!force && state.fetchedAt) return snapshot()
  if (state.inflight) return state.inflight
  state.inflight = (async () => {
    try {
      const list = await fetchGithub()
      state.list = list
      state.source = 'github'
      state.degraded = false
      state.error = ''
      state.fetchedAt = new Date().toISOString()
    } catch (err) {
      state.error = err?.message || String(err)
      if (!state.list.length) {
        state.list = localList()
        state.source = 'local'
      }
      state.degraded = true
      console.warn(
        `[releaseFeed] 拉取 GitHub Releases 失败，${state.source === 'local' ? '回退本地 releases.json' : '沿用上一次成功数据'}：${state.error}`
      )
    } finally {
      state.inflight = null
    }
    return snapshot()
  })()
  return state.inflight
}

/** 同步快照：构建脚本里直接读 */
export function snapshot() {
  return {
    list: state.list,
    source: state.source,
    fetchedAt: state.fetchedAt,
    degraded: state.degraded,
    error: state.error,
    repo: repo(),
    unknownChannels: state.list
      .filter((r) => r.channelResolved === false)
      .map((r) => r.version)
  }
}

export function listReleases({ channel = 'all' } = {}) {
  return snapshot().list.filter((r) => (channel && channel !== 'all' ? r.channel === channel : true))
}

export function findRelease(version) {
  const target = normalizeVersion(version)
  return snapshot().list.find((r) => normalizeVersion(r.version) === target) || null
}

export function latestRelease({ channel = 'all' } = {}) {
  return listReleases({ channel })[0] || null
}

/** 官网主按钮的目标：优先最新稳定版；一条稳定版都没有时退回最新测试包 */
export function downloadTarget() {
  const stable = latestRelease({ channel: 'stable' })
  if (stable) return { release: stable, stable: true }
  return { release: latestRelease({ channel: 'all' }), stable: false }
}

export { channelDetail, compareVersion, normalizeVersion }
