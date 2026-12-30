import { describe, it, expect, beforeEach } from 'vitest'
import { renderMarkdown, md } from '../../src/utils/markdown.js'

function dangerousNodes(html) {
  const root = document.createElement('div')
  root.innerHTML = html
  return root.querySelectorAll('script, [onclick], [onerror], [onload], [onmouseover]').length
}

describe('Markdown 危险协议链接过滤（jsdom）', () => {
  beforeEach(() => {
    document.body.innerHTML = ''
  })

  it('大写 JAVASCRIPT: 链接被剥离，不产出可执行 href', () => {
    const html = renderMarkdown('[x](JAVASCRIPT:alert(1))')
    expect(html).not.toMatch(/href="javascript:/i)
    expect(dangerousNodes(html)).toBe(0)
  })

  it('HTML 实体编码的 javascript: 链接被剥离', () => {
    const html = renderMarkdown('[x](&#106;avascript:alert(1))')
    expect(html).not.toMatch(/href="javascript:/i)
    expect(dangerousNodes(html)).toBe(0)
  })

  it('vbscript: 协议链接被剥离', () => {
    const html = renderMarkdown('[x](vbscript:msgbox(1))')
    expect(html).not.toMatch(/href="vbscript:/i)
    expect(dangerousNodes(html)).toBe(0)
  })

  it('data:text/html 危险链接/图片被剥离', () => {
    const html = renderMarkdown('[x](data:text/html,<script>alert(1)</script>)')
    expect(html).not.toMatch(/href="data:/i)
    expect(html).not.toMatch(/src="data:/i)
    expect(dangerousNodes(html)).toBe(0)
  })

  it('file: 与 blob: 协议链接被剥离', () => {
    const fileHtml = renderMarkdown('[x](file:///etc/passwd)')
    expect(fileHtml).not.toMatch(/href="file:/i)
    const blobHtml = renderMarkdown('[x](blob:https://evil.com/uuid)')
    expect(blobHtml).not.toMatch(/href="blob:/i)
  })

  it('大写 HTTP 外链保留 target=_blank 与 rel=noopener noreferrer', () => {
    const html = renderMarkdown('[官网](HTTP://example.com/a?q=1)')
    expect(html).toMatch(/href="HTTP:\/\/example\.com\/a\?q=1"/)
    expect(html).toMatch(/target="_blank"/)
    expect(html).toMatch(/rel="noopener noreferrer"/)
  })

  it('渲染层（DOMPurify 之前）即不产出 javascript: href', () => {
    const raw = md.render('[x](javascript:alert(1))')
    expect(raw).not.toMatch(/href="javascript:/i)
  })

  it('内联 script 标签被剥离，DOM 中无可执行脚本节点', () => {
    const html = renderMarkdown('文本 <script>alert(1)</script> 结尾')
    expect(html).not.toMatch(/<script/i)
    expect(document.querySelector('script')).toBeNull()
    expect(dangerousNodes(html)).toBe(0)
  })
})
