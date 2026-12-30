import test from 'node:test'
import assert from 'node:assert/strict'
import { filterSessionPending, matchApprovalCards } from './approvalRestore.js'

test('filterSessionPending 仅保留当前会话的 PENDING 单据', () => {
  const list = [
    { id: 'apr-1', sessionId: 11, status: 'PENDING', toolName: 'run_sql' },
    { id: 'apr-2', sessionId: 11, status: 'APPROVED', toolName: 'run_sql' },
    { id: 'apr-3', sessionId: 22, status: 'PENDING', toolName: 'run_sql' },
    { id: 'apr-4', sessionId: 11, status: 'REJECTED', toolName: 'http_get' },
    { id: 'apr-5', sessionId: 11, status: 'TIMEOUT', toolName: 'http_get' },
  ]
  const kept = filterSessionPending(list, 11)
  assert.deepEqual(kept.map((a) => a.id), ['apr-1'])
})

test('filterSessionPending 容错空值 / 非法入参', () => {
  assert.deepEqual(filterSessionPending(null, 11), [])
  assert.deepEqual(filterSessionPending(undefined, 11), [])
  assert.deepEqual(filterSessionPending('not-array', 11), [])
  assert.deepEqual(filterSessionPending([null, { sessionId: 11 }], 11), [])
})

test('matchApprovalCards 按 toolName 匹配到含同名工具调用的助手消息', () => {
  const messages = [
    { role: 'user', content: '查一下' },
    {
      role: 'assistant',
      toolCalls: [{ callId: 'c1', toolName: 'run_sql' }],
      approvals: [],
    },
  ]
  const approvals = [
    { id: 'apr-1', toolName: 'run_sql', toolSource: 'BUILTIN', toolParams: '{"sql":"select 1"}' },
  ]
  const matched = matchApprovalCards(approvals, messages)
  assert.equal(matched.length, 1)
  assert.equal(matched[0].target, messages[1])
  assert.deepEqual(matched[0].card, {
    approvalId: 'apr-1',
    callId: null,
    toolName: 'run_sql',
    source: 'BUILTIN',
    params: '{"sql":"select 1"}',
    status: 'PENDING',
    submitting: false,
  })
})

test('matchApprovalCards 匹配不到时挂到最近一条助手消息，字段缺省兜底', () => {
  const messages = [
    { role: 'user', content: '前一轮' },
    { role: 'assistant', content: '历史回复', toolCalls: [] },
    { role: 'assistant', content: '最新回复', toolCalls: [] },
  ]
  const matched = matchApprovalCards([{ id: 'apr-9', toolName: 'unknown_tool' }], messages)
  assert.equal(matched.length, 1)
  assert.equal(matched[0].target, messages[2])
  assert.equal(matched[0].card.source, 'BUILTIN')
  assert.equal(matched[0].card.params, '{}')
})

test('matchApprovalCards 无助手消息时不产出卡片', () => {
  const messages = [{ role: 'user', content: '只有用户消息' }]
  const matched = matchApprovalCards([{ id: 'apr-x', toolName: 'run_sql' }], messages)
  assert.deepEqual(matched, [])
})
