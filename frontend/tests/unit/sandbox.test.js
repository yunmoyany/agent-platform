import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { createPinia } from 'pinia'
import ElementPlus from 'element-plus'

vi.mock('../../src/api/sandbox', () => ({
  fetchSandboxStatus: vi.fn(),
  runSandboxCode: vi.fn(),
}))

vi.mock('element-plus', async () => {
  const actual = await vi.importActual('element-plus')
  return {
    ...actual,
    ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
  }
})

import { fetchSandboxStatus, runSandboxCode } from '../../src/api/sandbox.js'
import { ElMessage } from 'element-plus'
import SandboxView from '../../src/views/sandbox/SandboxView.vue'

const STATUS = {
  enabled: true,
  dockerAvailable: true,
  language: 'python',
  maxCodeChars: 4000,
  maxTimeoutSeconds: 30,
  maxConcurrentContainers: 4,
  rateLimitPerMinute: 10,
}

function completedResult(overrides = {}) {
  return {
    success: true,
    status: 'COMPLETED',
    exitCode: 0,
    stdout: '2',
    stderr: '',
    stdoutTruncated: false,
    stderrTruncated: false,
    durationMs: 12,
    message: '',
    ...overrides,
  }
}

function mountView() {
  return mount(SandboxView, {
    global: {
      plugins: [createPinia(), ElementPlus],
      stubs: { Tools: true, VideoPlay: true },
    },
  })
}

function buttonsByText(wrapper, text) {
  return wrapper.findAll('button').filter((b) => b.text().includes(text))
}

describe('SandboxView 状态展示', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  it('enabled=false 时展示默认关闭提示，运行按钮禁用，且不调用运行接口', async () => {
    fetchSandboxStatus.mockResolvedValue({ ...STATUS, enabled: false })
    const wrapper = mountView()
    await flushPromises()

    expect(wrapper.text()).toContain('沙箱默认关闭')
    const runBtn = buttonsByText(wrapper, '运行代码')[0]
    expect(runBtn.attributes('disabled')).toBeDefined()
    expect(runSandboxCode).not.toHaveBeenCalled()

    wrapper.unmount()
  })

  it('dockerAvailable=false 时展示 Docker 不可用提示并禁用运行', async () => {
    fetchSandboxStatus.mockResolvedValue({ ...STATUS, dockerAvailable: false })
    const wrapper = mountView()
    await flushPromises()

    expect(wrapper.text()).toContain('Docker 守护进程不可用')
    const runBtn = buttonsByText(wrapper, '运行代码')[0]
    expect(runBtn.attributes('disabled')).toBeDefined()
    expect(runSandboxCode).not.toHaveBeenCalled()

    wrapper.unmount()
  })
})

describe('SandboxView 提交运行', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    fetchSandboxStatus.mockResolvedValue(STATUS)
  })

  it('enabled=true 且 Docker 可用时调用 run，提交体只含 language/code/timeoutSeconds，无 userId', async () => {
    runSandboxCode.mockResolvedValue(completedResult())
    const wrapper = mountView()
    await flushPromises()

    const runBtn = buttonsByText(wrapper, '运行代码')[0]
    await runBtn.trigger('click')
    await flushPromises()

    expect(runSandboxCode).toHaveBeenCalledTimes(1)
    const [payload] = runSandboxCode.mock.calls[0]
    expect(Object.keys(payload).sort()).toEqual(['code', 'language', 'timeoutSeconds'])
    expect(payload).not.toHaveProperty('userId')
    expect(payload.language).toBe('python')
    expect(payload.code).toBe('print(1+1)')
    expect(payload.timeoutSeconds).toBe(10)

    wrapper.unmount()
  })

  it('COMPLETED 结果正确渲染 stdout、退出码与耗时', async () => {
    runSandboxCode.mockResolvedValue(completedResult({ stdout: '2', exitCode: 0, durationMs: 12 }))
    const wrapper = mountView()
    await flushPromises()

    await buttonsByText(wrapper, '运行代码')[0].trigger('click')
    await flushPromises()

    expect(wrapper.text()).toContain('退出码：0')
    expect(wrapper.text()).toContain('耗时：12 ms')
    expect(wrapper.findAll('pre')[0].text()).toContain('2')

    wrapper.unmount()
  })

  it('XSS：恶意 stdout 作为纯文本展示，不生成 script / 注入元素', async () => {
    const xss = '<script>window.__xss=1</script><img src=x onerror=alert(1)>'
    runSandboxCode.mockResolvedValue(completedResult({ stdout: xss }))
    const wrapper = mountView()
    await flushPromises()

    await buttonsByText(wrapper, '运行代码')[0].trigger('click')
    await flushPromises()

    expect(wrapper.find('script').exists()).toBe(false)
    expect(wrapper.html()).not.toMatch(/<script/i)
    const stdoutPre = wrapper.findAll('pre')[0]
    expect(stdoutPre.text()).toContain('window.__xss=1')
    expect(stdoutPre.text()).toContain('onerror=alert(1)')

    wrapper.unmount()
  })

  it('TIMEOUT 结果展示 warning 标签与 stderr', async () => {
    runSandboxCode.mockResolvedValue(
      completedResult({ status: 'TIMEOUT', exitCode: null, stderr: 'killed after timeout', stdout: '' })
    )
    const wrapper = mountView()
    await flushPromises()

    await buttonsByText(wrapper, '运行代码')[0].trigger('click')
    await flushPromises()

    const tag = wrapper.find('.result-head .el-tag')
    expect(tag.classes()).toContain('el-tag--warning')
    expect(wrapper.text()).toContain('执行超时')
    expect(wrapper.findAll('pre')[1].text()).toContain('killed after timeout')

    wrapper.unmount()
  })

  it('FAILED 结果展示 danger 标签与 stderr', async () => {
    runSandboxCode.mockResolvedValue(
      completedResult({ status: 'FAILED', exitCode: 1, stderr: 'ZeroDivisionError: division by zero', stdout: '' })
    )
    const wrapper = mountView()
    await flushPromises()

    await buttonsByText(wrapper, '运行代码')[0].trigger('click')
    await flushPromises()

    const tag = wrapper.find('.result-head .el-tag')
    expect(tag.classes()).toContain('el-tag--danger')
    expect(wrapper.text()).toContain('执行失败')
    expect(wrapper.findAll('pre')[1].text()).toContain('ZeroDivisionError')

    wrapper.unmount()
  })

  it('stdoutTruncated=true 时展示输出截断提示', async () => {
    runSandboxCode.mockResolvedValue(completedResult({ stdoutTruncated: true, stdout: '...' }))
    const wrapper = mountView()
    await flushPromises()

    await buttonsByText(wrapper, '运行代码')[0].trigger('click')
    await flushPromises()

    expect(wrapper.text()).toContain('输出已截断')

    wrapper.unmount()
  })
})

describe('SandboxView 客户端校验与错误处理', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    fetchSandboxStatus.mockResolvedValue(STATUS)
  })

  it('代码为空时不调用 run 接口并给出提示', async () => {
    const wrapper = mountView()
    await flushPromises()
    wrapper.vm.code = ''
    await wrapper.vm.handleRun()
    await flushPromises()

    expect(runSandboxCode).not.toHaveBeenCalled()
    expect(ElMessage.warning).toHaveBeenCalledWith(expect.stringContaining('代码不能为空'))

    wrapper.unmount()
  })

  it('代码超过 maxCodeChars 时不调用 run 接口并给出长度提示', async () => {
    const wrapper = mountView()
    await flushPromises()
    wrapper.vm.code = 'x'.repeat(STATUS.maxCodeChars + 1)
    await wrapper.vm.handleRun()
    await flushPromises()

    expect(runSandboxCode).not.toHaveBeenCalled()
    expect(ElMessage.warning).toHaveBeenCalledWith(expect.stringContaining('代码长度不能超过'))

    wrapper.unmount()
  })

  it('超时时间超出合法范围时不调用 run 接口并给出提示', async () => {
    const wrapper = mountView()
    await flushPromises()
    wrapper.vm.timeoutSeconds = 999
    await wrapper.vm.handleRun()
    await flushPromises()

    expect(runSandboxCode).not.toHaveBeenCalled()
    expect(ElMessage.warning).toHaveBeenCalledWith(expect.stringContaining('超时时间'))

    wrapper.unmount()
  })

  it('429 限流 reject 被 catch 处理，展示限流提示且不抛出未捕获异常', async () => {
    runSandboxCode.mockRejectedValue(new Error('请求过于频繁或并发已满，请稍后再试'))
    const wrapper = mountView()
    await flushPromises()

    await buttonsByText(wrapper, '运行代码')[0].trigger('click')
    await flushPromises()

    expect(runSandboxCode).toHaveBeenCalledTimes(1)
    // 本地错误条展示限流提示；全局 toast 由 request 拦截器在真实链路统一弹出
    expect(wrapper.text()).toContain('请求过于频繁')
    expect(wrapper.find('.error-alert').exists()).toBe(true)

    wrapper.unmount()
  })
})
