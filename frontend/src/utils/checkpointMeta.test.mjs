import test from 'node:test'
import assert from 'node:assert/strict'
import {
  stateLabel,
  stateTagType,
  isResumable,
  canViewResult,
  isTerminalState,
  isActiveState,
  parseParamsPreview,
  formatParamsDetail,
  formatCheckpointTime,
  checkpointDateMs,
  STATE_FILTER_OPTIONS,
  STREAM_STATE_LABELS,
  streamStateLabel,
  streamStateType,
  canResumeStream,
  canViewStreamFragment,
} from './checkpointMeta.js'

test('stateLabel 映射全部已知状态为中文文案，未知状态原样返回', () => {
  assert.equal(stateLabel('WAITING_APPROVAL'), '待审批')
  assert.equal(stateLabel('APPROVED_PENDING_RESUME'), '已通过待恢复')
  assert.equal(stateLabel('RESUMING'), '执行中')
  assert.equal(stateLabel('RESUMED'), '已恢复')
  assert.equal(stateLabel('REJECTED'), '已拒绝')
  assert.equal(stateLabel('EXPIRED'), '已过期')
  assert.equal(stateLabel('RESUME_FAILED'), '恢复失败')
  assert.equal(stateLabel('UNKNOWN_X'), 'UNKNOWN_X')
  assert.equal(stateLabel(undefined), '未知')
})

test('stateTagType 按状态返回 Element Plus tag 类型', () => {
  assert.equal(stateTagType('WAITING_APPROVAL'), 'warning')
  assert.equal(stateTagType('APPROVED_PENDING_RESUME'), 'primary')
  assert.equal(stateTagType('RESUMING'), 'primary')
  assert.equal(stateTagType('RESUMED'), 'success')
  assert.equal(stateTagType('REJECTED'), 'danger')
  assert.equal(stateTagType('EXPIRED'), 'info')
  assert.equal(stateTagType('RESUME_FAILED'), 'danger')
  assert.equal(stateTagType('nope'), 'info')
})

test('isTerminalState 终态判断与 isActiveState 互斥', () => {
  for (const s of ['REJECTED', 'EXPIRED', 'RESUMED', 'RESUME_FAILED']) {
    assert.equal(isTerminalState(s), true)
    assert.equal(isActiveState(s), false)
  }
  for (const s of ['WAITING_APPROVAL', 'APPROVED_PENDING_RESUME', 'RESUMING']) {
    assert.equal(isTerminalState(s), false)
    assert.equal(isActiveState(s), true)
  }
  assert.equal(isTerminalState(undefined), false)
})

test('checkpoint 日期兼容 ISO 字符串与 Jackson 数组格式', () => {
  assert.equal(formatCheckpointTime('2026-12-30T18:05:09'), '2026-12-30 18:05:09')
  assert.equal(formatCheckpointTime([2026, 12, 30, 18, 5, 9]), '2026-12-30 18:05:09')
  assert.equal(formatCheckpointTime([2026, 12, 30, 18, 5]), '2026-12-30 18:05:00')
  assert.equal(formatCheckpointTime('2026-12-30 18:05:09'), '2026-12-30 18:05:09')
  assert.equal(formatCheckpointTime(null), '—')
  assert.equal(formatCheckpointTime([1, 2]), '—')
  assert.ok(Number.isNaN(checkpointDateMs('not-a-date')))
  assert.equal(checkpointDateMs([2026, 12, 30, 18, 5, 9]), new Date('2026-12-30T18:05:09').getTime())
  assert.equal(checkpointDateMs('2026-12-30 18:05:09'), new Date('2026-12-30T18:05:09').getTime())
})

test('isResumable 仅认可 APPROVED_PENDING_RESUME 记录', () => {
  assert.equal(isResumable({ state: 'APPROVED_PENDING_RESUME' }), true)
  assert.equal(isResumable({ state: 'WAITING_APPROVAL' }), false)
  assert.equal(isResumable({ state: 'RESUMED' }), false)
  assert.equal(isResumable({ state: 'RESUME_FAILED' }), false)
  assert.equal(isResumable(null), false)
})

test('canViewResult 仅 RESUMED / RESUME_FAILED 可查看结果', () => {
  assert.equal(canViewResult({ state: 'RESUMED' }), true)
  assert.equal(canViewResult({ state: 'RESUME_FAILED' }), true)
  assert.equal(canViewResult({ state: 'APPROVED_PENDING_RESUME' }), false)
  assert.equal(canViewResult({ state: 'REJECTED' }), false)
  assert.equal(canViewResult(undefined), false)
})

test('parseParamsPreview 解析 JSON 对象为 key: value 摘要', () => {
  const preview = parseParamsPreview('{"sql":"SELECT 1","limit":3}')
  assert.match(preview, /sql: SELECT 1/)
  assert.match(preview, /limit: 3/)
})

test('parseParamsPreview 解析失败时原样返回原始字符串，不抛错', () => {
  const raw = '{not-json'
  assert.equal(parseParamsPreview(raw), raw)
})

test('parseParamsPreview 空值返回空串', () => {
  assert.equal(parseParamsPreview(null), '')
  assert.equal(parseParamsPreview(''), '')
})

test('parseParamsPreview 按 maxLen 截断并补省略号', () => {
  const long = '{"k":"' + 'x'.repeat(60) + '"}'
  const out = parseParamsPreview(long, 10)
  assert.ok(out.length <= 11)
  assert.ok(out.endsWith('…'))
})

test('parseParamsPreview 标量 JSON 原样转字符串展示', () => {
  assert.equal(parseParamsPreview('123'), '123')
  assert.equal(parseParamsPreview('"hello"'), 'hello')
})

test('formatParamsDetail 美化 JSON，解析失败回退原始文本', () => {
  assert.equal(formatParamsDetail('{"a":1}'), '{\n  "a": 1\n}')
  assert.equal(formatParamsDetail('{bad'), '{bad')
  assert.equal(formatParamsDetail(null), '')
})

test('STATE_FILTER_OPTIONS 首项为全部，其后覆盖七种状态', () => {
  assert.equal(STATE_FILTER_OPTIONS[0].value, '')
  assert.equal(STATE_FILTER_OPTIONS.length, 8)
})

test('STREAM_STATE_LABELS 与 streamStateLabel 覆盖全部流式状态及未知兜底', () => {
  assert.deepEqual(STREAM_STATE_LABELS, {
    STREAMING: '生成中',
    SUSPENDED: '已中断可续传',
    RESUMING: '续传中',
    RESUMED: '已完成',
    RESUME_FAILED: '续写失败',
    STOPPED: '已手动停止',
    AUTO_EXPIRED: '已过期',
  })
  for (const [state, label] of Object.entries(STREAM_STATE_LABELS)) {
    assert.equal(streamStateLabel(state), label)
  }
  assert.equal(streamStateLabel('UNKNOWN_STREAM'), 'UNKNOWN_STREAM')
  assert.equal(streamStateLabel(undefined), '未知')
})

test('streamStateType 返回正确的 Element Plus tag 类型', () => {
  assert.equal(streamStateType('STREAMING'), 'primary')
  assert.equal(streamStateType('SUSPENDED'), 'warning')
  assert.equal(streamStateType('RESUMING'), 'primary')
  assert.equal(streamStateType('RESUMED'), 'success')
  assert.equal(streamStateType('RESUME_FAILED'), 'danger')
  assert.equal(streamStateType('STOPPED'), 'info')
  assert.equal(streamStateType('AUTO_EXPIRED'), 'info')
  assert.equal(streamStateType('OTHER'), 'info')
  assert.equal(streamStateType(undefined), 'info')
})

test('canResumeStream 仅 SUSPENDED 状态允许继续生成', () => {
  assert.equal(canResumeStream({ state: 'SUSPENDED' }), true)
  for (const s of ['STREAMING', 'RESUMING', 'RESUMED', 'RESUME_FAILED', 'STOPPED', 'AUTO_EXPIRED']) {
    assert.equal(canResumeStream({ state: s }), false)
  }
  assert.equal(canResumeStream(null), false)
  assert.equal(canResumeStream(undefined), false)
})

test('canViewStreamFragment 对 STREAMING / RESUMING 隐藏操作按钮', () => {
  assert.equal(canViewStreamFragment({ state: 'STREAMING' }), false)
  assert.equal(canViewStreamFragment({ state: 'RESUMING' }), false)
  for (const s of ['SUSPENDED', 'RESUMED', 'RESUME_FAILED', 'STOPPED', 'AUTO_EXPIRED']) {
    assert.equal(canViewStreamFragment({ state: s }), true)
  }
  assert.equal(canViewStreamFragment(null), false)
})
