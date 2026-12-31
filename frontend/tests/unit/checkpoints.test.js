import { describe, it, expect, beforeEach, vi, afterEach } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { createPinia } from 'pinia'
import ElementPlus from 'element-plus'

vi.mock('../../src/api/request', () => ({
  default: { get: vi.fn(), post: vi.fn() },
  getToken: () => '',
  setToken: vi.fn(),
  clearAuth: vi.fn(),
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
import { ElMessage, ElMessageBox } from 'element-plus'
import CheckpointsView from '../../src/views/checkpoint/CheckpointsView.vue'

const POLL_INTERVAL = 5000

function seedRows() {
  return [
    {
      checkpointKey: 'chk-approved-1',
      sessionId: 11,
      approvalId: 'ap-1',
      toolName: 'queryCityInfo',
      paramsJson: '{"city":"武汉"}',
      state: 'APPROVED_PENDING_RESUME',
      resultText: '',
      decisionNote: '同意',
      lastError: '',
      createdAt: '2026-12-30T09:00:00',
      expireAt: '2026-12-31T09:00:00',
    },
    {
      checkpointKey: 'chk-done-2',
      sessionId: 12,
      approvalId: 'ap-2',
      toolName: 'getWeather',
      paramsJson: '{"city":"北京"}',
      state: 'RESUMED',
      resultText: '晴，北风 2 级',
      decisionNote: '',
      lastError: '',
      createdAt: '2026-12-30T08:00:00',
      expireAt: '',
    },
    {
      checkpointKey: 'chk-rejected-3',
      sessionId: 13,
      approvalId: 'ap-3',
      toolName: 'webSearch',
      paramsJson: '{bad-json',
      state: 'REJECTED',
      resultText: '',
      decisionNote: '拒绝',
      lastError: '',
      createdAt: '2026-12-30T07:00:00',
      expireAt: '',
    },
  ]
}

function mountView() {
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

describe('CheckpointsView 列表加载', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    request.get.mockResolvedValue(seedRows())
  })

  it('挂载后以 state/limit 参数调用 GET /checkpoints', async () => {
    const wrapper = mountView()
    await flushPromises()

    // 页面挂载还会拉取流式续传列表（/checkpoints/streams），这里仅统计 HITL 列表请求
    const hitlCalls = request.get.mock.calls.filter(([u]) => u === '/checkpoints')
    expect(hitlCalls).toHaveLength(1)
    const [url, config] = hitlCalls[0]
    expect(url).toBe('/checkpoints')
    expect(config.params.state).toBeUndefined()
    expect(config.params.limit).toBe(100)

    wrapper.unmount()
  })

  it('仅 APPROVED_PENDING_RESUME 行显示「执行恢复」按钮，RESUMED 行显示「查看结果」', async () => {
    const wrapper = mountView()
    await flushPromises()

    const resumeBtns = buttonsByText(wrapper, '执行恢复')
    expect(resumeBtns).toHaveLength(1)

    const resultBtns = buttonsByText(wrapper, '查看结果')
    expect(resultBtns).toHaveLength(1)
    expect(buttonsByText(wrapper, '查看失败原因')).toHaveLength(0)

    wrapper.unmount()
  })
})

describe('CheckpointsView 恢复执行', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    request.get.mockResolvedValue(seedRows())
    request.post.mockResolvedValue({ state: 'RESUMED', result: '执行完成' })
  })

  it('确认二次确认弹窗后调用正确的 POST 恢复接口并刷新列表', async () => {
    const wrapper = mountView()
    await flushPromises()

    const resumeBtns = buttonsByText(wrapper, '执行恢复')
    await resumeBtns[0].trigger('click')
    await flushPromises()

    expect(ElMessageBox.confirm).toHaveBeenCalledTimes(1)
    expect(request.post).toHaveBeenCalledTimes(1)
    const [postUrl] = request.post.mock.calls[0]
    expect(postUrl).toBe('/checkpoints/chk-approved-1/resume')

    await flushPromises()
    expect(ElMessage.success).toHaveBeenCalledWith('执行完成')
    // 恢复完成后刷新列表（初始加载 + 恢复后刷新）
    expect(request.get.mock.calls.length).toBeGreaterThanOrEqual(2)

    wrapper.unmount()
  })

  it('用户取消二次确认时不发起 POST 请求', async () => {
    ElMessageBox.confirm.mockRejectedValueOnce('cancel')
    const wrapper = mountView()
    await flushPromises()

    const resumeBtns = buttonsByText(wrapper, '执行恢复')
    await resumeBtns[0].trigger('click')
    await flushPromises()

    expect(request.post).not.toHaveBeenCalled()
    expect(ElMessage.success).not.toHaveBeenCalled()

    wrapper.unmount()
  })
})

describe('CheckpointsView 轮询与清理', () => {
  afterEach(() => {
    vi.useRealTimers()
  })

  it('存在非终态记录时按 5 秒轮询；组件卸载后定时器被清除，不再发起请求', async () => {
    vi.useFakeTimers()
    request.get.mockResolvedValue(seedRows())

    const wrapper = mountView()
    await flushPromises()

    const initialCalls = request.get.mock.calls.length
    await vi.advanceTimersByTimeAsync(POLL_INTERVAL)
    expect(request.get.mock.calls.length).toBe(initialCalls + 1)

    wrapper.unmount()
    await vi.advanceTimersByTimeAsync(POLL_INTERVAL * 2)
    expect(request.get.mock.calls.length).toBe(initialCalls + 1)
  })

  it('全部为终态记录时不启动轮询', async () => {
    vi.useFakeTimers()
    request.get.mockResolvedValue([
      { ...seedRows()[1], state: 'RESUMED' },
      { ...seedRows()[2], state: 'EXPIRED' },
    ])

    const wrapper = mountView()
    await flushPromises()

    const initialCalls = request.get.mock.calls.length
    await vi.advanceTimersByTimeAsync(POLL_INTERVAL * 2)
    expect(request.get.mock.calls.length).toBe(initialCalls)

    wrapper.unmount()
  })
})
