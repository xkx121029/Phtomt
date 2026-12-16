/**
 * 路由表与端点清单的唯一来源。
 *
 * 官网现在只有两种形态：GitHub Pages 静态站 + Cloudflare Worker（只接管 /api/*）。
 * 这份清单同时被静态快照与 Worker 数据脚本消费，避免「文档说有的端点实际不存在」。
 */

/** 前端路由表（同时驱动 sitemap 与站内引导清单） */
export const SITE_ROUTES = [
  { path: '/', name: 'home', title: '首页', group: '主要' },
  { path: '/features', name: 'features', title: '功能特性', group: '主要' },
  { path: '/how-it-works', name: 'how', title: '工作原理', group: '主要' },
  { path: '/scenarios', name: 'scenarios', title: '场景示例', group: '主要' },
  { path: '/download', name: 'download', title: '下载', group: '主要' },
  { path: '/ask', name: 'ask', title: 'AI 问答', group: '主要' },
  { path: '/changelog', name: 'changelog', title: '更新日志', group: '内容' },
  { path: '/changelog/:version', name: 'changelog-detail', title: '版本详情', group: '内容' },
  { path: '/docs', name: 'docs', title: '文档中心', group: '内容' },
  { path: '/docs/:slug', name: 'docs-detail', title: '文档详情', group: '内容' },
  { path: '/faq', name: 'faq', title: '常见问题', group: '内容' },
  { path: '/roadmap', name: 'roadmap', title: '路线图', group: '内容' },
  { path: '/about', name: 'about', title: '关于项目', group: '其他' }
]

/** 公开端点：无需鉴权，供官网前端、已安装客户端与第三方只读消费 */
export const PUBLIC_ENDPOINTS = [
  { method: 'GET', path: '/api/health', desc: '服务健康检查与内容集合计数' },
  { method: 'GET', path: '/api/site', desc: '站点元信息 + 最新版本 + 下载统计' },
  { method: 'GET', path: '/api/bootstrap', desc: '首屏聚合：站点 / 特性 / 版本 / 更新 / FAQ / 文档索引' },
  { method: 'GET', path: '/api/features', desc: '功能特性列表' },
  { method: 'GET', path: '/api/releases', desc: '版本列表，支持 ?channel=stable|beta|nightly|dev|all &limit=' },
  { method: 'GET', path: '/api/releases/latest', desc: '最新可下载版本，支持 ?channel=' },
  { method: 'GET', path: '/api/releases/:version', desc: '指定版本详情' },
  { method: 'GET', path: '/api/changelog', desc: '更新日志，支持 ?limit= 或 ?page=&size=' },
  { method: 'GET', path: '/api/changelog/:version', desc: '指定版本的更新记录' },
  { method: 'GET', path: '/api/docs', desc: '文档索引（不含正文）' },
  { method: 'GET', path: '/api/docs/:slug', desc: '单篇文档（含 Markdown 正文）' },
  { method: 'GET', path: '/api/faq', desc: '常见问题，支持 ?group=' },
  { method: 'GET', path: '/api/scenarios', desc: '场景示例，支持 ?category=' },
  { method: 'GET', path: '/api/roadmap', desc: '路线图：阶段与条目' },
  { method: 'GET', path: '/api/stats', desc: '下载统计：总量 / 分版本 / 近 14 天' },
  { method: 'GET', path: '/api/routes', desc: '站点路由表与端点清单' },
  { method: 'GET', path: '/api/ai/status', desc: '站点问答是否可用，以及助手名、开场白、推荐提问与是否允许带路' },
  {
    method: 'POST',
    path: '/api/ai/chat',
    desc: '站点问答：请求体 { messages: [{ role: "user" | "assistant", content }] }，以 SSE 流式返回 delta / done / error。回答里的 [[go:<路径>|<去处名>]] 是站内引导标记，由前端解析后直接跳转'
  },
  { method: 'GET', path: '/api/download/latest', desc: '重定向到最新版（GitHub / Gitee Release）' },
  { method: 'GET', path: '/api/download/:version', desc: '下载指定版本：302 到 Release 资产，计入统计' },
  { method: 'GET', path: '/api/download/sources/:version', desc: '该版本在 GitHub / Gitee 上的候选资产地址（供浏览器按首字节时间择优）' },
  {
    method: 'GET',
    path: '/api/update/check',
    desc: '客户端检查更新：?channel=stable|beta|dev|nightly&version=&build=，按频道矩阵判定是否升级并返回下载信息'
  },
  { method: 'GET', path: '/api/update/download/:version', desc: '旧客户端兼容入口：同样 302 到 Release 资产' },
  {
    method: 'POST',
    path: '/api/feedback',
    desc: '客户端执行数据反馈（用户主动开启后上报）：只接收动作类型 / 成败 / 耗时 / token 用量等脱敏字段，不接收任务文本、输入内容、截图、包名与设备标识；返回 202 与记录 id'
  }
]
