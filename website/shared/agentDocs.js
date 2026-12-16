import fs from 'node:fs'
import path from 'node:path'
import crypto from 'node:crypto'
import { AGENT_DOCS_DIR } from './content.js'

/**
 * Agent 执行文档库（构建期扫描）。
 *
 * 给装好的 App 里的 AI 用的「操作手册」：一篇文档 = 一个 Markdown 文件，
 * 文件头用极简 front-matter 描述匹配条件（包名 / 关键词 / 意图），正文是执行步骤。
 *
 * 官网没有常驻后端，文档在构建时扫描一次、烘进 Worker 数据；
 * 改文档 = 改 content/agent-docs/*.md + 提交，CI 重新构建后生效。
 */

export const DOC_DIR = AGENT_DOCS_DIR

const ID_RE = /^[A-Za-z0-9._-]+$/

/** front-matter 里的数组既支持 [a, b] 也支持 a, b；两者都没写时给空数组 */
function toList(value) {
  if (value === undefined || value === null) return []
  const raw = Array.isArray(value) ? value : String(value).replace(/^\[|\]$/g, '').split(',')
  return raw
    .map((s) => String(s).trim().replace(/^['"]|['"]$/g, ''))
    .filter(Boolean)
}

function toText(value) {
  if (value === undefined || value === null) return ''
  return String(value).trim().replace(/^['"]|['"]$/g, '')
}

function toNumber(value, fallback) {
  const n = Number(value)
  return Number.isFinite(n) ? n : fallback
}

/** 极简 front-matter：只认 `key: value` 单行，不引 yaml 依赖 */
export function splitFrontMatter(raw) {
  const text = String(raw).replace(/^\uFEFF/, '')
  const match = text.match(/^---\r?\n([\s\S]*?)\r?\n---\r?\n?/)
  if (!match) return { meta: {}, body: text.trim() }
  const meta = {}
  for (const line of match[1].split(/\r?\n/)) {
    const idx = line.indexOf(':')
    if (idx === -1) continue
    const key = line.slice(0, idx).trim()
    if (!key || key.startsWith('#')) continue
    meta[key] = line.slice(idx + 1).trim()
  }
  return { meta, body: text.slice(match[0].length).trim() }
}

function titleOf(body, fallback) {
  const heading = body.match(/^#\s+(.+)$/m)
  return heading ? heading[1].trim() : fallback
}

function summaryOf(body) {
  const lines = body.split(/\r?\n/)
  for (const line of lines) {
    const text = line.trim()
    if (!text || text.startsWith('#') || text.startsWith('---')) continue
    return text.replace(/^[-*>]\s*/, '').slice(0, 120)
  }
  return ''
}

function buildDoc(fileName, raw, stat) {
  const id = path.basename(fileName, '.md')
  const { meta, body } = splitFrontMatter(raw)
  const title = toText(meta.title) || titleOf(body, id)
  return {
    id,
    title,
    summary: toText(meta.summary) || summaryOf(body),
    version: toText(meta.version) || String(stat.mtimeMs),
    priority: toNumber(meta.priority, 50),
    enabled: toText(meta.enabled).toLowerCase() !== 'false',
    intents: toList(meta.intents ?? meta.intent),
    packages: toList(meta.packages ?? meta.package),
    keywords: toList(meta.keywords ?? meta.keyword),
    apps: toList(meta.apps ?? meta.app),
    tags: toList(meta.tags ?? meta.tag),
    chars: body.length,
    updatedAt: stat.mtime.toISOString(),
    etag: crypto.createHash('sha1').update(raw).digest('hex').slice(0, 16),
    body
  }
}

function scan() {
  if (!fs.existsSync(DOC_DIR)) return []
  const names = fs
    .readdirSync(DOC_DIR)
    .filter((f) => /\.md$/i.test(f) && !f.startsWith('.'))
    .sort()

  const docs = []
  for (const name of names) {
    const full = path.join(DOC_DIR, name)
    try {
      const stat = fs.statSync(full)
      docs.push(buildDoc(name, fs.readFileSync(full, 'utf8'), stat))
    } catch (err) {
      console.warn(`[agent-docs] 读取 ${name} 失败：${err.message}`)
    }
  }
  return docs
}

/** 索引里的单篇元信息（不含正文，正文按需单独 GET） */
function indexItem(doc) {
  return {
    id: doc.id,
    title: doc.title,
    summary: doc.summary,
    version: doc.version,
    priority: doc.priority,
    intents: doc.intents,
    packages: doc.packages,
    keywords: doc.keywords,
    apps: doc.apps,
    tags: doc.tags,
    chars: doc.chars,
    updatedAt: doc.updatedAt,
    etag: doc.etag
  }
}

/** 全量索引；索引自身的 ETag 由所有文档 etag 拼出，任何一篇更新都会换版本 */
export function listDocs() {
  const docs = scan()
    .filter((doc) => doc.enabled)
    .sort((a, b) => b.priority - a.priority || a.id.localeCompare(b.id))
  const items = docs.map(indexItem)
  const version = crypto
    .createHash('sha1')
    .update(items.map((d) => `${d.id}:${d.etag}`).join('|'))
    .digest('hex')
    .slice(0, 16)
  return {
    version,
    generatedAt: new Date().toISOString(),
    count: items.length,
    docs: items
  }
}

/** 取单篇；id 必须与磁盘上的文件名严格一致，杜绝路径穿越 */
export function getDoc(id) {
  const key = path.basename(String(id || '').replace(/\.md$/i, ''))
  if (!ID_RE.test(key)) return null
  const full = path.join(DOC_DIR, `${key}.md`)
  if (!fs.existsSync(full)) return null
  try {
    const doc = buildDoc(`${key}.md`, fs.readFileSync(full, 'utf8'), fs.statSync(full))
    return doc.enabled ? doc : null
  } catch {
    return null
  }
}
