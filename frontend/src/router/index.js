// 路由配置:createWebHistory(无 # 的 HTML5 模式)
// 结构:MainLayout 作为公共布局外壳,"/"下挂 chat / knowledge / logs 三个业务页
import { createRouter, createWebHistory } from 'vue-router'

// 路由表:组件全部用动态 import 懒加载,按页拆分 chunk
const routes = [
  {
    path: '/',
    // 布局路由:左侧菜单 + 右侧内容区(内含 <router-view />)都由 MainLayout 提供
    component: () => import('../layout/MainLayout.vue'),
    children: [
      // 根路径直接重定向到对话页
      { path: '', redirect: '/chat' },
      // 智能体对话页(SSE 流式聊天)
      { path: '/chat', name: 'chat', component: () => import('../views/chat/ChatView.vue'), meta: { title: '对话' } },
      // 知识库页(上传文档 / 向量检索)
      { path: '/knowledge', name: 'knowledge', component: () => import('../views/knowledge/KBView.vue'), meta: { title: '知识库' } },
      // 工具调用日志页(目前为界面骨架)
      { path: '/logs', name: 'logs', component: () => import('../views/logs/LogView.vue'), meta: { title: '工具日志' } },
    ],
  },
]

const router = createRouter({
  // HTML5 History 模式:URL 干净无 #,刷新时由 vite / 服务器回退到 index.html
  history: createWebHistory(),
  routes,
})

// 全局后置钩子:每次路由切换后按 meta.title 更新浏览器标签页标题
router.afterEach((to) => {
  document.title = to.meta.title ? `${to.meta.title} - AI 智能体平台` : 'AI 智能体平台'
})

export default router
