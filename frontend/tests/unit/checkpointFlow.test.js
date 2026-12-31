import { describe, it, expect, beforeEach, vi, afterEach } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { nextTick } from 'vue'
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
import CheckpointsView from '../../src/views/checkpoint/CheckpointsView.vue'

// jsdom 无 ResizeObserver，补一个空实现，避免 el-table 布局观察器异常导致 body 延迟渲染
if (typeof global.ResizeObserver === 'undefined') {
  global.ResizeObserver = class {
    observe() {}
    unobserve() {}
    disconnect() {}
  }
}

const POLL_INTERVAL = 5000

beforeEach(() => {
  vi.clearAllMocks()
  request.get.mockResolvedValue(seedRows())
})

function seedRows() {
  return [
    {
      checkpointKey: 'chk-approved-1',
      sessionId: 11,
      approvalId: 'ap-1',
      toolName: 'queryCityInfo',
      paramsJson: '{"city":"武汉","meta":{"a":1}}',
      state: 'APPROVED_PENDING_RESUME',
      resultText: '',
      decisionNote: '同意',
      lastError: '',
      createdAt: [2026, 12, 30, 9, 0],
      expireAt: '2026-12-31T09:00:00',
    },
    {
      checkpointKey: 'chk-failed-2',
      sessionId: 12,
      approvalId: 'ap-2',
      toolName: 'getWeather',
      paramsJson: '{"city":"北京"}',
      state: 'RESUME_FAILED',
      resultText: '',
      decisionNote: '',
      lastError: '工具执行超时',
      createdAt: '2026-12-30 08:05:09',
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

/** el-table body 在 jsdom 下可能延后一个渲染周期，轮询等待目标按钮出现。 */
async function findButton(wrapper, text, retries = 4) {
  for (let i = 0; i < retries; i++) {
    const btn = buttonsByText(wrapper, text)[0]
    if (btn) return btn
    await new Promise((r) => setTimeout(r, 20))
  }
  return buttonsByText(wrapper, text)[0]
}

async function mountAndFlush() {
  const wrapper = mountView()
  await flushPromises()
  await nextTick()
  return wrapper
}

describe('CheckpointsView 筛选与时间渲染', () => {
  it('切换状态筛选后，列表请求携带对应 state 参数', async () => {
    const wrapper = await mountAndFlush()

    const select = wrapper.findComponent({ name: 'ElSelect' })
    expect(select.exists()).toBe(true)
    await select.vm.$emit('update:modelValue', 'RESUMED')
    await flushPromises()
    await nextTick()

    const lastGet = request.get.mock.calls[request.get.mock.calls.length - 1]
    expect(lastGet[0]).toBe('/checkpoints')
    expect(lastGet[1].params.state).toBe('RESUMED')
    expect(lastGet[1].params.limit).toBe(100)

    wrapper.unmount()
  })

  it('数组格式与空格分隔时间都渲染为统一可读时间', async () => {
    const wrapper = await mountAndFlush()

    const text = wrapper.text()
    expect(text).toContain('2026-12-30 09:00:00')
    expect(text).toContain('2026-12-30 08:05:09')

    wrapper.unmount()
  })

  it('RESUME_FAILED 行展示「查看失败原因」入口', async () => {
    const wrapper = await mountAndFlush()

    expect(buttonsByText(wrapper, '查看失败原因')).toHaveLength(1)
    expect(buttonsByText(wrapper, '查看结果')).toHaveLength(0)

    wrapper.unmount()
  })
})

describe('CheckpointsView 恢复失败的 loading 复位', () => {
  afterEach(() => {
    vi.useRealTimers()
  })

  it('POST 恢复失败后 resumingKey 复位，按钮不卡在 loading，且不刷新列表', async () => {
    request.post.mockRejectedValue(new Error('boom'))
    const wrapper = await mountAndFlush()

    const resumeBtn = await findButton(wrapper, '执行恢复')
    expect(resumeBtn).toBeTruthy()
    await resumeBtn.trigger('click')
    await flushPromises()

    expect(request.post).toHaveBeenCalledTimes(1)
    expect(resumeBtn.classes('is-loading')).toBe(false)
    // 失败后不触发 HITL 列表刷新（挂载时另有 1 次 /checkpoints/streams 请求）
    const hitlCalls = request.get.mock.calls.filter(([u]) => u === '/checkpoints')
    expect(hitlCalls).toHaveLength(1)

    wrapper.unmount()
  })

  it('POST 成功后按钮解除 loading 并刷新列表', async () => {
    request.post.mockResolvedValue({ state: 'RESUMED', result: 'done' })
    const wrapper = await mountAndFlush()

    const resumeBtn = await findButton(wrapper, '执行恢复')
    await resumeBtn.trigger('click')
    await flushPromises()

    expect(resumeBtn.classes('is-loading')).toBe(false)
    expect(request.get.mock.calls.length).toBeGreaterThanOrEqual(2)

    wrapper.unmount()
  })
})

describe('CheckpointsView 轮询停止条件复核', () => {
  afterEach(() => {
    vi.useRealTimers()
  })

  it('列表变为全终态后停止轮询，不再发起请求', async () => {
    vi.useFakeTimers()
    request.get.mockResolvedValue(seedRows())

    const wrapper = await mountAndFlush()

    // 存在非终态记录，首个轮询周期应再请求一次
    const baseline = request.get.mock.calls.length
    await vi.advanceTimersByTimeAsync(POLL_INTERVAL)
    expect(request.get.mock.calls.length).toBe(baseline + 1)

    // 后续返回全终态记录，本轮询带回终态列表后定时器应被停止
    request.get.mockResolvedValue(seedRows().map((r) => ({ ...r, state: 'RESUMED' })))
    await vi.advanceTimersByTimeAsync(POLL_INTERVAL)
    const settled = request.get.mock.calls.length

    await vi.advanceTimersByTimeAsync(POLL_INTERVAL * 2)
    expect(request.get.mock.calls.length).toBe(settled)

    wrapper.unmount()
  })
})
