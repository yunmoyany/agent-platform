import test from 'node:test'
import assert from 'node:assert/strict'
import { md } from './markdown.js'

test('外链渲染 target=_blank 与 rel=noopener noreferrer', () => {
  const html = md.render('[官网](https://example.com/page)')
  assert.match(html, /<a href="https:\/\/example\.com\/page" target="_blank" rel="noopener noreferrer">/)
})

test('mailto 外链同样带 rel 安全属性', () => {
  const html = md.render('[邮箱](mailto:hello@example.com)')
  assert.match(html, /<a href="mailto:hello@example\.com" target="_blank" rel="noopener noreferrer">/)
})

test('站内相对链接保持同标签打开，不加 target', () => {
  const html = md.render('[对话页](/chat)')
  assert.match(html, /<a href="\/chat">/)
  assert.doesNotMatch(html, /target=/)
})

test('javascript: 链接不被加上 target=_blank（危险协议由 DOMPurify 白名单在渲染层剥离）', () => {
  const html = md.render('[x](javascript:alert(1))')
  // markdown-it 对含括号的 javascript 目标不生成外链；即便生成，renderer 也不会给其加 target
  assert.doesNotMatch(html, /target="_blank"/)
  assert.doesNotMatch(html, /rel="noopener/)
})

test('代码块复制按钮携带编码后的 data-code', () => {
  const html = md.render('```js\nconst a = 1\n```')
  assert.match(html, /data-code="[^"]+"/)
})
