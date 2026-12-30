import { describe, it, expect } from 'vitest'
import { createSseParser } from '../../src/utils/sseParser.js'

/**
 * 模拟 ChatView 读取循环：按指定切包粒度把字节串喂入 parser，流结束后调用 flush() 兜底。
 * @param {string} bytes
 * @param {number} chunkSize
 */
function feedLikeChatView(bytes, chunkSize) {
  const parser = createSseParser()
  const events = []
  for (let i = 0; i < bytes.length; i += chunkSize) {
    events.push(...parser.push(bytes.slice(i, i + chunkSize)))
  }
  events.push(...parser.flush())
  return events
}

const SPRING_SAMPLE = [
  'event:meta\ndata:{"sessionId":1,"model":"qwen"}\n\n',
  'event:token\ndata:{"content":"你好"}\n\n',
  'event:error\ndata:{"code":4090,"message":"当前会话正在生成回复，请稍后再试"}\n\n',
  'event:done\ndata:{"sessionId":1,"latencyMs":120}\n\n',
].join('')

describe('SSE 契约：Spring 编码器真实字节格式（无空格冒号）', () => {
  it('整包解析：事件名与 JSON 载荷完整保留', () => {
    const events = feedLikeChatView(SPRING_SAMPLE, 1024)
    expect(events.map((e) => e.event)).toEqual(['meta', 'token', 'error', 'done'])
    expect(events[0].data).toEqual({ sessionId: 1, model: 'qwen' })
    expect(events[1].data).toEqual({ content: '你好' })
    expect(events[2].data).toEqual({ code: 4090, message: '当前会话正在生成回复，请稍后再试' })
    expect(events[3].data).toEqual({ sessionId: 1, latencyMs: 120 })
  })

  it('1 字符极端碎包：与整包事件序列和完整 JSON 完全一致', () => {
    const events = feedLikeChatView(SPRING_SAMPLE, 1)
    expect(events.map((e) => e.event)).toEqual(['meta', 'token', 'error', 'done'])
    expect(events[1].data).toEqual({ content: '你好' })
    expect(events[2].data.code).toBe(4090)
    expect(events[3].data).toEqual({ sessionId: 1, latencyMs: 120 })
  })

  it('带空格变体（event: token / data: {...}）同样解析，仅剥离一个前导空格', () => {
    const events = feedLikeChatView(
      'event: token\ndata: {"content": "空格变体"}\n\n',
      3
    )
    expect(events).toHaveLength(1)
    expect(events[0].event).toBe('token')
    expect(events[0].data).toEqual({ content: '空格变体' })
  })

  it('CRLF 换行与跨 chunk 半块不丢帧', () => {
    const parser = createSseParser()
    expect(parser.push('event: token\r\ndata: {"content": "CR')).toEqual([])
    const rest = parser.push('LF"}\r\n\r\n')
    expect(rest).toHaveLength(1)
    expect(rest[0].event).toBe('token')
    expect(rest[0].data).toEqual({ content: 'CRLF' })
  })

  it('401 in-band error 载荷被识别（前端据此清登录态跳登录）', () => {
    const events = feedLikeChatView(
      'event:error\ndata:{"code":401,"message":"登录已过期，请重新登录"}\n\n',
      2
    )
    expect(events).toHaveLength(1)
    expect(events[0].event).toBe('error')
    expect(events[0].data.code).toBe(401)
    expect(events[0].data.message).toBe('登录已过期，请重新登录')
  })

  it('EOF 未闭合行兜底派发，纯空白残留不产出事件', () => {
    const parser = createSseParser()
    parser.push('event: token\ndata: {"content": "x"}\n\n')
    parser.push('event: done\ndata: {"sessionId": 9}')
    const tail = parser.flush()
    expect(tail).toHaveLength(1)
    expect(tail[0].event).toBe('done')
    expect(tail[0].data).toEqual({ sessionId: 9 })

    const trailing = createSseParser()
    trailing.push('event: token\ndata: {"content": "x"}\n\n\n  \r\n')
    expect(trailing.flush()).toEqual([])
  })
})
