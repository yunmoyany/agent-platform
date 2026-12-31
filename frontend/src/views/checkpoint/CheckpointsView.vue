<template>
  <div class="checkpoint-page">
    <div class="page-header">
      <div>
        <h2>Checkpoint 恢复中心</h2>
        <p>长周期审批放行后的持久化恢复：已批准的只读工具可在此认领并执行，结果与失败原因留档可查</p>
      </div>
      <div class="header-actions">
        <el-switch v-model="autoRefresh" inline-prompt active-text="自动刷新" inactive-text="自动刷新" @change="startPolling" />
        <el-button :loading="loading || streamLoading" @click="refreshAll">
          <el-icon><Refresh /></el-icon> 刷新数据
        </el-button>
      </div>
    </div>

    <div class="card intro-card">
      <el-icon class="intro-icon"><WarningFilled /></el-icon>
      <div class="intro-text">
        Checkpoint 用于长周期审批放行后的持久化恢复：会话 / SSE 链路中断后，已批准的工具调用会落库挂起，待审批通过后可在此页面一键恢复。
        恢复认领采用数据库 CAS（Compare-And-Swap）保证同一被批准工具最多执行一次，仅白名单内只读工具可恢复；工具异常将记录为恢复失败，不自动重试。
      </div>
    </div>

    <div class="card">
      <div class="filter-bar">
        <el-select v-model="activeState" placeholder="状态筛选" style="width: 200px" @change="loadList">
          <el-option v-for="opt in STATE_FILTER_OPTIONS" :key="opt.value" :label="opt.label" :value="opt.value" />
        </el-select>
        <el-tag v-if="activeState" type="info" size="small">当前筛选：{{ stateLabel(activeState) }}</el-tag>
      </div>

      <el-table :data="rows" stripe v-loading="loading" empty-text="暂无 Checkpoint 记录">
        <el-table-column label="Checkpoint Key" min-width="200">
          <template #default="{ row }">
            <span class="key-cell">
              <code>{{ shortKey(row.checkpointKey) }}</code>
              <el-button link type="primary" size="small" @click="copyKey(row)">复制</el-button>
            </span>
          </template>
        </el-table-column>
        <el-table-column label="工具名" width="180">
          <template #default="{ row }">
            <el-tag size="small" type="info">{{ row.toolName || '—' }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="130">
          <template #default="{ row }">
            <el-tag size="small" :type="stateTagType(row.state)">{{ stateLabel(row.state) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="所属会话" width="140" show-overflow-tooltip>
          <template #default="{ row }">
            {{ row.sessionId ?? '—' }}
          </template>
        </el-table-column>
        <el-table-column label="参数摘要" min-width="200">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="openParams(row)">
              {{ paramsPreview(row) || '查看参数' }}
            </el-button>
          </template>
        </el-table-column>
        <el-table-column label="创建时间 / 过期" width="190">
          <template #default="{ row }">
            <div class="time-cell">
              <div>{{ formatTime(row.createdAt) }}</div>
              <div v-if="row.expireAt" class="time-sub">过期：{{ formatTime(row.expireAt) }}{{ remainText(row) }}</div>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="170" fixed="right">
          <template #default="{ row }">
            <el-button
              v-if="isResumable(row)"
              type="primary"
              size="small"
              :loading="resumingKey === row.checkpointKey"
              @click="resumeRow(row)"
            >执行恢复</el-button>
            <el-button v-if="canViewResult(row)" link type="primary" size="small" @click="openResult(row)">
              {{ row.state === 'RESUME_FAILED' ? '查看失败原因' : '查看结果' }}
            </el-button>
            <span v-if="!isResumable(row) && !canViewResult(row)" class="op-placeholder">—</span>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <!-- 长流断点续传列表 -->
    <div class="card">
      <div class="stream-card-header">
        <div>
          <h3>流式续传</h3>
          <p>长流生成中断后可原地续写（PREFIX_CONTINUE）或回放已持久化片段，续传事件按序号去重</p>
        </div>
        <el-button size="small" :loading="streamLoading" @click="loadStreamList">
          <el-icon><Refresh /></el-icon> 刷新流式记录
        </el-button>
      </div>

      <el-table :data="streamRows" stripe v-loading="streamLoading" empty-text="暂无流式续传记录">
        <el-table-column label="Checkpoint Key" min-width="190">
          <template #default="{ row }">
            <code class="stream-key-code">{{ shortKey(row.checkpointKey) }}</code>
          </template>
        </el-table-column>
        <el-table-column label="会话 ID" width="130" show-overflow-tooltip>
          <template #default="{ row }">
            {{ row.sessionId ?? '—' }}
          </template>
        </el-table-column>
        <el-table-column label="状态" width="135">
          <template #default="{ row }">
            <el-tag size="small" :type="streamStateType(row.state)">{{ streamStateLabel(row.state) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="lastSeq" width="90" prop="lastSeq" />
        <el-table-column label="续传模式" width="155" show-overflow-tooltip>
          <template #default="{ row }">
            {{ row.resumeMode || '—' }}
          </template>
        </el-table-column>
        <el-table-column label="创建时间" width="170">
          <template #default="{ row }">
            {{ formatTime(row.createdAt) }}
          </template>
        </el-table-column>
        <el-table-column label="最近错误" min-width="180" show-overflow-tooltip>
          <template #default="{ row }">
            <span v-if="row.lastError" class="stream-error-text">{{ previewStreamError(row.lastError) }}</span>
            <span v-else class="op-placeholder">—</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="180" fixed="right">
          <template #default="{ row }">
            <template v-if="canViewStreamFragment(row)">
              <el-button link type="primary" size="small" :disabled="streamResuming" @click="openStreamFragment(row)">
                查看片段
              </el-button>
              <el-button
                v-if="canResumeStream(row)"
                link
                type="success"
                size="small"
                :loading="isRowResuming(row)"
                :disabled="streamResuming"
                @click="startStreamResume(row)"
              >继续生成</el-button>
            </template>
            <span v-else class="op-placeholder">—</span>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <!-- 流式片段 / 原地续传弹窗 -->
    <el-dialog
      v-model="streamDialogVisible"
      :title="streamDialogTitle"
      width="720px"
      @close="handleStreamDialogClose"
    >
      <div class="detail-box">
        <el-descriptions :column="2" border size="small">
          <el-descriptions-item label="Checkpoint Key" :span="2">
            <code>{{ activeStreamRow?.checkpointKey || '—' }}</code>
          </el-descriptions-item>
          <el-descriptions-item label="会话 ID">{{ activeStreamRow?.sessionId ?? '—' }}</el-descriptions-item>
          <el-descriptions-item label="起始 lastSeq">{{ activeStreamRow?.lastSeq ?? 0 }}</el-descriptions-item>
        </el-descriptions>

        <el-alert
          v-if="streamDialogError"
          class="stream-alert"
          type="error"
          :title="streamDialogError"
          :closable="false"
          show-icon
        />
        <div v-else-if="streamResuming" class="stream-status">正在拉流续传，请稍候…</div>
        <div v-else-if="streamDone" class="stream-status stream-status-done">续传已完成</div>

        <h4>生成片段（只读）</h4>
        <pre class="json-pre stream-text-pre" v-loading="streamDialogLoading">{{ streamFragmentText || '（暂无文本片段）' }}</pre>

        <template v-if="streamFragmentNotes.length">
          <h4>工具 / 引用 / 审批事件</h4>
          <ul class="stream-note-list">
            <li v-for="(note, idx) in streamFragmentNotes" :key="idx">{{ note }}</li>
          </ul>
        </template>
      </div>
      <template #footer>
        <el-button @click="streamDialogVisible = false">关闭</el-button>
        <el-button
          v-if="activeStreamRow && canResumeStream(activeStreamRow) && !streamDone"
          type="primary"
          :loading="streamResuming"
          :disabled="streamResuming"
          @click="startStreamResume(activeStreamRow)"
        >继续生成</el-button>
      </template>
    </el-dialog>

    <!-- 参数详情弹窗 -->
    <el-dialog v-model="paramsDialogVisible" title="工具入参快照" width="520px">
      <div v-if="paramsRow" class="detail-box">
        <el-descriptions :column="1" border size="small">
          <el-descriptions-item label="工具名">{{ paramsRow.toolName || '—' }}</el-descriptions-item>
          <el-descriptions-item label="状态">{{ stateLabel(paramsRow.state) }}</el-descriptions-item>
          <el-descriptions-item label="会话 ID">{{ paramsRow.sessionId ?? '—' }}</el-descriptions-item>
        </el-descriptions>
        <h4>入参 JSON</h4>
        <pre class="json-pre">{{ previewText(formatParamsDetail(paramsRow.paramsJson)) || '{}' }}</pre>
      </div>
    </el-dialog>

    <!-- 结果 / 失败原因弹窗 -->
    <el-dialog v-model="resultDialogVisible" :title="activeRow?.state === 'RESUME_FAILED' ? '恢复失败原因' : '恢复执行结果'" width="520px">
      <div v-if="activeRow" class="detail-box">
        <el-descriptions :column="1" border size="small">
          <el-descriptions-item label="工具名">{{ activeRow.toolName || '—' }}</el-descriptions-item>
          <el-descriptions-item label="状态">{{ stateLabel(activeRow.state) }}</el-descriptions-item>
          <el-descriptions-item v-if="activeRow.decisionNote" label="审批备注">{{ activeRow.decisionNote }}</el-descriptions-item>
        </el-descriptions>
        <h4>{{ activeRow.state === 'RESUME_FAILED' ? '错误信息' : '执行结果' }}</h4>
        <pre class="json-pre">{{ previewText(activeRow.state === 'RESUME_FAILED' ? (activeRow.lastError || '无错误信息') : (activeRow.resultText || '无结果')) }}</pre>
      </div>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, computed, watch, onMounted, onUnmounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import request, { getToken } from '../../api/request'
import {
  STATE_FILTER_OPTIONS,
  stateLabel,
  stateTagType,
  isResumable,
  canViewResult,
  isActiveState,
  parseParamsPreview,
  formatParamsDetail,
  formatCheckpointTime,
  checkpointDateMs,
  streamStateLabel,
  streamStateType,
  canResumeStream,
  canViewStreamFragment,
} from '../../utils/checkpointMeta'
import { createSseParser } from '../../utils/sseParser'
import { createStreamDecoder } from '../../utils/sseChunkDecode.mjs'
import { safePreview } from '../../utils/sbxViewGuard.mjs'

const POLL_INTERVAL = 5000
const LIST_LIMIT = 100

const rows = ref([])
const loading = ref(false)
const activeState = ref('')
const autoRefresh = ref(true)
const resumingKey = ref(null)
const timer = ref(null)

const paramsDialogVisible = ref(false)
const paramsRow = ref(null)
const resultDialogVisible = ref(false)
const activeRow = ref(null)

// 竞态守卫：请求序号 + 卸载标志；旧筛选 / 卸载后的慢响应不得覆盖当前列表
let listSeq = 0
let disposed = false

/** 展示层安全预览：截断超长文本，避免切断 emoji 代理对。 */
function previewText(v) {
  return safePreview(v ?? '').text
}

function shortKey(key) {
  if (!key) return '—'
  return key.length > 24 ? `${key.slice(0, 12)}…${key.slice(-6)}` : key
}

function paramsPreview(row) {
  return parseParamsPreview(row?.paramsJson, 40)
}

function formatTime(value) {
  return formatCheckpointTime(value)
}

function remainText(row) {
  if (!row.expireAt || isActiveState(row.state) === false) return ''
  const remain = checkpointDateMs(row.expireAt) - Date.now()
  if (Number.isNaN(remain)) return ''
  if (remain <= 0) return '（已过期）'
  const min = Math.floor(remain / 60000)
  if (min < 1) return '（剩余不足 1 分钟）'
  if (min < 60) return `（剩余 ${min} 分钟）`
  return `（剩余 ${Math.floor(min / 60)} 小时）`
}

function hasActiveRows() {
  return rows.value.some((r) => isActiveState(r.state))
}

function stopPolling() {
  if (timer.value) {
    clearInterval(timer.value)
    timer.value = null
  }
}

function startPolling() {
  stopPolling()
  if (!autoRefresh.value) return
  if (!hasActiveRows()) return
  if (typeof document !== 'undefined' && document.visibilityState !== 'visible') return
  timer.value = setInterval(() => {
    loadList()
  }, POLL_INTERVAL)
}

async function loadList() {
  const seq = ++listSeq
  const targetState = activeState.value
  loading.value = true
  try {
    const res = await request.get('/checkpoints', {
      params: {
        state: targetState || undefined,
        limit: LIST_LIMIT,
      },
    })
    // 响应返回前若已切换筛选 / 卸载 / 被更新的加载取代，丢弃旧结果
    if (disposed || seq !== listSeq || activeState.value !== targetState) return
    rows.value = Array.isArray(res) ? res : res?.data || []
  } catch {
    // 错误提示由 request.js 拦截器统一弹出，这里保留上一次列表
  } finally {
    loading.value = false
    if (!disposed) startPolling()
  }
}

async function copyKey(row) {
  try {
    await navigator.clipboard.writeText(row.checkpointKey)
    ElMessage.success('Checkpoint Key 已复制')
  } catch {
    ElMessage.warning('复制失败，请手动选择复制')
  }
}

function openParams(row) {
  paramsRow.value = row
  paramsDialogVisible.value = true
}

function openResult(row) {
  activeRow.value = row
  resultDialogVisible.value = true
}

async function resumeRow(row) {
  // 恢复请求飞行中拒绝重复触发，避免并发恢复与响应乱序
  if (resumingKey.value) return
  try {
    await ElMessageBox.confirm(
      '该只读工具将立即执行，且通过数据库 CAS 认领保证同一工具最多执行一次，操作不可撤销。是否继续？',
      '确认恢复执行',
      { type: 'warning', confirmButtonText: '执行恢复', cancelButtonText: '取消' }
    )
  } catch {
    // 用户取消，静默返回
    return
  }
  resumingKey.value = row.checkpointKey
  try {
    const res = await request.post(`/checkpoints/${encodeURIComponent(row.checkpointKey)}/resume`)
    ElMessage.success(res?.result || '恢复执行完成')
    await loadList()
  } catch {
    // 错误提示由拦截器统一弹出
  } finally {
    resumingKey.value = null
  }
}

function onVisibilityChange() {
  if (document.visibilityState === 'visible') {
    refreshAll()
    startPolling()
  } else {
    stopPolling()
  }
}

// ---------------------------------------------------------------------------
// 流式续传：列表、片段回放与原地 PREFIX_CONTINUE 续写
// ---------------------------------------------------------------------------

const STREAM_LIST_LIMIT = 50
const STREAM_EVENT_LIMIT = 500

const streamRows = ref([])
const streamLoading = ref(false)
const streamDialogVisible = ref(false)
const streamDialogLoading = ref(false)
const streamDialogError = ref('')
const streamDialogMode = ref('fragment')
const streamFragmentText = ref('')
const streamFragmentNotes = ref([])
const activeStreamRow = ref(null)
const streamDone = ref(false)
const streamResuming = ref(false)
const streamResumingKey = ref(null)

let streamAbortController = null
// 代次守卫：关闭弹窗 / 切换记录后，旧的流回调与慢响应不再写入当前弹窗
let streamGen = 0
let maxTokenSeq = 0

const streamDialogTitle = computed(() => {
  const label = streamDialogMode.value === 'resume' ? '继续生成' : '查看片段'
  return `流式续传 · ${label}`
})

function refreshAll() {
  loadList()
  loadStreamList()
}

async function loadStreamList() {
  streamLoading.value = true
  try {
    const res = await request.get('/checkpoints/streams', { params: { limit: STREAM_LIST_LIMIT } })
    if (disposed) return
    streamRows.value = Array.isArray(res) ? res : res?.data || []
  } catch {
    // 错误提示由 request.js 拦截器统一弹出
  } finally {
    if (!disposed) streamLoading.value = false
  }
}

function previewStreamError(err) {
  const text = String(err || '')
  return text.length > 60 ? `${text.slice(0, 60)}…` : text
}

function isRowResuming(row) {
  return streamResuming.value && streamResumingKey.value === row?.checkpointKey
}

function abortStreamFetch() {
  streamGen += 1
  if (streamAbortController) {
    streamAbortController.abort()
    streamAbortController = null
  }
  streamResuming.value = false
  streamResumingKey.value = null
}

function handleStreamDialogClose() {
  abortStreamFetch()
  streamDialogLoading.value = false
}

function tokenContentOf(data) {
  if (typeof data === 'string') return data
  return typeof data?.content === 'string' ? data.content : ''
}

/** 非 token 事件渲染为简要行；无需单独成行的类型返回空串。 */
function briefStreamNote(event, data) {
  const obj = data && typeof data === 'object' ? data : {}
  const toolName = obj.toolName || obj.name || ''
  switch (event) {
    case 'tool_start':
      return `[工具开始] ${toolName || '工具调用'}`
    case 'tool_end':
      return `[工具结束] ${toolName || ''}${obj.success === false ? '（失败）' : ''}`.replace(/\s+$/, '')
    case 'citation':
      return `[引用] ${obj.title || obj.docName || obj.source || obj.fileName || '引用来源'}`
    case 'approval_required':
      return `[审批请求] ${toolName || obj.message || '等待审批'}`
    case 'approval_resolved':
      return `[审批结果] ${obj.approved === false ? '已拒绝' : obj.approved === true ? '已通过' : (obj.decision || obj.message || '已处理')}`
    default:
      return ''
  }
}

function pushStreamNote(event, data) {
  const line = briefStreamNote(event, data)
  if (line) streamFragmentNotes.value.push(line)
}

/** 拉取已持久化事件并拼接文本片段；失败返回 false。 */
async function loadFragmentEvents(row, gen) {
  streamDialogLoading.value = true
  try {
    const list = await request.get(`/checkpoints/${encodeURIComponent(row.checkpointKey)}/events`, {
      params: { afterSeq: 0, limit: STREAM_EVENT_LIMIT },
    })
    if (disposed || gen !== streamGen || !streamDialogVisible.value) return false
    const events = (Array.isArray(list) ? list : []).slice().sort((a, b) => (a.seq ?? 0) - (b.seq ?? 0))
    maxTokenSeq = 0
    for (const item of events) {
      const seq = Number(item?.seq)
      if (item?.event === 'token') {
        if (Number.isFinite(seq) && seq <= maxTokenSeq) continue
        if (Number.isFinite(seq)) maxTokenSeq = Math.max(maxTokenSeq, seq)
        streamFragmentText.value += tokenContentOf(item.data)
      } else {
        pushStreamNote(item?.event, item?.data)
      }
    }
    return true
  } catch (e) {
    if (disposed || gen !== streamGen) return false
    const msg = e?.message || ''
    const status = e?.response?.status
    streamDialogError.value =
      status === 404 || /404|不存在|无权/.test(msg) ? '记录不存在或无权访问' : msg || '加载片段失败'
    return false
  } finally {
    if (gen === streamGen) streamDialogLoading.value = false
  }
}

async function openStreamFragment(row) {
  abortStreamFetch()
  const gen = streamGen
  activeStreamRow.value = row
  streamDialogMode.value = 'fragment'
  streamFragmentText.value = ''
  streamFragmentNotes.value = []
  streamDialogError.value = ''
  streamDone.value = false
  streamDialogVisible.value = true
  await loadFragmentEvents(row, gen)
}

function formatStreamSseError(data) {
  if (data?.code === 4092) return '其他实例正在处理，请稍后重试'
  const msg = typeof data === 'string' ? data : data?.message
  return msg || '续传失败'
}

async function startStreamResume(row) {
  if (streamResuming.value || !row?.checkpointKey) return
  abortStreamFetch()
  const gen = streamGen
  activeStreamRow.value = row
  streamDialogMode.value = 'resume'
  streamFragmentText.value = ''
  streamFragmentNotes.value = []
  streamDialogError.value = ''
  streamDone.value = false
  streamDialogVisible.value = true

  // 先回放已持久化事件补齐上下文，再用 lastSeq 水位去重服务端回放/尾随事件
  const loaded = await loadFragmentEvents(row, gen)
  if (!loaded || gen !== streamGen || !streamDialogVisible.value) return
  maxTokenSeq = Math.max(maxTokenSeq, Number(row.lastSeq) || 0)

  streamResuming.value = true
  streamResumingKey.value = row.checkpointKey
  const controller = new AbortController()
  streamAbortController = controller
  let gotDone = false
  let gotError = false
  let replayOnly = false

  const handleEvent = (ev) => {
    if (ev.event === 'token') {
      const seq = ev.id != null && ev.id !== '' ? Number(ev.id) : NaN
      if (Number.isFinite(seq)) {
        if (seq <= maxTokenSeq) return
        maxTokenSeq = Math.max(maxTokenSeq, seq)
      }
      streamFragmentText.value += tokenContentOf(ev.data)
    } else if (ev.event === 'done') {
      gotDone = true
      streamDone.value = true
    } else if (ev.event === 'error') {
      gotError = true
      streamDialogError.value = formatStreamSseError(ev.data)
    } else if (ev.event === 'meta' && ev.data?.replayOnly) {
      replayOnly = true
    } else {
      pushStreamNote(ev.event, ev.data)
    }
  }

  try {
    const url = `/api/chat/stream?resumeCheckpointKey=${encodeURIComponent(row.checkpointKey)}&lastSeq=${encodeURIComponent(String(row.lastSeq ?? 0))}`
    const resp = await fetch(url, {
      method: 'GET',
      headers: { Authorization: `Bearer ${getToken()}` },
      signal: controller.signal,
    })
    if (!resp.ok || !resp.body) {
      let errText = `HTTP ${resp.status}`
      try {
        const errJson = await resp.json()
        errText = errJson.message || errText
      } catch {
        // 非 JSON 错误体保留 HTTP 状态码
      }
      throw new Error(errText)
    }

    const reader = resp.body.getReader()
    const decoder = createStreamDecoder()
    const parser = createSseParser()
    while (true) {
      const { done, value } = await reader.read()
      if (done) break
      if (controller.signal.aborted || gen !== streamGen) return
      for (const ev of parser.push(decoder.decode(value))) handleEvent(ev)
    }
    for (const ev of parser.push(decoder.flush())) handleEvent(ev)
    for (const ev of parser.flush()) handleEvent(ev)

    if (!gotDone && !gotError && !replayOnly && !controller.signal.aborted && gen === streamGen) {
      streamDialogError.value = '连接中断，可再次点击继续生成'
    }
  } catch (e) {
    if (e?.name === 'AbortError' || controller.signal.aborted || gen !== streamGen) return
    streamDialogError.value = e?.message || '续传连接失败'
  } finally {
    if (gen === streamGen) {
      streamResuming.value = false
      streamResumingKey.value = null
      if (streamAbortController === controller) streamAbortController = null
      // done 后刷新列表；异常终止也同步一次最新状态
      loadStreamList()
    }
  }
}

watch(activeState, () => loadList())
watch(autoRefresh, () => startPolling())

onMounted(() => {
  refreshAll()
  document.addEventListener('visibilitychange', onVisibilityChange)
})

onUnmounted(() => {
  disposed = true
  abortStreamFetch()
  stopPolling()
  document.removeEventListener('visibilitychange', onVisibilityChange)
})
</script>

<style scoped>
.checkpoint-page {
  height: 100%;
  padding: 22px 26px;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 14px;
  background: var(--bg-canvas);
}
.page-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding-bottom: 14px;
  border-bottom: 1px solid var(--border);
}
.page-header h2 {
  font-size: 17px;
  font-weight: 600;
  letter-spacing: -0.02em;
  color: var(--text-main);
}
.page-header p {
  font-size: 12.5px;
  color: var(--text-sub);
  margin-top: 3px;
}
.header-actions {
  display: flex;
  align-items: center;
  gap: 10px;
}
.card {
  background: var(--bg-surface);
  border: 1px solid var(--border);
  border-radius: 8px;
  padding: 16px;
}
.intro-card {
  display: flex;
  gap: 10px;
  align-items: flex-start;
}
.intro-icon {
  color: var(--amber);
  margin-top: 2px;
  flex-shrink: 0;
}
.intro-text {
  font-size: 12.5px;
  line-height: 1.7;
  color: var(--text-sub);
}
.filter-bar {
  display: flex;
  gap: 8px;
  margin-bottom: 12px;
  align-items: center;
  flex-wrap: wrap;
}
.key-cell {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}
.key-cell code {
  font-family: ui-monospace, SFMono-Regular, monospace;
  font-size: 12px;
  color: var(--text-main);
}
.time-cell {
  font-size: 12px;
  color: var(--text-main);
}
.time-sub {
  font-size: 11px;
  color: var(--text-muted);
  margin-top: 2px;
}
.op-placeholder {
  color: var(--text-muted);
}
.stream-card-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 12px;
  gap: 12px;
}
.stream-card-header h3 {
  font-size: 14.5px;
  font-weight: 600;
  color: var(--text-main);
}
.stream-card-header p {
  font-size: 12px;
  color: var(--text-sub);
  margin-top: 3px;
}
.stream-key-code {
  font-family: ui-monospace, SFMono-Regular, monospace;
  font-size: 12px;
  color: var(--text-main);
}
.stream-error-text {
  color: var(--el-color-danger, #f56c6c);
  font-size: 12px;
}
.stream-alert {
  margin-top: 12px;
}
.stream-status {
  margin-top: 12px;
  font-size: 12.5px;
  color: var(--el-color-primary, #409eff);
}
.stream-status-done {
  color: var(--el-color-success, #67c23a);
}
.stream-text-pre {
  max-height: 360px;
  min-height: 120px;
}
.stream-note-list {
  margin: 0;
  padding-left: 18px;
  font-size: 12px;
  line-height: 1.8;
  color: var(--text-sub);
  max-height: 140px;
  overflow-y: auto;
}
.detail-box h4 {
  margin: 14px 0 6px;
  font-size: 12.5px;
  color: var(--text-sub);
}
.json-pre {
  background: var(--bg-surface);
  border: 1px solid var(--border);
  color: var(--text-main);
  padding: 12px;
  border-radius: 7px;
  white-space: pre-wrap;
  word-break: break-word;
  font-size: 12px;
  font-family: ui-monospace, SFMono-Regular, monospace;
  max-height: 280px;
  overflow-y: auto;
}
</style>
