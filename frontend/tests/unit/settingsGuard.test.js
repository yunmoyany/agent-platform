import { describe, it, expect, beforeEach, vi, afterEach } from 'vitest'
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
    ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn(), info: vi.fn() },
    ElMessageBox: { confirm: vi.fn().mockResolvedValue('confirm') },
  }
})

import request from '../../src/api/request.js'
import { ElMessage } from 'element-plus'
import SettingsView from '../../src/views/settings/SettingsView.vue'

const PROVIDERS = [
  {
    id: 1,
    name: '供应商 A',
    providerType: 'OPENAI',
    baseUrl: 'https://a.example.com/v1',
    completionsPath: '/v1/chat/completions',
    defaultModel: 'model-a',
    models: ['model-a'],
    enabled: true,
    hasApiKey: true,
    apiKeyMasked: 'sk12****wxyz',
  },
  {
    id: 2,
    name: '供应商 B',
    providerType: 'OPENAI',
    baseUrl: 'https://b.example.com/v1',
    completionsPath: '/v1/chat/completions',
    defaultModel: 'model-b',
    models: ['model-b'],
    enabled: true,
    hasApiKey: false,
  },
]

const MCP_LIST = [
  {
    id: 1,
    name: '地图 MCP',
    description: '高德示例',
    transportType: 'SSE',
    endpointUrl: 'https://example.com/sse',
    enabled: true,
    lastSyncStatus: 'UNCHECKED',
    tools: [],
    headers: { Authorization: '******', 'Content-Type': 'application/json' },
  },
]

function mountView() {
  return mount(SettingsView, {
    global: { plugins: [createPinia(), ElementPlus] },
  })
}

function findButtons(wrapper, text) {
  return wrapper.findAll('button').filter((b) => b.text().includes(text))
}

function findExactButton(wrapper, text) {
  return wrapper.findAll('button').find((b) => b.text().trim() === text)
}

async function openProviderEdit(wrapper, index) {
  const btns = findButtons(wrapper, '编辑 / 管理模型')
  expect(btns[index]).toBeTruthy()
  await btns[index].trigger('click')
  await flushPromises()
}

async function openMcpEdit(wrapper) {
  const btn = findExactButton(wrapper, '编辑')
  expect(btn).toBeTruthy()
  await btn.trigger('click')
  await flushPromises()
}

describe('SettingsView 并发竞态 / 掩码回传 / 纯文本渲染加固', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    request.get.mockImplementation((url) => {
      if (url === '/providers') return Promise.resolve(PROVIDERS)
      if (url === '/providers/presets') return Promise.resolve([])
      return Promise.resolve(MCP_LIST)
    })
    request.put.mockResolvedValue({})
    request.delete.mockResolvedValue({})
  })

  afterEach(() => {
    document.body.innerHTML = ''
  })

  it('保存配置请求飞行中重复点击：只发出 1 次保存请求', async () => {
    request.post.mockResolvedValue({})
    const wrapper = mountView()
    await flushPromises()

    await openProviderEdit(wrapper, 0)
    const saveBtn = findButtons(wrapper, '保存配置')[0]
    // 连续两次点击，第二次应被并发锁忽略
    await saveBtn.trigger('click')
    await saveBtn.trigger('click')
    await flushPromises()

    expect(request.put).toHaveBeenCalledTimes(1)
    expect(request.post).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('切换编辑目标后，在途的拉模型慢响应返回不覆盖新表单（旧模型不串入）', async () => {
    let resolveFetch
    const fetchPromise = new Promise((resolve) => { resolveFetch = resolve })
    request.post.mockImplementation((url) => {
      if (url === '/providers/fetch-models') return fetchPromise
      return Promise.resolve({})
    })

    const wrapper = mountView()
    await flushPromises()

    // 打开供应商 A 的编辑弹窗，发起在途的 /models 拉取
    await openProviderEdit(wrapper, 0)
    const fetchBtn = findButtons(wrapper, '自动拉取 /models')[0]
    await fetchBtn.trigger('click')
    await flushPromises()

    // 未等响应返回，切换到供应商 B 的编辑弹窗
    await openProviderEdit(wrapper, 1)

    // A 的慢响应后到，携带旧模型列表
    resolveFetch(['stale-model-a'])
    await flushPromises()

    const chips = wrapper.find('.editable-chips')
    expect(chips.exists()).toBe(true)
    expect(chips.text()).toContain('model-b')
    expect(chips.text()).not.toContain('stale-model-a')
    wrapper.unmount()
  })

  it('编辑保存时 API Key 掩码占位（xxxx****xxxx）被剔除，不当新 Key 覆盖真 Key', async () => {
    const wrapper = mountView()
    await flushPromises()

    await openProviderEdit(wrapper, 0)
    const pwdInput = wrapper.find('input[type="password"]')
    await pwdInput.setValue('sk12****wxyz')

    await findButtons(wrapper, '保存配置')[0].trigger('click')
    await flushPromises()

    expect(request.put).toHaveBeenCalledTimes(1)
    const [url, payload] = request.put.mock.calls[0]
    expect(url).toBe('/providers/1')
    expect('apiKey' in payload).toBe(false)
    wrapper.unmount()
  })

  it('编辑保存时真实填写的新 Key 仍正常提交（非掩码不误伤）', async () => {
    const wrapper = mountView()
    await flushPromises()

    await openProviderEdit(wrapper, 0)
    const pwdInput = wrapper.find('input[type="password"]')
    await pwdInput.setValue('sk-real-9988776655443322')

    await findButtons(wrapper, '保存配置')[0].trigger('click')
    await flushPromises()

    expect(request.put).toHaveBeenCalledTimes(1)
    const [, payload] = request.put.mock.calls[0]
    expect(payload.apiKey).toBe('sk-real-9988776655443322')
    wrapper.unmount()
  })

  it('MCP 掩码 headers（******）原样回传，后端按掩码回填原值，不误清空', async () => {
    request.post.mockResolvedValue({})
    const wrapper = mountView()
    await flushPromises()

    await openMcpEdit(wrapper)
    await findExactButton(wrapper, '保存').trigger('click')
    await flushPromises()

    expect(request.put).toHaveBeenCalledTimes(1)
    const [url, payload] = request.put.mock.calls[0]
    expect(url).toBe('/mcp/1')
    expect(payload.headers.Authorization).toBe('******')
    expect(payload.headers['Content-Type']).toBe('application/json')
    wrapper.unmount()
  })

  it('MCP headers 非法 JSON 本地拦截：不发请求，且保留用户原输入', async () => {
    request.post.mockResolvedValue({})
    const wrapper = mountView()
    await flushPromises()

    await openMcpEdit(wrapper)
    const ta = wrapper.find('textarea')
    await ta.setValue('{not-json')
    await findExactButton(wrapper, '保存').trigger('click')
    await flushPromises()

    expect(request.put).not.toHaveBeenCalled()
    expect(request.post).not.toHaveBeenCalled()
    expect(ta.element.value).toBe('{not-json')
    expect(ElMessage.warning).toHaveBeenCalled()
    wrapper.unmount()
  })

  it('后端返回的文本（含恶意 HTML 片段）经 ElMessage 纯文本渲染，未开启 HTML 解析', async () => {
    request.post.mockImplementation((url) => {
      if (url === '/providers/1/test') return Promise.resolve({ model: '<img src=x onerror=alert(1)>', latencyMs: 12 })
      return Promise.resolve({})
    })

    const wrapper = mountView()
    await flushPromises()

    const testBtn = findButtons(wrapper, '测试连通')[0]
    await testBtn.trigger('click')
    await flushPromises()

    const successCalls = ElMessage.success.mock.calls
    expect(successCalls.length).toBeGreaterThan(0)
    const lastCall = successCalls[successCalls.length - 1]
    expect(String(lastCall[0])).toContain('<img src=x onerror=alert(1)>')
    // 未传入任何开启 HTML 渲染的选项（dangerouslyUseHTMLString 缺省即纯文本）
    const opts = lastCall[1]
    if (opts) expect(opts.dangerouslyUseHTMLString).not.toBe(true)
    wrapper.unmount()
  })
})
