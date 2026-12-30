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
    ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
    ElMessageBox: { confirm: vi.fn().mockResolvedValue('confirm') },
  }
})

import request from '../../src/api/request.js'
import { ElMessage } from 'element-plus'
import SettingsView from '../../src/views/settings/SettingsView.vue'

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
    global: {
      plugins: [createPinia(), ElementPlus],
    },
  })
}

function findButton(wrapper, text) {
  return wrapper.findAll('button').find((b) => b.text().trim() === text)
}

async function openEditDialog(wrapper) {
  const editBtn = findButton(wrapper, '编辑')
  expect(editBtn).toBeTruthy()
  await editBtn.trigger('click')
  await flushPromises()
}

async function setHeadersText(wrapper, json) {
  const ta = wrapper.find('textarea')
  expect(ta.exists()).toBe(true)
  await ta.setValue(json)
}

describe('MCP 自定义请求头：脱敏回显与提交闭环', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    request.get.mockImplementation((url) => (url === '/mcp' ? Promise.resolve(MCP_LIST) : Promise.resolve([])))
    request.put.mockResolvedValue({})
    request.post.mockResolvedValue({})
    request.delete.mockResolvedValue({})
  })

  afterEach(() => {
    document.body.innerHTML = ''
  })

  it('后端返回脱敏 headers 时列表正常渲染，打开编辑弹窗正确载入掩码 JSON', async () => {
    const wrapper = mountView()
    await flushPromises()
    expect(wrapper.text()).toContain('地图 MCP')

    await openEditDialog(wrapper)
    const ta = wrapper.find('textarea')
    expect(ta.element.value).toContain('Authorization')
    expect(ta.element.value).toContain('******')
    expect(ta.element.value).toContain('application/json')
    wrapper.unmount()
  })

  it('未修改 headers 直接保存：掩码与非敏感头原样回传，后端按掩码回填原值', async () => {
    const wrapper = mountView()
    await flushPromises()
    await openEditDialog(wrapper)

    await findButton(wrapper, '保存').trigger('click')
    await flushPromises()

    expect(request.put).toHaveBeenCalledTimes(1)
    const [url, payload] = request.put.mock.calls[0]
    expect(url).toBe('/mcp/1')
    expect(payload.headers.Authorization).toBe('******')
    expect(payload.headers['Content-Type']).toBe('application/json')
    wrapper.unmount()
  })

  it('填入新密钥后提交载荷携带新值', async () => {
    const wrapper = mountView()
    await flushPromises()
    await openEditDialog(wrapper)

    await setHeadersText(wrapper, '{"Authorization": "sk-new-123", "Content-Type": "application/json"}')
    await findButton(wrapper, '保存').trigger('click')
    await flushPromises()

    expect(request.put).toHaveBeenCalledTimes(1)
    const [url, payload] = request.put.mock.calls[0]
    expect(url).toBe('/mcp/1')
    expect(payload.headers.Authorization).toBe('sk-new-123')
    expect(payload.headers['Content-Type']).toBe('application/json')
    wrapper.unmount()
  })

  it('清空 headers 文本域：提交载荷省略 headers 字段（后端缺省/空整图保留已存凭证）', async () => {
    const wrapper = mountView()
    await flushPromises()
    await openEditDialog(wrapper)

    await setHeadersText(wrapper, '')
    await findButton(wrapper, '保存').trigger('click')
    await flushPromises()

    expect(request.put).toHaveBeenCalledTimes(1)
    const [url, payload] = request.put.mock.calls[0]
    expect(url).toBe('/mcp/1')
    expect('headers' in payload).toBe(false)
    wrapper.unmount()
  })

  it('非法 JSON 拦截提交并提示，不调用保存接口', async () => {
    const wrapper = mountView()
    await flushPromises()
    await openEditDialog(wrapper)

    await setHeadersText(wrapper, '{not-json')
    await findButton(wrapper, '保存').trigger('click')
    await flushPromises()

    expect(ElMessage.warning).toHaveBeenCalled()
    expect(request.put).not.toHaveBeenCalled()
    expect(request.post).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('新建 MCP Server：headers 留空时提交载荷不含 headers 字段', async () => {
    const wrapper = mountView()
    await flushPromises()

    await findButton(wrapper, '注册 MCP Server').trigger('click')
    await flushPromises()

    const ta = wrapper.find('textarea')
    expect(ta.element.value).toBe('')

    const nameInput = wrapper.findAll('input').find((i) => i.element.placeholder.includes('高德地图'))
    const urlInput = wrapper.findAll('input').find((i) => i.element.placeholder.includes('sse'))
    await nameInput.setValue('新 MCP')
    await urlInput.setValue('https://example.com/mcp')
    await flushPromises()

    await findButton(wrapper, '保存').trigger('click')
    await flushPromises()

    expect(request.post).toHaveBeenCalledTimes(1)
    const [url, payload] = request.post.mock.calls[0]
    expect(url).toBe('/mcp')
    expect('headers' in payload).toBe(false)
    wrapper.unmount()
  })
})
