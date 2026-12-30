/**
 * SSE（Server-Sent Events）流式增量解析器（B-01 配套抽取）。
 *
 * 从 ChatView.vue 中把「buffer 切分 event:/data: 帧」的纯逻辑抽离到此处，
 * 便于在 Node 环境单元测试。支持：
 * - `\n` 与 `\r\n` 两种换行；
 * - 事件块跨 chunk 到达（buffer 保留半块，直到收到空行分隔）；
 * - 单个事件跨 chunk 到达；
 * - 多行 `data:` 合并（按 SSE 规范以 `\n` 拼接）；
 * - 注释 / 心跳行（以 `:` 开头）忽略；
 * - data 载荷优先 JSON.parse，失败时保留原始字符串。
 */

/**
 * 解析单个 SSE 事件块（不含结尾空行）。
 * @param {string} block
 * @returns {{event: string, data: any, raw: string} | null}
 */
function parseBlock(block) {
  let eventName = 'message'
  const dataLines = []

  for (const rawLine of block.split(/\r?\n/)) {
    if (!rawLine || rawLine.startsWith(':')) continue
    if (rawLine.startsWith('event:')) {
      eventName = rawLine.slice(6).trim()
    } else if (rawLine.startsWith('data:')) {
      let val = rawLine.slice(5)
      if (val.startsWith(' ')) val = val.slice(1)
      dataLines.push(val)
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
  return { event: eventName, data, raw: payloadStr }
}

/**
 * 创建一个流式解析器实例。
 * @returns {{ push: (chunk: string) => Array<{event: string, data: any, raw: string}>, reset: () => void }}
 */
export function createSseParser() {
  let buffer = ''
  const pending = []

  function push(chunk) {
    if (chunk) buffer += chunk
    const blocks = buffer.split(/\r?\n\r?\n/)
    buffer = blocks.pop() || ''
    for (const block of blocks) {
      const ev = parseBlock(block)
      if (ev) pending.push(ev)
    }
    return drain()
  }

  function drain() {
    return pending.splice(0, pending.length)
  }

  function reset() {
    buffer = ''
    pending.length = 0
  }

  return { push, drain, reset }
}
