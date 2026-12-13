<template>
  <div class="chat-page" @click="handleCodeCopy">
    <!-- Left: Agent Selector + Session List -->
    <aside class="session-panel">
      <div class="agent-picker">
        <div class="picker-label">当前智能体</div>
        <el-select v-model="selectedAgentId" placeholder="选择智能体" style="width: 100%" size="default">
          <el-option v-for="a in agents" :key="a.id" :label="a.name" :value="a.id">
            <div class="agent-opt">
              <span>{{ a.name }}</span>
              <el-tag size="small" effect="plain">{{ a.modelName }}</el-tag>
            </div>
          </el-option>
        </el-select>
      </div>

      <button class="new-btn" :disabled="loading" @click="newSession">
        <el-icon><Plus /></el-icon>
        <span>新建对话</span>
      </button>

      <div class="session-list">
        <div
          v-for="s in sessions"
          :key="s.id"
          class="session-item"
          :class="{ active: s.id === currentId }"
          @click="switchSession(s.id)"
        >
          <el-icon class="session-ico"><ChatLineRound /></el-icon>
          <span class="title">{{ s.title }}</span>
          <el-icon class="act-btn" title="重命名" @click.stop="renameSession(s)"><Edit /></el-icon>
          <el-icon class="del-btn" title="删除" @click.stop="removeSession(s.id)"><Delete /></el-icon>
        </div>
        <el-empty v-if="!sessions.length" description="暂无会话" :image-size="56" />
      </div>
    </aside>

    <!-- Right: Chat Stream Workspace -->
    <section class="chat-panel">
      <header class="chat-head">
        <div class="chat-title">
          <span class="dot" />
          <span class="agent-name-txt">{{ activeAgent?.name || '智能体对话' }}</span>
          <el-tag size="small" effect="plain" round>{{ currentModelDisplay }}</el-tag>
          <el-tag v-if="activeAgent?.kbIds?.length" size="small" type="success" effect="light" round>
            知识库 ×{{ activeAgent.kbIds.length }}
          </el-tag>
          <el-tag v-if="activeAgent?.mcpServerIds?.length" size="small" type="warning" effect="light" round>
            MCP ×{{ activeAgent.mcpServerIds.length }}
          </el-tag>
        </div>
        <div class="head-actions">
          <el-select
            v-if="modelOptions.length"
            v-model="overrideModelKey"
            clearable
            size="small"
            placeholder="切换 API 模型"
            style="width: 180px"
          >
            <el-option v-for="opt in modelOptions" :key="opt.key" :label="opt.label" :value="opt.key" />
          </el-select>
          <el-button v-else size="small" type="primary" plain @click="router.push('/settings')">
            + 添加 API 模型
          </el-button>
          <el-button size="small" text :disabled="!messages.length" @click="exportChatMarkdown">
            <el-icon><Download /></el-icon> 导出
          </el-button>
          <el-button size="small" text type="primary" @click="router.push('/agents')">
            <el-icon><Setting /></el-icon> Agent
          </el-button>
        </div>
      </header>

      <div v-if="missingChatKey" class="key-banner">
        <span>尚未添加可用的对话大模型 API Key（千问 v4 向量检索与精排已就绪）。</span>
        <el-button size="small" type="primary" link @click="router.push('/settings')">立即添加自定义 API 模型 →</el-button>
      </div>

      <div class="msg-list" ref="msgListRef">
        <div v-if="!messages.length" class="welcome-box">
          <h2>你好，我是 {{ activeAgent?.name || 'AI 智能体' }}</h2>
          <p>{{ activeAgent?.description || '支持多轮上下文记忆、实时工具调用、MCP 扩展与混合 RAG 知识库问答。' }}</p>
          <div class="quick-prompts">
            <button v-for="q in quickPrompts" :key="q" class="quick-chip" @click="useQuickPrompt(q)">
              {{ q }}
            </button>
          </div>
        </div>

        <div v-for="(m, idx) in messages" :key="idx" class="msg" :class="m.role">
          <div class="avatar" :class="m.role">
            <el-icon v-if="m.role === 'user'"><User /></el-icon>
            <el-icon v-else><MagicStick /></el-icon>
          </div>

          <div class="msg-body">
            <!-- Live / Persisted Tool Execution Cards -->
            <div v-if="m.toolCalls && m.toolCalls.length" class="tool-cards">
              <div v-for="tc in m.toolCalls" :key="tc.callId" class="tool-card" :class="tc.status">
                <div class="tool-card-head" @click="tc.expanded = !tc.expanded">
                  <el-icon v-if="tc.status === 'RUNNING'" class="is-loading"><Loading /></el-icon>
                  <el-icon v-else-if="tc.status === 'SUCCESS'" color="#16a34a"><CircleCheck /></el-icon>
                  <el-icon v-else color="#dc2626"><CircleClose /></el-icon>
                  <span class="tc-name">{{ tc.toolName }}</span>
                  <el-tag size="small" :type="tc.source === 'RAG' ? 'success' : tc.source === 'MCP' ? 'warning' : 'info'" effect="plain">
                    {{ tc.source }}
                  </el-tag>
                  <span v-if="tc.costTimeMs != null" class="tc-cost">{{ tc.costTimeMs }} ms</span>
                  <el-icon class="tc-arrow"><ArrowDown v-if="!tc.expanded" /><ArrowUp v-else /></el-icon>
                </div>
                <div v-if="tc.expanded" class="tool-card-detail">
                  <div class="tc-row"><strong>入参：</strong><code>{{ tc.params || '{}' }}</code></div>
                  <div v-if="tc.resultPreview" class="tc-row"><strong>返回：</strong><pre>{{ tc.resultPreview }}</pre></div>
                  <div v-if="tc.errorMessage" class="tc-row err"><strong>错误：</strong>{{ tc.errorMessage }}</div>
                </div>
              </div>
            </div>

            <!-- Interactive HITL High-Risk Tool Approval Cards -->
            <div v-if="m.approvals && m.approvals.length" class="approval-cards">
              <div v-for="apr in m.approvals" :key="apr.approvalId" class="approval-card" :class="apr.status">
                <div class="apr-head">
                  <el-icon color="#d97706"><WarningFilled /></el-icon>
                  <span class="apr-title">高危工具人工审批（HITL）· <code>{{ apr.toolName }}</code></span>
                  <el-tag size="small" :type="apr.status === 'PENDING' ? 'warning' : apr.status === 'APPROVED' ? 'success' : 'danger'">
                    {{ apr.status === 'PENDING' ? '等待确认' : apr.status === 'APPROVED' ? '已同意执行' : apr.status }}
                  </el-tag>
                </div>
                <pre class="apr-params">{{ apr.params }}</pre>
                <div v-if="apr.status === 'PENDING'" class="apr-actions">
                  <el-button size="small" type="success" :loading="apr.submitting" @click="decideApproval(apr, true)">
                    同意执行
                  </el-button>
                  <el-button size="small" type="danger" plain :loading="apr.submitting" @click="decideApproval(apr, false)">
                    拒绝执行
                  </el-button>
                </div>
              </div>
            </div>

            <!-- Message Bubble -->
            <div class="bubble" :class="{ typing: m.typing && !m.content }">
              <div v-if="m.role === 'user'" class="plain-text">{{ m.content }}</div>
              <div v-else class="md-body" v-html="renderMarkdown(m.content || (m.typing ? '正在思考中…' : ''))" />
            </div>

            <!-- RAG Citation Chips -->
            <div v-if="m.citations && m.citations.length" class="citations">
              <span class="cite-label">引用来源：</span>
              <button
                v-for="(c, ci) in m.citations"
                :key="ci"
                class="cite-chip"
                @click="openCitation(c)"
              >
                [{{ ci + 1 }}] {{ c.filename }} #{{ c.chunkIndex }} ({{ Math.round((c.score || 0) * 100) }}%)
              </button>
            </div>

            <!-- Token & Latency Footer -->
            <div v-if="m.role === 'assistant' && !m.typing" class="msg-meta">
              <span v-if="m.latencyMs">耗时 {{ (m.latencyMs / 1000).toFixed(2) }}s</span>
              <span v-if="m.totalTokens">Tokens: {{ m.totalTokens }} (in {{ m.promptTokens }} / out {{ m.completionTokens }})</span>
              <button v-if="m.content" class="copy-reply-btn" @click="copyReply(m.content)">复制回答</button>
              <button v-if="idx === messages.length - 1 && !loading" class="copy-reply-btn" @click="regenerateLast">重新生成</button>
            </div>
          </div>
        </div>
      </div>

      <!-- Input Area -->
      <div class="input-area">
        <div class="input-card">
          <textarea
            v-model="inputText"
            class="input-box"
            rows="3"
            placeholder="输入问题，Enter 发送，Shift+Enter 换行（可试试查天气、算数、查城市库或问知识库文档）"
            :disabled="loading"
            @keydown.enter.exact.prevent="send"
          />
          <div class="input-tools">
            <span class="hint">已开启全链路工具审计 · RAG 引用自动溯源</span>
            <div class="btn-group">
              <button v-if="loading" class="stop-btn" @click="stopStream">
                <el-icon><VideoPause /></el-icon> 停止生成
              </button>
              <button v-else class="send-btn" :disabled="!inputText.trim()" @click="send">
                发送
              </button>
            </div>
          </div>
        </div>
      </div>
    </section>

    <!-- Citation Detail Drawer -->
    <el-drawer v-model="citeDrawerVisible" title="知识库引用溯源" size="460px">
      <div v-if="activeCitation" class="cite-detail">
        <div class="cite-meta-row">
          <el-tag type="primary">{{ activeCitation.filename }}</el-tag>
          <el-tag type="info">片段 #{{ activeCitation.chunkIndex }}</el-tag>
          <el-tag type="success">综合相关度 {{ ((activeCitation.score || 0) * 100).toFixed(1) }}%</el-tag>
          <el-tag v-if="activeCitation.source" type="warning">{{ activeCitation.source }}</el-tag>
        </div>
        <div class="cite-content">{{ activeCitation.content }}</div>
      </div>
    </el-drawer>
  </div>
</template>

<script setup>
import { ref, computed, nextTick, onMounted } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import request, { getToken } from '../../api/request'
import { renderMarkdown } from '../../utils/markdown'

const router = useRouter()
const agents = ref([])
const providers = ref([])
const selectedAgentId = ref(null)
const overrideModelKey = ref('')
const sessions = ref([])
const currentId = ref(null)
const messages = ref([])
const inputText = ref('')
const loading = ref(false)
const msgListRef = ref(null)
const citeDrawerVisible = ref(false)
const activeCitation = ref(null)
let abortController = null

const quickPrompts = [
  '帮我用 Text-to-SQL 统计 demo_city 表里人口最多的前 5 个城市（触发 HITL 人工审批）',
  '联网搜索一下 Spring AI 1.1 最近有哪些重要特性',
  '请检索知识库，总结已上传文档的核心要点',
]

const activeAgent = computed(() => agents.value.find((a) => a.id === selectedAgentId.value) || agents.value[0])
const missingChatKey = computed(() => !providers.value.some((p) => p.enabled && (p.hasApiKey || p.providerType === 'OLLAMA')))
const modelOptions = computed(() => {
  const opts = []
  for (const p of providers.value) {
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
  const ready = providers.value.find((p) => p.enabled && (p.hasApiKey || p.providerType === 'OLLAMA'))
  return ready?.defaultModel || '跟随默认 API 模型'
})

onMounted(async () => {
  await Promise.all([loadAgents(), loadSessions(), loadProviders()])
  if (sessions.value.length > 0) {
    // Fix v1 bug: automatically select & load the most recent session on mount
    await switchSession(sessions.value[0].id)
  } else {
    await newSession()
  }
})

async function loadProviders() {
  try {
    providers.value = (await request.get('/providers')) || []
  } catch {
    providers.value = []
  }
}

async function loadAgents() {
  const list = await request.get('/agents')
  agents.value = list || []
  if (agents.value.length && !selectedAgentId.value) {
    selectedAgentId.value = agents.value[0].id
  }
}

async function loadSessions() {
  const list = await request.get('/session/list')
  sessions.value = list || []
}

async function switchSession(id) {
  currentId.value = id
  const found = sessions.value.find((s) => s.id === id)
  if (found?.agentId && agents.value.some((a) => a.id === found.agentId)) {
    selectedAgentId.value = found.agentId
  }
  const list = await request.get(`/session/${id}/messages`)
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

async function newSession() {
  const s = await request.post('/session/create', {
    agentId: selectedAgentId.value,
    modelName: activeAgent.value?.modelName,
  })
  currentId.value = s.id
  sessions.value = [s, ...sessions.value]
  messages.value = []
}

async function renameSession(session) {
  try {
    const { value } = await ElMessageBox.prompt('请输入新的会话标题', '重命名会话', {
      inputValue: session.title,
      inputPattern: /\S+/,
      inputErrorMessage: '标题不能为空',
    })
    const updated = await request.put(`/session/${session.id}/title`, { title: value })
    session.title = updated.title
    ElMessage.success('已重命名')
  } catch {
    // user cancelled
  }
}

function copyReply(text) {
  navigator.clipboard?.writeText(text).then(() => ElMessage.success('已复制到剪贴板'))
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
  a.download = `chat-session-${currentId.value || 'export'}.md`
  a.click()
  URL.revokeObjectURL(url)
  ElMessage.success('已导出 Markdown 对话记录')
}

async function removeSession(id) {
  await request.delete(`/session/${id}`)
  sessions.value = sessions.value.filter((s) => s.id !== id)
  if (currentId.value === id) {
    if (sessions.value.length) {
      await switchSession(sessions.value[0].id)
    } else {
      await newSession()
    }
  }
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
        sessionId: currentId.value,
        agentId: selectedAgentId.value,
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
          // Preserve exact payload characters (do NOT trim leading whitespace of code tokens!)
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
        currentId.value = data.sessionId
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
        if (data.sessionId) currentId.value = data.sessionId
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
    await loadSessions()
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
.chat-page {
  display: flex;
  height: 100%;
}

.session-panel {
  width: 236px;
  background: #fff;
  border-right: 1px solid var(--border);
  display: flex;
  flex-direction: column;
  padding: 14px 12px;
  flex-shrink: 0;
}

.agent-picker {
  margin-bottom: 12px;
}
.picker-label {
  font-size: 11.5px;
  font-weight: 600;
  color: var(--text-sub);
  margin-bottom: 6px;
}
.agent-opt {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
}

.new-btn {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  width: 100%;
  height: 38px;
  border: none;
  border-radius: 10px;
  background: var(--primary-grad);
  color: #fff;
  font-size: 13.5px;
  font-weight: 600;
  cursor: pointer;
  margin-bottom: 12px;
  box-shadow: 0 4px 12px rgba(79, 70, 229, 0.28);
}
.new-btn:disabled { opacity: 0.6; cursor: not-allowed; }

.session-list {
  flex: 1;
  overflow-y: auto;
}
.session-item {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 10px 10px;
  border-radius: 9px;
  cursor: pointer;
  font-size: 13px;
  margin-bottom: 3px;
  color: var(--text-main);
}
.session-item:hover { background: #f1f5f9; }
.session-item.active {
  background: var(--primary-light);
  color: var(--primary);
  font-weight: 600;
}
.session-item .title {
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.session-item .act-btn,
.session-item .del-btn {
  visibility: hidden;
  color: #94a3b8;
}
.session-item:hover .act-btn,
.session-item:hover .del-btn { visibility: visible; }
.session-item .act-btn:hover { color: var(--primary); }
.session-item .del-btn:hover { color: #ef4444; }

.key-banner {
  background: #fffbeb;
  border-bottom: 1px solid #fde68a;
  padding: 8px 22px;
  font-size: 12.5px;
  color: #92400e;
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.copy-reply-btn {
  background: transparent;
  border: none;
  color: #94a3b8;
  font-size: 11.5px;
  cursor: pointer;
  padding: 0 4px;
}
.copy-reply-btn:hover { color: var(--primary); }

.chat-panel {
  flex: 1;
  display: flex;
  flex-direction: column;
  min-width: 0;
}

.chat-head {
  min-height: 54px;
  padding: 10px 20px;
  background: rgba(255, 255, 255, 0.92);
  backdrop-filter: blur(8px);
  border-bottom: 1px solid var(--border);
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 10px;
}
.chat-title {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  font-size: 14.5px;
  font-weight: 700;
}
.agent-name-txt {
  white-space: nowrap;
}
.chat-title .dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: #22c55e;
}
.head-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.msg-list {
  flex: 1;
  overflow-y: auto;
  padding: 24px 28px;
}
.msg {
  max-width: 840px;
  margin: 0 auto 22px;
  display: flex;
  gap: 12px;
}

.welcome-box {
  max-width: 680px;
  margin: 48px auto;
  text-align: center;
}
.welcome-box h2 {
  font-size: 22px;
  font-weight: 700;
  margin-bottom: 8px;
}
.welcome-box p {
  color: var(--text-sub);
  font-size: 13.5px;
  margin-bottom: 22px;
}
.quick-prompts {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
  justify-content: center;
}
.quick-chip {
  background: #fff;
  border: 1px solid var(--border);
  padding: 10px 14px;
  border-radius: 12px;
  font-size: 13px;
  color: var(--text-main);
  cursor: pointer;
  transition: all 0.16s;
  box-shadow: var(--shadow-card);
}
.quick-chip:hover {
  border-color: var(--primary);
  color: var(--primary);
  transform: translateY(-1px);
}

.msg {
  display: flex;
  gap: 12px;
  margin-bottom: 22px;
}
.msg.user { flex-direction: row-reverse; }

.avatar {
  width: 34px;
  height: 34px;
  border-radius: 10px;
  display: flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}
.avatar.user { background: var(--primary-grad); color: #fff; }
.avatar.assistant { background: #fff; color: var(--primary); border: 1px solid var(--border); }

.msg-body {
  max-width: 78%;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.msg.user .msg-body { align-items: flex-end; }

.tool-cards {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.tool-card {
  background: #fff;
  border: 1px solid var(--border);
  border-radius: 10px;
  overflow: hidden;
  font-size: 12.5px;
}
.tool-card.RUNNING { border-color: #a5b4fc; background: #eef2ff; }
.tool-card.ERROR { border-color: #fecaca; background: #fef2f2; }
.tool-card-head {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 7px 12px;
  cursor: pointer;
}
.tc-name { font-weight: 600; font-family: monospace; }
.tc-cost { color: var(--text-sub); margin-left: auto; font-size: 11.5px; }
.tc-arrow { color: var(--text-sub); }
.tool-card-detail {
  padding: 8px 12px;
  border-top: 1px dashed var(--border);
  background: #f8fafc;
}
.tc-row { margin-bottom: 6px; }
.tc-row:last-child { margin-bottom: 0; }
.tc-row pre {
  margin-top: 4px;
  white-space: pre-wrap;
  word-break: break-word;
  font-size: 12px;
  max-height: 180px;
  overflow-y: auto;
  background: #fff;
  padding: 6px 8px;
  border-radius: 6px;
  border: 1px solid var(--border);
}
.tc-row.err { color: #dc2626; }

.bubble {
  padding: 12px 16px;
  border-radius: 14px;
  box-shadow: var(--shadow-card);
}
.msg.user .bubble {
  background: var(--primary-grad);
  color: #fff;
  border-bottom-right-radius: 4px;
}
.msg.assistant .bubble {
  background: #fff;
  border: 1px solid var(--border);
  border-bottom-left-radius: 4px;
}
.plain-text {
  white-space: pre-wrap;
  word-break: break-word;
  font-size: 14px;
  line-height: 1.65;
}

.citations {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}
.cite-label {
  font-size: 12px;
  color: var(--text-sub);
}
.cite-chip {
  background: #eef2ff;
  color: var(--primary);
  border: 1px solid #c7d2fe;
  border-radius: 999px;
  padding: 3px 10px;
  font-size: 11.5px;
  cursor: pointer;
}
.cite-chip:hover { background: #e0e7ff; }

.msg-meta {
  display: flex;
  gap: 12px;
  font-size: 11.5px;
  color: #94a3b8;
  padding-left: 4px;
}

.input-area {
  padding: 12px 24px 18px;
}
.input-card {
  max-width: 840px;
  margin: 0 auto;
  background: #fff;
  border: 1px solid var(--border);
  border-radius: var(--radius-lg);
  padding: 12px 14px 10px;
  box-shadow: var(--shadow-float);
}
.input-box {
  width: 100%;
  border: none;
  outline: none;
  resize: none;
  font-size: 14px;
  line-height: 1.6;
  font-family: inherit;
}
.input-tools {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-top: 8px;
}
.hint { font-size: 12px; color: #94a3b8; }
.send-btn, .stop-btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 34px;
  padding: 0 18px;
  border: none;
  border-radius: 9px;
  font-size: 13.5px;
  font-weight: 600;
  cursor: pointer;
}
.send-btn { background: var(--primary-grad); color: #fff; }
.send-btn:disabled { opacity: 0.5; cursor: not-allowed; }
.stop-btn { background: #fee2e2; color: #dc2626; }

.cite-meta-row {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 16px;
}
.cite-content {
  white-space: pre-wrap;
  line-height: 1.8;
  font-size: 13.5px;
  background: #f8fafc;
  padding: 14px;
  border-radius: 10px;
  border: 1px solid var(--border);
}

.approval-cards { display: flex; flex-direction: column; gap: 8px; }
.approval-card {
  background: #fffbeb;
  border: 1px solid #fcd34d;
  border-radius: 11px;
  padding: 12px 14px;
}
.approval-card.APPROVED { background: #f0fdf4; border-color: #86efac; }
.approval-card.REJECTED, .approval-card.TIMEOUT { background: #fef2f2; border-color: #fca5a5; }
.apr-head { display: flex; align-items: center; gap: 8px; margin-bottom: 8px; font-size: 13px; font-weight: 700; }
.apr-title { flex: 1; }
.apr-params {
  background: #fff;
  border: 1px solid var(--border);
  border-radius: 7px;
  padding: 8px 10px;
  font-size: 12px;
  white-space: pre-wrap;
  word-break: break-word;
  margin-bottom: 10px;
}
.apr-actions { display: flex; gap: 8px; }
</style>
