<template>
  <div class="chat-page">
    <!-- 左侧:会话列表 -->
    <div class="session-panel">
      <!-- 新建会话按钮:请求中禁用,避免重复创建 -->
      <button class="new-btn" :disabled="loading" @click="newSession">
        <el-icon><Plus /></el-icon>
        <span>新建会话</span>
      </button>
      <div class="session-list">
        <!-- 会话条目:点击切换(加载历史消息),hover 显示删除按钮 -->
        <div
          v-for="s in sessions"
          :key="s.id"
          class="session-item"
          :class="{ active: s.id === currentId }"
          @click="switchSession(s.id)"
        >
          <el-icon class="session-ico"><ChatLineRound /></el-icon>
          <span class="title">{{ s.title }}</span>
          <el-icon class="del-btn" @click.stop="removeSession(s.id)"><Close /></el-icon>
        </div>
        <!-- 无会话时的空态提示 -->
        <el-empty v-if="!sessions.length" description="暂无会话" :image-size="60" />
      </div>
    </div>

    <!-- 右侧:聊天区 -->
    <div class="chat-panel">
      <!-- 顶部栏 -->
      <div class="chat-head">
        <div class="chat-title">
          <span class="dot" />
          <span>智能体对话</span>
          <!-- 模型标签:仅前端展示,与后端 application.yml 里配置的 glm-4-flash 一致 -->
          <el-tag size="small" effect="plain" round class="model-tag">glm-4-flash</el-tag>
        </div>
      </div>

      <!-- 消息列表 -->
      <div class="msg-list" ref="msgListRef">
        <!-- 首屏空态:一句引导文案 -->
        <el-empty v-if="!messages.length" description="开始你的第一次对话吧" :image-size="90" />
        <!-- 消息气泡:user 在右、assistant 在左;typing=true 时气泡尾部显示闪烁光标 -->
        <div v-for="(m, i) in messages" :key="i" class="msg" :class="m.role">
          <div class="avatar" :class="m.role">
            <el-icon v-if="m.role === 'user'"><User /></el-icon>
            <el-icon v-else><MagicStick /></el-icon>
          </div>
          <div class="bubble" :class="{ typing: m.typing }">{{ m.content }}</div>
        </div>
      </div>

      <!-- 输入区 -->
      <div class="input-area">
        <div class="input-card">
          <!-- 输入框:Enter 直接发送(阻止默认换行),Shift+Enter 换行 -->
          <textarea
            v-model="inputText"
            class="input-box"
            rows="3"
            placeholder="输入问题,Enter 发送,Shift+Enter 换行"
            :disabled="loading"
            @keydown.enter.exact.prevent="send"
          />
          <div class="input-tools">
            <span class="hint">AI 生成内容仅供参考</span>
            <!-- 发送按钮:输入为空或请求中禁用;loading 时显示旋转圈 -->
            <button class="send-btn" :disabled="!inputText.trim() || loading" :class="{ loading }" @click="send">
              <span v-if="!loading">发送</span>
              <span v-else class="spinner" />
            </button>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup>
// ============================================================
// 智能体对话页:会话管理 + SSE 流式打字机效果
// 数据流:后端 /api/chat/stream 逐块推 data:{"content":"增量"},前端累加渲染
// ============================================================
import { ref, nextTick, onMounted } from 'vue'
import request from '../../api/request'

// 阶段 3:多会话 + 历史持久化已接入
// 会话列表(后端返回 [{id, title, ...}])
const sessions = ref([])
// 当前选中的会话 id,新建/切换时更新
const currentId = ref(null)
// 当前会话的消息数组,元素形如 { role: 'user'|'assistant', content, typing? }
const messages = ref([])
// 输入框内容(v-model 双向绑定)
const inputText = ref('')
// 是否正在请求中:用于禁用输入/发送按钮,防止并发发送
const loading = ref(false)
// 消息滚动容器的 DOM 引用,用于自动滚到底部
const msgListRef = ref(null)

// 页面加载:拉会话列表;一个会话都没有就自动建一个(像微信的"新会话"体验)
onMounted(async () => {
  await loadSessions()
  if (!sessions.value.length) {
    await newSession()
  }
})

// 拉取会话列表:GET /api/session/list
async function loadSessions() {
  const list = await request.get('/session/list')
  sessions.value = list || []
}

// 切换会话:从数据库加载该会话的历史消息(关闭页面再开也能"续聊")
async function switchSession(id) {
  currentId.value = id
  // GET /api/session/{id}/messages:只取 role/content 两个字段用于渲染
  const list = await request.get(`/session/${id}/messages`)
  messages.value = (list || []).map((m) => ({ role: m.role, content: m.content }))
  scrollToBottom()
}

// 新建会话:POST /api/session/create 拿到新会话(含 id),插到列表最前并清空消息区
async function newSession() {
  const s = await request.post('/session/create')
  currentId.value = s.id
  sessions.value = [s, ...sessions.value]
  messages.value = []
}

// 删除会话(可选功能)
async function removeSession(id) {
  await request.delete(`/session/${id}`)
  sessions.value = sessions.value.filter((s) => s.id !== id)
  // 删的正好是当前会话:清空消息区;列表空了就再自动建一个
  if (currentId.value === id) {
    currentId.value = null
    messages.value = []
    if (!sessions.value.length) await newSession()
  }
}

// 发送消息:乐观渲染用户气泡 → 拉 SSE 流 → 逐块追加到 AI 气泡
async function send() {
  const text = inputText.value.trim()
  if (!text || loading.value) return

  // 用户消息上屏
  messages.value.push({ role: 'user', content: text })
  // AI 消息占位(typing 标记用于打字机光点)
  messages.value.push({ role: 'assistant', content: '', typing: true })
  inputText.value = ''
  loading.value = true
  scrollToBottom()

  try {
    // 用原生 fetch 读取 SSE 流:EventSource 只支持 GET 无法携带 body,所以用 POST + 手动解析
    const resp = await fetch('/api/chat/stream', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ message: text, sessionId: currentId.value }),
    })
    if (!resp.ok || !resp.body) throw new Error(`HTTP ${resp.status}`)

    // 读取 SSE 流:data:{"content":"增量片段"}
    const reader = resp.body.getReader()
    const decoder = new TextDecoder()
    // 取刚才压入的 AI 占位消息,后续把增量内容累加进去
    const aiMsg = messages.value[messages.value.length - 1]
    // 跨 chunk 的文本缓冲:一次 read 可能拿到半个事件,需拼接后再切分
    let buffer = ''

    while (true) {
      const { done, value } = await reader.read()
      if (done) break
      buffer += decoder.decode(value, { stream: true })

      // 按空行切分 SSE 事件
      const events = buffer.split('\n\n')
      buffer = events.pop()
      for (const ev of events) {
        for (const line of ev.split('\n')) {
          if (!line.startsWith('data:')) continue
          const payload = line.slice(5).trim()
          if (!payload) continue
          // Spring MVC SSE 序列化为 data:{"content":"..."},可能直接是纯文本
          let chunk = payload
          try {
            const parsed = JSON.parse(payload)
            // 优先取 content 字段;取不到时(如 JSON 解析结果本身就是字符串)直接用解析结果
            chunk = parsed.content ?? parsed
          } catch {
            // 非 JSON,用原文
          }
          aiMsg.content += chunk
          scrollToBottom()
        }
      }
    }
  } catch (e) {
    // 异常兜底:把错误信息写进 AI 气泡(若已有部分内容则保留)
    const aiMsg = messages.value[messages.value.length - 1]
    aiMsg.content = aiMsg.content || `请求失败:${e.message}`
  } finally {
    // 收尾:去掉打字光标、解除禁用、滚到底部,并刷新会话列表
    const aiMsg = messages.value[messages.value.length - 1]
    aiMsg.typing = false
    loading.value = false
    scrollToBottom()
    loadSessions() // 标题/消息数可能变了,刷新会话列表
  }
}

// 消息区自动滚到底部:等 DOM 更新完(nextTick)再改 scrollTop,避免拿到的还是旧高度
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

/* ========== 会话列表 ========== */
.session-panel {
  width: 240px;
  background: #fff;
  border-right: 1px solid var(--border);
  display: flex;
  flex-direction: column;
  padding: 14px;
}

.new-btn {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  width: 100%;
  height: 40px;
  border: none;
  border-radius: 12px;
  background: var(--primary-grad);
  color: #fff;
  font-size: 14px;
  font-weight: 600;
  cursor: pointer;
  margin-bottom: 12px;
  box-shadow: 0 4px 12px rgba(99, 102, 241, 0.35);
  transition: transform 0.15s ease, box-shadow 0.15s ease;
}
.new-btn:hover {
  transform: translateY(-1px);
  box-shadow: 0 6px 18px rgba(99, 102, 241, 0.45);
}
.new-btn:disabled {
  opacity: 0.6;
  cursor: not-allowed;
}

.session-list {
  flex: 1;
  overflow-y: auto;
}

.session-item {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 11px 12px;
  border-radius: 10px;
  cursor: pointer;
  color: var(--text-main);
  font-size: 13.5px;
  margin-bottom: 2px;
  transition: background 0.15s ease;
}

.session-item:hover {
  background: #f1f3f9;
}

.session-item.active {
  background: #eef0ff;
  color: var(--primary);
  font-weight: 600;
}

.session-ico {
  color: #9ca3af;
  font-size: 15px;
}
.session-item.active .session-ico {
  color: var(--primary);
}

.session-item .title {
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.session-item .del-btn {
  visibility: hidden;
  color: #909399;
  font-size: 13px;
}

.session-item:hover .del-btn {
  visibility: visible;
}

.session-item .del-btn:hover {
  color: #f56c6c;
}

/* ========== 聊天区 ========== */
.chat-panel {
  flex: 1;
  display: flex;
  flex-direction: column;
  min-width: 0;
}

.chat-head {
  height: 56px;
  display: flex;
  align-items: center;
  padding: 0 24px;
  background: rgba(255, 255, 255, 0.8);
  backdrop-filter: blur(8px);
  border-bottom: 1px solid var(--border);
}

.chat-title {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 15px;
  font-weight: 600;
}

.chat-title .dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: #22c55e;
  box-shadow: 0 0 0 4px rgba(34, 197, 94, 0.15);
}

.model-tag {
  color: var(--text-sub);
  border-color: var(--border);
}

.msg-list {
  flex: 1;
  overflow-y: auto;
  padding: 28px 24px;
  background: linear-gradient(180deg, #f8f9fc 0%, #f3f4f8 100%);
}

.msg {
  display: flex;
  gap: 12px;
  margin-bottom: 22px;
  animation: msg-in 0.25s ease;
}

@keyframes msg-in {
  from {
    opacity: 0;
    transform: translateY(6px);
  }
  to {
    opacity: 1;
    transform: translateY(0);
  }
}

.msg.user {
  flex-direction: row-reverse;
}

.avatar {
  width: 36px;
  height: 36px;
  border-radius: 12px;
  display: flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  box-shadow: 0 2px 8px rgba(15, 23, 42, 0.12);
}

.avatar.user {
  background: var(--primary-grad);
  color: #fff;
}

.avatar.assistant {
  background: #fff;
  color: var(--primary);
  border: 1px solid var(--border);
}

.bubble {
  max-width: 72%;
  padding: 11px 16px;
  border-radius: 14px;
  line-height: 1.75;
  font-size: 14px;
  white-space: pre-wrap;
  word-break: break-word;
}

.bubble.typing::after {
  content: '▋';
  animation: blink 1s infinite;
  color: #9ca3af;
}

@keyframes blink {
  50% {
    opacity: 0;
  }
}

.msg.user .bubble {
  background: var(--primary-grad);
  color: #fff;
  border-bottom-right-radius: 4px;
  box-shadow: 0 4px 12px rgba(99, 102, 241, 0.25);
}

.msg.assistant .bubble {
  background: #fff;
  color: var(--text-main);
  border: 1px solid var(--border);
  border-bottom-left-radius: 4px;
  box-shadow: var(--shadow-card);
}

/* ========== 输入区 ========== */
.input-area {
  padding: 14px 24px 20px;
  background: transparent;
}

.input-card {
  background: #fff;
  border: 1px solid var(--border);
  border-radius: var(--radius-lg);
  padding: 12px 14px 10px;
  box-shadow: var(--shadow-float);
  transition: border-color 0.2s ease, box-shadow 0.2s ease;
}

.input-card:focus-within {
  border-color: var(--primary);
  box-shadow: 0 0 0 3px rgba(99, 102, 241, 0.12), var(--shadow-float);
}

.input-box {
  width: 100%;
  border: none;
  outline: none;
  resize: none;
  font-size: 14px;
  line-height: 1.6;
  font-family: inherit;
  color: var(--text-main);
  background: transparent;
}

.input-tools {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-top: 8px;
}

.hint {
  color: #9ca3af;
  font-size: 12px;
}

.send-btn {
  display: flex;
  align-items: center;
  justify-content: center;
  min-width: 76px;
  height: 34px;
  border: none;
  border-radius: 10px;
  background: var(--primary-grad);
  color: #fff;
  font-size: 13.5px;
  font-weight: 600;
  cursor: pointer;
  transition: all 0.15s ease;
  box-shadow: 0 3px 10px rgba(99, 102, 241, 0.3);
}

.send-btn:hover:not(:disabled) {
  transform: translateY(-1px);
  box-shadow: 0 5px 16px rgba(99, 102, 241, 0.4);
}

.send-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
  box-shadow: none;
}

.send-btn.loading {
  background: #eef0ff;
  box-shadow: none;
}

.spinner {
  width: 16px;
  height: 16px;
  border: 2px solid rgba(99, 102, 241, 0.3);
  border-top-color: var(--primary);
  border-radius: 50%;
  animation: spin 0.8s linear infinite;
}

@keyframes spin {
  to {
    transform: rotate(360deg);
  }
}
</style>
