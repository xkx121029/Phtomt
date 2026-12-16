import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

/**
 * 构建期内容目录。
 *
 * 官网不再有常驻后端：内容就是仓库里的 JSON 与 Markdown，构建时读一次、
 * 烘成静态快照（src/data/fallback.js）与 Worker 数据（worker/src/data.generated.js）。
 * 改内容 = 改这里的文件 + 提交，CI 重新构建后生效。
 */

const here = path.dirname(fileURLToPath(import.meta.url))
export const ROOT = path.resolve(here, '..')
export const CONTENT_DIR = path.join(ROOT, 'content')
export const AGENT_DOCS_DIR = path.join(CONTENT_DIR, 'agent-docs')

export function readJSON(name, fallback) {
  const file = path.join(CONTENT_DIR, `${name}.json`)
  if (!fs.existsSync(file)) return fallback
  try {
    return JSON.parse(fs.readFileSync(file, 'utf8'))
  } catch (err) {
    console.warn(`  ! ${name}.json 解析失败，用空值兜底：${err.message}`)
    return fallback
  }
}
