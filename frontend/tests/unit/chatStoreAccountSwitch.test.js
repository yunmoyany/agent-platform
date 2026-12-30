import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import ElementPlus from 'element-plus'

vi.mock('../../src/api/request', () => ({
  default: { get: vi.fn(), post: vi.fn(), put: vi.fn(), delete: vi.fn() },
  getToken: () => localStorage.getItem('agent_platform_token') || '',
  setToken: (t) => (t ? localStorage.setItem('agent_platform_token', t) : localStorage.removeItem('agent_platform_token')),
  clearAuth: vi.fn(),
}))

vi.mock('element-plus', async () => {
  const actual = await vi.importActual('element-plus')
  return {
    ...actual,
    ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
    ElMessageBox: { confirm: vi.fn().mockResolvedValue('ok'), prompt: vi.fn().mockResolvedValue({ value: '新标题' }) },
  }
})

vi.mock('vue-router', async () => {
  const { reactive } = await vi.importActual('vue')
  const route = reactive({ path: '/chat' })
  return {
    useRoute: () => route,
    useRouter: () => ({ push: vi.fn(), replace: vi.fn() }),
    __route: route,
  }
})

import request from '../../src/api/request.js'
import { useChatStore } from '../../src/stores/chat.js'
import MainLayout from '../../src/layout/MainLayout.vue'

function deferred() {
  let resolve
  let reject
  const p = new Promise((res, rej) => {
    resolve = res
    reject = rej
  })
  return { p, resolve, reject }
}

function seedAccountA(chat) {
  chat.agents = [{ id: 10, name: '助手A', modelName: 'qwen' }]
  chat.providers = [{ id: 1, enabled: true, hasApiKey: true }]
  chat.sessions = [
    { id: 1, title: 'A 会话一' },
    { id: 2, title: 'A 会话二' },
  ]
  chat.selectedAgentId = 10
  chat.currentSessionId = 1
  chat.initialized = true
}

describe('chat store 账号切换 / 会话删除与重命名竞态', () => {
  beforeEach(() => {
    localStorage.clear()
    vi.clearAllMocks()
    setActivePinia(createPinia())
  })

  it('reset 清空上一账号在单例 store 中的全部残留', () => {
    const chat = useChatStore()
    seedAccountA(chat)

    chat.reset()

    expect(chat.sessions).toEqual([])
    expect(chat.agents).toEqual([])
    expect(chat.providers).toEqual([])
    expect(chat.currentSessionId).toBeNull()
    expect(chat.selectedAgentId).toBeNull()
    expect(chat.initialized).toBe(false)
  })

  it('换号重新加载会话列表后不残留旧账号会话', async () => {
    const chat = useChatStore()
    seedAccountA(chat)
    chat.reset()

    request.get.mockResolvedValue([{ id: 9, title: 'B 会话九' }, { id: 10, title: 'B 会话十' }])
    await chat.loadSessions()

    expect(chat.sessions.map((s) => s.id)).toEqual([9, 10])
    expect(chat.sessions.some((s) => s.id === 1 || s.id === 2)).toBe(false)
  })

  it('删除会话请求失败时本地不乐观删除，currentSessionId 保持不变', async () => {
    const chat = useChatStore()
    seedAccountA(chat)
    request.delete.mockRejectedValue(new Error('删除失败 500'))

    await expect(chat.deleteSession(1)).rejects.toThrow('删除失败 500')

    expect(chat.sessions).toHaveLength(2)
    expect(chat.currentSessionId).toBe(1)
  })

  it('删除当前会话进行中切换到另一会话，删除成功后保留新会话 currentSessionId', async () => {
    const chat = useChatStore()
    seedAccountA(chat)
    const d = deferred()
    request.delete.mockReturnValue(d.p)

    const pending = chat.deleteSession(1)
    // 删除请求仍在飞行中，用户点击切换到会话二
    chat.currentSessionId = 2
    d.resolve({ ok: true })
    await pending

    expect(chat.sessions.map((s) => s.id)).toEqual([2])
    // 已切换到会话二，删除成功后不得把 currentSessionId 回退或清空
    expect(chat.currentSessionId).toBe(2)
  })

  it('重命名成功后本地标题更新为后端返回的新标题', async () => {
    const chat = useChatStore()
    seedAccountA(chat)
    request.put.mockResolvedValue({ id: 1, title: '改名后标题' })

    await chat.renameSession(chat.sessions[0], '改名后标题')

    expect(chat.sessions[0].title).toBe('改名后标题')
  })

  it('重命名失败不回滚本地已有标题（不乐观更新）', async () => {
    const chat = useChatStore()
    seedAccountA(chat)
    const d = deferred()
    request.put.mockReturnValue(d.p)

    const pending = chat.renameSession(chat.sessions[0], '改名后标题')
    d.reject(new Error('重命名失败 409'))
    await expect(pending).rejects.toThrow('重命名失败 409')

    expect(chat.sessions[0].title).toBe('A 会话一')
  })

  it('迟到的全量列表响应会覆盖本地重命名标题（ABA 现状锁定：store 无版本守卫）', async () => {
    const chat = useChatStore()
    seedAccountA(chat)
    request.put.mockResolvedValue({ id: 1, title: '改名后标题' })
    await chat.renameSession(chat.sessions[0], '改名后标题')
    expect(chat.sessions[0].title).toBe('改名后标题')

    // 一条迟到的 /session/list 响应带回旧标题，覆盖本地新标题
    request.get.mockResolvedValue([
      { id: 1, title: 'A 会话一' },
      { id: 2, title: 'A 会话二' },
    ])
    await chat.loadSessions()

    // 现状：迟到全量列表覆盖了重命名后的标题（store 层未做版本/序号守卫）
    expect(chat.sessions[0].title).toBe('A 会话一')
  })
})

describe('MainLayout 路由进入登录页时清理 chat store 残留', () => {
  let pinia
  beforeEach(() => {
    localStorage.clear()
    vi.clearAllMocks()
    pinia = createPinia()
    setActivePinia(pinia)
  })

  function mockRoutes() {
    request.get.mockImplementation((url) => {
      if (url === '/health') return Promise.resolve({ status: 'UP' })
      if (url === '/agents') return Promise.resolve([])
      if (url === '/providers') return Promise.resolve([])
      if (url === '/session/list') return Promise.resolve([])
      return Promise.resolve([])
    })
  }

  const ICON_STUBS = [
    'Search', 'EditPen', 'Plus', 'Edit', 'Delete', 'Document', 'Fold', 'Expand', 'SwitchButton',
    'ChatDotRound', 'Cpu', 'Collection', 'DataLine', 'Monitor', 'VideoPlay', 'Tools', 'Setting',
  ]

  it('路由进入 /login 时调用 chatStore.reset 清空旧账号残留', async () => {
    const routerMock = await import('vue-router')
    const chat = useChatStore()
    seedAccountA(chat)
    mockRoutes()

    const wrapper = mount(MainLayout, {
      global: {
        plugins: [pinia, ElementPlus],
        stubs: Object.fromEntries(ICON_STUBS.map((n) => [n, true])),
      },
    })
    await flushPromises()
    // 重新注入上一账号残留模拟退出前状态
    seedAccountA(chat)
    expect(chat.sessions).toHaveLength(2)

    routerMock.__route.path = '/login'
    await flushPromises()

    expect(chat.sessions).toEqual([])
    expect(chat.currentSessionId).toBeNull()
    expect(chat.agents).toEqual([])
    expect(chat.initialized).toBe(false)
    wrapper.unmount()
  })

  it('停留在受保护路由 /chat 时不触发 reset，会话列表保持', async () => {
    const chat = useChatStore()
    seedAccountA(chat)
    mockRoutes()

    const wrapper = mount(MainLayout, {
      global: {
        plugins: [pinia, ElementPlus],
        stubs: Object.fromEntries(ICON_STUBS.map((n) => [n, true])),
      },
    })
    await flushPromises()

    // 未跳转到登录页，watcher 不执行 reset：上一账号残留保留（initialized=true 也跳过 bootstrap）
    expect(chat.sessions).toHaveLength(2)
    expect(chat.currentSessionId).toBe(1)
    wrapper.unmount()
  })
})
