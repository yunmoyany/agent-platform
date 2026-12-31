/**
 * SSE（Server-Sent Events）流式增量解析器（B-01 配套抽取，SSE 契约加固）。
 *
 * 严格按 WHATWG Server-Sent Events 规范解析，兼容后端 Spring MVC / WebFlux 编码器
 * 实际产出的字节格式（`event:token\n`、`data:{json}\n\n`，冒号后不带空格）：
 * - 换行同时识别 `\n`、`\r\n`、单独 `\r`；
 * - 字段名按第一个冒号切分；值去掉**至多一个**前导空格（`data:foo` 与 `data: foo` 等价）；
 * - 无冒号的行按未知字段忽略；`:` 开头的行视为注释 / 心跳，忽略；
 * - 多行 `data:` 按 `\n` 拼接；未显式给出 `event` 时默认 `message`；
 * - 事件块跨 chunk 到达时缓冲半块，直到收到空行分隔；
 * - 流结束（EOF）时缓冲区里最后一个未带尾部空行的完整事件由 `flush()` 兜底派发，
 *   不发射半截垃圾行；
 * - data 载荷优先 JSON.parse，失败时保留原始字符串。
 */

// 行边界：\r\n、单独 \r、单独 \n
const LINE_BREAK = /\r\n?|\n/

/**
 * 解析单个 SSE 事件块（不含结尾空行）。
 * @param {string} block
 * @returns {{event: string, data: any, raw: string, id: string | null} | null}
 */
function parseBlock(block) {
  let eventName = 'message'
  let eventId = null
  const dataLines = []

  for (const rawLine of block.split(LINE_BREAK)) {
    if (rawLine === '' || rawLine.startsWith(':')) continue
    const colonIdx = rawLine.indexOf(':')
    let field
    let value
    if (colonIdx === -1) {
      // 规范：无冒号的行，整行是字段名，值为空（未知字段直接忽略）
      field = rawLine
      value = ''
    } else {
      field = rawLine.slice(0, colonIdx)
      value = rawLine.slice(colonIdx + 1)
      // 仅剥离一个前导 U+0020 空格，其余空格保留在值内
      if (value.startsWith(' ')) value = value.slice(1)
    }
    if (field === 'event') {
      eventName = value
    } else if (field === 'id') {
      // 断点续传事件序号（服务端写入的 seq），供前端 lastSeq 去重与续传定位
      eventId = value
    } else if (field === 'data') {
      dataLines.push(value)
    }
  }

  if (!dataLines.length) return null
  const payloadStr = dataLines.join('\n')
  let data = payloadStr
  try {
    data = JSON.parse(payloadStr)
  } catch {
    // 保留原始字符串
  }
  return { event: eventName, data, raw: payloadStr, id: eventId }
}

/**
 * 创建一个流式解析器实例。
 * @returns {{ push: (chunk: string) => Array<{event: string, data: any, raw: string}>,
 *             flush: () => Array<{event: string, data: any, raw: string}>,
 *             drain: () => Array, reset: () => void }}
 */
export function createSseParser() {
  let buffer = ''
  // 当前尚未收到空行分隔的事件块已完成行（跨 chunk 保留）
  let blockLines = []
  const pending = []

  function push(chunk) {
    if (chunk) buffer += chunk

    let lineStart = 0
    let i = 0
    while (i < buffer.length) {
      let br = 0
      if (buffer[i] === '\r') {
        br = buffer[i + 1] === '\n' ? 2 : 1
      } else if (buffer[i] === '\n') {
        br = 1
      } else {
        i += 1
        continue
      }
      const line = buffer.slice(lineStart, i)
      lineStart = i + br
      i = lineStart
      if (line === '') {
        // 空行：派发当前事件块
        if (blockLines.length) {
          const ev = parseBlock(blockLines.join('\n'))
          if (ev) pending.push(ev)
          blockLines = []
        }
      } else {
        blockLines.push(line)
      }
    }
    buffer = buffer.slice(lineStart)
    return drain()
  }

  /**
   * 流结束兜底：派发缓冲区中最后一个未以空行结尾的完整事件。
   * 若剩余缓冲仅为空白或不构成事件，则不产出垃圾。
   */
  function flush() {
    if (buffer.trim() !== '') blockLines.push(buffer)
    buffer = ''
    if (blockLines.length) {
      const ev = parseBlock(blockLines.join('\n'))
      blockLines = []
      if (ev) pending.push(ev)
    }
    return drain()
  }

  function drain() {
    return pending.splice(0, pending.length)
  }

  function reset() {
    buffer = ''
    blockLines = []
    pending.length = 0
  }

  return { push, flush, drain, reset }
}
