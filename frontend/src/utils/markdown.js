import MarkdownIt from 'markdown-it'
import hljs from 'highlight.js'
import DOMPurify from 'dompurify'

const md = new MarkdownIt({
  html: false,
  linkify: true,
  breaks: true,
  highlight(str, lang) {
    const safeLang = lang && hljs.getLanguage(lang) ? lang : ''
    let highlighted = ''
    try {
      highlighted = safeLang
        ? hljs.highlight(str, { language: safeLang, ignoreIllegals: true }).value
        : md.utils.escapeHtml(str)
    } catch {
      highlighted = md.utils.escapeHtml(str)
    }
    const label = safeLang || 'text'
    return `<div class="code-block-wrap"><div class="code-block-head"><span class="code-lang">${label}</span><button class="code-copy-btn" type="button" data-code="${encodeURIComponent(str)}">复制</button></div><pre class="hljs"><code>${highlighted}</code></pre></div>`
  },
})

export function renderMarkdown(text) {
  if (!text) return ''
  const rawHtml = md.render(text)
  return DOMPurify.sanitize(rawHtml, {
    ADD_ATTR: ['data-code', 'type'],
  })
}
