/**
 * 视图层展示安全辅助：纯函数、无 Vue / DOM 依赖，可被单测直接复用。
 */

/**
 * 展示层安全预览：按 Unicode code point 截断长文本。
 *
 * 使用 Array.from 按码点切分而不是按 UTF-16 码元 slice，避免把 emoji 等
 * 代理对（surrogate pair）或组合字符切成半截乱码；超出上限时末尾追加省略号。
 *
 * @param {unknown} text 原始文本（可能为 null / undefined / 非字符串）
 * @param {number} maxChars 最多保留的 code point 数量
 * @returns {{ text: string, truncated: boolean }}
 */
export function safePreview(text, maxChars = 200000) {
  if (text == null) return { text: '', truncated: false }
  const source = String(text)
  const chars = Array.from(source)
  if (chars.length <= maxChars) return { text: source, truncated: false }
  return {
    text: chars.slice(0, maxChars).join('') + '…',
    truncated: true,
  }
}
