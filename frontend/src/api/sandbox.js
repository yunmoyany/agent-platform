import request from './request'

/**
 * 代码沙箱状态查询（GET /api/sandbox/status）。
 * 拦截器在业务码 200 时直接返回载荷 data。
 * @returns {Promise<{
 *   enabled: boolean,
 *   dockerAvailable: boolean,
 *   language: string,
 *   maxCodeChars: number,
 *   maxTimeoutSeconds: number,
 *   maxConcurrentContainers: number,
 *   rateLimitPerMinute: number
 * }>}
 */
export function fetchSandboxStatus() {
  return request.get('/sandbox/status')
}

/**
 * 在隔离容器中执行代码（POST /api/sandbox/run）。
 * 注意：请求体只携带 language / code / timeoutSeconds，不传 userId。
 * @param {{ language: string, code: string, timeoutSeconds: number }} payload
 * @returns {Promise<{
 *   success: boolean,
 *   status: 'COMPLETED' | 'FAILED' | 'TIMEOUT' | 'DISABLED' | 'DOCKER_UNAVAILABLE',
 *   exitCode: number,
 *   stdout: string,
 *   stderr: string,
 *   stdoutTruncated: boolean,
 *   stderrTruncated: boolean,
 *   durationMs: number,
 *   message: string
 * }>}
 */
export function runSandboxCode(payload) {
  return request.post('/sandbox/run', payload)
}
