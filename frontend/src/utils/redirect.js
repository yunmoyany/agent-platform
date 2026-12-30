/**
 * 安全回跳路径校验工具（B-05 / B-11）。
 *
 * 仅允许站内相对路径（以单个 `/` 开头），拒绝：
 * - 协议相对地址 `//evil.com`、`/\\evil.com`
 * - 绝对 URL `https://evil.com`、`http://evil.com`
 * - 非 http(s) 协议 `javascript:alert(1)`、`data:`、`vbscript:`
 * - 空值、非字符串、数组等非法形态
 */

const BASE_ORIGIN = 'http://local.invalid'

/**
 * 判断给定路径是否为安全的站内路径。
 * @param {unknown} path
 * @returns {boolean}
 */
export function isSafeInternalPath(path) {
  if (typeof path !== 'string' || !path) return false
  if (path === '/') return true
  // 必须以单个斜杠开头：直接拒绝 http(s)://、javascript:、mailto:、// 等形态
  if (!path.startsWith('/')) return false
  // 协议相对地址（双斜杠）与反斜杠转义
  if (path.startsWith('//')) return false
  if (path.startsWith('/\\')) return false
  if (path.includes('\\')) return false
  // 排除 URL 片段中可能出现的控制字符
  if (/[\x00-\x1f]/.test(path)) return false

  try {
    const u = new URL(path, BASE_ORIGIN)
    // 相对路径解析后主机应仍为本地伪基准；协议相对地址会带出外部主机名
    if (u.hostname && u.hostname !== 'local.invalid') return false
    if (u.protocol !== 'http:' && u.protocol !== 'https:') return false
    if (!u.pathname.startsWith('/')) return false
    return true
  } catch {
    return false
  }
}

/**
 * 将任意来源的 redirect 参数清洗为安全站内路径；不合法则回退到 fallback。
 * @param {unknown} path
 * @param {string} [fallback]
 * @returns {string}
 */
export function sanitizeRedirect(path, fallback = '/chat') {
  const candidate = Array.isArray(path) ? path[0] : path
  return isSafeInternalPath(candidate) ? candidate : fallback
}
