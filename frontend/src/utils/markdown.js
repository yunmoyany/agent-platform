import MarkdownIt from 'markdown-it'
import hljs from 'highlight.js/lib/core'
import java from 'highlight.js/lib/languages/java'
import javascript from 'highlight.js/lib/languages/javascript'
import typescript from 'highlight.js/lib/languages/typescript'
import python from 'highlight.js/lib/languages/python'
import sql from 'highlight.js/lib/languages/sql'
import bash from 'highlight.js/lib/languages/bash'
import json from 'highlight.js/lib/languages/json'
import yaml from 'highlight.js/lib/languages/yaml'
import xml from 'highlight.js/lib/languages/xml'
import css from 'highlight.js/lib/languages/css'
import go from 'highlight.js/lib/languages/go'
import dockerfile from 'highlight.js/lib/languages/dockerfile'
import nginx from 'highlight.js/lib/languages/nginx'
import markdown from 'highlight.js/lib/languages/markdown'
import diff from 'highlight.js/lib/languages/diff'
import DOMPurify from 'dompurify'

hljs.registerLanguage('java', java)
hljs.registerLanguage('javascript', javascript)
hljs.registerLanguage('js', javascript)
hljs.registerLanguage('typescript', typescript)
hljs.registerLanguage('ts', typescript)
hljs.registerLanguage('python', python)
hljs.registerLanguage('py', python)
hljs.registerLanguage('sql', sql)
hljs.registerLanguage('bash', bash)
hljs.registerLanguage('sh', bash)
hljs.registerLanguage('shell', bash)
hljs.registerLanguage('json', json)
hljs.registerLanguage('yaml', yaml)
hljs.registerLanguage('yml', yaml)
hljs.registerLanguage('xml', xml)
hljs.registerLanguage('html', xml)
hljs.registerLanguage('css', css)
hljs.registerLanguage('go', go)
hljs.registerLanguage('dockerfile', dockerfile)
hljs.registerLanguage('nginx', nginx)
hljs.registerLanguage('markdown', markdown)
hljs.registerLanguage('md', markdown)
hljs.registerLanguage('diff', diff)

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

// 危险协议：在渲染层就剥离 href，避免产出可执行 / 可跳转目标（DOMPurify 白名单之外的防御纵深）。
const DANGEROUS_SCHEME_RE = /^(?:javascript|data|vbscript|file|blob)\s*:/i

// 外链安全加固（B-10）：外链新标签打开并带 noopener/noreferrer；站内相对锚点保持同标签。
md.renderer.rules.link_open = (tokens, idx, options, env, self) => {
  const token = tokens[idx]
  const href = token.attrGet('href') || ''
  if (DANGEROUS_SCHEME_RE.test(href)) {
    const hrefIdx = token.attrIndex('href')
    if (hrefIdx >= 0) token.attrs.splice(hrefIdx, 1)
    return self.renderToken(tokens, idx, options)
  }
  const isExternal = /^https?:\/\//i.test(href) || /^mailto:/i.test(href)
  if (isExternal) {
    token.attrSet('target', '_blank')
    token.attrSet('rel', 'noopener noreferrer')
  }
  return self.renderToken(tokens, idx, options)
}

// DOMPurify 链接协议白名单：仅放行 http(s)、mailto、tel 与站内相对 / 锚点，
// 显式拦截 javascript:、data:、vbscript: 等危险 URI。
const SAFE_URI_REGEXP = /^(?:https?:|mailto:|tel:|\/|#|\.)/i

export function renderMarkdown(text) {
  if (!text) return ''
  const rawHtml = md.render(text)
  return DOMPurify.sanitize(rawHtml, {
    // target / rel 需显式放行：DOMPurify 默认不保留 <a> 的 target 属性；
    // 自定义 URI 白名单后 _blank 不再被默认 URI 正则放行，故同时加入 URI_SAFE_ATTR。
    ADD_ATTR: ['data-code', 'type', 'target', 'rel'],
    ADD_URI_SAFE_ATTR: ['target', 'rel'],
    ALLOWED_URI_REGEXP: SAFE_URI_REGEXP,
  })
}

// 导出纯渲染实例，便于 Node 环境对链接 renderer 做单元测试（不经过 DOMPurify / DOM）。
export { md }
