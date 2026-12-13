<template>
  <div class="app-shell">
    <aside class="sidebar">
      <div class="brand">
        <div class="brand-icon">
          <el-icon :size="20"><Cpu /></el-icon>
        </div>
        <div class="brand-meta">
          <div class="brand-name">Agent Platform</div>
          <div class="brand-sub">v2.4 · Two-Stage RAG</div>
        </div>
      </div>

      <nav class="nav-list">
        <router-link
          v-for="item in navItems"
          :key="item.path"
          :to="item.path"
          class="nav-item"
          :class="{ active: route.path === item.path }"
        >
          <el-icon :size="18"><component :is="item.icon" /></el-icon>
          <span>{{ item.label }}</span>
        </router-link>
      </nav>

      <div class="sidebar-footer">
        <div class="dev-links">
          <a href="/swagger-ui/index.html" target="_blank" rel="noreferrer">OpenAPI 文档</a>
          <span>·</span>
          <a href="/actuator/prometheus" target="_blank" rel="noreferrer">Prometheus</a>
        </div>
        <div class="health-pill" :class="healthStatus === 'UP' ? 'ok' : 'warn'">
          <span class="dot" />
          <span>{{ healthText }}</span>
        </div>

        <div class="user-card">
          <div class="user-avatar">{{ userInitial }}</div>
          <div class="user-info">
            <div class="user-name">{{ authStore.user?.nickname || authStore.user?.username || '用户' }}</div>
            <div class="user-role">{{ authStore.user?.role || 'USER' }}</div>
          </div>
          <el-tooltip content="退出登录" placement="top">
            <button class="logout-btn" @click="handleLogout">
              <el-icon><SwitchButton /></el-icon>
            </button>
          </el-tooltip>
        </div>
      </div>
    </aside>

    <main class="main-content">
      <router-view />
    </main>
  </div>
</template>

<script setup>
import { ref, computed, onMounted } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useAuthStore } from '../stores/auth'
import request from '../api/request'

const route = useRoute()
const router = useRouter()
const authStore = useAuthStore()

const healthStatus = ref('UP')
const healthText = ref('MySQL · Redis · Qdrant')

const navItems = [
  { path: '/chat', label: '对话工作台', icon: 'ChatDotRound' },
  { path: '/agents', label: 'Agent 工坊', icon: 'MagicStick' },
  { path: '/knowledge', label: '知识库 RAG', icon: 'Collection' },
  { path: '/eval', label: 'RAG 评测台', icon: 'TrendCharts' },
  { path: '/logs', label: '可观测审计', icon: 'DataAnalysis' },
  { path: '/settings', label: '模型与 MCP', icon: 'Setting' },
]

const userInitial = computed(() => {
  const n = authStore.user?.nickname || authStore.user?.username || 'U'
  return n.slice(0, 1).toUpperCase()
})

onMounted(async () => {
  try {
    if (!authStore.user) await authStore.fetchMe()
    const h = await request.get('/health')
    healthStatus.value = h?.status || 'UP'
    const emb = h?.components?.embedding?.model || 'text-embedding-v4'
    healthText.value = `${h?.status === 'UP' ? '服务正常' : '部分降级'} · ${emb}`
  } catch {
    healthStatus.value = 'WARN'
    healthText.value = '状态检测失败'
  }
})

async function handleLogout() {
  await authStore.logout()
  router.replace('/login')
}
</script>

<style scoped>
.app-shell {
  display: flex;
  width: 100%;
  height: 100%;
  overflow: hidden;
}

.sidebar {
  width: 224px;
  background: #0f172a;
  color: #e2e8f0;
  display: flex;
  flex-direction: column;
  padding: 18px 14px;
  flex-shrink: 0;
}

.brand {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 4px 6px 20px;
  border-bottom: 1px solid rgba(255, 255, 255, 0.08);
  margin-bottom: 14px;
}

.brand-icon {
  width: 38px;
  height: 38px;
  border-radius: 11px;
  background: var(--primary-grad);
  display: flex;
  align-items: center;
  justify-content: center;
  color: #fff;
  box-shadow: 0 4px 12px rgba(79, 70, 229, 0.45);
}

.brand-name {
  font-size: 15px;
  font-weight: 700;
  color: #fff;
}

.brand-sub {
  font-size: 11px;
  color: #94a3b8;
  margin-top: 2px;
}

.nav-list {
  flex: 1;
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.nav-item {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 11px 12px;
  border-radius: 10px;
  color: #94a3b8;
  text-decoration: none;
  font-size: 14px;
  font-weight: 500;
  transition: all 0.16s ease;
}

.nav-item:hover {
  background: rgba(255, 255, 255, 0.06);
  color: #f8fafc;
}

.nav-item.active {
  background: var(--primary-grad);
  color: #fff;
  box-shadow: 0 4px 14px rgba(79, 70, 229, 0.35);
}

.sidebar-footer {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding-top: 12px;
  border-top: 1px solid rgba(255, 255, 255, 0.08);
}

.dev-links {
  display: flex;
  justify-content: center;
  gap: 8px;
  font-size: 11.5px;
  color: #64748b;
}
.dev-links a {
  color: #94a3b8;
  text-decoration: none;
}
.dev-links a:hover {
  color: #e2e8f0;
  text-decoration: underline;
}

.health-pill {
  display: flex;
  align-items: center;
  gap: 7px;
  font-size: 11.5px;
  padding: 6px 10px;
  border-radius: 8px;
  background: rgba(255, 255, 255, 0.05);
  color: #cbd5e1;
}
.health-pill .dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: #22c55e;
  flex-shrink: 0;
}
.health-pill.warn .dot {
  background: #f59e0b;
}

.user-card {
  display: flex;
  align-items: center;
  gap: 9px;
  padding: 8px 10px;
  border-radius: 10px;
  background: rgba(255, 255, 255, 0.06);
}

.user-avatar {
  width: 32px;
  height: 32px;
  border-radius: 9px;
  background: #334155;
  color: #fff;
  display: flex;
  align-items: center;
  justify-content: center;
  font-weight: 700;
  font-size: 13px;
}

.user-info {
  flex: 1;
  min-width: 0;
}
.user-name {
  font-size: 13px;
  font-weight: 600;
  color: #f8fafc;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.user-role {
  font-size: 11px;
  color: #94a3b8;
}

.logout-btn {
  background: transparent;
  border: none;
  color: #94a3b8;
  cursor: pointer;
  padding: 6px;
  border-radius: 6px;
}
.logout-btn:hover {
  background: rgba(239, 68, 68, 0.16);
  color: #f87171;
}

.main-content {
  flex: 1;
  min-width: 0;
  height: 100%;
  overflow: hidden;
  background: var(--bg-page);
}
</style>
