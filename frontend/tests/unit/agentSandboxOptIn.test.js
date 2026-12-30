import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { createPinia } from 'pinia'
import ElementPlus from 'element-plus'

vi.mock('../../src/api/request', () => ({
  default: { get: vi.fn(), post: vi.fn(), put: vi.fn(), delete: vi.fn() },
}))

vi.mock('element-plus', async () => {
  const actual = await vi.importActual('element-plus')
  return {
    ...actual,
    ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
    ElMessageBox: { confirm: vi.fn().mockResolvedValue('confirm') },
  }
})

vi.mock('vue-router', () => ({
  useRouter: () => ({ push: vi.fn() }),
}))

import request from '../../src/api/request.js'
import AgentView from '../../src/views/agents/AgentView.vue'

// 与后端 AgentTools.catalog() 保持一致的工具目录（name / risk）
const CATALOG = [
  { name: 'getCurrentTime', label: '当前时间', risk: 'LOW' },
  { name: 'calculate', label: '安全计算器', risk: 'LOW' },
  { name: 'webSearch', label: '实时联网搜索', risk: 'LOW' },
  { name: 'inspectAnalyticsTables', label: '查看分析库表结构', risk: 'LOW' },
  { name: 'executeReadOnlySql', label: '受控只读 Text-to-SQL', risk: 'HIGH' },
  { name: 'getWeather', label: '实时天气查询', risk: 'LOW' },
  { name: 'queryCityInfo', label: '城市数据查询', risk: 'LOW' },
  { name: 'executeSandboxPython', label: '沙箱 Python 执行', risk: 'HIGH' },
]

const SANDBOX = 'executeSandboxPython'
const HIGH_RISK_TOOLS = CATALOG.filter((t) => t.risk === 'HIGH').map((t) => t.name)

function mountView(agentRows = []) {
  return mount(AgentView, {
    global: {
      plugins: [createPinia(), ElementPlus],
      stubs: { Plus: true, MagicStick: true },
    },
  })
}

function seedRequests(agentRows) {
  request.get.mockImplementation((url) => {
    if (url === '/agents') return Promise.resolve(agentRows)
    if (url === '/chat/tools/catalog') return Promise.resolve(CATALOG)
    if (url === '/providers') return Promise.resolve([])
    if (url === '/kb/bases') return Promise.resolve([])
    if (url === '/mcp') return Promise.resolve([])
    return Promise.resolve([])
  })
  request.post.mockResolvedValue({})
  request.put.mockResolvedValue({})
  request.delete.mockResolvedValue({})
}

function checkboxByText(wrapper, text) {
  return wrapper.findAll('.el-checkbox').find((c) => c.text().includes(text))
}

describe('沙箱工具 executeSandboxPython opt-in 默认关闭', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    seedRequests([])
  })

  it('新建智能体表单默认不包含沙箱工具（enabledTools 与 approvalTools 均未勾选）', async () => {
    const wrapper = mountView()
    await flushPromises()

    const newBtn = wrapper.findAll('button').find((b) => b.text().includes('新建智能体'))
    await newBtn.trigger('click')
    await flushPromises()

    expect(wrapper.vm.form.enabledTools).not.toContain(SANDBOX)
    expect(wrapper.vm.form.approvalTools).not.toContain(SANDBOX)
  })

  it('编辑未开启沙箱的智能体时，表单加载后仍未勾选该工具', async () => {
    const agent = {
      id: 7,
      name: '普通助手',
      systemPrompt: '你是助手',
      builtin: false,
      enabledTools: ['getCurrentTime', 'calculate'],
      approvalTools: ['executeReadOnlySql'],
    }
    seedRequests([agent])
    const wrapper = mountView()
    await flushPromises()

    const editBtn = wrapper.findAll('button').find((b) => b.text().includes('编辑'))
    await editBtn.trigger('click')
    await flushPromises()

    expect(wrapper.vm.form.enabledTools).not.toContain(SANDBOX)
    expect(wrapper.vm.form.approvalTools).not.toContain(SANDBOX)
    expect(wrapper.vm.form.enabledTools).toEqual(agent.enabledTools)
  })

  it('编辑已开启沙箱并勾选其审批的智能体时，两个列表正确回显', async () => {
    const agent = {
      id: 9,
      name: '代码助手',
      systemPrompt: '你是助手',
      builtin: false,
      enabledTools: ['getCurrentTime', SANDBOX],
      approvalTools: ['executeReadOnlySql', SANDBOX],
    }
    seedRequests([agent])
    const wrapper = mountView()
    await flushPromises()

    const editBtn = wrapper.findAll('button').find((b) => b.text().includes('编辑'))
    await editBtn.trigger('click')
    await flushPromises()

    expect(wrapper.vm.form.enabledTools).toContain(SANDBOX)
    expect(wrapper.vm.form.approvalTools).toContain(SANDBOX)
  })
})

describe('保存载荷与后端 DTO 契约一致', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    seedRequests([])
  })

  it('勾选启用沙箱后保存：POST 载荷 enabledTools 包含该工具，approvalTools 不变', async () => {
    const wrapper = mountView()
    await flushPromises()
    const newBtn = wrapper.findAll('button').find((b) => b.text().includes('新建智能体'))
    await newBtn.trigger('click')
    await flushPromises()

    wrapper.vm.form.name = '代码助手'
    wrapper.vm.form.enabledTools = [...wrapper.vm.form.enabledTools, SANDBOX]
    await wrapper.vm.save()
    await flushPromises()

    expect(request.post).toHaveBeenCalledTimes(1)
    const [url, payload] = request.post.mock.calls[0]
    expect(url).toBe('/agents')
    expect(payload.enabledTools).toContain(SANDBOX)
    expect(payload.approvalTools).not.toContain(SANDBOX)
  })

  it('勾选沙箱 HITL 审批后保存：载荷 approvalTools 包含该工具', async () => {
    const agent = {
      id: 11,
      name: '普通助手',
      systemPrompt: '你是助手',
      builtin: false,
      enabledTools: ['getCurrentTime'],
      approvalTools: ['executeReadOnlySql'],
    }
    seedRequests([agent])
    const wrapper = mountView()
    await flushPromises()
    const editBtn = wrapper.findAll('button').find((b) => b.text().includes('编辑'))
    await editBtn.trigger('click')
    await flushPromises()

    wrapper.vm.form.approvalTools = [...wrapper.vm.form.approvalTools, SANDBOX]
    await wrapper.vm.save()
    await flushPromises()

    expect(request.put).toHaveBeenCalledTimes(1)
    const [url, payload] = request.put.mock.calls[0]
    expect(url).toBe('/agents/11')
    expect(payload.approvalTools).toContain(SANDBOX)
    expect(payload.enabledTools).not.toContain(SANDBOX)
  })

  it('取消勾选沙箱审批后保存：载荷 approvalTools 移除该工具', async () => {
    const agent = {
      id: 12,
      name: '代码助手',
      systemPrompt: '你是助手',
      builtin: false,
      enabledTools: ['getCurrentTime', SANDBOX],
      approvalTools: ['executeReadOnlySql', SANDBOX],
    }
    seedRequests([agent])
    const wrapper = mountView()
    await flushPromises()
    const editBtn = wrapper.findAll('button').find((b) => b.text().includes('编辑'))
    await editBtn.trigger('click')
    await flushPromises()

    wrapper.vm.form.approvalTools = wrapper.vm.form.approvalTools.filter((t) => t !== SANDBOX)
    await wrapper.vm.save()
    await flushPromises()

    const [, payload] = request.put.mock.calls[0]
    expect(payload.approvalTools).not.toContain(SANDBOX)
    expect(payload.enabledTools).toContain(SANDBOX)
  })

  it('取消勾选沙箱启用后保存：载荷 enabledTools 移除该工具', async () => {
    const agent = {
      id: 13,
      name: '代码助手',
      systemPrompt: '你是助手',
      builtin: false,
      enabledTools: ['getCurrentTime', SANDBOX],
      approvalTools: ['executeReadOnlySql'],
    }
    seedRequests([agent])
    const wrapper = mountView()
    await flushPromises()
    const editBtn = wrapper.findAll('button').find((b) => b.text().includes('编辑'))
    await editBtn.trigger('click')
    await flushPromises()

    wrapper.vm.form.enabledTools = wrapper.vm.form.enabledTools.filter((t) => t !== SANDBOX)
    await wrapper.vm.save()
    await flushPromises()

    const [, payload] = request.put.mock.calls[0]
    expect(payload.enabledTools).not.toContain(SANDBOX)
  })

  it('enabledTools / approvalTools 为字符串数组，字段名与后端 SaveAgentReq 一致，非逗号分隔字符串', async () => {
    const wrapper = mountView()
    await flushPromises()
    const newBtn = wrapper.findAll('button').find((b) => b.text().includes('新建智能体'))
    await newBtn.trigger('click')
    await flushPromises()

    wrapper.vm.form.name = '契约助手'
    await wrapper.vm.save()
    await flushPromises()

    const [, payload] = request.post.mock.calls[0]
    expect(payload).toHaveProperty('enabledTools')
    expect(payload).toHaveProperty('approvalTools')
    expect(Array.isArray(payload.enabledTools)).toBe(true)
    expect(Array.isArray(payload.approvalTools)).toBe(true)
    expect(payload.enabledTools.every((t) => typeof t === 'string')).toBe(true)
    expect(payload.approvalTools.every((t) => typeof t === 'string')).toBe(true)
    expect(typeof payload.enabledTools).not.toBe('string')
  })
})

describe('HITL 审批区与后端高风险工具目录一致', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    seedRequests([])
  })

  it('审批复选框覆盖目录中全部 risk=HIGH 的工具，且 key 与 catalog 一致', async () => {
    const wrapper = mountView()
    await flushPromises()
    const newBtn = wrapper.findAll('button').find((b) => b.text().includes('新建智能体'))
    await newBtn.trigger('click')
    await flushPromises()

    const approvalItem = wrapper.findAll('.el-form-item').find((item) =>
      item.text().includes('人工审批 HITL'),
    )
    expect(approvalItem).toBeDefined()
    const approvalText = approvalItem.text()
    for (const name of HIGH_RISK_TOOLS) {
      expect(approvalText).toContain(name)
    }
  })

  it('启用工具区按 catalog 渲染沙箱工具复选框（标签与 name 均出现）', async () => {
    const wrapper = mountView()
    await flushPromises()
    const newBtn = wrapper.findAll('button').find((b) => b.text().includes('新建智能体'))
    await newBtn.trigger('click')
    await flushPromises()

    const enableItem = wrapper.findAll('.el-form-item').find((item) =>
      item.text().includes('启用内置工具'),
    )
    expect(enableItem).toBeDefined()
    expect(enableItem.text()).toContain(SANDBOX)
    expect(checkboxByText(wrapper, '沙箱 Python 执行')).toBeDefined()
  })
})
