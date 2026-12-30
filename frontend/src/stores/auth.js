import { defineStore } from 'pinia'
import { ref, computed } from 'vue'
import request, { getToken, setToken, clearAuth } from '../api/request'

export const useAuthStore = defineStore('auth', () => {
  const token = ref(getToken())
  const user = ref(JSON.parse(localStorage.getItem('agent_platform_user') || 'null'))

  const isAuthenticated = computed(() => Boolean(token.value))

  function persist(t, u) {
    token.value = t || ''
    user.value = u || null
    if (t) {
      setToken(t)
      if (u) localStorage.setItem('agent_platform_user', JSON.stringify(u))
      else localStorage.removeItem('agent_platform_user')
    } else {
      // 登出 / 401：按前缀清理全部用户级缓存键（token、userInfo 及后续新增键）
      clearAuth()
    }
  }

  async function login(username, password) {
    const data = await request.post('/auth/login', { username, password })
    persist(data.token, data.user)
    return data
  }

  async function register(username, password, nickname) {
    const data = await request.post('/auth/register', { username, password, nickname })
    persist(data.token, data.user)
    return data
  }

  async function fetchMe() {
    if (!token.value) return null
    const u = await request.get('/auth/me')
    persist(token.value, u)
    return u
  }

  async function logout() {
    try {
      if (token.value) await request.post('/auth/logout')
    } catch {
      // ignore network error on logout
    }
    persist('', null)
  }

  /**
   * 仅清理本地登录态（不调用后端登出接口）。
   * 供对话流 fetch 收到 401 等无法走 axios 拦截器的场景复位前端状态。
   */
  function clearLocal() {
    persist('', null)
  }

  return { token, user, isAuthenticated, login, register, fetchMe, logout, clearLocal }
})
