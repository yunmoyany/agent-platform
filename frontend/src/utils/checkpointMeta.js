/**
 * Checkpoint 状态展示纯函数（无 Vue / 无 DOM 依赖，可被单测直接复用）。
 * 状态机与后端 AgentCheckpointService 常量保持一致：
 * WAITING_APPROVAL -> APPROVED_PENDING_RESUME -> RESUMING -> RESUMED / RESUME_FAILED；
 * REJECTED / EXPIRED 为终态。
 */

export const STATE_WAITING_APPROVAL = 'WAITING_APPROVAL'
export const STATE_APPROVED_PENDING_RESUME = 'APPROVED_PENDING_RESUME'
export const STATE_RESUMING = 'RESUMING'
export const STATE_RESUMED = 'RESUMED'
export const STATE_REJECTED = 'REJECTED'
export const STATE_EXPIRED = 'EXPIRED'
export const STATE_RESUME_FAILED = 'RESUME_FAILED'

const STATE_META = {
  [STATE_WAITING_APPROVAL]: { label: '待审批', tagType: 'warning' },
  [STATE_APPROVED_PENDING_RESUME]: { label: '已通过待恢复', tagType: 'primary' },
  [STATE_RESUMING]: { label: '执行中', tagType: 'primary' },
  [STATE_RESUMED]: { label: '已恢复', tagType: 'success' },
  [STATE_REJECTED]: { label: '已拒绝', tagType: 'danger' },
  [STATE_EXPIRED]: { label: '已过期', tagType: 'info' },
  [STATE_RESUME_FAILED]: { label: '恢复失败', tagType: 'danger' },
}

const TERMINAL_STATES = new Set([STATE_REJECTED, STATE_EXPIRED, STATE_RESUMED, STATE_RESUME_FAILED])

/** 状态筛选项（第一项为「全部」，value 为空串）。 */
export const STATE_FILTER_OPTIONS = [
  { value: '', label: '全部' },
  ...Object.entries(STATE_META).map(([value, meta]) => ({ value, label: meta.label })),
]

/** 中文友好状态文案；未知状态原样返回。 */
export function stateLabel(state) {
  return STATE_META[state]?.label || state || '未知'
}

/** Element Plus tag 类型（success / warning / danger / info / primary）。 */
export function stateTagType(state) {
  return STATE_META[state]?.tagType || 'info'
}

/** 仅「已通过待恢复」的记录允许用户触发恢复执行。 */
export function isResumable(row) {
  return !!row && row.state === STATE_APPROVED_PENDING_RESUME
}

/** 已恢复 / 恢复失败的记录可查看结果或失败原因。 */
export function canViewResult(row) {
  return !!row && (row.state === STATE_RESUMED || row.state === STATE_RESUME_FAILED)
}

/** 终态：不再随轮询变化。 */
export function isTerminalState(state) {
  return TERMINAL_STATES.has(state)
}

/** 非终态：需要保留轮询关注。 */
export function isActiveState(state) {
  return !isTerminalState(state)
}

// ---------------------------------------------------------------------------
// 长流断点续传（AiCheckpointStream）状态展示
// 状态与后端流式 checkpoint 状态机保持一致：
// STREAMING -> SUSPENDED / RESUMING -> RESUMED / RESUME_FAILED，STOPPED / AUTO_EXPIRED 为终止态。
// ---------------------------------------------------------------------------

const STREAM_STATE_META = {
  STREAMING: { label: '生成中', tagType: 'primary' },
  SUSPENDED: { label: '已中断可续传', tagType: 'warning' },
  RESUMING: { label: '续传中', tagType: 'primary' },
  RESUMED: { label: '已完成', tagType: 'success' },
  RESUME_FAILED: { label: '续写失败', tagType: 'danger' },
  STOPPED: { label: '已手动停止', tagType: 'info' },
  AUTO_EXPIRED: { label: '已过期', tagType: 'info' },
}

/** 流式状态 -> 中文文案映射（只读使用，勿外部改写）。 */
export const STREAM_STATE_LABELS = Object.freeze(
  Object.fromEntries(Object.entries(STREAM_STATE_META).map(([k, v]) => [k, v.label]))
)

/** 流式状态中文文案；未知状态原样返回。 */
export function streamStateLabel(state) {
  return STREAM_STATE_LABELS[state] || state || '未知'
}

/** 流式状态对应的 Element Plus tag 类型。 */
export function streamStateType(state) {
  return STREAM_STATE_META[state]?.tagType || 'info'
}

/** 仅「已中断可续传」状态允许触发原地续写。 */
export function canResumeStream(row) {
  return !!row && row.state === 'SUSPENDED'
}

/** 正在生成 / 续传中的行不展示操作按钮，其余状态可查看已持久化片段。 */
export function canViewStreamFragment(row) {
  return !!row && row.state !== 'STREAMING' && row.state !== 'RESUMING'
}

function truncate(s, maxLen) {
  if (s == null) return ''
  const text = String(s)
  return text.length <= maxLen ? text : text.slice(0, maxLen) + '…'
}

/**
 * 入参摘要预览：优先格式化 JSON 对象为 `key: value · ...`；
 * JSON 解析失败时原样展示原始字符串，绝不抛错白屏。
 * @param {string} paramsJson 后端 paramsJson 字段
 * @param {number} maxLen 摘要最大长度
 */
export function parseParamsPreview(paramsJson, maxLen = 120) {
  if (paramsJson == null || paramsJson === '') return ''
  let parsed
  try {
    parsed = JSON.parse(paramsJson)
  } catch {
    return truncate(paramsJson, maxLen)
  }
  if (parsed == null) return ''
  if (typeof parsed !== 'object') return truncate(String(parsed), maxLen)
  const parts = Object.entries(parsed).map(([key, value]) => {
    const v = typeof value === 'object' && value !== null ? JSON.stringify(value) : String(value)
    return `${key}: ${v}`
  })
  return truncate(parts.join(' · '), maxLen)
}

/**
 * 弹窗内格式化展示参数：JSON 美化缩进；解析失败回退原始文本。
 */
export function formatParamsDetail(paramsJson) {
  if (paramsJson == null || paramsJson === '') return ''
  try {
    return JSON.stringify(JSON.parse(paramsJson), null, 2)
  } catch {
    return String(paramsJson)
  }
}

function pad2(n) {
  return String(n).padStart(2, '0')
}

/** 兼容数组/ISO字符串/epoch时间戳转为毫秒；无法解析返回 NaN。 */
export function checkpointDateMs(value) {
  if (value == null || value === '') return NaN
  if (Array.isArray(value)) {
    if (value.length < 3 || value.some((n) => typeof n !== 'number')) return NaN
    const [y, m, d, hh = 0, mm = 0, ss = 0] = value
    return new Date(y, m - 1, d, hh, mm, ss).getTime()
  }
  if (typeof value === 'number') {
    const ms = value < 1e11 ? value * 1000 : value
    return new Date(ms).getTime()
  }
  const s = String(value).trim()
  // 'yyyy-MM-dd HH:mm:ss' 转为 ISO T 分隔，避免部分浏览器解析歧义
  const normalized = /^\d{4}-\d{2}-\d{2} \d{2}:\d{2}/.test(s) ? s.replace(' ', 'T') : s
  const ms = new Date(normalized).getTime()
  return ms
}

/** 兼容字符串/数组/时间戳的时间显示，统一返回 `YYYY-MM-DD HH:mm:ss`，失败回退 '—'。 */
export function formatCheckpointTime(value) {
  if (value == null || value === '') return '—'
  const ms = checkpointDateMs(value)
  if (Number.isNaN(ms)) return '—'
  if (typeof value === 'string' && !/^\d+$/.test(value.trim())) {
    const t = value.trim().replace('T', ' ')
    return t.length > 19 && t[10] === ' ' ? t.slice(0, 19) : t
  }
  const d = new Date(ms)
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())} ${pad2(d.getHours())}:${pad2(d.getMinutes())}:${pad2(d.getSeconds())}`
}
