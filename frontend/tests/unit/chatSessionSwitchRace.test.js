import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import ElementPlus from 'element-plus'

vi.mock('../../src/api/request', () => ({
  default: { get: vi.fn(), post: vi.fn(), put: vi.fn(), delete: vi.fn() },
  getToken: () => 'test-token',
  setToken: vi.fn(),
  clearAuth: vi.fn(),
  loginRedirectUrl: () => '/login?redirect=%2Fchat',
}))

vi.mock('element-plus', async () => {
  const actual = await vi.importActual('element-plus')
  return {
    ...actual,
    ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
    ElMessageBox: { confirm: vi.fn().mockResolvedValue('ok') },
  }
})

vi.mock('vue-router', () => ({
  useRouter: () => ({ push: vi.fn(), replace: vi.fn() }),
}))

import request from '../../src/api/request.js'
import ChatView from '../../src/views/chat/ChatView.vue'
import { useChatStore } from '../../src/stores/chat.js'

const ICON_STUBS = {
  Plus: true,
  Download: true,
  Setting: true,
  User: true,
  Loading: true,
  CircleCheck: true,
  CircleClose: true,
  ArrowDown: true,
  ArrowUp: true,
  WarningFilled: true,
  VideoPause: true,
}

const SESSIONS = [
  { id: 1, title: 'S1' },
  { id: 2, title: 'S2' },
  { id: 3, title: 'S3' },
]

function deferred() {
  let resolve
  let reject
  const p = new Promise((res, rej) => {
    resolve = res
    reject = rej
  })
  return { p, resolve, reject }
}

// 预挂一个静默 catch，避免在 await 处理之前就被判定为未处理 rejection
function handledReject(err) {
  const p = Promise.reject(err)
  p.catch(() => {})
  return p
}

function row(id, content) {
  return {
    id,
    role: 'user',
    content,
    toolCallsJson: '[]',
    citationsJson: '[]',
    promptTokens: 0,
    completionTokens: 0,
  }
}

const S1 = [row(11, '会话一消息')]
const S2 = [row(21, '会话二消息')]
const S3 = [row(31, '会话三消息')]

let pinia

function seedStore() {
  const chat = useChatStore()
  chat.agents = [{ id: 10, name: '助手', modelName: 'qwen' }]
  chat.providers = [{ id: 1, enabled: true, hasApiKey: true }]
  chat.sessions = SESSIONS.map((s) => ({ ...s }))
  chat.currentSessionId = 1
}

function mountView() {
  return mount(ChatView, {
    global: {
      plugins: [pinia, ElementPlus],
      stubs: ICON_STUBS,
    },
  })
}

/**
 * 按 URL 组装默认 GET mock；可通过 overrides 覆盖指定会话消息 / 审批响应。
 */
function mockGet(overrides = {}) {
  request.get.mockImplementation((url) => {
    if (url === '/session/list') return Promise.resolve(overrides['/session/list'] || SESSIONS.map((s) => ({ ...s })))
    if (url === '/agents') return Promise.resolve([{ id: 10 }])
    if (url === '/providers') return Promise.resolve([{ id: 1, enabled: true, hasApiKey: true }])
    if (url === '/approvals') return Promise.resolve([])
    if (overrides[url]) return overrides[url]
    return Promise.resolve([])
  })
}

describe('会话切换迟到响应竞态守卫', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    pinia = createPinia()
    setActivePinia(pinia)
    seedStore()
  })

  it('切换到会话 B 后，会话 A 的迟到响应不得覆盖当前聊天区', async () => {
    const d1 = deferred()
    mockGet({
      '/session/1/messages': d1.p,
      '/session/2/messages': Promise.resolve(S2),
    })

    const wrapper = mountView()
    await flushPromises()

    const chat = useChatStore()
    chat.currentSessionId = 2
    await flushPromises()
    expect(wrapper.vm.messages.map((m) => m.content)).toEqual(['会话二消息'])

    d1.resolve(S1)
    await flushPromises()
    // 旧会话迟到响应被守卫丢弃，消息仍是会话二
    expect(wrapper.vm.messages.map((m) => m.content)).toEqual(['会话二消息'])

    wrapper.unmount()
  })

  it('反向时序：会话 B 先挂起，A 先返回，B 迟到响应不得覆盖 A', async () => {
    const d2 = deferred()
    mockGet({
      '/session/1/messages': Promise.resolve(S1),
      '/session/2/messages': d2.p,
    })

    const chat = useChatStore()
    chat.currentSessionId = 2
    const wrapper = mountView()
    await flushPromises()

    chat.currentSessionId = 1
    await flushPromises()
    expect(wrapper.vm.messages.map((m) => m.content)).toEqual(['会话一消息'])

    d2.resolve(S2)
    await flushPromises()
    expect(wrapper.vm.messages.map((m) => m.content)).toEqual(['会话一消息'])

    wrapper.unmount()
  })

  it('三连切 A→B→C，最先挂起的 A 迟到响应被丢弃', async () => {
    const d1 = deferred()
    mockGet({
      '/session/1/messages': d1.p,
      '/session/2/messages': Promise.resolve(S2),
      '/session/3/messages': Promise.resolve(S3),
    })

    const wrapper = mountView()
    await flushPromises()

    const chat = useChatStore()
    chat.currentSessionId = 2
    await flushPromises()
    chat.currentSessionId = 3
    await flushPromises()
    expect(wrapper.vm.messages.map((m) => m.content)).toEqual(['会话三消息'])

    d1.resolve(S1)
    await flushPromises()
    expect(wrapper.vm.messages.map((m) => m.content)).toEqual(['会话三消息'])

    wrapper.unmount()
  })

  it('历史消息加载失败时不清空当前已展示的消息', async () => {
    mockGet({
      '/session/1/messages': Promise.resolve(S1),
      '/session/2/messages': handledReject(new Error('网络异常')),
    })

    const wrapper = mountView()
    await flushPromises()
    expect(wrapper.vm.messages.map((m) => m.content)).toEqual(['会话一消息'])

    const chat = useChatStore()
    chat.currentSessionId = 2
    await flushPromises()
    // 加载失败不把本地消息清空
    expect(wrapper.vm.messages.map((m) => m.content)).toEqual(['会话一消息'])

    wrapper.unmount()
  })

  it('迟到的审批响应不挂载到切换后的新会话消息上', async () => {
    const dApprovals = deferred()
    mockGet({
      '/session/1/messages': Promise.resolve(S1),
      '/session/2/messages': Promise.resolve(S2),
      '/approvals': dApprovals.p,
    })

    const wrapper = mountView()
    await flushPromises()

    const chat = useChatStore()
    chat.currentSessionId = 2
    await flushPromises()
    expect(wrapper.vm.messages.map((m) => m.content)).toEqual(['会话二消息'])

    dApprovals.resolve([
      { approvalId: 'ap-1', sessionId: 1, toolName: 'executeReadOnlySql', status: 'PENDING' },
    ])
    await flushPromises()
    // 迟到审批属于会话一，不得挂到会话二消息
    for (const m of wrapper.vm.messages) {
      expect(m.approvals || []).toEqual([])
    }

    wrapper.unmount()
  })

  it('会话 id 置空时清空消息列表', async () => {
    mockGet({ '/session/1/messages': Promise.resolve(S1) })

    const wrapper = mountView()
    await flushPromises()
    expect(wrapper.vm.messages).toHaveLength(1)

    const chat = useChatStore()
    chat.currentSessionId = null
    await flushPromises()
    expect(wrapper.vm.messages).toHaveLength(0)

    wrapper.unmount()
  })

  it('挂载时没有有效会话则调用 createSession 新建会话', async () => {
    const chat = useChatStore()
    chat.sessions = []
    chat.currentSessionId = null
    request.post.mockResolvedValue({ id: 201, title: '新会话' })
    mockGet({ '/session/list': [] })

    const wrapper = mountView()
    await flushPromises()

    expect(request.post).toHaveBeenCalledWith('/session/create', expect.any(Object))
    expect(chat.currentSessionId).toBe(201)

    wrapper.unmount()
  })

  it('同一会话重新加载会刷新消息列表（正向链路不被守卫误拦截）', async () => {
    mockGet({ '/session/1/messages': Promise.resolve(S1) })

    const wrapper = mountView()
    await flushPromises()
    expect(wrapper.vm.messages.map((m) => m.content)).toEqual(['会话一消息'])

    await wrapper.vm.loadMessages(1)
    await flushPromises()
    expect(wrapper.vm.messages.map((m) => m.content)).toEqual(['会话一消息'])

    wrapper.unmount()
  })
})
