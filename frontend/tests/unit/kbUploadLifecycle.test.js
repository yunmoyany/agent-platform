import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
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
import KBView from '../../src/views/knowledge/KBView.vue'

const KB1 = { id: 1, name: '规范库', docCount: 2, chunkSize: 450, chunkOverlap: 80 }
const KB2 = { id: 2, name: '手册库', docCount: 1, chunkSize: 450, chunkOverlap: 80 }

const DOCS_KB1 = [
  { id: 11, filename: 'a.pdf', fileType: 'pdf', chunkCount: 3, status: 'PROCESSING', errorMessage: '' },
  { id: 12, filename: 'b.md', fileType: 'md', chunkCount: 0, status: 'PENDING', errorMessage: '' },
]
const DOCS_KB2 = [
  { id: 21, filename: 'c.txt', fileType: 'txt', chunkCount: 5, status: 'COMPLETED', errorMessage: '' },
]

function seedRequests({ kb1Docs = DOCS_KB1, kb2Docs = DOCS_KB2 } = {}) {
  request.get.mockImplementation((url, opts) => {
    if (url === '/kb/bases') return Promise.resolve([KB1, KB2])
    if (url === '/kb/documents') {
      const kbId = opts?.params?.kbId
      return Promise.resolve(kbId === 1 ? kb1Docs : kb2Docs)
    }
    if (url.startsWith('/kb/documents/') && url.endsWith('/chunks')) return Promise.resolve([])
    if (url === '/kb/search') return Promise.resolve([])
    return Promise.resolve([])
  })
  request.post.mockResolvedValue({})
  request.delete.mockResolvedValue({})
}

function mountView() {
  return mount(KBView, {
    global: {
      plugins: [createPinia(), ElementPlus],
      stubs: { Plus: true, Upload: true, Delete: true, Search: true },
    },
  })
}

function docGetCalls() {
  return request.get.mock.calls.filter(([url]) => url === '/kb/documents')
}

describe('知识库文档轮询生命周期', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    seedRequests()
  })

  afterEach(() => {
    vi.useRealTimers()
  })

  it('存在 PROCESSING/PENDING 文档时启动轮询，切换到全终态知识库后不再重复轮询', async () => {
    vi.useFakeTimers()
    const wrapper = mountView()
    await flushPromises()

    expect(wrapper.vm.activeKbId).toBe(1)
    expect(docGetCalls()).toHaveLength(1)

    await vi.advanceTimersByTimeAsync(2500)
    await vi.advanceTimersByTimeAsync(2500)
    // KB1 有进行中文档：轮询周期内再次拉取文档列表
    expect(docGetCalls().length).toBeGreaterThan(1)

    // 切换到全终态的 KB2
    await wrapper.vm.selectKb(2)
    const callsAfterSwitch = docGetCalls().length
    await vi.advanceTimersByTimeAsync(2500)
    await vi.advanceTimersByTimeAsync(2500)
    // KB2 全部终态：不应再产生新的文档轮询请求（定时器已停）
    expect(docGetCalls().length).toBe(callsAfterSwitch)
    expect(wrapper.vm.docs.map((d) => d.id)).toEqual([21])

    wrapper.unmount()
  })

  it('切换知识库时旧 KB 的慢响应不覆盖新 KB 文档（跨 KB 竞态守卫）', async () => {
    let resolveKb1
    const kb1Slow = new Promise((resolve) => {
      resolveKb1 = resolve
    })
    request.get.mockImplementation((url, opts) => {
      if (url === '/kb/bases') return Promise.resolve([KB1, KB2])
      if (url === '/kb/documents') {
        return opts?.params?.kbId === 1 ? kb1Slow : Promise.resolve(DOCS_KB2)
      }
      return Promise.resolve([])
    })

    const wrapper = mountView()
    await flushPromises()
    // 初始加载 KB1 的慢请求挂起中，切到 KB2
    await wrapper.vm.selectKb(2)
    expect(wrapper.vm.docs.map((d) => d.id)).toEqual([21])

    // 旧 KB1 的慢响应稍后返回，不得覆盖 KB2 的文档列表
    resolveKb1(DOCS_KB1)
    await flushPromises()
    expect(wrapper.vm.docs.map((d) => d.id)).toEqual([21])

    wrapper.unmount()
  })

  it('组件卸载后定时器彻底清理，不再发出文档请求', async () => {
    vi.useFakeTimers()
    const wrapper = mountView()
    await flushPromises()
    const beforeUnmount = docGetCalls().length

    wrapper.unmount()
    await vi.advanceTimersByTimeAsync(5000)
    expect(docGetCalls().length).toBe(beforeUnmount)
  })
})

describe('文件上传预校验与 loading 复位', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    seedRequests()
  })

  it('非法扩展名直接拦截，不发起上传请求', async () => {
    const wrapper = mountView()
    await flushPromises()

    await wrapper.vm.handleUpload({ file: { name: 'evil.exe', size: 10 } })
    const uploadCalls = request.post.mock.calls.filter(([url]) => url.includes('/upload'))
    expect(uploadCalls).toHaveLength(0)
    expect(ElMessage.warning).toHaveBeenCalledWith(expect.stringContaining('不支持的文件格式'))
    expect(wrapper.vm.uploading).toBe(false)
  })

  it('超过 20MB 直接拦截，不发起上传请求', async () => {
    const wrapper = mountView()
    await flushPromises()

    const oversized = 20 * 1024 * 1024 + 1
    await wrapper.vm.handleUpload({ file: { name: 'big.pdf', size: oversized } })
    const uploadCalls = request.post.mock.calls.filter(([url]) => url.includes('/upload'))
    expect(uploadCalls).toHaveLength(0)
    expect(ElMessage.warning).toHaveBeenCalledWith(expect.stringContaining('20MB'))
    expect(wrapper.vm.uploading).toBe(false)
  })

  it('合法文件上传成功后 uploading 复位并刷新文档列表', async () => {
    const wrapper = mountView()
    await flushPromises()

    await wrapper.vm.handleUpload({ file: { name: 'note.txt', size: 1024 } })
    const uploadCalls = request.post.mock.calls.filter(([url]) => url.includes('/upload'))
    expect(uploadCalls).toHaveLength(1)
    expect(uploadCalls[0][0]).toBe('/kb/bases/1/upload')
    await flushPromises()
    expect(wrapper.vm.uploading).toBe(false)
  })
})

describe('重试解析防并发', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    seedRequests()
  })

  it('重复点击重试只发起一次重试请求，结束后复位锁', async () => {
    let resolveRetry
    const retryPending = new Promise((resolve) => {
      resolveRetry = resolve
    })
    request.post.mockImplementation((url) => {
      if (url.endsWith('/retry')) return retryPending
      return Promise.resolve({})
    })

    const wrapper = mountView()
    await flushPromises()

    const failedDoc = { id: 11, filename: 'a.pdf', fileType: 'pdf', status: 'FAILED', errorMessage: '解析失败' }
    const first = wrapper.vm.retryDoc(failedDoc)
    const second = wrapper.vm.retryDoc(failedDoc)
    const retryCalls = request.post.mock.calls.filter(([url]) => url.endsWith('/retry'))
    expect(retryCalls).toHaveLength(1)

    resolveRetry({})
    await Promise.all([first, second])
    await flushPromises()
    expect(wrapper.vm.retryingDocId).toBeNull()
  })
})
