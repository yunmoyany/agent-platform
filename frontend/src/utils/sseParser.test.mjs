import test from 'node:test'
import assert from 'node:assert/strict'
import { createSseParser } from './sseParser.js'

test('解析完整事件块（\n 换行，JSON data）', () => {
  const parser = createSseParser()
  const events = parser.push(
    'event: token\ndata: {"content": "你好"}\n\n' +
    'event: done\ndata: {"sessionId": 1, "latencyMs": 120}\n\n'
  )
  assert.equal(events.length, 2)
  assert.equal(events[0].event, 'token')
  assert.deepEqual(events[0].data, { content: '你好' })
  assert.equal(events[1].event, 'done')
  assert.deepEqual(events[1].data, { sessionId: 1, latencyMs: 120 })
})

test('兼容 \r\n 换行与事件名缺省（message）', () => {
  const parser = createSseParser()
  const events = parser.push('data: plain-text\r\n\r\n')
  assert.equal(events.length, 1)
  assert.equal(events[0].event, 'message')
  assert.equal(events[0].data, 'plain-text')
})

test('事件块跨 chunk 到达时缓冲半块，不丢帧不半包', () => {
  const parser = createSseParser()
  assert.deepEqual(parser.push('event: token\ndata: {"content": "你'), [])
  const events = parser.push('好"}\n\n')
  assert.equal(events.length, 1)
  assert.equal(events[0].event, 'token')
  assert.deepEqual(events[0].data, { content: '你好' })
})

test('多个事件跨多个 chunk 交错到达', () => {
  const parser = createSseParser()
  const meta = parser.push('event: meta\ndata: {"sessionId": 99}\n\n')
  const batch1 = parser.push('event: token\ndata: {"content": "A"}\n\n')
  const batch2 = parser.push('event: token\ndata: {"content": "B"}')
  assert.equal(meta.length, 1)
  assert.equal(meta[0].event, 'meta')
  assert.equal(batch1.length, 1)
  assert.equal(batch1[0].event, 'token')
  assert.deepEqual(batch2, [])
  const rest = parser.push('\n\n')
  assert.equal(rest.length, 1)
  assert.deepEqual(rest[0].data, { content: 'B' })
})

test('多行 data 按 \n 拼接，JSON 解析失败时保留原始字符串', () => {
  const parser = createSseParser()
  const events = parser.push('event: tool_start\ndata: line1\ndata: line2\n\n')
  assert.equal(events.length, 1)
  assert.equal(events[0].raw, 'line1\nline2')
  assert.equal(events[0].data, 'line1\nline2')
})

test('注释 / 心跳行被忽略', () => {
  const parser = createSseParser()
  const events = parser.push(': heartbeat\n: keep-alive\n\nevent: token\ndata: {"content": "x"}\n\n')
  assert.equal(events.length, 1)
  assert.deepEqual(events[0].data, { content: 'x' })
})

test('reset 清空缓冲与待处理事件', () => {
  const parser = createSseParser()
  parser.push('event: token\ndata: {"content": "x"}\n\n')
  parser.reset()
  assert.deepEqual(parser.drain(), [])
  const events = parser.push('event: done\ndata: {"sessionId": 1}\n\n')
  assert.equal(events.length, 1)
  assert.equal(events[0].event, 'done')
})
