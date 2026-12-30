import { describe, it, expect, beforeEach, vi } from 'vitest'
import { setActivePinia, createPinia } from 'pinia'

vi.mock('../../src/api/request', () => {
  const TOKEN_KEY = 'agent_platform_token'
  const USER_KEY = 'agent_platform_user'
  return {
    default: { get: vi.fn(), post: vi.fn(), put: vi.fn(), delete: vi.fn() },
    getToken: () => localStorage.getItem(TOKEN_KEY) || '',
    setToken: (t) => (t ? localStorage.setItem(TOKEN_KEY, t) : localStorage.removeItem(TOKEN_KEY)),
    clearAuth: () => {
      localStorage.removeItem(TOKEN_KEY)
      localStorage.removeItem(USER_KEY)
    },
  }
})

import request from '../../src/api/request.js'
import { useAuthStore } from '../../src/stores/auth.js'
import { useChatStore } from '../../src/stores/chat.js'

const TOKEN_KEY = 'agent_platform_token'
const USER_KEY = 'agent_platform_user'

describe('auth store', () => {
  beforeEach(() => {
    localStorage.clear()
    vi.clearAllMocks()
    setActivePinia(createPinia())
  })

  it('login 写入 token 与 user 并同步 localStorage', async () => {
    request.post.mockResolvedValue({ token: 't-1', user: { id: 7, username: 'admin' } })
    const auth = useAuthStore()
    await auth.login('admin', 'pw')
    expect(auth.token).toBe('t-1')
    expect(auth.user.username).toBe('admin')
    expect(localStorage.getItem(TOKEN_KEY)).toBe('t-1')
    expect(JSON.parse(localStorage.getItem(USER_KEY)).id).toBe(7)
  })

  it('logout 清除 token/user 与 localStorage', async () => {
    request.post.mockResolvedValue({})
    const auth = useAuthStore()
    // 先登录写入
    request.post.mockResolvedValueOnce({ token: 't-1', user: { id: 7, username: 'admin' } })
    await auth.login('admin', 'pw')
    await auth.logout()
    expect(auth.token).toBe('')
    expect(auth.user).toBeNull()
    expect(localStorage.getItem(TOKEN_KEY)).toBeNull()
    expect(localStorage.getItem(USER_KEY)).toBeNull()
  })

  it('clearLocal 仅清本地态，不调后端', () => {
    const auth = useAuthStore()
    auth.token = 'seed'
    auth.user = { id: 1 }
    localStorage.setItem(TOKEN_KEY, 'seed')
    localStorage.setItem(USER_KEY, JSON.stringify({ id: 1 }))
    auth.clearLocal()
    expect(auth.token).toBe('')
    expect(auth.user).toBeNull()
    expect(localStorage.getItem(TOKEN_KEY)).toBeNull()
    expect(localStorage.getItem(USER_KEY)).toBeNull()
    expect(request.post).not.toHaveBeenCalled()
  })
})

describe('chat store', () => {
  beforeEach(() => {
    localStorage.clear()
    vi.clearAllMocks()
    setActivePinia(createPinia())
  })

  it('loadSessions 加载会话列表', async () => {
    request.get.mockResolvedValue([{ id: 1, title: 'S1' }, { id: 2, title: 'S2' }])
    const chat = useChatStore()
    await chat.loadSessions()
    expect(chat.sessions).toHaveLength(2)
  })

  it('createSession 回填 currentSessionId 并置顶新会话', async () => {
    request.post.mockResolvedValue({ id: 201, title: '新会话' })
    const chat = useChatStore()
    await chat.createSession()
    expect(chat.currentSessionId).toBe(201)
    expect(chat.sessions[0].id).toBe(201)
  })

  it('删除当前会话后回退到剩余首个会话', async () => {
    request.get.mockResolvedValue([{ id: 1, title: 'S1' }, { id: 2, title: 'S2' }])
    const chat = useChatStore()
    await chat.loadSessions()
    chat.currentSessionId = 1
    await chat.deleteSession(1)
    expect(chat.sessions).toHaveLength(1)
    expect(chat.currentSessionId).toBe(2)
  })

  it('删除非当前会话不改变 currentSessionId', async () => {
    request.get.mockResolvedValue([{ id: 1, title: 'S1' }, { id: 2, title: 'S2' }])
    const chat = useChatStore()
    await chat.loadSessions()
    chat.currentSessionId = 1
    await chat.deleteSession(2)
    expect(chat.currentSessionId).toBe(1)
    expect(chat.sessions).toHaveLength(1)
  })

  it('loadAgents 回填默认选中智能体', async () => {
    request.get.mockResolvedValue([{ id: 10, modelName: 'qwen' }])
    const chat = useChatStore()
    await chat.loadAgents()
    expect(chat.selectedAgentId).toBe(10)
    expect(chat.activeAgent.modelName).toBe('qwen')
  })

  it('reset 清空全部本地状态', async () => {
    request.get.mockResolvedValue([{ id: 1, title: 'S1' }])
    const chat = useChatStore()
    await chat.loadSessions()
    chat.currentSessionId = 1
    chat.reset()
    expect(chat.sessions).toHaveLength(0)
    expect(chat.currentSessionId).toBeNull()
    expect(chat.selectedAgentId).toBeNull()
    expect(chat.initialized).toBe(false)
  })
})
