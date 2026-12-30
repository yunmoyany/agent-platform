import { describe, it, expect, beforeEach, vi, afterEach } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { createPinia } from 'pinia'
import ElementPlus from 'element-plus'

vi.mock('../../src/api/request', () => ({
  default: { get: vi.fn(), post: vi.fn(), put: vi.fn(), delete: vi.fn() },
  getToken: () => '',
  setToken: vi.fn(),
  clearAuth: vi.fn(),
}))

vi.mock('../../src/api/sandbox', () => ({
  fetchSandboxStatus: vi.fn(),
  runSandboxCode: vi.fn(),
}))

vi.mock('element-plus', async () => {
  const actual = await vi.importActual('element-plus')
  return {
    ...actual,
    ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
    ElMessageBox: { confirm: vi.fn().mockResolvedValue('confirm') },
  }
})

import request from '../../src/api/request.js'
import { fetchSandboxStatus, runSandboxCode } from '../../src/api/sandbox.js'
import CheckpointsView from '../../src/views/checkpoint/CheckpointsView.vue'
import SandboxView from '../../src/views/sandbox/SandboxView.vue'

if (typeof global.ResizeObserver === 'undefined') {
  global.ResizeObserver = class {
    observe() {}
    unobserve() {}
    disconnect() {}
  }
}

const POLL_INTERVAL = 5000

function deferred() {
  let resolve
  let reject
  const p = new Promise((res, rej) => {
    resolve = res
    reject = rej
  })
  return { p, resolve, reject }
}

function seedRows(overrides = {}) {
  return [
    {
      checkpointKey: 'chk-approved-1',
      sessionId: 11,
      toolName: 'queryCityInfo',
      paramsJson: '{"city":"武汉"}',
      state: 'APPROVED_PENDING_RESUME',
      resultText: '',
      decisionNote: '',
      lastError: '',
      createdAt: '2026-12-30T09:00:00',
      expireAt: '2026-12-31T09:00:00',
      ...overrides,
    },
  ]
}

function mountCheckpoints() {
  return mount(CheckpointsView, {
    global: {
      plugins: [createPinia(), ElementPlus],
      stubs: { Refresh: true, WarningFilled: true },
    },
  })
}

function buttonsByText(wrapper, text) {
  return wrapper.findAll('button').filter((b) => b.text().includes(text))
}

describe('SandboxView 输出安全与执行防重入', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    fetchSandboxStatus.mockResolvedValue({
      enabled: true,
      dockerAvailable: true,
      language: 'python',
      maxCodeChars: 4000,
      maxTimeoutSeconds: 30,
      maxConcurrentContainers: 4,
      rateLimitPerMinute: 10,
    })
  })

  it('恶意 stdout 作为纯文本展示，不生成 script / 注入元素', async () => {
    const xss = '<script>window.__xss=1</script><img src=x onerror=alert(1)>'
    runSandboxCode.mockResolvedValue({
      status: 'COMPLETED', exitCode: 0, stdout: xss, stderr: '',
      stdoutTruncated: false, stderrTruncated: false, durationMs: 12, message: '',
    })
    const wrapper = mount(SandboxView, {
      global: { plugins: [createPinia(), ElementPlus], stubs: { Tools: true, VideoPlay: true } },
    })
    await flushPromises()

    await buttonsByText(wrapper, '运行代码')[0].trigger('click')
    await flushPromises()

    expect(wrapper.find('script').exists()).toBe(false)
    expect(wrapper.html()).not.toMatch(/<script/i)
    expect(wrapper.findAll('pre')[0].text()).toContain('onerror=alert(1)')
    wrapper.unmount()
  })

  it('执行请求飞行中重复触发 handleRun，runSandboxCode 仅调用一次', async () => {
    const d = deferred()
    runSandboxCode.mockReturnValue(d.p)
    const wrapper = mount(SandboxView, {
      global: { plugins: [createPinia(), ElementPlus], stubs: { Tools: true, VideoPlay: true } },
    })
    await flushPromises()

    const p1 = wrapper.vm.handleRun()
    const p2 = wrapper.vm.handleRun()
    expect(runSandboxCode).toHaveBeenCalledTimes(1)

    d.resolve({ status: 'COMPLETED', exitCode: 0, stdout: 'ok', stderr: '', stdoutTruncated: false, stderrTruncated: false, durationMs: 5, message: '' })
    await Promise.all([p1, p2])
    await flushPromises()
    expect(wrapper.vm.running).toBe(false)
    wrapper.unmount()
  })
})

describe('CheckpointsView 恢复防重入 / 筛选竞态 / 卸载清理', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    request.get.mockResolvedValue(seedRows())
    request.post.mockResolvedValue({ state: 'RESUMED', result: 'done' })
  })

  afterEach(() => {
    vi.useRealTimers()
  })

  it('恢复请求飞行中重复点击「执行恢复」，POST 仅发起一次', async () => {
    const d = deferred()
    request.post.mockReturnValue(d.p)
    const wrapper = mountCheckpoints()
    await flushPromises()

    const btn = buttonsByText(wrapper, '执行恢复')[0]
    await btn.trigger('click')
    // 等待确认弹窗通过、resumingKey 置位
    await flushPromises()
    await btn.trigger('click')
    await flushPromises()

    expect(request.post).toHaveBeenCalledTimes(1)
    d.resolve({ state: 'RESUMED', result: 'done' })
    await flushPromises()
    expect(wrapper.vm.resumingKey).toBeNull()
    wrapper.unmount()
  })

  it('切换筛选条件后，旧筛选的慢响应不得覆盖新筛选列表（seq 值守卫）', async () => {
    const listA = deferred()
    const listB = deferred()
    let call = 0
    request.get.mockImplementation((url) => {
      if (url !== '/checkpoints') return Promise.resolve([])
      call += 1
      return call === 1 ? listA.p : listB.p
    })

    const wrapper = mountCheckpoints()
    await flushPromises()

    // 切换到 RESUMED 筛选，触发第二次列表请求
    wrapper.vm.activeState = 'RESUMED'
    await flushPromises()

    const staleRows = seedRows({ checkpointKey: 'stale-old', state: 'WAITING_APPROVAL' })
    const freshRows = seedRows({ checkpointKey: 'fresh-new', state: 'RESUMED' })
    listA.resolve(staleRows)
    await flushPromises()
    listB.resolve(freshRows)
    await flushPromises()

    expect(wrapper.vm.rows.map((r) => r.checkpointKey)).toEqual(['fresh-new'])
    wrapper.unmount()
  })

  it('组件卸载后在途列表响应不回写状态，也不抛未捕获异常', async () => {
    const d = deferred()
    request.get.mockReturnValue(d.p)
    const wrapper = mountCheckpoints()
    await flushPromises()
    wrapper.unmount()

    d.resolve(seedRows({ checkpointKey: 'late' }))
    await flushPromises()
    // 卸载后无回写、无异常即可
    expect(wrapper.vm.rows).toEqual([])
  })

  it('恢复 POST 路径对 checkpointKey 做 URL 编码（保留空格 / 斜杠 / 问号）', async () => {
    request.get.mockResolvedValue(
      seedRows({ checkpointKey: 'key/space?x=y' })
    )
    const wrapper = mountCheckpoints()
    await flushPromises()

    const btn = buttonsByText(wrapper, '执行恢复')[0]
    await btn.trigger('click')
    await flushPromises()

    const [postUrl] = request.post.mock.calls[0]
    expect(postUrl).toBe('/checkpoints/key%2Fspace%3Fx%3Dy/resume')
    wrapper.unmount()
  })

  it('恢复失败后 resumingKey 复位，按钮不卡在 loading', async () => {
    request.post.mockRejectedValue(new Error('boom'))
    const wrapper = mountCheckpoints()
    await flushPromises()

    const btn = buttonsByText(wrapper, '执行恢复')[0]
    await btn.trigger('click')
    await flushPromises()

    expect(request.post).toHaveBeenCalledTimes(1)
    expect(wrapper.vm.resumingKey).toBeNull()
    expect(btn.classes('is-loading')).toBe(false)
    wrapper.unmount()
  })
})
