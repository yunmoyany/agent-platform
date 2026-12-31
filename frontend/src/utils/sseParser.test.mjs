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

test('Spring 无空格变体：event:xxx / data:{json} 冒号后不带空格', () => {
  const parser = createSseParser()
  const events = parser.push('event:token\ndata:{"delta":"你好"}\n\n')
  assert.equal(events.length, 1)
  assert.equal(events[0].event, 'token')
  assert.deepEqual(events[0].data, { delta: '你好' })
})

test('兼容单独 \\r 换行与 \\r\\r 块分隔', () => {
  const parser = createSseParser()
  const events = parser.push('event: token\rdata: {"content": "A"}\r\revent: done\rdata: {"sessionId": 7}\r\r')
  assert.equal(events.length, 2)
  assert.equal(events[0].event, 'token')
  assert.deepEqual(events[0].data, { content: 'A' })
  assert.equal(events[1].event, 'done')
  assert.deepEqual(events[1].data, { sessionId: 7 })
})

test('EOF 兜底：末尾事件未带尾部空行也能派发，纯空白残留不产出垃圾', () => {
  const parser = createSseParser()
  parser.push('event: token\ndata: {"content": "x"}\n\n')
  parser.push('event: done\ndata: {"sessionId": 1}')
  const rest = parser.flush()
  assert.equal(rest.length, 1)
  assert.equal(rest[0].event, 'done')
  assert.deepEqual(rest[0].data, { sessionId: 1 })

  const trailing = createSseParser()
  trailing.push('event: token\ndata: {"content": "x"}\n\n\n  \r\n')
  assert.deepEqual(trailing.flush(), [])
})

test('4090 / 401 error 事件载荷解析不崩，code 与 message 完整保留', () => {
  const parser = createSseParser()
  const events = parser.push(
    'event:error\ndata:{"code":4090,"message":"当前会话正在生成回复，请稍后再试"}\n\n' +
    'event:error\ndata:{"code":401,"message":"登录已过期"}\n\n'
  )
  assert.equal(events.length, 2)
  assert.equal(events[0].event, 'error')
  assert.deepEqual(events[0].data, { code: 4090, message: '当前会话正在生成回复，请稍后再试' })
  assert.equal(events[1].data.code, 401)
  assert.equal(events[1].data.message, '登录已过期')
})

test('无冒号行与未知字段被忽略，不影响事件解析', () => {
  const parser = createSseParser()
  const events = parser.push('retry:1000\nunknown-field\nevent:token\ndata:{"content":"k"}\n\n')
  assert.equal(events.length, 1)
  assert.equal(events[0].event, 'token')
  assert.deepEqual(events[0].data, { content: 'k' })
})

test('随机切点碎包：100 次随机切分后事件序列与完整 JSON 完全一致', () => {
  const payload = [
    'event: meta\ndata: {"sessionId": 1, "model": "qwen"}\n\n',
    'event: token\ndata: {"content": "你好，世界"}\n\n',
    'event: citation\ndata: {"hits": [{"filename": "a.pdf", "chunkIndex": 3}]}\n\n',
    'event: error\ndata: {"code": 4090, "message": "当前会话正在生成回复，请稍后再试"}\n\n',
    'event: done\ndata: {"sessionId": 1, "promptTokens": 10, "completionTokens": 20, "totalTokens": 30, "latencyMs": 120}\n\n',
  ].join('')

  const direct = createSseParser()
  const expected = direct.push(payload)
  expected.push(...direct.flush())

  for (let trial = 0; trial < 100; trial++) {
    const parser = createSseParser()
    const events = []
    const cuts = new Set([0, payload.length])
    const n = 3 + Math.floor(Math.random() * 8)
    for (let i = 0; i < n; i++) {
      cuts.add(Math.floor(Math.random() * (payload.length + 1)))
    }
    const sorted = [...cuts].sort((a, b) => a - b)
    let pos = 0
    for (const cut of sorted) {
      if (cut > pos) {
        events.push(...parser.push(payload.slice(pos, cut)))
        pos = cut
      }
    }
    events.push(...parser.flush())

    assert.equal(events.length, expected.length, `trial ${trial} 事件数`)
    for (let i = 0; i < expected.length; i++) {
      assert.equal(events[i].event, expected[i].event, `trial ${trial} 事件名 #${i}`)
      assert.deepEqual(events[i].data, expected[i].data, `trial ${trial} 载荷 #${i}`)
    }
  }
})

test('提取 SSE id 字段：跨 chunk 的 id 行与无 id 事件均正确解析', () => {
  const parser = createSseParser()
  assert.deepEqual(parser.push('id: 41\nevent: token\ndata: {"content":"A"}\n'), [])
  const first = parser.push('\n')
  assert.equal(first.length, 1)
  assert.equal(first[0].id, '41')
  assert.equal(first[0].event, 'token')
  assert.deepEqual(first[0].data, { content: 'A' })

  const second = parser.push('id:42\nevent:token\ndata:{"content":"B"}\n\n')
  assert.equal(second[0].id, '42')

  // 无 id 字段（例如旧版后端或合成事件）保持 null，不污染去重逻辑
  const third = parser.push('event: meta\ndata: {"resumed": true}\n\n')
  assert.equal(third[0].id, null)
  assert.equal(third[0].event, 'meta')
})
