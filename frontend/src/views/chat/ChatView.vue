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
            <rect width="16" height="16" rx="4" fill="#18181B" />
            <path d="M4.2 10.8L10.8 4.2M4.2 7.5L7.5 4.2M7.5 11.8L11.8 7.5" stroke="#ffffff" stroke-width="1.4" stroke-linecap="round" />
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
              <path d="M3.5 11.5L11.5 3.5M3.5 7.5L7.5 3.5M7.5 12.5L12.5 7.5" stroke="#18181B" stroke-width="1.6" stroke-linecap="round" />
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
import { ref, computed, watch, nextTick, onMounted, onUnmounted } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import request, { getToken, clearAuth, loginRedirectUrl } from '../../api/request'
import { renderMarkdown } from '../../utils/markdown'
import { createSseParser } from '../../utils/sseParser'
import { createStreamDecoder } from '../../utils/sseChunkDecode.mjs'
import { filterSessionPending, matchApprovalCards } from '../../utils/approvalRestore'
import { useChatStore } from '../../stores/chat'
import { useAuthStore } from '../../stores/auth'

const router = useRouter()
const chatStore = useChatStore()
const authStore = useAuthStore()

const overrideModelKey = ref('')
const messages = ref([])
const inputText = ref('')
const loading = ref(false)
const msgListRef = ref(null)
const citeDrawerVisible = ref(false)
const activeCitation = ref(null)

// ---- SSE 流生命周期与竞态守卫（B-01 / B-02 / B-03） ----
let abortController = null
let reader = null
// 流代次：每次发送 / 停止自增，旧流回调写入前比对，防止串扰
let streamGeneration = 0
// 当前在途流所属会话；用于区分「自己本次流回填 sessionId」与「用户手动切会话」
let selfStreamSessionId = null
let isUnmounted = false
// 消息加载序号：防止快速切换会话时旧响应覆盖新数据
let loadSeq = 0
// ---- 断点续传（P1）：checkpointKey / 已收到最大 seq / 是否已收到终态 / 是否手动停止 ----
let streamCheckpointKey = null
let streamLastSeq = 0
let streamTerminalReceived = false
let manualStopRequested = false
const MAX_RESUME_ATTEMPTS = 5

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

onUnmounted(() => {
  // 组件卸载：标记卸载并中断在途 SSE 流，避免卸载后回写状态 / 泄漏 reader（B-01 / B-12）；
  // 仅本地断开（不调 /chat/stop），后端保留宽限期内可续传状态
  isUnmounted = true
  abortLocalStream()
})

watch(
  () => chatStore.currentSessionId,
  async (newId, oldId) => {
    // 仅当用户切换到其它会话时才停止在途流；自己本次流通过 meta/done 回填
    // 同一个 sessionId 时不会触发（newId === selfStreamSessionId），切勿误 abort。
    if (newId !== oldId && newId !== selfStreamSessionId) {
      // 仅本地断开旧流；不调用 /chat/stop，避免误杀仍可续传的后端生成
      abortLocalStream()
    }
    if (!newId) {
      messages.value = []
      return
    }
    const found = chatStore.sessions.find((s) => s.id === newId)
    if (found?.agentId && chatStore.agents.some((a) => a.id === found.agentId)) {
      chatStore.selectedAgentId = found.agentId
    }
    await loadMessages(newId)
  }
)

async function loadMessages(sessionId) {
  const seq = ++loadSeq
  let list = []
  try {
    list = (await request.get(`/session/${sessionId}/messages`)) || []
  } catch {
    return
  }
  // 竞态守卫：响应返回前若已切换会话或组件卸载，则丢弃本次结果（B-02 / B-13）
  if (seq !== loadSeq || isUnmounted || chatStore.currentSessionId !== sessionId) return
  messages.value = list.map((m) => ({
    role: m.role,
    content: m.content || '',
    toolCalls: safeParseArray(m.toolCallsJson).map((t) => ({ ...t, expanded: false })),
    citations: safeParseArray(m.citationsJson),
    approvals: [],
    promptTokens: m.promptTokens || 0,
    completionTokens: m.completionTokens || 0,
    totalTokens: (m.promptTokens || 0) + (m.completionTokens || 0),
    latencyMs: m.latencyMs || 0,
    typing: false,
  }))
  await restorePendingApprovals(sessionId)
  scrollToBottom()
}

/**
 * 恢复当前会话尚未决策的 HITL 审批卡片（B-06，纯前端实现，不改后端）。
 * 后端 GET /approvals 返回当前用户最近 50 条，字段：id/sessionId/toolName/toolSource/
 * toolParams/status/createdTime…（无 callId 持久化）。
 * 匹配策略：先按 toolName 匹配到含同名工具调用的助手消息；匹配不到则挂到最近一条助手消息。
 */
async function restorePendingApprovals(sessionId) {
  const seq = loadSeq
  let all = []
  try {
    all = (await request.get('/approvals')) || []
  } catch {
    return
  }
  // 竞态守卫：拉取期间已卸载 / 切会话 / 被更新的加载取代，丢弃旧结果（B-02 / B-06 / B-12）
  if (isUnmounted || seq !== loadSeq || chatStore.currentSessionId !== sessionId) return
  const approvals = filterSessionPending(all, sessionId)
  if (!approvals.length) return
  for (const { card, target } of matchApprovalCards(approvals, messages.value)) {
    if (!target.approvals) target.approvals = []
    target.approvals.push(card)
  }
}

function copyReply(text) {
  navigator.clipboard?.writeText(text).then(() => ElMessage.success('已复制'))
}

function regenerateLast() {
  if (loading.value) return
  let userIdx = -1
  for (let i = messages.value.length - 1; i >= 0; i--) {
    if (messages.value[i].role === 'user') {
      userIdx = i
      break
    }
  }
  if (userIdx === -1) return
  const text = messages.value[userIdx].content
  // 移除末尾用户提问及其后的助手回复，再由 send() 统一追加，避免重复 user 轮次（B-09）。
  // 注意：后端 buildHistory 仍会带上旧 assistant 持久化记录，此处为前后端折中；
  // 如需彻底重跑最后一轮，需后端提供「截断历史」语义，本次不改后端契约。
  messages.value.length = userIdx
  inputText.value = text
  send()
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
  if (loading.value) return
  inputText.value = q
  send()
}

function abortLocalStream() {
  // 失效当前流代次，使旧流回调在写入前自检退出（B-01 / B-03）
  streamGeneration++
  const ctrl = abortController
  abortController = null
  const r = reader
  reader = null
  if (ctrl) ctrl.abort()
  // abort 后 reader 可能已进入错误态，cancel 拒绝需静默吞掉，避免未处理 rejection
  if (r) r.cancel().catch(() => {})
}

function stopStream() {
  // 显式停止：通知后端立即 dispose 上游（区别于网络断连的宽限期），且不触发自动续传
  manualStopRequested = true
  const key = streamCheckpointKey
  if (key) {
    request.post('/chat/stop', { checkpointKey: key }).catch(() => {})
  }
  abortLocalStream()
}

async function handleStreamUnauthorized() {
  clearAuth()
  authStore.clearLocal()
  router.replace(loginRedirectUrl())
}

function dispatchStreamEvent(eventName, data, reactiveAiMsg) {
  if (eventName === 'meta' && data?.sessionId) {
    selfStreamSessionId = data.sessionId
    chatStore.currentSessionId = data.sessionId
    if (data.checkpointKey) {
      streamCheckpointKey = data.checkpointKey
    }
  } else if (eventName === 'resume' && data) {
    // 后端已接受断点续传：随后会按 seq > lastSeq 回放并在原流存活时实时尾随（P1）
    if (data.checkpointKey) {
      streamCheckpointKey = data.checkpointKey
    }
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
    if (data.sessionId) {
      selfStreamSessionId = data.sessionId
      chatStore.currentSessionId = data.sessionId
    }
    reactiveAiMsg.promptTokens = data.promptTokens || 0
    reactiveAiMsg.completionTokens = data.completionTokens || 0
    reactiveAiMsg.totalTokens = data.totalTokens || 0
    reactiveAiMsg.latencyMs = data.latencyMs || 0
  } else if (eventName === 'error') {
    // 后端 SSE error 事件载荷：{ code: 4090 | 4091 | 4092 | 4041 | 403 | 5001 | 401, message }
    const code = data?.code
    const msg = data?.message || '模型调用失败'
    if (code === 401) {
      // 与 B-04 一致：清本地登录态并跳转登录（带安全回跳）
      handleStreamUnauthorized()
      return
    }
    if (code === 4092) {
      // 其他实例正在处理该流：可重试冲突，不污染回复内容（外层会自动退避续传）
      return
    }
    reactiveAiMsg.content += (reactiveAiMsg.content ? '\n\n' : '') + `> **错误**：${msg}`
  }
  scrollToBottom()
}

function handleStreamEvent(ev, gen, reactiveAiMsg) {
  if (isUnmounted || gen !== streamGeneration || chatStore.currentSessionId !== selfStreamSessionId) return
  const seq = ev.id != null ? Number(ev.id) : NaN
  if (Number.isFinite(seq) && seq > 0) {
    // 断点续传去重：重放 + 尾随交界处仅接受 seq > 已处理水位
    if (seq <= streamLastSeq) return
    streamLastSeq = seq
  }
  if (ev.event === 'done') {
    streamTerminalReceived = true
  } else if (ev.event === 'error') {
    const code = ev.data?.code
    // 4092（该流正由其他实例处理）可退避重试，不视为终态
    streamTerminalReceived = code !== 4092
  } else if (ev.event === 'meta' && ev.data?.replayOnly) {
    // 仅回放已持久化事件（跨进程续写尚未启用）：回放结束即完成，不再重试
    streamTerminalReceived = true
  }
  dispatchStreamEvent(ev.event, ev.data, reactiveAiMsg)
}

async function streamOnce(url, init, gen, reactiveAiMsg) {
  const resp = await fetch(url, { ...init, signal: abortController.signal })
  if (!resp.ok || !resp.body) {
    if (resp.status === 401) {
      await handleStreamUnauthorized()
      throw new Error('登录已过期，请重新登录')
    }
    let errText = `HTTP ${resp.status}`
    try {
      const errJson = await resp.json()
      errText = errJson.message || errText
    } catch {}
    throw new Error(errText)
  }

  reader = resp.body.getReader()
  const decoder = createStreamDecoder()
  const parser = createSseParser()
  while (true) {
    const { done, value } = await reader.read()
    if (done) break
    for (const ev of parser.push(decoder.decode(value))) handleStreamEvent(ev, gen, reactiveAiMsg)
  }
  // EOF 兜底：解码器收尾残留字节，再派发解析器中最后一个未带尾部空行的完整事件（不产生半截垃圾行）
  for (const ev of parser.push(decoder.flush())) handleStreamEvent(ev, gen, reactiveAiMsg)
  for (const ev of parser.flush()) handleStreamEvent(ev, gen, reactiveAiMsg)
}

async function send() {
  const text = inputText.value.trim()
  if (!text || loading.value) return
  // 同步置位，确保 await createSession() 间隙不会并发进入第二条流（B-03）
  loading.value = true
  let aiMsg = null
  streamCheckpointKey = null
  streamLastSeq = 0
  streamTerminalReceived = false
  manualStopRequested = false
  try {
    if (!chatStore.currentSessionId) {
      await chatStore.createSession()
    }
    const sessionId = chatStore.currentSessionId
    selfStreamSessionId = sessionId

    messages.value.push({ role: 'user', content: text })
    aiMsg = {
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
    scrollToBottom()

    abortController = new AbortController()
    const gen = ++streamGeneration

    const overrideOpt = modelOptions.value.find((o) => o.key === overrideModelKey.value)
    let streamError = null
    try {
      await streamOnce('/api/chat/stream', {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Authorization: `Bearer ${getToken()}`,
        },
        body: JSON.stringify({
          message: text,
          sessionId,
          agentId: chatStore.selectedAgentId,
          providerId: overrideOpt?.providerId,
          modelName: overrideOpt?.modelName,
        }),
      }, gen, reactiveAiMsg)
    } catch (e) {
      if (e.name === 'AbortError') throw e
      streamError = e
    }

    // 自动续传：网络异常 / 流意外 EOF / 4092 冲突时，以 lastSeq 为水位调用 GET 续流端点回放 + 尾随
    const canResume = () =>
      !isUnmounted && !manualStopRequested && !streamTerminalReceived
      && !!streamCheckpointKey && gen === streamGeneration
    let attempt = 0
    while (!streamTerminalReceived && canResume() && attempt < MAX_RESUME_ATTEMPTS) {
      if (streamError && streamError.message === '登录已过期，请重新登录') break
      const delayMs = streamError ? Math.min(3000, 250 * 2 ** attempt) : 0
      if (delayMs > 0) {
        await new Promise((resolve) => setTimeout(resolve, delayMs))
      }
      if (!canResume()) break
      attempt++
      streamError = null
      abortController = new AbortController()
      try {
        await streamOnce(
          `/api/chat/stream?resumeCheckpointKey=${encodeURIComponent(streamCheckpointKey)}&lastSeq=${streamLastSeq}`,
          { method: 'GET', headers: { Authorization: `Bearer ${getToken()}` } },
          gen,
          reactiveAiMsg,
        )
      } catch (e) {
        if (e.name === 'AbortError') throw e
        streamError = e
      }
    }

    if (streamError && !manualStopRequested && !isUnmounted) {
      if (streamCheckpointKey && streamError.message !== '登录已过期，请重新登录') {
        aiMsg.content += (aiMsg.content ? '\n\n' : '') + `> **连接中断**：续传失败（${streamError.message}）`
        ElMessage.error('连接中断，续传失败')
      } else {
        throw streamError
      }
    }
  } catch (e) {
    if (isUnmounted) return
    if (e.name === 'AbortError') {
      if (aiMsg && manualStopRequested) aiMsg.content += (aiMsg.content ? '\n\n' : '') + '*（已手动停止生成）*'
    } else if (e.message !== '登录已过期，请重新登录') {
      if (aiMsg) aiMsg.content = aiMsg.content || `> **请求失败**：${e.message}`
      ElMessage.error(e.message)
    }
  } finally {
    if (reader) {
      // 流结束 / 异常 / 取消后释放 reader 锁，避免流句柄泄漏；活跃或已关闭态静默忽略
      try {
        if (reader.locked) reader.releaseLock()
      } catch {}
    }
    if (!isUnmounted) {
      if (aiMsg) aiMsg.typing = false
      loading.value = false
      abortController = null
      reader = null
      scrollToBottom()
      await chatStore.loadSessions()
    }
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
  background: var(--bg-surface);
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
  background: var(--primary);
  border-color: var(--primary);
  color: #ffffff;
}
.ghost-pill.accent:hover {
  background: var(--primary-hover);
  border-color: var(--primary-hover);
  color: #ffffff;
}

/* Subtle Hairline Notice Bar */
.notice-strip {
  padding: 7px 18px;
  background: #fffbeb;
  border-bottom: 1px solid #fde68a;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  font-size: 12px;
  color: #92400e;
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
  background: #d97706;
}
.notice-link {
  border: none;
  background: transparent;
  color: var(--text-main);
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
}
.notice-link:hover {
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
  font-weight: 600;
  color: var(--text-sub);
  letter-spacing: 0.01em;
}
.prompt-arrow {
  font-size: 11px;
  color: var(--text-muted);
}
.prompt-text {
  font-size: 12.5px;
  line-height: 1.5;
  color: var(--text-main);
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
  background: var(--primary);
  border-color: var(--primary);
  color: #ffffff;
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
  color: var(--text-main);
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
  background: var(--bg-elevated);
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
  background: #ffffff;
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
  color: var(--text-main);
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
  background: #ffffff;
  border: 1px solid var(--border);
  font-family: ui-monospace, SFMono-Regular, monospace;
  font-size: 11.5px;
  color: var(--text-main);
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
  background: var(--bg-surface);
  border-radius: 0 6px 6px 0;
  color: var(--text-sub);
}
.md-body :deep(code:not(.hljs code)) {
  background: var(--bg-elevated);
  border: 1px solid var(--border-subtle);
  padding: 1px 5px;
  border-radius: 4px;
  font-family: ui-monospace, SFMono-Regular, monospace;
  font-size: 12px;
  color: var(--text-main);
}
.md-body :deep(.code-block-wrap) {
  margin: 10px 0;
  border-radius: 8px;
  overflow: hidden;
  border: 1px solid var(--border);
  background: #f8f9fb;
}
.md-body :deep(.code-block-head) {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 6px 12px;
  background: #f1f2f5;
  border-bottom: 1px solid var(--border-subtle);
  font-size: 11px;
  color: var(--text-sub);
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
  color: var(--text-main);
  border-radius: 5px;
  padding: 2px 8px;
  font-size: 11.5px;
  cursor: pointer;
}
.cite-chip:hover {
  border-color: var(--border-strong);
  background: var(--bg-elevated);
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
  background: #ffffff;
  border: 1px solid var(--border-strong);
  border-radius: 10px;
  padding: 10px 12px 8px;
  box-shadow: 0 2px 8px rgba(0, 0, 0, 0.03);
  transition: border-color 0.14s, box-shadow 0.14s;
}
.composer-box:focus-within {
  border-color: var(--primary);
  box-shadow: 0 0 0 3px rgba(24, 24, 27, 0.07);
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
  background: var(--bg-surface);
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
  color: var(--text-main);
  background: var(--bg-surface);
  border: 1px solid var(--border);
  border-radius: 8px;
  padding: 14px;
}
</style>
