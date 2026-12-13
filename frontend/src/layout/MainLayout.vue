<template>
  <div class="app-shell">
    <aside class="sidebar" :class="{ collapsed }">
      <div class="brand">
        <div class="brand-icon">
          <el-icon :size="18"><Cpu /></el-icon>
        </div>
        <div v-if="!collapsed" class="brand-meta">
          <div class="brand-name">Agent Platform</div>
          <div class="brand-sub">v2.5 · Enterprise AI</div>
        </div>
        <button class="collapse-btn" :title="collapsed ? '展开侧栏' : '收起侧栏'" @click="collapsed = !collapsed">
          <el-icon :size="14"><Expand v-if="collapsed" /><Fold v-else /></el-icon>
        </button>
      </div>

      <nav class="nav-scroll">
        <div v-for="group in navGroups" :key="group.title" class="nav-group">
          <div v-if="!collapsed" class="nav-group-title">{{ group.title }}</div>
          <router-link
            v-for="item in group.items"
            :key="item.path"
            :to="item.path"
            class="nav-item"
            :class="{ active: route.path === item.path }"
            :title="collapsed ? item.label : ''"
          >
            <el-icon :size="17"><component :is="item.icon" /></el-icon>
            <span v-if="!collapsed" class="nav-label">{{ item.label }}</span>
          </router-link>
        </div>
      </nav>

      <div class="sidebar-footer">
        <div v-if="!collapsed" class="dev-links">
          <a href="/swagger-ui/index.html" target="_blank" rel="noreferrer">OpenAPI</a>
          <span>·</span>
          <a href="/actuator/prometheus" target="_blank" rel="noreferrer">Prometheus</a>
        </div>

        <div class="health-pill" :class="healthStatus === 'UP' ? 'ok' : 'warn'" :title="healthText">
          <span class="dot" />
          <span v-if="!collapsed" class="health-txt">{{ healthText }}</span>
        </div>

        <div class="user-card">
          <div class="user-avatar">{{ userInitial }}</div>
          <div v-if="!collapsed" class="user-info">
            <div class="user-name">{{ authStore.user?.nickname || authStore.user?.username || '用户' }}</div>
            <div class="user-role">{{ authStore.user?.role || 'USER' }}</div>
          </div>
          <el-tooltip content="退出登录" placement="right">
            <button class="logout-btn" @click="handleLogout">
              <el-icon :size="15"><SwitchButton /></el-icon>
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

const collapsed = ref(window.innerWidth < 1080)
const healthStatus = ref('UP')
const healthText = ref('服务正常')

const navGroups = [
  {
    title: '智能体工作台',
    items: [
      { path: '/chat', label: '对话工作台', icon: 'ChatDotRound' },
      { path: '/agents', label: 'Agent 工坊', icon: 'MagicStick' },
    ],
  },
  {
    title: '知识与评测',
    items: [
      { path: '/knowledge', label: '知识库 RAG', icon: 'Collection' },
      { path: '/eval', label: 'RAG 评测台', icon: 'TrendCharts' },
    ],
  },
  {
    title: '平台治理',
    items: [
      { path: '/logs', label: '可观测审计', icon: 'DataAnalysis' },
      { path: '/settings', label: 'API 模型与 MCP', icon: 'Setting' },
    ],
  },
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
    healthText.value = `${h?.status === 'UP' ? '在线' : '降级'} · ${emb}`
  } catch {
    healthStatus.value = 'WARN'
    healthText.value = '检测异常'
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
  width: 212px;
  background: #0b1120;
  color: #cbd5e1;
  display: flex;
  flex-direction: column;
  padding: 14px 12px;
  flex-shrink: 0;
  border-right: 1px solid rgba(255, 255, 255, 0.06);
  transition: width 0.2s ease;
}
.sidebar.collapsed {
  width: 68px;
  padding: 14px 10px;
}

.brand {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 4px 4px 16px;
  border-bottom: 1px solid rgba(255, 255, 255, 0.06);
  margin-bottom: 12px;
}
.brand-icon {
  width: 34px;
  height: 34px;
  border-radius: 9px;
  background: var(--primary-grad);
  display: flex;
  align-items: center;
  justify-content: center;
  color: #fff;
  flex-shrink: 0;
}
.brand-meta { flex: 1; min-width: 0; }
.brand-name { font-size: 14px; font-weight: 700; color: #f8fafc; letter-spacing: -0.01em; }
.brand-sub { font-size: 10.5px; color: #64748b; margin-top: 1px; }

.collapse-btn {
  background: transparent;
  border: none;
  color: #64748b;
  cursor: pointer;
  padding: 5px;
  border-radius: 6px;
  display: flex;
  align-items: center;
  justify-content: center;
}
.collapse-btn:hover { background: rgba(255, 255, 255, 0.08); color: #e2e8f0; }

.nav-scroll {
  flex: 1;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 14px;
}
.nav-group { display: flex; flex-direction: column; gap: 2px; }
.nav-group-title {
  font-size: 10.5px;
  font-weight: 600;
  text-transform: uppercase;
  letter-spacing: 0.06em;
  color: #475569;
  padding: 0 10px 4px;
}

.nav-item {
  position: relative;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 9px 11px;
  border-radius: 8px;
  color: #94a3b8;
  text-decoration: none;
  font-size: 13.5px;
  font-weight: 500;
  transition: all 0.14s ease;
}
.sidebar.collapsed .nav-item {
  justify-content: center;
  padding: 10px 0;
}
.nav-item:hover {
  background: rgba(255, 255, 255, 0.05);
  color: #f1f5f9;
}
.nav-item.active {
  background: rgba(99, 102, 241, 0.18);
  color: #ffffff;
  font-weight: 600;
}
.nav-item.active::before {
  content: '';
  position: absolute;
  left: 0;
  top: 7px;
  bottom: 7px;
  width: 3px;
  border-radius: 0 3px 3px 0;
  background: #818cf8;
}

.sidebar-footer {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding-top: 12px;
  border-top: 1px solid rgba(255, 255, 255, 0.06);
}
.dev-links {
  display: flex;
  justify-content: center;
  gap: 8px;
  font-size: 11px;
  color: #475569;
}
.dev-links a { color: #94a3b8; text-decoration: none; }
.dev-links a:hover { color: #e2e8f0; }

.health-pill {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 7px;
  font-size: 11px;
  padding: 6px 8px;
  border-radius: 7px;
  background: rgba(255, 255, 255, 0.04);
  color: #94a3b8;
}
.health-pill .dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: #22c55e;
  flex-shrink: 0;
}
.health-pill.warn .dot { background: #f59e0b; }
.health-txt { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }

.user-card {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 7px 8px;
  border-radius: 9px;
  background: rgba(255, 255, 255, 0.04);
}
.sidebar.collapsed .user-card {
  flex-direction: column;
  padding: 6px 4px;
}
.user-avatar {
  width: 30px;
  height: 30px;
  border-radius: 8px;
  background: #1e293b;
  color: #e2e8f0;
  border: 1px solid rgba(255, 255, 255, 0.08);
  display: flex;
  align-items: center;
  justify-content: center;
  font-weight: 700;
  font-size: 12.5px;
  flex-shrink: 0;
}
.user-info { flex: 1; min-width: 0; }
.user-name { font-size: 12.5px; font-weight: 600; color: #f8fafc; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.user-role { font-size: 10.5px; color: #64748b; }
.logout-btn {
  background: transparent;
  border: none;
  color: #64748b;
  cursor: pointer;
  padding: 5px;
  border-radius: 6px;
}
.logout-btn:hover { background: rgba(239, 68, 68, 0.14); color: #f87171; }

.main-content {
  flex: 1;
  min-width: 0;
  height: 100%;
  overflow: hidden;
  background: var(--bg-page);
}
</style>
