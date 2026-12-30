import axios from 'axios'
import { ElMessage } from 'element-plus'
import { sanitizeRedirect } from '../utils/redirect'

const TOKEN_KEY = 'agent_platform_token'
const USER_KEY = 'agent_platform_user'

/**
 * 凭证校验接口：登录 / 注册返回 401 表示凭证本身错误（密码错误、用户不存在等），
 * 不能被当成「会话过期」处理——否则会强制跳转刷新页面、吞掉后端错误提示，
 * 并连带清掉用户刚输入的表单。
 */
const CREDENTIAL_ENDPOINTS = ['/auth/login', '/auth/register']

function getRequestUrl(config) {
  return config && typeof config.url === 'string' ? config.url : ''
}

function isCredentialEndpoint(config) {
  const url = getRequestUrl(config)
  return CREDENTIAL_ENDPOINTS.some((p) => url === p || url.endsWith(p))
}

export function getToken() {
  return localStorage.getItem(TOKEN_KEY) || ''
}

export function setToken(token) {
  if (token) {
    localStorage.setItem(TOKEN_KEY, token)
  } else {
    localStorage.removeItem(TOKEN_KEY)
  }
}

/**
 * 清理本地登录态（token + 用户信息 + 所有同前缀的用户级缓存键）。
 * 抽取为纯函数供 axios 拦截器与对话流 fetch 的 401 分支复用，避免循环依赖。
 */
export function clearAuth() {
  const USER_STORAGE_PREFIX = 'agent_platform_'
  for (let i = localStorage.length - 1; i >= 0; i -= 1) {
    const key = localStorage.key(i)
    if (key && key.startsWith(USER_STORAGE_PREFIX)) {
      localStorage.removeItem(key)
    }
  }
}

/**
 * 构造带安全回跳参数的登录页地址；已在登录页则不带 redirect，防止循环。
 * @returns {string}
 */
export function loginRedirectUrl() {
  if (typeof window === 'undefined' || window.location.pathname === '/login') return '/login'
  const redirect = sanitizeRedirect(window.location.pathname + window.location.search)
  return `/login?redirect=${encodeURIComponent(redirect)}`
}

const request = axios.create({
  baseURL: '/api',
  timeout: 120000,
})

request.interceptors.request.use((config) => {
  const token = getToken()
  if (token) {
    config.headers.Authorization = `Bearer ${token}`
  }
  return config
})

function handleUnauthorized(config) {
  // 凭证校验接口的 401：仅拒绝当前请求，不登出、不清缓存、不跳转
  if (isCredentialEndpoint(config)) return
  // 同一批次并发 401 去重：首个 401 已清掉 token，后续同批次 401 不再重复跳转
  const alreadyCleared = !getToken()
  clearAuth()
  if (!alreadyCleared && typeof window !== 'undefined' && window.location.pathname !== '/login') {
    window.location.href = loginRedirectUrl()
  }
}

request.interceptors.response.use(
  (response) => {
    const res = response.data
    if (res && typeof res === 'object' && 'code' in res) {
      if (res.code === 200) {
        return res.data
      }
      if (res.code === 401) {
        handleUnauthorized(response.config)
      }
      ElMessage.error(res.message || '请求失败')
      return Promise.reject(new Error(res.message || '请求失败'))
    }
    return res
  },
  (error) => {
    const status = error.response?.status
    const msg = error.response?.data?.message || error.message || '网络异常'
    if (status === 401) {
      handleUnauthorized(error.config)
    }
    ElMessage.error(msg)
    return Promise.reject(new Error(msg))
  }
)

export default request
