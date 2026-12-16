/**
 * 构建期共用的小工具。
 *
 * 版本比较、渠道判定、体积格式化在快照脚本与 Worker 数据脚本里都要用，
 * 放一份避免两边判据漂移（同一个仓库产出两个「最新版本」是最难排查的事故）。
 */

export const normalizeVersion = (input) => {
  const v = String(input || '').trim()
  if (!v) return ''
  return /^v/i.test(v) ? v : `v${v}`
}

/** 剥掉 `-beta` / `-dev` 预发布后缀再逐段比较 */
export const compareVersion = (a, b) => {
  const segments = (v) =>
    String(v)
      .replace(/^v/i, '')
      .split('-')[0]
      .split('.')
      .map((n) => Number(n) || 0)
  const pa = segments(a)
  const pb = segments(b)
  for (let i = 0; i < Math.max(pa.length, pb.length); i += 1) {
    const diff = (pa[i] || 0) - (pb[i] || 0)
    if (diff) return diff
  }
  return 0
}

export const humanSize = (bytes) => {
  if (!Number.isFinite(bytes) || bytes <= 0) return '—'
  const units = ['B', 'KB', 'MB', 'GB']
  let value = bytes
  let unit = 0
  while (value >= 1024 && unit < units.length - 1) {
    value /= 1024
    unit += 1
  }
  return `${value >= 10 || unit === 0 ? Math.round(value) : value.toFixed(1)} ${units[unit]}`
}

/** 构建号＝tag 末段数字；先剥掉渠道后缀，避免 `9160-dev` 被 Number 成 NaN */
export const buildOf = (tag) => {
  const parts = String(tag || '').replace(/^v/i, '').split('.')
  const last = String(parts[parts.length - 1] || '').split('-')[0]
  const n = Number(last)
  return Number.isFinite(n) ? n : 0
}

/**
 * 渠道判定：以 CI 的 tag 命名为准（`v0.2.91xx-dev` / `v0.2.91xx-beta`）。
 * 两处都判不出来时按 dev 兜底，并标记 `resolved: false` 供排查。
 */
export const channelDetail = (tag, name = '') => {
  const t = String(tag || '').toLowerCase()
  if (t.endsWith('-dev')) return { channel: 'dev', resolved: true }
  if (t.endsWith('-beta')) return { channel: 'beta', resolved: true }
  if (t.endsWith('-nightly')) return { channel: 'nightly', resolved: true }
  if (t.endsWith('-stable')) return { channel: 'stable', resolved: true }
  const n = String(name || '')
  if (n.includes('开发版') || /\(dev\)/i.test(n)) return { channel: 'dev', resolved: true }
  if (n.includes('测试版') || /\(beta\)/i.test(n)) return { channel: 'beta', resolved: true }
  return { channel: 'dev', resolved: false }
}

/** 最新判据：发布时间倒序；号段混用时纯数字排序会把已停用的号段顶到最前 */
export const sortByTime = (list) =>
  [...list].sort((a, b) => {
    const ta = Date.parse(a.publishedAt || '') || 0
    const tb = Date.parse(b.publishedAt || '') || 0
    if (tb !== ta) return tb - ta
    return compareVersion(b.version, a.version)
  })
