import { createRouter, createWebHistory } from 'vue-router'
import { getToken } from '../api/request'

const routes = [
  {
    path: '/login',
    name: 'login',
    component: () => import('../views/login/LoginView.vue'),
    meta: { title: '登录', public: true },
  },
  {
    path: '/',
    component: () => import('../layout/MainLayout.vue'),
    children: [
      { path: '', redirect: '/chat' },
      { path: '/chat', name: 'chat', component: () => import('../views/chat/ChatView.vue'), meta: { title: '对话工作台' } },
      { path: '/agents', name: 'agents', component: () => import('../views/agents/AgentView.vue'), meta: { title: 'Agent 工坊' } },
      { path: '/knowledge', name: 'knowledge', component: () => import('../views/knowledge/KBView.vue'), meta: { title: '知识库 (RAG)' } },
      { path: '/kb', redirect: '/knowledge' },
      { path: '/eval', name: 'eval', component: () => import('../views/eval/EvalView.vue'), meta: { title: 'RAG 评测台' } },
      { path: '/logs', name: 'logs', component: () => import('../views/logs/LogView.vue'), meta: { title: '可观测审计' } },
      { path: '/checkpoints', name: 'checkpoints', component: () => import('../views/checkpoint/CheckpointsView.vue'), meta: { title: 'Checkpoint 恢复中心' } },
      { path: '/sandbox', name: 'sandbox', component: () => import('../views/sandbox/SandboxView.vue'), meta: { title: '代码沙箱' } },
      { path: '/settings', name: 'settings', component: () => import('../views/settings/SettingsView.vue'), meta: { title: '模型与 MCP' } },
    ],
  },
  { path: '/:pathMatch(.*)*', redirect: '/chat' },
]

const router = createRouter({
  history: createWebHistory(),
  routes,
})

router.beforeEach((to) => {
  const authed = Boolean(getToken())
  if (!to.meta.public && !authed) {
    return { path: '/login', query: { redirect: to.fullPath } }
  }
  if (to.path === '/login' && authed) {
    return '/chat'
  }
  return true
})

router.afterEach((to) => {
  document.title = to.meta.title ? `${to.meta.title} - Agent Platform` : 'Agent Platform'
})

// Auto-recover if a lazy chunk hash became stale after a new frontend deployment
router.onError((err, to) => {
  const msg = String(err?.message || err || '')
  if (msg.includes('Failed to fetch dynamically imported module') || msg.includes('Importing a module script failed')) {
    const key = 'agy_chunk_reload_' + (to?.fullPath || '')
    if (!sessionStorage.getItem(key)) {
      sessionStorage.setItem(key, '1')
      window.location.assign(to?.fullPath || window.location.href)
    }
  }
})

export default router
