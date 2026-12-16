import { createRouter, createWebHistory, createWebHashHistory } from 'vue-router'
// 首页不走懒加载：它是绝大多数访问的落点，懒加载会多出「入口 → 首页分块」一次往返，
// 且分块里的样式要等 JS 执行后才注入，首屏会先按骨架样式画一遍再闪一下。即时加载后，
// 首页的 JS 随入口一起（已有 modulepreload，不额外请求），样式并入入口样式表、
// 也一并被服务端内联进 HTML——照面即完整，一条往返到底。其他路由照旧懒加载。
import HomeView from '../views/HomeView.vue'

/**
 * 路由表。
 *
 * 官网只有一种部署形态：GitHub Pages 静态站（hash 路由，深链接不会 404），
 * 同域名的 /api/* 由 Cloudflare Worker 接管。本地 `npm run dev` 用 history 路由。
 */
const history = __STATIC_EXPORT__ ? createWebHashHistory() : createWebHistory()

export const routes = [
  {
    path: '/',
    name: 'home',
    component: HomeView,
    meta: { title: '首页', group: '主要' }
  },
  {
    path: '/features',
    name: 'features',
    component: () => import('../views/FeaturesView.vue'),
    meta: { title: '功能特性', group: '主要' }
  },
  {
    path: '/how-it-works',
    name: 'how',
    component: () => import('../views/HowItWorksView.vue'),
    meta: { title: '工作原理', group: '主要' }
  },
  {
    path: '/scenarios',
    name: 'scenarios',
    component: () => import('../views/ScenariosView.vue'),
    meta: { title: '场景示例', group: '主要' }
  },
  {
    path: '/download',
    name: 'download',
    component: () => import('../views/DownloadView.vue'),
    meta: { title: '下载', group: '主要' }
  },
  {
    // 不装 App 先试一遍：整屏交给 public/demo/app.html，所以 no shell
    path: '/demo',
    name: 'demo',
    component: () => import('../views/DemoView.vue'),
    meta: { title: '界面试用', group: '主要', standalone: true }
  },
  {
    path: '/ask',
    name: 'ask',
    component: () => import('../views/AskView.vue'),
    meta: { title: 'AI 问答', group: '主要' }
  },
  {
    path: '/changelog',
    name: 'changelog',
    component: () => import('../views/ChangelogView.vue'),
    meta: { title: '更新日志', group: '内容' }
  },
  {
    path: '/changelog/:version',
    name: 'changelog-detail',
    component: () => import('../views/ChangelogDetailView.vue'),
    meta: { title: '版本详情', group: '内容' }
  },
  {
    path: '/docs',
    name: 'docs',
    component: () => import('../views/DocsView.vue'),
    meta: { title: '文档中心', group: '内容' }
  },
  {
    path: '/docs/:slug',
    name: 'docs-detail',
    component: () => import('../views/DocDetailView.vue'),
    meta: { title: '文档', group: '内容' }
  },
  {
    path: '/faq',
    name: 'faq',
    component: () => import('../views/FaqView.vue'),
    meta: { title: '常见问题', group: '内容' }
  },
  {
    path: '/roadmap',
    name: 'roadmap',
    component: () => import('../views/RoadmapView.vue'),
    meta: { title: '路线图', group: '内容' }
  },
  {
    path: '/about',
    name: 'about',
    component: () => import('../views/AboutView.vue'),
    meta: { title: '关于项目', group: '其他' }
  },
  {
    path: '/:pathMatch(.*)*',
    name: 'not-found',
    component: () => import('../views/NotFoundView.vue'),
    meta: { title: '页面不存在' }
  }
]

const router = createRouter({
  history,
  routes,
  scrollBehavior(to, from, saved) {
    if (saved) return saved
    if (to.hash) return { el: to.hash, top: 90, behavior: 'smooth' }
    return { top: 0 }
  }
})

router.afterEach((to) => {
  const title = to.meta?.title
  document.title = title && to.name !== 'home' ? `${title} · Happy Phone Agent` : 'Happy Phone Agent — 一句话，手机自己把事做完'
})

export default router
