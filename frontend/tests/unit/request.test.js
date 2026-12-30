import { describe, it, expect, beforeEach, vi } from 'vitest'

vi.mock('element-plus', () => ({
  ElMessage: { error: vi.fn(), success: vi.fn(), warning: vi.fn() },
}))

import request, { getToken, loginRedirectUrl } from '../../src/api/request.js'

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
  request.defaults.adapter = async () => {
    const e = new Error(data?.message || '网络异常')
    e.response = { status, data: data || {} }
    throw e
  }
}

function setLocationMock(pathname, search = '') {
  const loc = { pathname, search, href: '' }
  Object.defineProperty(window, 'location', { value: loc, configurable: true, writable: true })
  return loc
}

describe('loginRedirectUrl 安全回跳', () => {
  it('非登录页携带编码后的 redirect', () => {
    setLocationMock('/knowledge', '?a=1')
    expect(loginRedirectUrl()).toBe('/login?redirect=%2Fknowledge%3Fa%3D1')
  })

  it('已在登录页不携带 redirect，防止循环', () => {
    setLocationMock('/login')
    expect(loginRedirectUrl()).toBe('/login')
  })
})

describe('axios 响应拦截器', () => {
  beforeEach(() => {
    localStorage.clear()
  })

  it('业务码 200 直接返回 data', async () => {
    mockSuccessAdapter({ code: 200, data: { ok: true } })
    const data = await request.get('/agents')
    expect(data).toEqual({ ok: true })
  })

  it('业务码 409 reject 且携带 message，不清理登录态', async () => {
    localStorage.setItem(TOKEN_KEY, 'keep-token')
    localStorage.setItem(USER_KEY, JSON.stringify({ id: 1 }))
    mockSuccessAdapter({ code: 409, message: '资源冲突' })
    await expect(request.get('/agents/1')).rejects.toThrow('资源冲突')
    expect(getToken()).toBe('keep-token')
    expect(localStorage.getItem(USER_KEY)).not.toBeNull()
  })

  it('业务码 401 清理 token/user 并跳转登录页（带安全 redirect）', async () => {
    localStorage.setItem(TOKEN_KEY, 'expired-token')
    localStorage.setItem(USER_KEY, JSON.stringify({ id: 1, username: 'admin' }))
    const loc = setLocationMock('/chat', '')
    mockSuccessAdapter({ code: 401, message: '未登录' })
    await expect(request.get('/session/list')).rejects.toThrow('未登录')
    expect(getToken()).toBe('')
    expect(localStorage.getItem(USER_KEY)).toBeNull()
    expect(loc.href).toMatch(/^\/login\?redirect=/)
    expect(decodeURIComponent(loc.href)).toContain('/chat')
  })

  it('HTTP 401 同样清理登录态并 reject', async () => {
    localStorage.setItem(TOKEN_KEY, 'expired-token')
    localStorage.setItem(USER_KEY, JSON.stringify({ id: 1 }))
    const loc = setLocationMock('/eval', '')
    mockErrorAdapter(401, { message: 'token 已过期' })
    await expect(request.get('/providers')).rejects.toThrow('token 已过期')
    expect(getToken()).toBe('')
    expect(localStorage.getItem(USER_KEY)).toBeNull()
    expect(loc.href).toMatch(/^\/login\?redirect=/)
  })

  it('HTTP 500 不清理登录态', async () => {
    localStorage.setItem(TOKEN_KEY, 'keep-token')
    mockErrorAdapter(500, { message: '服务异常' })
    await expect(request.get('/providers')).rejects.toThrow('服务异常')
    expect(getToken()).toBe('keep-token')
  })
})
