import test from 'node:test'
import assert from 'node:assert/strict'
import {
  STATE_WAITING_APPROVAL,
  STATE_APPROVED_PENDING_RESUME,
  STATE_RESUMING,
  STATE_RESUMED,
  STATE_REJECTED,
  STATE_EXPIRED,
  STATE_RESUME_FAILED,
  stateLabel,
  stateTagType,
  isResumable,
  canViewResult,
  isTerminalState,
  isActiveState,
  parseParamsPreview,
  checkpointDateMs,
  formatCheckpointTime,
  STATE_FILTER_OPTIONS,
} from './checkpointMeta.js'

const ALL_STATES = [
  STATE_WAITING_APPROVAL,
  STATE_APPROVED_PENDING_RESUME,
  STATE_RESUMING,
  STATE_RESUMED,
  STATE_REJECTED,
  STATE_EXPIRED,
  STATE_RESUME_FAILED,
]

test('7 个状态的 label 与 tagType 互不冲突且都被筛选项覆盖', () => {
  for (const s of ALL_STATES) {
    assert.ok(stateLabel(s), `缺少 ${s} 的中文标签`)
    assert.ok(['success', 'warning', 'danger', 'info', 'primary'].includes(stateTagType(s)))
  }
  const optionValues = STATE_FILTER_OPTIONS.map((o) => o.value)
  for (const s of ALL_STATES) assert.ok(optionValues.includes(s))
  assert.equal(STATE_FILTER_OPTIONS[0].value, '')
  assert.equal(new Set(ALL_STATES).size, 7)
})

test('isResumable 矩阵：仅 APPROVED_PENDING_RESUME 可恢复', () => {
  const expectTrue = [STATE_APPROVED_PENDING_RESUME]
  const expectFalse = ALL_STATES.filter((s) => !expectTrue.includes(s))
  for (const s of expectTrue) assert.equal(isResumable({ state: s }), true)
  for (const s of expectFalse) assert.equal(isResumable({ state: s }), false)
  assert.equal(isResumable(null), false)
  assert.equal(isResumable(undefined), false)
  assert.equal(isResumable({}), false)
})

test('canViewResult 矩阵：仅 RESUMED / RESUME_FAILED 可查看结果', () => {
  const expectTrue = [STATE_RESUMED, STATE_RESUME_FAILED]
  const expectFalse = ALL_STATES.filter((s) => !expectTrue.includes(s))
  for (const s of expectTrue) assert.equal(canViewResult({ state: s }), true)
  for (const s of expectFalse) assert.equal(canViewResult({ state: s }), false)
  assert.equal(canViewResult(null), false)
  assert.equal(canViewResult({}), false)
})

test('终态与非终态互斥覆盖全部状态', () => {
  for (const s of ALL_STATES) {
    assert.equal(isTerminalState(s) === !isActiveState(s), true)
  }
  for (const s of [STATE_REJECTED, STATE_EXPIRED, STATE_RESUMED, STATE_RESUME_FAILED]) {
    assert.equal(isTerminalState(s), true)
  }
  for (const s of [STATE_WAITING_APPROVAL, STATE_APPROVED_PENDING_RESUME, STATE_RESUMING]) {
    assert.equal(isTerminalState(s), false)
  }
})

test('parseParamsPreview 嵌套对象被 JSON.stringify 展开', () => {
  const out = parseParamsPreview('{"city":"武汉","meta":{"a":1,"b":[2,3]}}')
  assert.match(out, /city: 武汉/)
  assert.match(out, /meta: \{"a":1,"b":\[2,3\]\}/)
})

test('parseParamsPreview 数组 JSON 不抛错并展示索引值', () => {
  const out = parseParamsPreview('[1,"x",null]')
  assert.ok(out.includes('0: 1'))
  assert.ok(out.includes('1: x'))
})

test('parseParamsPreview 含 null 值字段展示为 null 文本', () => {
  const out = parseParamsPreview('{"k":null,"v":"ok"}')
  assert.match(out, /k: null/)
  assert.match(out, /v: ok/)
})

test('parseParamsPreview 超长字符串按 maxLen 截断补省略号', () => {
  const long = '{"k":"' + 'y'.repeat(80) + '"}'
  const out = parseParamsPreview(long, 12)
  assert.ok(out.length <= 13)
  assert.ok(out.endsWith('…'))
})

test('parseParamsPreview 非法 JSON 原样兜底，不抛异常', () => {
  assert.equal(parseParamsPreview('{oops'), '{oops')
  assert.equal(parseParamsPreview('"unterminated'), '"unterminated')
})

test('parseParamsPreview 标量与布尔值正常展示', () => {
  assert.equal(parseParamsPreview('true'), 'true')
  assert.equal(parseParamsPreview('42'), '42')
  assert.equal(parseParamsPreview(''), '')
  assert.equal(parseParamsPreview(null), '')
})

test('checkpointDateMs 兼容 ISO 带毫秒、空格分隔、数组缺秒位', () => {
  const iso = checkpointDateMs('2026-12-30T18:05:09.123')
  assert.ok(!Number.isNaN(iso))
  assert.equal(iso, new Date('2026-12-30T18:05:09.123').getTime())

  const space = checkpointDateMs('2026-12-30 18:05:09')
  assert.equal(space, new Date('2026-12-30T18:05:09').getTime())

  const arrNoSec = checkpointDateMs([2026, 12, 30, 18, 5])
  assert.equal(arrNoSec, new Date('2026-12-30T18:05:00').getTime())

  const arrSec = checkpointDateMs([2026, 12, 30, 18, 5, 9])
  assert.equal(arrSec, new Date('2026-12-30T18:05:09').getTime())
})

test('checkpointDateMs 非法值返回 NaN，数字时间戳秒/毫秒自适应', () => {
  assert.ok(Number.isNaN(checkpointDateMs('not-a-date')))
  assert.ok(Number.isNaN(checkpointDateMs('')))
  assert.ok(Number.isNaN(checkpointDateMs(null)))
  assert.ok(Number.isNaN(checkpointDateMs([1, 2])))
  assert.ok(Number.isNaN(checkpointDateMs([2026, 'x', 30])))

  const secs = checkpointDateMs(1735689600)
  assert.equal(secs, new Date(1735689600000).getTime())
  const ms = checkpointDateMs(1735689600000)
  assert.equal(ms, 1735689600000)
})

test('formatCheckpointTime 合法日期统一为 YYYY-MM-DD HH:mm:ss，非法值回退 —', () => {
  assert.equal(formatCheckpointTime('2026-12-30T18:05:09'), '2026-12-30 18:05:09')
  assert.equal(formatCheckpointTime('2026-12-30 18:05:09'), '2026-12-30 18:05:09')
  assert.equal(formatCheckpointTime([2026, 12, 30, 18, 5]), '2026-12-30 18:05:00')
  assert.equal(formatCheckpointTime('2026-12-30T18:05:09.123'), '2026-12-30 18:05:09')
  assert.equal(formatCheckpointTime('not-a-date'), '—')
  assert.equal(formatCheckpointTime('garbage!!'), '—')
  assert.equal(formatCheckpointTime(null), '—')
  assert.equal(formatCheckpointTime([1, 2]), '—')
})
