import { describe, it, expect, beforeEach } from 'vitest'
import DOMPurify from 'dompurify'
import { renderMarkdown } from '../../src/utils/markdown.js'

function eventAttrsOf(html) {
  const root = document.createElement('div')
  root.innerHTML = html
  const attrs = []
  root.querySelectorAll('*').forEach((el) => {
    for (const attr of el.attributes) {
      if (attr.name.startsWith('on')) attrs.push(attr.name)
    }
  })
  return attrs
}

describe('renderMarkdown DOMPurify 真实 DOM 净化（jsdom）', () => {
  beforeEach(() => {
    document.body.innerHTML = ''
  })

  it('剥离内联 <script> 标签，不产出可执行脚本节点', () => {
    const html = renderMarkdown('普通文本 <script>alert(1)</script> 结尾')
    expect(html).not.toMatch(/<script/i)
    expect(html).not.toMatch(/<\/script>/i)
    expect(document.querySelector('script')).toBeNull()
  })

  it('拦截 javascript: 链接，不产出可执行 href', () => {
    const html = renderMarkdown('[x](javascript:alert(1))')
    expect(html).not.toMatch(/href="javascript:/i)
    expect(eventAttrsOf(html)).not.toContain('onclick')
  })

  it('DOMPurify 剥离 onerror / onclick 等事件属性（防御纵深）', () => {
    const raw = '<img src="x.png" onerror="alert(1)"><a href="https://a.com" onclick="alert(2)">x</a>'
    const out = DOMPurify.sanitize(raw)
    expect(eventAttrsOf(out)).not.toContain('onerror')
    expect(eventAttrsOf(out)).not.toContain('onclick')
  })

  it('拦截 data:text/html 危险图片协议', () => {
    const html = renderMarkdown('![x](data:text/html,<script>alert(1)</script>)')
    expect(html).not.toMatch(/<img/i)
    expect(html).not.toMatch(/src="data:/i)
  })

  it('合法 https 外链带 target=_blank 与 rel=noopener noreferrer', () => {
    const html = renderMarkdown('[官网](https://example.com/page?q=1)')
    expect(html).toMatch(/<a href="https:\/\/example\.com\/page\?q=1"/)
    expect(html).toMatch(/target="_blank"/)
    expect(html).toMatch(/rel="noopener noreferrer"/)
  })

  it('mailto 外链同样带安全 rel 与 target', () => {
    const html = renderMarkdown('[邮箱](mailto:hello@example.com)')
    expect(html).toMatch(/target="_blank"/)
    expect(html).toMatch(/rel="noopener noreferrer"/)
  })

  it('代码块生成高亮 HTML 且 data-code 可解码还原源码', () => {
    const source = 'const a = 1\nconsole.log(a)'
    const html = renderMarkdown('```js\n' + source + '\n```')
    expect(html).toMatch(/data-code="[^"]+"/)
    const match = html.match(/data-code="([^"]+)"/)
    const decoded = decodeURIComponent(match[1])
    expect(decoded.trim()).toBe(source)
    expect(html).toMatch(/hljs|code-block-wrap/)
  })

  it('站内相对链接保持同标签，不加 target', () => {
    const html = renderMarkdown('[对话](/chat)')
    expect(html).toMatch(/href="\/chat"/)
    expect(html).not.toMatch(/target=/)
  })
})
