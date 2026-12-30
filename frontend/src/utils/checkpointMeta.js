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
