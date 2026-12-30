<template>
  <div class="linear-shell" :class="{ collapsed: isCollapsed }">
    <!-- Single Unified Linear Sidebar (NO double-sidebar!) -->
    <aside class="linear-sidebar">
      <!-- Top Workspace Bar -->
      <div class="ws-bar">
        <button class="ws-brand" @click="router.push('/chat')" title="Agent Platform">
          <span class="ws-logo" aria-hidden="true">
            <svg width="16" height="16" viewBox="0 0 16 16" fill="none">
              <rect width="16" height="16" rx="4" fill="#18181B" />
              <path d="M4.2 10.8L10.8 4.2M4.2 7.5L7.5 4.2M7.5 11.8L11.8 7.5" stroke="#fff" stroke-width="1.5" stroke-linecap="round" />
            </svg>
          </span>
          <span v-show="!isCollapsed" class="ws-name">Agent Platform</span>
        </button>

        <div v-show="!isCollapsed" class="ws-actions">
          <button class="icon-btn" title="命令面板 (Ctrl+K)" @click="openCmdPalette">
            <el-icon :size="14"><Search /></el-icon>
          </button>
          <button class="icon-btn compose-btn" title="新建对话" @click="handleNewChat">
            <el-icon :size="14"><EditPen /></el-icon>
          </button>
        </div>
      </div>

      <!-- Primary Navigation -->
      <nav class="nav-list">
        <router-link
          v-for="item in navItems"
          :key="item.path"
          :to="item.path"
          class="nav-row"
          :class="{ active: isNavActive(item.path) }"
          :title="isCollapsed ? item.label : undefined"
        >
          <el-icon class="nav-ico" :size="15"><component :is="item.icon" /></el-icon>
          <span v-show="!isCollapsed" class="nav-label">{{ item.label }}</span>
        </router-link>
      </nav>

      <!-- Integrated Recent Conversations (inside the SAME sidebar) -->
      <div v-show="!isCollapsed" class="sessions-section">
        <div class="section-head">
          <span>最近对话</span>
          <button class="mini-add-btn" title="新建对话" @click="handleNewChat">
            <el-icon :size="12"><Plus /></el-icon>
          </button>
        </div>
        <div class="sessions-scroll">
          <div
            v-for="s in chatStore.sessions"
            :key="s.id"
            class="session-row"
            :class="{ active: route.path === '/chat' && chatStore.currentSessionId === s.id }"
            @click="openSession(s.id)"
          >
            <span class="session-dot" />
            <span class="session-title">{{ s.title || '新对话' }}</span>
            <span class="session-ops" @click.stop>
              <button class="op-ico" title="重命名" @click="handleRenameSession(s)">
                <el-icon :size="12"><Edit /></el-icon>
              </button>
              <button class="op-ico danger" title="删除" @click="handleDeleteSession(s.id)">
                <el-icon :size="12"><Delete /></el-icon>
              </button>
            </span>
          </div>
          <div v-if="!chatStore.sessions.length" class="sessions-empty">暂无对话记录</div>
        </div>
      </div>

      <!-- Minimal Bottom Bar -->
      <div class="sidebar-footer">
        <div class="user-row" :title="`${authStore.user?.nickname || authStore.user?.username} · ${healthText}`">
          <span class="user-avatar">
            {{ (authStore.user?.nickname || authStore.user?.username || 'U').slice(0, 1).toUpperCase() }}
            <span class="status-dot" :class="{ ok: healthOk }" />
          </span>
          <span v-show="!isCollapsed" class="user-name">
            {{ authStore.user?.nickname || authStore.user?.username || '用户' }}
          </span>
          <div v-show="!isCollapsed" class="footer-icons">
            <a class="icon-btn" href="/swagger-ui/index.html" target="_blank" rel="noopener" title="OpenAPI 文档">
              <el-icon :size="13"><Document /></el-icon>
            </a>
            <button class="icon-btn" title="收起侧边栏" @click="isCollapsed = !isCollapsed">
              <el-icon :size="13"><Fold /></el-icon>
            </button>
            <button class="icon-btn" title="退出登录" @click="handleLogout">
              <el-icon :size="13"><SwitchButton /></el-icon>
            </button>
          </div>
        </div>
        <button v-show="isCollapsed" class="icon-btn expand-btn" title="展开侧边栏" @click="isCollapsed = false">
          <el-icon :size="14"><Expand /></el-icon>
        </button>
      </div>
    </aside>

    <!-- Linear Signature Floating Rounded Inset Workspace -->
    <main class="linear-canvas">
      <router-view />
    </main>

    <!-- Linear Command Palette (Ctrl+K / Cmd+K) -->
    <div v-if="cmdOpen" class="cmd-backdrop" @click.self="cmdOpen = false">
      <div class="cmd-dialog">
        <div class="cmd-input-row">
          <el-icon class="cmd-search-ico" :size="15"><Search /></el-icon>
          <input
            ref="cmdInputRef"
            v-model="cmdQuery"
            class="cmd-input"
            placeholder="搜索页面、切换智能体或执行快捷操作…"
            @keydown.esc="cmdOpen = false"
            @keydown.enter.prevent="runFirstCmd"
          />
          <kbd class="kbd-hint">ESC</kbd>
        </div>
        <div class="cmd-list">
          <button
            v-for="item in filteredCommands"
            :key="item.id"
            class="cmd-item"
            @click="executeCmd(item)"
          >
            <el-icon :size="14"><component :is="item.icon" /></el-icon>
            <span class="cmd-label">{{ item.label }}</span>
            <span class="cmd-tag">{{ item.group }}</span>
          </button>
          <div v-if="!filteredCommands.length" class="cmd-empty">无匹配命令</div>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup>
import { ref, computed, nextTick, watch, onMounted, onUnmounted } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useAuthStore } from '../stores/auth'
import { useChatStore } from '../stores/chat'
import request from '../api/request'

const route = useRoute()
const router = useRouter()
const authStore = useAuthStore()
const chatStore = useChatStore()

const healthOk = ref(false)
const healthText = ref('服务连接中…')
const isCollapsed = ref(window.innerWidth < 1024)
const cmdOpen = ref(false)
const cmdQuery = ref('')
const cmdInputRef = ref(null)

const navItems = [
  { path: '/chat', label: '对话', icon: 'ChatDotRound' },
  { path: '/agents', label: '智能体', icon: 'Cpu' },
  { path: '/knowledge', label: '知识库', icon: 'Collection' },
  { path: '/eval', label: 'RAG 评测', icon: 'DataLine' },
  { path: '/logs', label: '审计日志', icon: 'Monitor' },
  { path: '/checkpoints', label: '恢复中心', icon: 'VideoPlay' },
  { path: '/sandbox', label: '代码沙箱', icon: 'Tools' },
  { path: '/settings', label: '模型与 MCP', icon: 'Setting' },
]

function isNavActive(path) {
  return route.path === path || route.path.startsWith(path + '/')
}

const commandItems = computed(() => {
  const base = [
    { id: 'new-chat', label: '新建对话', group: '操作', icon: 'EditPen', run: () => handleNewChat() },
    { id: 'add-model', label: '添加自定义 API 模型', group: '设置', icon: 'Plus', run: () => router.push('/settings') },
    ...navItems.map((n) => ({
      id: `nav-${n.path}`,
      label: `前往 ${n.label}`,
      group: '导航',
      icon: n.icon,
      run: () => router.push(n.path),
    })),
    ...chatStore.agents.map((a) => ({
      id: `agent-${a.id}`,
      label: `切换智能体：${a.name}`,
      group: 'Agent',
      icon: 'Cpu',
      run: () => switchAgent(a.id),
    })),
  ]
  return base
})

const filteredCommands = computed(() => {
  const q = cmdQuery.value.trim().toLowerCase()
  if (!q) return commandItems.value
  return commandItems.value.filter(
    (item) => item.label.toLowerCase().includes(q) || item.group.toLowerCase().includes(q)
  )
})

function openCmdPalette() {
  cmdQuery.value = ''
  cmdOpen.value = true
  nextTick(() => cmdInputRef.value?.focus())
}

function executeCmd(item) {
  cmdOpen.value = false
  item.run()
}

function runFirstCmd() {
  if (filteredCommands.value.length) {
    executeCmd(filteredCommands.value[0])
  }
}

function onKeydown(e) {
  if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 'k') {
    e.preventDefault()
    if (cmdOpen.value) cmdOpen.value = false
    else openCmdPalette()
  }
}

function onResize() {
  if (window.innerWidth < 1024 && !isCollapsed.value) {
    isCollapsed.value = true
  }
}

async function handleNewChat() {
  try {
    await chatStore.createSession()
    if (route.path !== '/chat') {
      router.push('/chat')
    }
  } catch (e) {
    ElMessage.error(e?.message || '新建对话失败')
  }
}

/**
 * 命令面板切换智能体（B-14，最小惊讶原则）：
 * 选择智能体后开启一个新会话草稿，避免把已有历史会话静默绑定到新智能体；
 * 新会话创建失败则保留当前会话，仅更新本地选中项。
 */
async function switchAgent(agentId) {
  chatStore.selectedAgentId = agentId
  try {
    await chatStore.createSession()
  } catch {
    // 保留当前会话，仅更新本地选中项
  }
  if (route.path !== '/chat') {
    router.push('/chat')
  }
}

function openSession(id) {
  chatStore.currentSessionId = id
  if (route.path !== '/chat') {
    router.push('/chat')
  }
}

async function handleRenameSession(s) {
  try {
    const { value } = await ElMessageBox.prompt('请输入新的会话标题', '重命名会话', {
      inputValue: s.title,
      inputPattern: /\S+/,
      inputErrorMessage: '标题不能为空',
    })
    await chatStore.renameSession(s, value)
    ElMessage.success('已重命名')
  } catch {
    // cancelled
  }
}

async function handleDeleteSession(id) {
  try {
    await chatStore.deleteSession(id)
    if (!chatStore.sessions.length && route.path === '/chat') {
      await chatStore.createSession()
    }
  } catch (e) {
    ElMessage.error(e?.message || '删除失败')
  }
}

async function handleLogout() {
  await authStore.logout()
  chatStore.reset()
  router.replace('/login')
}

// 退出登录 / 401 被 SPA 重定向到登录页时，清空上一账号在单例 chat store 中的残留，
// 避免换号后侧边栏仍展示旧账号会话、智能体或误把旧会话 id 带到新账号请求上。
watch(
  () => route.path,
  (to) => {
    if (to === '/login') chatStore.reset()
  }
)

onMounted(async () => {
  window.addEventListener('resize', onResize)
  window.addEventListener('keydown', onKeydown)
  if (!chatStore.initialized) {
    chatStore.bootstrap().catch(() => {})
  }
  try {
    const data = await request.get('/health')
    healthOk.value = data?.status === 'UP'
    healthText.value = healthOk.value
      ? `在线 · ${data.components?.embedding?.model || 'text-embedding-v4'}`
      : '服务异常'
  } catch {
    healthOk.value = false
    healthText.value = '离线'
  }
})

onUnmounted(() => {
  window.removeEventListener('resize', onResize)
  window.removeEventListener('keydown', onKeydown)
})
</script>

<style scoped>
.linear-shell {
  display: flex;
  width: 100%;
  height: 100vh;
  overflow: hidden;
  background: var(--bg-app);
}

/* ===== Single Unified Linear Sidebar ===== */
.linear-sidebar {
  width: 232px;
  background: var(--bg-app);
  display: flex;
  flex-direction: column;
  padding: 10px 10px 10px 12px;
  flex-shrink: 0;
  transition: width 0.16s ease;
  user-select: none;
}

.linear-shell.collapsed .linear-sidebar {
  width: 56px;
  padding: 10px 8px;
  align-items: center;
}

/* Workspace Header Row */
.ws-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  height: 32px;
  margin-bottom: 10px;
  width: 100%;
}

.ws-brand {
  display: flex;
  align-items: center;
  gap: 8px;
  background: transparent;
  border: none;
  padding: 4px 6px;
  border-radius: 6px;
  cursor: pointer;
  color: var(--text-main);
  min-width: 0;
  transition: background 0.12s;
}
.ws-brand:hover {
  background: var(--bg-hover);
}
.ws-logo {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}
.ws-name {
  font-size: 13px;
  font-weight: 600;
  letter-spacing: -0.015em;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.ws-actions {
  display: flex;
  align-items: center;
  gap: 3px;
  flex-shrink: 0;
}

.icon-btn {
  width: 26px;
  height: 26px;
  border-radius: 6px;
  border: 1px solid transparent;
  background: transparent;
  color: var(--text-sub);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
  text-decoration: none;
  transition: background 0.12s, color 0.12s, border-color 0.12s;
}
.icon-btn:hover {
  background: var(--bg-hover);
  color: var(--text-main);
}
.compose-btn {
  background: #ffffff;
  border-color: var(--border-strong);
  color: var(--text-main);
  box-shadow: 0 1px 2px rgba(0, 0, 0, 0.04);
}
.compose-btn:hover {
  background: #f8f9fb;
  border-color: rgba(0, 0, 0, 0.22);
}

/* Primary Nav */
.nav-list {
  display: flex;
  flex-direction: column;
  gap: 1px;
  width: 100%;
}

.nav-row {
  display: flex;
  align-items: center;
  gap: 9px;
  height: 30px;
  padding: 0 8px;
  border-radius: 6px;
  color: var(--text-sub);
  text-decoration: none;
  font-size: 13px;
  font-weight: 500;
  transition: background 0.12s, color 0.12s;
}
.linear-shell.collapsed .nav-row {
  justify-content: center;
  padding: 0;
  width: 34px;
  height: 34px;
}
.nav-row:hover {
  background: var(--bg-hover);
  color: var(--text-main);
}
.nav-row.active {
  background: var(--bg-active);
  color: var(--text-main);
}
.nav-ico {
  flex-shrink: 0;
  opacity: 0.82;
}
.nav-row.active .nav-ico {
  opacity: 1;
  color: var(--text-main);
}

/* Integrated Recent Conversations */
.sessions-section {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
  margin-top: 14px;
  padding-top: 12px;
  border-top: 1px solid var(--border-subtle);
}

.section-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0 8px 6px;
  font-size: 11px;
  font-weight: 500;
  color: var(--text-muted);
  letter-spacing: 0.02em;
}

.mini-add-btn {
  width: 20px;
  height: 20px;
  border: none;
  border-radius: 4px;
  background: transparent;
  color: var(--text-muted);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
}
.mini-add-btn:hover {
  background: var(--bg-hover);
  color: var(--text-main);
}

.sessions-scroll {
  flex: 1;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 1px;
}

.session-row {
  display: flex;
  align-items: center;
  gap: 7px;
  height: 28px;
  padding: 0 6px 0 8px;
  border-radius: 6px;
  cursor: pointer;
  color: var(--text-sub);
  font-size: 12.5px;
  transition: background 0.1s, color 0.1s;
}
.session-row:hover {
  background: var(--bg-hover);
  color: var(--text-main);
}
.session-row.active {
  background: var(--bg-active);
  color: var(--text-main);
}

.session-dot {
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: var(--text-muted);
  flex-shrink: 0;
  opacity: 0.55;
}
.session-row.active .session-dot {
  background: var(--primary);
  opacity: 1;
}

.session-title {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.session-ops {
  display: none;
  align-items: center;
  gap: 2px;
  flex-shrink: 0;
}
.session-row:hover .session-ops {
  display: inline-flex;
}

.op-ico {
  width: 20px;
  height: 20px;
  border: none;
  border-radius: 4px;
  background: transparent;
  color: var(--text-muted);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
}
.op-ico:hover {
  background: rgba(0, 0, 0, 0.06);
  color: var(--text-main);
}
.op-ico.danger:hover {
  color: var(--red);
}

.sessions-empty {
  padding: 10px 8px;
  font-size: 12px;
  color: var(--text-muted);
}

/* Minimal Footer */
.sidebar-footer {
  margin-top: auto;
  padding-top: 8px;
  border-top: 1px solid var(--border-subtle);
  width: 100%;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.user-row {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 4px 4px;
  border-radius: 6px;
}
.linear-shell.collapsed .user-row {
  justify-content: center;
  padding: 4px 0;
}

.user-avatar {
  position: relative;
  width: 24px;
  height: 24px;
  border-radius: 50%;
  background: #ffffff;
  border: 1px solid var(--border-strong);
  color: var(--text-main);
  font-size: 11px;
  font-weight: 600;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}

.status-dot {
  position: absolute;
  right: -1px;
  bottom: -1px;
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--amber);
  border: 1.5px solid var(--bg-app);
}
.status-dot.ok {
  background: var(--green);
}

.user-name {
  flex: 1;
  min-width: 0;
  font-size: 12.5px;
  color: var(--text-sub);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.footer-icons {
  display: flex;
  align-items: center;
  gap: 1px;
}

.expand-btn {
  margin: 0 auto;
}

/* ===== Floating Rounded Inset Canvas (Signature Linear Frame) ===== */
.linear-canvas {
  flex: 1;
  min-width: 0;
  margin: 8px 8px 8px 0;
  background: var(--bg-canvas);
  border: 1px solid var(--border);
  border-radius: 10px;
  box-shadow: var(--shadow-canvas);
  overflow: hidden;
  display: flex;
  flex-direction: column;
}

/* ===== Command Palette (Ctrl+K) ===== */
.cmd-backdrop {
  position: fixed;
  inset: 0;
  background: rgba(15, 17, 21, 0.28);
  backdrop-filter: blur(3px);
  display: flex;
  align-items: flex-start;
  justify-content: center;
  padding-top: 14vh;
  z-index: 2000;
}

.cmd-dialog {
  width: 540px;
  max-width: calc(100vw - 32px);
  background: #ffffff;
  border: 1px solid var(--border-strong);
  border-radius: 10px;
  box-shadow: var(--shadow-modal);
  overflow: hidden;
}

.cmd-input-row {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 12px 14px;
  border-bottom: 1px solid var(--border);
}

.cmd-search-ico {
  color: var(--text-muted);
}

.cmd-input {
  flex: 1;
  border: none;
  outline: none;
  background: transparent;
  color: var(--text-main);
  font-size: 13.5px;
  font-family: inherit;
}
.cmd-input::placeholder {
  color: var(--text-muted);
}

.kbd-hint {
  font-size: 10.5px;
  color: var(--text-muted);
  border: 1px solid var(--border);
  border-radius: 4px;
  padding: 1px 5px;
  font-family: ui-monospace, SFMono-Regular, monospace;
}

.cmd-list {
  max-height: 320px;
  overflow-y: auto;
  padding: 6px;
}

.cmd-item {
  width: 100%;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 8px 10px;
  border: none;
  border-radius: 6px;
  background: transparent;
  color: var(--text-main);
  font-size: 13px;
  cursor: pointer;
  text-align: left;
  transition: background 0.1s;
}
.cmd-item:hover {
  background: var(--bg-hover);
}

.cmd-label {
  flex: 1;
}
.cmd-tag {
  font-size: 11px;
  color: var(--text-muted);
}

.cmd-empty {
  padding: 20px;
  text-align: center;
  font-size: 12.5px;
  color: var(--text-muted);
}
</style>
