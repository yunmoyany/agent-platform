/**
 * SSE 流式字节解码辅助（纯状态对象，可独立单测）。
 *
 * 背景：fetch ReadableStream 按网络 chunk 给出 Uint8Array，多字节 UTF-8 字符
 * （中文 3 字节、emoji 代理对 4 字节）可能正好被切在两个 chunk 边界。正确做法：
 * - 全程复用同一个 TextDecoder 实例；
 * - 逐段 decode(chunk, { stream: true })，让解码器在内部保留不完整字节序列；
 * - 流结束时再 flush() 一次（decode(undefined, { stream: false })），把末尾残留
 *   序列收尾，避免不完整字节被替换为 U+FFFD 乱码 / 丢字。
 *
 * 注意：本文件只负责「字节 → 字符串」的流式解码；SSE 分帧（event/data/空行/注释行/
 * 多行 data 拼接）由 sseParser.js 负责，两者在 ChatView 读取循环中串联。
 */

/**
 * 归一化输入为 Uint8Array，兼容 ArrayBuffer / TypedArray / 空值。
 * @param {Uint8Array|ArrayBuffer|null|undefined} chunk
 * @returns {Uint8Array}
 */
function toBytes(chunk) {
  if (!chunk) return new Uint8Array(0)
  if (chunk instanceof Uint8Array) return chunk
  if (chunk instanceof ArrayBuffer) return new Uint8Array(chunk)
  return new Uint8Array(chunk)
}

/**
 * 创建一个跨 chunk 保留内部缓冲的 UTF-8 流解码器。
 *
 * @returns {{
 *   decode: (chunk: Uint8Array|ArrayBuffer|null) => string,
 *   flush: () => string,
 *   reset: () => void,
 * }}
 */
export function createStreamDecoder() {
  let decoder = new TextDecoder('utf-8')

  function decode(chunk) {
    const bytes = toBytes(chunk)
    if (bytes.length === 0) return ''
    return decoder.decode(bytes, { stream: true })
  }

  function flush() {
    // stream:false 收尾：解码器内部残留的不完整序列在此按 UTF-8 规则落地
    return decoder.decode(undefined, { stream: false })
  }

  function reset() {
    // TextDecoder 无公开 reset 接口；重建实例以清空内部缓冲
    decoder = new TextDecoder('utf-8')
  }

  return { decode, flush, reset }
}

/**
 * 模拟 ChatView 读取循环：把字节段列表逐段解码 → 送入 SSE 解析器；
 * 流结束时先 flush 解码器收尾，再 flush 解析器派发最后一个未闭合事件。
 *
 * @param {Array<Uint8Array|ArrayBuffer>} chunks 按网络顺序排列的字节段
 * @param {import('./sseParser.js').SseParser} parser 已创建的 SSE 解析器实例
 * @returns {Array<{event: string, data: any, raw: string}>} 解析出的事件序列
 */
export function decodeSseChunks(chunks, parser) {
  const decoder = createStreamDecoder()
  const events = []
  for (const chunk of chunks) {
    events.push(...parser.push(decoder.decode(chunk)))
  }
  // 解码器末尾残留 + 解析器半块事件，依次兜底
  events.push(...parser.push(decoder.flush()))
  events.push(...parser.flush())
  return events
}
