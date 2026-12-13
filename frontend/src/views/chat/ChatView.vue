<template>
  <div class="chat-workspace" @click="handleCodeCopy">
    <!-- Slim 44px Linear Top Header -->
    <header class="chat-toolbar">
      <div class="toolbar-left">
        <span class="agent-dot" />
        <el-select
          v-model="chatStore.selectedAgentId"
          placeholder="选择智能体"
          size="small"
          class="agent-inline-select"
        >
          <el-option v-for="a in chatStore.agents" :key="a.id" :label="a.name" :value="a.id">
            <div class="agent-opt">
              <span>{{ a.name }}</span>
              <span class="opt-model">{{ a.modelName || '默认模型' }}</span>
            </div>
          </el-option>
        </el-select>

        <span class="toolbar-sep">/</span>
        <span class="model-badge">{{ currentModelDisplay }}</span>

        <span v-if="activeAgent?.kbIds?.length" class="meta-pill green">
          KB · {{ activeAgent.kbIds.length }}
        </span>
        <span v-if="activeAgent?.mcpServerIds?.length" class="meta-pill amber">
          MCP · {{ activeAgent.mcpServerIds.length }}
        </span>
      </div>

      <div class="toolbar-right">
        <el-select
          v-if="modelOptions.length"
          v-model="overrideModelKey"
          clearable
          size="small"
          placeholder="临时切换模型"
          style="width: 172px"
        >
          <el-option v-for="opt in modelOptions" :key="opt.key" :label="opt.label" :value="opt.key" />
        </el-select>
        <button v-else class="ghost-pill accent" @click="router.push('/settings')">
          <el-icon :size="12"><Plus /></el-icon>
          <span>添加 API 模型</span>
        </button>

        <button class="ghost-pill" :disabled="!messages.length" @click="exportChatMarkdown">
          <el-icon :size="13"><Download /></el-icon>
          <span>导出</span>
        </button>
        <button class="ghost-pill" @click="router.push('/agents')">
          <el-icon :size="13"><Setting /></el-icon>
          <span>配置</span>
        </button>
      </div>
    </header>

    <!-- Subtle Amber Hairline Notice when Chat API Key is not configured yet -->
    <div v-if="missingChatKey" class="notice-strip">
      <span class="notice-text">
        <span class="notice-dot" />
        尚未配置对话大模型 API Key（千问 v4 向量检索与精排已就绪）
      </span>
      <button class="notice-link" @click="router.push('/settings')">前往添加自定义 API 模型 →</button>
    </div>

    <!-- Centered Reading Stream -->
    <div class="stream-scroll" ref="msgListRef">
      <!-- Linear Minimal Welcome State -->
      <div v-if="!messages.length" class="welcome-wrap">
        <div class="welcome-mark">
          <svg width="24" height="24" viewBox="0 0 16 16" fill="none">
            <rect width="16" height="16" rx="4" fill="#5E6AD2" fill-opacity="0.18" />
            <path d="M4.2 10.8L10.8 4.2M4.2 7.5L7.5 4.2M7.5 11.8L11.8 7.5" stroke="#8C96EA" stroke-width="1.4" stroke-linecap="round" />
          </svg>
        </div>
        <h1 class="welcome-title">{{ activeAgent?.name || 'Agent Platform' }}</h1>
        <p class="welcome-desc">
          {{ activeAgent?.description || '支持多轮上下文记忆、ReAct 工具调用、HITL 人工审批、MCP 协议扩展与两阶段混合 RAG。' }}
        </p>

        <div class="prompt-grid">
          <button v-for="q in quickPrompts" :key="q.title" class="prompt-card" @click="useQuickPrompt(q.text)">
            <div class="prompt-top">
              <span class="prompt-kicker">{{ q.tag }}</span>
              <span class="prompt-arrow">↗</span>
            </div>
            <div class="prompt-text">{{ q.text }}</div>
          </button>
        </div>
      </div>

      <!-- Messages -->
      <div v-else class="msg-column">
        <div v-for="(m, idx) in messages" :key="idx" class="msg-row" :class="m.role">
          <div class="msg-avatar" :class="m.role">
            <el-icon v-if="m.role === 'user'" :size="13"><User /></el-icon>
            <svg v-else width="13" height="13" viewBox="0 0 16 16" fill="none">
              <path d="M3.5 11.5L11.5 3.5M3.5 7.5L7.5 3.5M7.5 12.5L12.5 7.5" stroke="#8C96EA" stroke-width="1.6" stroke-linecap="round" />
            </svg>
          </div>

          <div class="msg-content-col">
            <!-- Live / Persisted Tool Execution Accordion -->
            <div v-if="m.toolCalls && m.toolCalls.length" class="tool-stack">
              <div v-for="tc in m.toolCalls" :key="tc.callId" class="tool-item" :class="tc.status">
                <div class="tool-head" @click="tc.expanded = !tc.expanded">
                  <el-icon v-if="tc.status === 'RUNNING'" class="is-loading" :size="13"><Loading /></el-icon>
                  <el-icon v-else-if="tc.status === 'SUCCESS'" color="#4ade80" :size="13"><CircleCheck /></el-icon>
                  <el-icon v-else color="#f87171" :size="13"><CircleClose /></el-icon>
                  <span class="tc-name">{{ tc.toolName }}</span>
                  <span class="tc-source">{{ tc.source }}</span>
                  <span v-if="tc.costTimeMs != null" class="tc-cost">{{ tc.costTimeMs }} ms</span>
                  <el-icon class="tc-arrow" :size="12"><ArrowDown v-if="!tc.expanded" /><ArrowUp v-else /></el-icon>
                </div>
                <div v-if="tc.expanded" class="tool-detail">
                  <div class="tc-row"><span class="tc-key">IN</span><code>{{ tc.params || '{}' }}</code></div>
                  <div v-if="tc.resultPreview" class="tc-row"><span class="tc-key">OUT</span><pre>{{ tc.resultPreview }}</pre></div>
                  <div v-if="tc.errorMessage" class="tc-row err"><span class="tc-key">ERR</span>{{ tc.errorMessage }}</div>
                </div>
              </div>
            </div>

            <!-- Interactive HITL High-Risk Tool Approval Card -->
            <div v-if="m.approvals && m.approvals.length" class="approval-stack">
              <div v-for="apr in m.approvals" :key="apr.approvalId" class="approval-card" :class="apr.status">
                <div class="apr-head">
                  <el-icon color="#fbbf24" :size="14"><WarningFilled /></el-icon>
                  <span class="apr-title">HITL 高危工具审批 · <code>{{ apr.toolName }}</code></span>
                  <span class="apr-status" :class="apr.status">
                    {{ apr.status === 'PENDING' ? '待确认' : apr.status === 'APPROVED' ? '已放行' : apr.status }}
                  </span>
                </div>
                <pre class="apr-params">{{ apr.params }}</pre>
                <div v-if="apr.status === 'PENDING'" class="apr-actions">
                  <el-button size="small" type="primary" :loading="apr.submitting" @click="decideApproval(apr, true)">
                    同意执行
                  </el-button>
                  <el-button size="small" :loading="apr.submitting" @click="decideApproval(apr, false)">
                    拒绝
                  </el-button>
                </div>
              </div>
            </div>

            <!-- Message Body -->
            <div class="msg-bubble" :class="[m.role, { typing: m.typing && !m.content }]">
              <div v-if="m.role === 'user'" class="plain-text">{{ m.content }}</div>
              <div v-else class="md-body" v-html="renderMarkdown(m.content || (m.typing ? '正在思考…' : ''))" />
            </div>

            <!-- RAG Citation Chips -->
            <div v-if="m.citations && m.citations.length" class="citations">
              <span class="cite-label">引用</span>
              <button
                v-for="(c, ci) in m.citations"
                :key="ci"
                class="cite-chip"
                @click="openCitation(c)"
              >
                [{{ ci + 1 }}] {{ c.filename }} #{{ c.chunkIndex }} · {{ Math.round((c.score || 0) * 100) }}%
              </button>
            </div>

            <!-- Metadata & Actions -->
            <div v-if="m.role === 'assistant' && !m.typing" class="msg-meta">
              <span v-if="m.latencyMs">{{ (m.latencyMs / 1000).toFixed(2) }}s</span>
              <span v-if="m.totalTokens">{{ m.totalTokens }} tok ({{ m.promptTokens }}/{{ m.completionTokens }})</span>
              <button v-if="m.content" class="meta-btn" @click="copyReply(m.content)">复制</button>
              <button v-if="idx === messages.length - 1 && !loading" class="meta-btn" @click="regenerateLast">重新生成</button>
            </div>
          </div>
        </div>
      </div>
    </div>

    <!-- Bottom Linear Composer -->
    <div class="composer-wrap">
      <div class="composer-box">
        <textarea
          v-model="inputText"
          class="composer-input"
          rows="2"
          placeholder="输入消息，Enter 发送，Shift+Enter 换行…（支持工具调用、Text-to-SQL、知识库问答）"
          :disabled="loading"
          @keydown.enter.exact.prevent="send"
        />
        <div class="composer-bar">
          <span class="composer-hint">ReAct 审计 · RAG 溯源 · 按 <kbd>Ctrl+K</kbd> 唤起命令面板</span>
          <div class="composer-actions">
            <button v-if="loading" class="stop-btn" @click="stopStream">
              <el-icon :size="13"><VideoPause /></el-icon>
              <span>停止</span>
            </button>
            <button v-else class="send-btn" :disabled="!inputText.trim()" @click="send">
              <span>发送</span>
              <span class="send-kbd">↵</span>
            </button>
          </div>
        </div>
      </div>
    </div>

    <!-- Citation Detail Drawer -->
    <el-drawer v-model="citeDrawerVisible" title="知识库引用溯源" size="460px">
      <div v-if="activeCitation" class="cite-detail">
        <div class="cite-meta-row">
          <el-tag type="primary">{{ activeCitation.filename }}</el-tag>
          <el-tag type="info">片段 #{{ activeCitation.chunkIndex }}</el-tag>
          <el-tag type="success">相关度 {{ ((activeCitation.score || 0) * 100).toFixed(1) }}%</el-tag>
          <el-tag v-if="activeCitation.source" type="warning">{{ activeCitation.source }}</el-tag>
        </div>
        <div class="cite-content">{{ activeCitation.content }}</div>
      </div>
    </el-drawer>
  </div>
</template>

<script setup>
import { ref, computed, watch, nextTick, onMounted } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import request, { getToken } from '../../api/request'
import { renderMarkdown } from '../../utils/markdown'
import { useChatStore } from '../../stores/chat'

const router = useRouter()
const chatStore = useChatStore()

const overrideModelKey = ref('')
const messages = ref([])
const inputText = ref('')
const loading = ref(false)
const msgListRef = ref(null)
const citeDrawerVisible = ref(false)
const activeCitation = ref(null)
let abortController = null

const quickPrompts = [
  {
    tag: 'Text-to-SQL · HITL',
    text: '帮我用 Text-to-SQL 统计 demo_city 表里人口最多的前 5 个城市（触发 HITL 人工审批）',
  },
  {
    tag: '联网搜索',
    text: '联网搜索一下 Spring AI 1.1 最近有哪些重要特性',
  },
  {
    tag: '两阶段 RAG',
    text: '请检索知识库，总结已上传文档的核心要点',
  },
]

const activeAgent = computed(() => chatStore.activeAgent)
const missingChatKey = computed(
  () => !chatStore.providers.some((p) => p.enabled && (p.hasApiKey || p.providerType === 'OLLAMA'))
)
const modelOptions = computed(() => {
  const opts = []
  for (const p of chatStore.providers) {
    if (!p.enabled) continue
    for (const m of p.models || [p.defaultModel]) {
      if (m) opts.push({ key: `${p.id}::${m}`, providerId: p.id, modelName: m, label: `${p.name} · ${m}` })
    }
  }
  return opts
})
const currentModelDisplay = computed(() => {
  const override = modelOptions.value.find((o) => o.key === overrideModelKey.value)
  if (override) return override.modelName
  if (activeAgent.value?.modelName) return activeAgent.value.modelName
  const ready = chatStore.providers.find((p) => p.enabled && (p.hasApiKey || p.providerType === 'OLLAMA'))
  return ready?.defaultModel || '跟随默认模型'
})

onMounted(async () => {
  await chatStore.bootstrap()
  if (chatStore.currentSessionId && chatStore.sessions.some((s) => s.id === chatStore.currentSessionId)) {
    await loadMessages(chatStore.currentSessionId)
  } else if (chatStore.sessions.length > 0) {
    chatStore.currentSessionId = chatStore.sessions[0].id
  } else {
    await chatStore.createSession()
  }
})

watch(
  () => chatStore.currentSessionId,
  async (newId, oldId) => {
    if (!newId) {
      messages.value = []
      return
    }
    if (newId === oldId && messages.value.length) return
    const found = chatStore.sessions.find((s) => s.id === newId)
    if (found?.agentId && chatStore.agents.some((a) => a.id === found.agentId)) {
      chatStore.selectedAgentId = found.agentId
    }
    await loadMessages(newId)
  }
)

async function loadMessages(sessionId) {
  const list = await request.get(`/session/${sessionId}/messages`)
  messages.value = (list || []).map((m) => ({
    role: m.role,
    content: m.content || '',
    toolCalls: safeParseArray(m.toolCallsJson).map((t) => ({ ...t, expanded: false })),
    citations: safeParseArray(m.citationsJson),
    promptTokens: m.promptTokens || 0,
    completionTokens: m.completionTokens || 0,
    totalTokens: (m.promptTokens || 0) + (m.completionTokens || 0),
    latencyMs: m.latencyMs || 0,
    typing: false,
  }))
  scrollToBottom()
}

function copyReply(text) {
  navigator.clipboard?.writeText(text).then(() => ElMessage.success('已复制'))
}

function regenerateLast() {
  if (loading.value) return
  for (let i = messages.value.length - 1; i >= 0; i--) {
    if (messages.value[i].role === 'user') {
      inputText.value = messages.value[i].content
      send()
      return
    }
  }
}

function exportChatMarkdown() {
  if (!messages.value.length) return
  const lines = [`# ${activeAgent.value?.name || 'Agent Platform'} 对话记录\n`]
  for (const m of messages.value) {
    lines.push(m.role === 'user' ? '## 用户' : '## 智能体')
    if (m.toolCalls?.length) {
      lines.push('> 调用工具：' + m.toolCalls.map((t) => `${t.toolName}(${t.status}, ${t.costTimeMs ?? 0}ms)`).join(' / '))
    }
    lines.push(m.content || '')
    if (m.citations?.length) {
      lines.push('\n**引用来源：** ' + m.citations.map((c) => `${c.filename} #${c.chunkIndex}`).join('；'))
    }
    lines.push('')
  }
  const blob = new Blob([lines.join('\n')], { type: 'text/markdown;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = `chat-session-${chatStore.currentSessionId || 'export'}.md`
  a.click()
  URL.revokeObjectURL(url)
  ElMessage.success('已导出 Markdown')
}

function useQuickPrompt(q) {
  inputText.value = q
  send()
}

function stopStream() {
  if (abortController) {
    abortController.abort()
    abortController = null
  }
}

async function send() {
  const text = inputText.value.trim()
  if (!text || loading.value) return

  if (!chatStore.currentSessionId) {
    await chatStore.createSession()
  }

  messages.value.push({ role: 'user', content: text })
  const aiMsg = {
    role: 'assistant',
    content: '',
    toolCalls: [],
    approvals: [],
    citations: [],
    promptTokens: 0,
    completionTokens: 0,
    totalTokens: 0,
    latencyMs: 0,
    typing: true,
  }
  messages.value.push(aiMsg)
  const reactiveAiMsg = messages.value[messages.value.length - 1]

  inputText.value = ''
  loading.value = true
  scrollToBottom()

  abortController = new AbortController()

  try {
    const overrideOpt = modelOptions.value.find((o) => o.key === overrideModelKey.value)
    const resp = await fetch('/api/chat/stream', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${getToken()}`,
      },
      body: JSON.stringify({
        message: text,
        sessionId: chatStore.currentSessionId,
        agentId: chatStore.selectedAgentId,
        providerId: overrideOpt?.providerId,
        modelName: overrideOpt?.modelName,
      }),
      signal: abortController.signal,
    })

    if (!resp.ok || !resp.body) {
      let errText = `HTTP ${resp.status}`
      try {
        const errJson = await resp.json()
        errText = errJson.message || errText
      } catch {}
      throw new Error(errText)
    }

    const reader = resp.body.getReader()
    const decoder = new TextDecoder()
    let buffer = ''

    const processEventBlock = (block) => {
      let eventName = 'message'
      const dataLines = []
      for (const rawLine of block.split(/\r?\n/)) {
        if (rawLine.startsWith('event:')) {
          eventName = rawLine.slice(6).trim()
        } else if (rawLine.startsWith('data:')) {
          let val = rawLine.slice(5)
          if (val.startsWith(' ')) val = val.slice(1)
          dataLines.push(val)
        }
      }
      if (!dataLines.length) return
      const payloadStr = dataLines.join('\n')
      let data = payloadStr
      try {
        data = JSON.parse(payloadStr)
      } catch {}

      if (eventName === 'meta' && data?.sessionId) {
        chatStore.currentSessionId = data.sessionId
      } else if (eventName === 'tool_start' && data) {
        reactiveAiMsg.toolCalls.push({
          callId: data.callId,
          toolName: data.toolName,
          source: data.source || 'BUILTIN',
          params: data.params,
          status: 'RUNNING',
          expanded: false,
        })
      } else if (eventName === 'tool_end' && data) {
        const tc = reactiveAiMsg.toolCalls.find((t) => t.callId === data.callId)
        if (tc) {
          tc.status = data.status || 'SUCCESS'
          tc.resultPreview = data.resultPreview || ''
          tc.errorMessage = data.errorMessage || ''
          tc.costTimeMs = data.costTimeMs
        }
      } else if (eventName === 'approval_required' && data) {
        reactiveAiMsg.approvals.push({
          approvalId: data.approvalId,
          callId: data.callId,
          toolName: data.toolName,
          source: data.source || 'BUILTIN',
          params: data.params || '{}',
          status: 'PENDING',
          submitting: false,
        })
      } else if (eventName === 'approval_resolved' && data) {
        const apr = reactiveAiMsg.approvals.find((a) => a.approvalId === data.approvalId)
        if (apr) {
          apr.status = data.status || 'APPROVED'
          apr.submitting = false
        }
      } else if (eventName === 'citation' && Array.isArray(data?.hits)) {
        reactiveAiMsg.citations.push(...data.hits)
      } else if (eventName === 'token') {
        reactiveAiMsg.content += typeof data === 'object' ? (data.content ?? '') : String(data)
      } else if (eventName === 'done' && data) {
        if (data.sessionId) chatStore.currentSessionId = data.sessionId
        reactiveAiMsg.promptTokens = data.promptTokens || 0
        reactiveAiMsg.completionTokens = data.completionTokens || 0
        reactiveAiMsg.totalTokens = data.totalTokens || 0
        reactiveAiMsg.latencyMs = data.latencyMs || 0
      } else if (eventName === 'error') {
        const msg = data?.message || '模型调用失败'
        reactiveAiMsg.content += (reactiveAiMsg.content ? '\n\n' : '') + `> **错误**：${msg}`
      }
      scrollToBottom()
    }

    while (true) {
      const { done, value } = await reader.read()
      if (done) break
      buffer += decoder.decode(value, { stream: true })
      const blocks = buffer.split(/\r?\n\r?\n/)
      buffer = blocks.pop() || ''
      for (const b of blocks) {
        if (b.trim()) processEventBlock(b)
      }
    }
    if (buffer.trim()) {
      processEventBlock(buffer)
    }
  } catch (e) {
    if (e.name === 'AbortError') {
      reactiveAiMsg.content += (reactiveAiMsg.content ? '\n\n' : '') + '*（已手动停止生成）*'
    } else {
      reactiveAiMsg.content = reactiveAiMsg.content || `> **请求失败**：${e.message}`
      ElMessage.error(e.message)
    }
  } finally {
    reactiveAiMsg.typing = false
    loading.value = false
    abortController = null
    scrollToBottom()
    await chatStore.loadSessions()
  }
}

function openCitation(cite) {
  activeCitation.value = cite
  citeDrawerVisible.value = true
}

async function decideApproval(apr, approved) {
  apr.submitting = true
  try {
    await request.post(`/approvals/${apr.approvalId}/decision`, {
      approved,
      note: approved ? '用户确认放行' : '用户在对话界面拒绝执行',
    })
    apr.status = approved ? 'APPROVED' : 'REJECTED'
  } finally {
    apr.submitting = false
  }
}

function handleCodeCopy(e) {
  const btn = e.target.closest?.('.code-copy-btn')
  if (!btn) return
  const code = decodeURIComponent(btn.dataset.code || '')
  navigator.clipboard?.writeText(code).then(() => {
    btn.textContent = '已复制'
    setTimeout(() => (btn.textContent = '复制'), 1400)
  })
}

function safeParseArray(str) {
  if (!str) return []
  try {
    const arr = JSON.parse(str)
    return Array.isArray(arr) ? arr : []
  } catch {
    return []
  }
}

function scrollToBottom() {
  nextTick(() => {
    if (msgListRef.value) {
      msgListRef.value.scrollTop = msgListRef.value.scrollHeight
    }
  })
}
</script>

<style scoped>
.chat-workspace {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-width: 0;
  background: var(--bg-canvas);
}

/* Slim 44px Linear Top Toolbar */
.chat-toolbar {
  height: 44px;
  padding: 0 18px;
  border-bottom: 1px solid var(--border);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-shrink: 0;
}

.toolbar-left {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.agent-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--green);
  flex-shrink: 0;
}

.agent-inline-select {
  width: 158px;
}
.agent-inline-select :deep(.el-select__wrapper) {
  background: transparent !important;
  box-shadow: none !important;
  padding: 2px 6px !important;
}
.agent-inline-select :deep(.el-select__wrapper:hover) {
  background: var(--bg-hover) !important;
}
.agent-inline-select :deep(.el-select__selected-item) {
  font-weight: 600;
  font-size: 13px;
  color: var(--text-main) !important;
}

.agent-opt {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}
.opt-model {
  font-size: 11px;
  color: var(--text-muted);
  font-family: ui-monospace, SFMono-Regular, monospace;
}

.toolbar-sep {
  color: var(--text-muted);
  font-size: 12px;
  opacity: 0.6;
}

.model-badge {
  font-size: 12px;
  color: var(--text-sub);
  background: rgba(255, 255, 255, 0.045);
  border: 1px solid var(--border);
  padding: 2px 8px;
  border-radius: 5px;
  font-family: ui-monospace, SFMono-Regular, monospace;
  white-space: nowrap;
}

.meta-pill {
  font-size: 11px;
  padding: 1px 7px;
  border-radius: 4px;
  font-weight: 500;
  white-space: nowrap;
}
.meta-pill.green {
  background: var(--green-soft);
  color: var(--green);
}
.meta-pill.amber {
  background: var(--amber-soft);
  color: var(--amber);
}

.toolbar-right {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}

.ghost-pill {
  height: 26px;
  padding: 0 9px;
  border-radius: 6px;
  border: 1px solid var(--border);
  background: transparent;
  color: var(--text-sub);
  font-size: 12px;
  font-weight: 500;
  display: inline-flex;
  align-items: center;
  gap: 5px;
  cursor: pointer;
  transition: background 0.12s, color 0.12s, border-color 0.12s;
}
.ghost-pill:hover:not(:disabled) {
  background: var(--bg-hover);
  color: var(--text-main);
  border-color: var(--border-strong);
}
.ghost-pill:disabled {
  opacity: 0.4;
  cursor: not-allowed;
}
.ghost-pill.accent {
  background: var(--primary-light);
  border-color: var(--primary-border);
  color: #a5b0ff;
}
.ghost-pill.accent:hover {
  background: rgba(94, 106, 210, 0.25);
  color: #fff;
}

/* Subtle Hairline Notice Bar */
.notice-strip {
  padding: 7px 18px;
  background: rgba(251, 191, 36, 0.05);
  border-bottom: 1px solid rgba(251, 191, 36, 0.15);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  font-size: 12px;
  color: #d6b66f;
  flex-shrink: 0;
}
.notice-text {
  display: inline-flex;
  align-items: center;
  gap: 8px;
}
.notice-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--amber);
}
.notice-link {
  border: none;
  background: transparent;
  color: #a5b0ff;
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
}
.notice-link:hover {
  color: #fff;
  text-decoration: underline;
}

/* Stream Scroll Area */
.stream-scroll {
  flex: 1;
  overflow-y: auto;
  padding: 28px 24px 20px;
}

/* Welcome State */
.welcome-wrap {
  max-width: 720px;
  margin: 72px auto 24px;
}
.welcome-mark {
  width: 36px;
  height: 36px;
  border-radius: 9px;
  border: 1px solid var(--border-strong);
  background: var(--bg-surface);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  margin-bottom: 14px;
}
.welcome-title {
  font-size: 22px;
  font-weight: 600;
  letter-spacing: -0.025em;
  color: var(--text-main);
  margin-bottom: 6px;
}
.welcome-desc {
  font-size: 13.5px;
  color: var(--text-sub);
  margin-bottom: 24px;
  max-width: 560px;
}

.prompt-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(210px, 1fr));
  gap: 10px;
}

.prompt-card {
  text-align: left;
  padding: 13px 14px;
  border-radius: 8px;
  background: var(--bg-surface);
  border: 1px solid var(--border);
  cursor: pointer;
  transition: border-color 0.14s, background 0.14s;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.prompt-card:hover {
  background: var(--bg-elevated);
  border-color: var(--border-strong);
}
.prompt-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
}
.prompt-kicker {
  font-size: 11px;
  font-weight: 500;
  color: #8c96ea;
  letter-spacing: 0.01em;
}
.prompt-arrow {
  font-size: 11px;
  color: var(--text-muted);
}
.prompt-text {
  font-size: 12.5px;
  line-height: 1.5;
  color: #d0d3d8;
}

/* Conversation Column */
.msg-column {
  max-width: 760px;
  margin: 0 auto;
  display: flex;
  flex-direction: column;
  gap: 20px;
}

.msg-row {
  display: flex;
  gap: 12px;
  align-items: flex-start;
}

.msg-avatar {
  width: 26px;
  height: 26px;
  border-radius: 6px;
  border: 1px solid var(--border);
  background: var(--bg-surface);
  color: var(--text-sub);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  margin-top: 2px;
}
.msg-avatar.user {
  background: var(--primary-light);
  border-color: var(--primary-border);
  color: #a5b0ff;
}

.msg-content-col {
  flex: 1;
  min-width: 0;
}

.msg-bubble.user {
  background: var(--bg-surface);
  border: 1px solid var(--border);
  border-radius: 8px;
  padding: 10px 14px;
  color: var(--text-main);
}
.msg-bubble.assistant {
  padding: 2px 0;
  color: #e2e4e9;
}
.msg-bubble.typing {
  color: var(--text-muted);
}

.plain-text {
  white-space: pre-wrap;
  word-break: break-word;
  font-size: 13.5px;
  line-height: 1.65;
}

/* Tool Cards */
.tool-stack {
  display: flex;
  flex-direction: column;
  gap: 6px;
  margin-bottom: 10px;
}
.tool-item {
  border-radius: 7px;
  border: 1px solid var(--border);
  background: var(--bg-surface);
  overflow: hidden;
  font-size: 12px;
}
.tool-head {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 7px 11px;
  cursor: pointer;
}
.tool-head:hover {
  background: var(--bg-hover);
}
.tc-name {
  font-family: ui-monospace, SFMono-Regular, monospace;
  font-weight: 500;
  color: var(--text-main);
}
.tc-source {
  font-size: 10.5px;
  padding: 1px 6px;
  border-radius: 4px;
  background: rgba(255, 255, 255, 0.06);
  color: var(--text-sub);
}
.tc-cost {
  margin-left: auto;
  font-family: ui-monospace, SFMono-Regular, monospace;
  color: var(--text-muted);
  font-size: 11px;
}
.tc-arrow {
  color: var(--text-muted);
}
.tool-detail {
  padding: 8px 11px;
  border-top: 1px solid var(--border-subtle);
  background: #0d0e10;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.tc-row {
  display: flex;
  gap: 8px;
  align-items: flex-start;
}
.tc-key {
  font-family: ui-monospace, SFMono-Regular, monospace;
  font-size: 10px;
  color: var(--text-muted);
  padding-top: 2px;
  flex-shrink: 0;
}
.tc-row code,
.tc-row pre {
  margin: 0;
  font-family: ui-monospace, SFMono-Regular, monospace;
  font-size: 11.5px;
  color: #c8ccd4;
  white-space: pre-wrap;
  word-break: break-all;
}
.tc-row.err {
  color: var(--red);
}

/* HITL Approval Card */
.approval-stack {
  margin-bottom: 10px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.approval-card {
  border-radius: 8px;
  border: 1px solid rgba(251, 191, 36, 0.3);
  background: rgba(251, 191, 36, 0.05);
  padding: 10px 12px;
}
.apr-head {
  display: flex;
  align-items: center;
  gap: 7px;
  font-size: 12.5px;
  margin-bottom: 8px;
}
.apr-title {
  font-weight: 500;
  color: var(--text-main);
}
.apr-title code {
  font-family: ui-monospace, SFMono-Regular, monospace;
  color: var(--amber);
}
.apr-status {
  margin-left: auto;
  font-size: 11px;
  padding: 1px 7px;
  border-radius: 4px;
  background: var(--amber-soft);
  color: var(--amber);
}
.apr-status.APPROVED {
  background: var(--green-soft);
  color: var(--green);
}
.apr-status.REJECTED {
  background: var(--red-soft);
  color: var(--red);
}
.apr-params {
  margin: 0 0 10px;
  padding: 8px 10px;
  border-radius: 6px;
  background: #0d0e10;
  border: 1px solid var(--border);
  font-family: ui-monospace, SFMono-Regular, monospace;
  font-size: 11.5px;
  color: #d0d3d8;
  white-space: pre-wrap;
  word-break: break-all;
}
.apr-actions {
  display: flex;
  gap: 8px;
}

/* Markdown Styling (Linear Dark) */
.md-body {
  font-size: 13.5px;
  line-height: 1.7;
  word-break: break-word;
}
.md-body :deep(p) {
  margin: 0 0 10px;
}
.md-body :deep(p:last-child) {
  margin-bottom: 0;
}
.md-body :deep(ul),
.md-body :deep(ol) {
  padding-left: 20px;
  margin: 6px 0 10px;
}
.md-body :deep(blockquote) {
  margin: 8px 0;
  padding: 8px 12px;
  border-left: 2px solid var(--primary);
  background: rgba(94, 106, 210, 0.08);
  border-radius: 0 6px 6px 0;
  color: #d0d3d8;
}
.md-body :deep(code:not(.hljs code)) {
  background: rgba(255, 255, 255, 0.07);
  border: 1px solid var(--border-subtle);
  padding: 1px 5px;
  border-radius: 4px;
  font-family: ui-monospace, SFMono-Regular, monospace;
  font-size: 12px;
  color: #a5b4fc;
}
.md-body :deep(.code-block-wrap) {
  margin: 10px 0;
  border-radius: 8px;
  overflow: hidden;
  border: 1px solid var(--border);
  background: #0b0c0e;
}
.md-body :deep(.code-block-head) {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 6px 12px;
  background: #141519;
  border-bottom: 1px solid var(--border-subtle);
  font-size: 11px;
  color: var(--text-muted);
}
.md-body :deep(.code-copy-btn) {
  border: 1px solid var(--border);
  background: transparent;
  color: var(--text-sub);
  border-radius: 4px;
  padding: 2px 8px;
  font-size: 11px;
  cursor: pointer;
}
.md-body :deep(.code-copy-btn:hover) {
  color: var(--text-main);
  border-color: var(--border-strong);
}
.md-body :deep(pre.hljs) {
  margin: 0;
  padding: 12px 14px;
  overflow-x: auto;
  font-size: 12.5px;
  line-height: 1.6;
  font-family: ui-monospace, SFMono-Regular, monospace;
}

/* Citations & Meta */
.citations {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  margin-top: 10px;
}
.cite-label {
  font-size: 11px;
  color: var(--text-muted);
}
.cite-chip {
  border: 1px solid var(--border);
  background: var(--bg-surface);
  color: #a5b0ff;
  border-radius: 5px;
  padding: 2px 8px;
  font-size: 11.5px;
  cursor: pointer;
}
.cite-chip:hover {
  border-color: var(--primary-border);
  background: var(--primary-light);
}

.msg-meta {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-top: 8px;
  font-size: 11.5px;
  color: var(--text-muted);
  font-family: ui-monospace, SFMono-Regular, monospace;
}
.meta-btn {
  border: none;
  background: transparent;
  color: var(--text-muted);
  font-size: 11.5px;
  cursor: pointer;
  padding: 0;
  font-family: inherit;
}
.meta-btn:hover {
  color: var(--text-main);
}

/* Bottom Linear Composer */
.composer-wrap {
  padding: 10px 24px 18px;
  flex-shrink: 0;
}
.composer-box {
  max-width: 760px;
  margin: 0 auto;
  background: var(--bg-surface);
  border: 1px solid var(--border-strong);
  border-radius: 10px;
  padding: 10px 12px 8px;
  transition: border-color 0.14s, box-shadow 0.14s;
}
.composer-box:focus-within {
  border-color: var(--primary);
  box-shadow: 0 0 0 3px rgba(94, 106, 210, 0.14);
}
.composer-input {
  width: 100%;
  border: none;
  outline: none;
  resize: none;
  background: transparent;
  color: var(--text-main);
  font-family: inherit;
  font-size: 13.5px;
  line-height: 1.55;
}
.composer-input::placeholder {
  color: var(--text-muted);
}

.composer-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-top: 8px;
  padding-top: 8px;
  border-top: 1px solid var(--border-subtle);
}
.composer-hint {
  font-size: 11.5px;
  color: var(--text-muted);
}
.composer-hint kbd {
  font-family: ui-monospace, SFMono-Regular, monospace;
  font-size: 10.5px;
  padding: 1px 4px;
  border-radius: 4px;
  border: 1px solid var(--border);
  background: rgba(255, 255, 255, 0.04);
  color: var(--text-sub);
}

.send-btn {
  height: 28px;
  padding: 0 12px;
  border-radius: 6px;
  border: none;
  background: var(--primary);
  color: #fff;
  font-size: 12.5px;
  font-weight: 500;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  cursor: pointer;
  box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.18);
  transition: background 0.12s, opacity 0.12s;
}
.send-btn:hover:not(:disabled) {
  background: var(--primary-hover);
}
.send-btn:disabled {
  opacity: 0.35;
  cursor: not-allowed;
}
.send-kbd {
  font-size: 11px;
  opacity: 0.75;
}

.stop-btn {
  height: 28px;
  padding: 0 10px;
  border-radius: 6px;
  border: 1px solid rgba(248, 113, 113, 0.35);
  background: var(--red-soft);
  color: var(--red);
  font-size: 12px;
  display: inline-flex;
  align-items: center;
  gap: 5px;
  cursor: pointer;
}

/* Citation Drawer */
.cite-meta-row {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-bottom: 14px;
}
.cite-content {
  white-space: pre-wrap;
  line-height: 1.7;
  font-size: 13px;
  color: #d0d3d8;
  background: var(--bg-surface);
  border: 1px solid var(--border);
  border-radius: 8px;
  padding: 14px;
}
</style>
