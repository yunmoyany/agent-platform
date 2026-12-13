import { defineStore } from 'pinia'
import { ref, computed } from 'vue'
import request, { getToken, setToken } from '../api/request'

export const useAuthStore = defineStore('auth', () => {
  const token = ref(getToken())
  const user = ref(JSON.parse(localStorage.getItem('agent_platform_user') || 'null'))

  const isAuthenticated = computed(() => Boolean(token.value))

  function persist(t, u) {
    token.value = t || ''
    user.value = u || null
    setToken(t || '')
    if (u) localStorage.setItem('agent_platform_user', JSON.stringify(u))
    else localStorage.removeItem('agent_platform_user')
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

  return { token, user, isAuthenticated, login, register, fetchMe, logout }
})
