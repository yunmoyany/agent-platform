import axios from 'axios'
import { ElMessage } from 'element-plus'
import { sanitizeRedirect } from '../utils/redirect'

const TOKEN_KEY = 'agent_platform_token'
const USER_KEY = 'agent_platform_user'

export function getToken() {
  return localStorage.getItem(TOKEN_KEY) || ''
}

export function setToken(token) {
  if (token) localStorage.setItem(TOKEN_KEY, token)
  else localStorage.removeItem(TOKEN_KEY)
}

/**
 * 清理本地登录态（token + 用户信息）。
 * 抽取为纯函数供 axios 拦截器与对话流 fetch 的 401 分支复用，避免循环依赖。
 */
export function clearAuth() {
  setToken('')
  localStorage.removeItem(USER_KEY)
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

function handleUnauthorized() {
  clearAuth()
  if (typeof window !== 'undefined' && window.location.pathname !== '/login') {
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
        handleUnauthorized()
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
      handleUnauthorized()
    }
    ElMessage.error(msg)
    return Promise.reject(new Error(msg))
  }
)

export default request
