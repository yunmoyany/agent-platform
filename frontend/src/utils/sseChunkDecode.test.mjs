import test from 'node:test'
import assert from 'node:assert/strict'
import { createStreamDecoder, decodeSseChunks } from './sseChunkDecode.mjs'
import { createSseParser } from './sseParser.js'

const encoder = new TextEncoder()

// 混合 ASCII / 3 字节中文 / 4 字节 emoji 的长文本，用于边界切碎回归
const SAMPLE = '你好，世界！👍🎉 Agent Platform 流式解码契约测试：中文与 emoji 跨 chunk 边界不得乱码丢字。🚀'

function byteCuts(length, count) {
  const cuts = new Set([0, length])
  for (let i = 0; i < count; i++) cuts.add(Math.floor(Math.random() * (length + 1)))
  return [...cuts].sort((a, b) => a - b)
}

function chunksAt(bytes, cuts) {
  const out = []
  let pos = 0
  for (const cut of cuts) {
    if (cut > pos) out.push(bytes.slice(pos, cut))
    pos = cut
  }
  return out
}

test('复用同一解码器：按任意字节切碎中文+emoji，拼接文本与原文 100% 相等', () => {
  const bytes = encoder.encode(SAMPLE)
  for (let trial = 0; trial < 200; trial++) {
    const decoder = createStreamDecoder()
    const parts = chunksAt(bytes, byteCuts(bytes.length, 4 + Math.floor(Math.random() * 8)))
    let out = ''
    for (const c of parts) out += decoder.decode(c)
    out += decoder.flush()
    assert.equal(out, SAMPLE, `trial ${trial} 文本不一致`)
  }
})

test('确定性边界：切点落在中文字节中段与 emoji 4 字节中段，仍可完整还原', () => {
  const bytes = encoder.encode(SAMPLE)
  // 手工选取跨字符边界的切点（1/4/9/13/16 均落在多字节序列内部）
  const cuts = [0, 1, 4, 9, 13, 16, bytes.length]
  const decoder = createStreamDecoder()
  let out = ''
  let pos = 0
  for (const cut of cuts) {
    if (cut > pos) out += decoder.decode(bytes.slice(pos, cut))
    pos = cut
  }
  out += decoder.flush()
  assert.equal(out, SAMPLE)
})

test('反例对照：每个 chunk 新建解码器会在边界处产生乱码（文档化经典 bug 类）', () => {
  const bytes = encoder.encode(SAMPLE)
  const cuts = [0, 1, 4, 9, 13, 16, bytes.length]
  let broken = ''
  let pos = 0
  for (const cut of cuts) {
    if (cut > pos) {
      // 错误做法：每段 new TextDecoder，不保留跨段缓冲
      broken += new TextDecoder('utf-8').decode(bytes.slice(pos, cut))
    }
    pos = cut
  }
  assert.notEqual(broken, SAMPLE)
  assert.match(broken, /\uFFFD/)
})

test('decodeSseChunks：中文/emoji 的 SSE 事件流按字节切碎后，事件名与 JSON 载荷完整一致', () => {
  const payload = [
    'event:meta\ndata:{"sessionId":1,"greeting":"你好"}\n\n',
    'event:token\ndata:{"content":"中文输出 +  emoji 👍🎉 不得乱码"}\n\n',
    'event:citation\ndata:{"hits":[{"filename":"报告.pdf","chunkIndex":3}]}\n\n',
    'event:done\ndata:{"sessionId":1,"latencyMs":120}\n\n',
  ].join('')
  const bytes = encoder.encode(payload)

  const direct = decodeSseChunks([bytes], createSseParser())
  for (let trial = 0; trial < 100; trial++) {
    const chunks = chunksAt(bytes, byteCuts(bytes.length, 3 + Math.floor(Math.random() * 7)))
    const events = decodeSseChunks(chunks, createSseParser())
    assert.equal(events.length, direct.length, `trial ${trial} 事件数`)
    for (let i = 0; i < direct.length; i++) {
      assert.equal(events[i].event, direct[i].event, `trial ${trial} 事件名 #${i}`)
      assert.deepEqual(events[i].data, direct[i].data, `trial ${trial} 载荷 #${i}`)
    }
  }
})

test('flush 收尾：空流 / 空 chunk 不抛错，完整字符边界处切分后文本不丢', () => {
  const decoder = createStreamDecoder()
  assert.equal(decoder.decode(null), '')
  assert.equal(decoder.decode(undefined), '')
  assert.equal(decoder.decode(new Uint8Array(0)), '')
  assert.equal(decoder.flush(), '')

  const bytes = encoder.encode('收尾文本')
  const a = decoder.decode(bytes.slice(0, 6)) // 「收尾」为完整 6 字节
  const b = decoder.decode(bytes.slice(6))
  assert.equal(a + b, '收尾文本')
  assert.equal(decoder.flush(), '')
})

test('reset 清空内部缓冲，后续解码互不串扰', () => {
  const decoder = createStreamDecoder()
  decoder.decode(encoder.encode('你好'))
  decoder.reset()
  const out = decoder.decode(encoder.encode('世界'))
  assert.equal(out, '世界')
  assert.equal(decoder.flush(), '')
})
