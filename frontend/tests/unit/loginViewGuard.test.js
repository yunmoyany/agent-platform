import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import ElementPlus from 'element-plus'

const routerSpy = { push: vi.fn(), replace: vi.fn() }
const route = { query: {} }

vi.mock('../../src/api/request', () => ({
  default: { get: vi.fn(), post: vi.fn(), put: vi.fn(), delete: vi.fn() },
  getToken: () => localStorage.getItem('agent_platform_token') || '',
  setToken: vi.fn(),
  clearAuth: vi.fn(),
}))

vi.mock('element-plus', async () => {
  const actual = await vi.importActual('element-plus')
  return {
    ...actual,
    ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
  }
})

vi.mock('vue-router', () => ({
  useRoute: () => route,
  useRouter: () => routerSpy,
}))

import request from '../../src/api/request.js'
import LoginView from '../../src/views/login/LoginView.vue'

function deferred() {
  let resolve
  let reject
  const p = new Promise((res, rej) => {
    resolve = res
    reject = rej
  })
  return { p, resolve, reject }
}

function mountView() {
  const pinia = createPinia()
  setActivePinia(pinia)
  return mount(LoginView, {
    global: { plugins: [pinia, ElementPlus] },
  })
}

function fill(wrapper, username = 'admin', password = 'admin123') {
  wrapper.vm.form.username = username
  wrapper.vm.form.password = password
}

describe('LoginView 登录回跳安全与重复提交守卫', () => {
  beforeEach(() => {
    localStorage.clear()
    vi.clearAllMocks()
    route.query = {}
  })

  it('合法内部 redirect 原样回跳到目标路径', async () => {
    route.query = { redirect: '/knowledge?a=1' }
    request.post.mockResolvedValue({ token: 't-1', user: { id: 1, username: 'admin' } })
    const wrapper = mountView()
    fill(wrapper)

    await wrapper.vm.submit()
    await flushPromises()

    expect(routerSpy.replace).toHaveBeenCalledWith('/knowledge?a=1')
    wrapper.unmount()
  })

  it('协议相对地址 //evil.com 被净化，回退到 /chat', async () => {
    route.query = { redirect: '//evil.com/phish' }
    request.post.mockResolvedValue({ token: 't-1', user: { id: 1 } })
    const wrapper = mountView()
    fill(wrapper)

    await wrapper.vm.submit()
    await flushPromises()

    expect(routerSpy.replace).toHaveBeenCalledWith('/chat')
    wrapper.unmount()
  })

  it('绝对外部 URL https://evil.com 被净化，回退到 /chat', async () => {
    route.query = { redirect: 'https://evil.com/phish' }
    request.post.mockResolvedValue({ token: 't-1', user: { id: 1 } })
    const wrapper = mountView()
    fill(wrapper)

    await wrapper.vm.submit()
    await flushPromises()

    expect(routerSpy.replace).toHaveBeenCalledWith('/chat')
    wrapper.unmount()
  })

  it('javascript: 协议 payload 被净化，回退到 /chat', async () => {
    route.query = { redirect: 'javascript:alert(1)' }
    request.post.mockResolvedValue({ token: 't-1', user: { id: 1 } })
    const wrapper = mountView()
    fill(wrapper)

    await wrapper.vm.submit()
    await flushPromises()

    expect(routerSpy.replace).toHaveBeenCalledWith('/chat')
    wrapper.unmount()
  })

  it('redirect 为数组且首项非法时回退到默认首页', async () => {
    route.query = { redirect: ['//evil.com', '/chat'] }
    request.post.mockResolvedValue({ token: 't-1', user: { id: 1 } })
    const wrapper = mountView()
    fill(wrapper)

    await wrapper.vm.submit()
    await flushPromises()

    expect(routerSpy.replace).toHaveBeenCalledWith('/chat')
    wrapper.unmount()
  })

  it('请求飞行中重复触发 submit 不会产生并发登录（防重入锁）', async () => {
    const d = deferred()
    request.post.mockReturnValue(d.p)
    const wrapper = mountView()
    fill(wrapper)

    const p1 = wrapper.vm.submit()
    const p2 = wrapper.vm.submit()
    // 第二次同步进入即被 loading 守卫拦截，登录请求只发出一次
    expect(request.post).toHaveBeenCalledTimes(1)

    d.resolve({ token: 't-1', user: { id: 1 } })
    await Promise.all([p1, p2])
    await flushPromises()

    expect(wrapper.vm.loading).toBe(false)
    wrapper.unmount()
  })

  it('登录失败后 loading 必然复位，不卡在提交态', async () => {
    request.post.mockRejectedValue(new Error('用户名或密码错误'))
    const wrapper = mountView()
    fill(wrapper)

    await expect(wrapper.vm.submit()).rejects.toThrow('用户名或密码错误')
    await flushPromises()

    expect(wrapper.vm.loading).toBe(false)
    expect(request.post).toHaveBeenCalledTimes(1)
    wrapper.unmount()
  })

  it('用户名或密码为空时不发起登录请求', async () => {
    const wrapper = mountView()
    wrapper.vm.form.username = ''
    wrapper.vm.form.password = ''

    await wrapper.vm.submit()
    await flushPromises()

    expect(request.post).not.toHaveBeenCalled()
    expect(wrapper.vm.loading).toBe(false)
    wrapper.unmount()
  })
})
