import { describe, it, expect, beforeEach, vi } from 'vitest'

vi.mock('element-plus', () => ({
  ElMessage: { error: vi.fn(), success: vi.fn(), warning: vi.fn() },
}))

import request, { getToken, clearAuth } from '../../src/api/request.js'

const TOKEN_KEY = 'agent_platform_token'
const USER_KEY = 'agent_platform_user'

function mockSuccessAdapter(payload) {
  request.defaults.adapter = async (config) => ({
    data: payload,
    status: 200,
    statusText: 'OK',
    headers: {},
    config,
  })
}

function mockErrorAdapter(status, data) {
  request.defaults.adapter = async (config) => {
    const e = new Error(data?.message || '网络异常')
    e.response = { status, data: data || {} }
    e.config = config
    throw e
  }
}

function setLocationMock(pathname, search = '') {
  const loc = { pathname, search }
  let href = ''
  let redirectCount = 0
  Object.defineProperty(loc, 'href', {
    get: () => href,
    set: (v) => {
      redirectCount += 1
      href = v
    },
    configurable: true,
  })
  Object.defineProperty(loc, 'redirectCount', {
    get: () => redirectCount,
    configurable: true,
  })
  Object.defineProperty(window, 'location', { value: loc, configurable: true, writable: true })
  return loc
}

describe('凭证校验接口 401 不误判会话过期', () => {
  beforeEach(() => {
    localStorage.clear()
  })

  it('登录接口 HTTP 401：不清缓存、不跳转，只 reject 后端错误消息', async () => {
    localStorage.setItem(TOKEN_KEY, 'stale-token')
    localStorage.setItem(USER_KEY, JSON.stringify({ id: 1, username: 'admin' }))
    const loc = setLocationMock('/login')
    mockErrorAdapter(401, { message: '用户名或密码错误' })

    await expect(request.post('/auth/login', { username: 'admin', password: 'wrong' }))
      .rejects.toThrow('用户名或密码错误')

    // 现有登录态与表单不被清空
    expect(getToken()).toBe('stale-token')
    expect(localStorage.getItem(USER_KEY)).not.toBeNull()
    // 不触发跳转
    expect(loc.href).toBe('')
    expect(loc.redirectCount).toBe(0)
  })

  it('注册接口业务码 401：同样不清理、不跳转', async () => {
    localStorage.setItem(TOKEN_KEY, 'stale-token')
    localStorage.setItem(USER_KEY, JSON.stringify({ id: 1 }))
    const loc = setLocationMock('/login')
    mockSuccessAdapter({ code: 401, message: '注册凭证校验失败' })

    await expect(request.post('/auth/register', { username: 'a', password: 'b' }))
      .rejects.toThrow('注册凭证校验失败')

    expect(getToken()).toBe('stale-token')
    expect(localStorage.getItem(USER_KEY)).not.toBeNull()
    expect(loc.href).toBe('')
  })
})

describe('非登录接口 401 并发去重', () => {
  beforeEach(() => {
    localStorage.clear()
  })

  it('并发 3 个过期请求：只跳转一次，全部 reject，用户缓存键一并清空', async () => {
    localStorage.setItem(TOKEN_KEY, 'expired-token')
    localStorage.setItem(USER_KEY, JSON.stringify({ id: 1, username: 'admin' }))
    // 额外的用户级缓存键（前缀约定），登出/401 时应一并清理
    localStorage.setItem('agent_platform_ui_pref', JSON.stringify({ theme: 'dark' }))
    const loc = setLocationMock('/chat')
    mockErrorAdapter(401, { message: 'token 已过期' })

    const settled = await Promise.allSettled([
      request.get('/agents'),
      request.get('/session/list'),
      request.get('/providers'),
    ])

    // 三个请求都被拒绝，未走成功分支
    expect(settled.every((s) => s.status === 'rejected')).toBe(true)
    expect(settled[0].reason.message).toBe('token 已过期')

    // 登录态与全部前缀缓存键清空
    expect(getToken()).toBe('')
    expect(localStorage.getItem(USER_KEY)).toBeNull()
    expect(localStorage.getItem('agent_platform_ui_pref')).toBeNull()

    // 跳转只发生一次，避免跳转风暴
    expect(loc.redirectCount).toBe(1)
    expect(loc.href).toMatch(/^\/login\?redirect=/)
    expect(decodeURIComponent(loc.href)).toContain('/chat')
  })

  it('登录失败 401 不污染后续真正的会话过期跳转', async () => {
    localStorage.setItem(TOKEN_KEY, 'expired-token')
    localStorage.setItem(USER_KEY, JSON.stringify({ id: 1 }))
    const loc = setLocationMock('/chat')

    // 先在登录页提交错误密码（401 被跳过，不应跳转/清缓存）
    mockErrorAdapter(401, { message: '密码错误' })
    await expect(request.post('/auth/login', { username: 'admin', password: 'x' }))
      .rejects.toThrow('密码错误')
    expect(loc.redirectCount).toBe(0)
    expect(getToken()).toBe('expired-token')

    // 随后其它接口携带过期 token 收到 401：仍应正常触发一次登出跳转
    mockErrorAdapter(401, { message: 'token 已过期' })
    await expect(request.get('/agents')).rejects.toThrow('token 已过期')
    expect(loc.redirectCount).toBe(1)
    expect(loc.href).toMatch(/^\/login\?redirect=/)
  })
})

describe('clearAuth 缓存键清理', () => {
  it('按前缀清理全部用户级缓存键，保留无关键', () => {
    localStorage.setItem(TOKEN_KEY, 't')
    localStorage.setItem(USER_KEY, JSON.stringify({ id: 1 }))
    localStorage.setItem('agent_platform_kb_selection', 'kb-9')
    localStorage.setItem('other_key', 'keep-me')

    clearAuth()

    expect(localStorage.getItem(TOKEN_KEY)).toBeNull()
    expect(localStorage.getItem(USER_KEY)).toBeNull()
    expect(localStorage.getItem('agent_platform_kb_selection')).toBeNull()
    expect(localStorage.getItem('other_key')).toBe('keep-me')
  })
})
