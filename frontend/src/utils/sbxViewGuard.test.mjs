import test from 'node:test'
import assert from 'node:assert/strict'
import { safePreview } from './sbxViewGuard.mjs'

test('空值与短文本原样返回，truncated=false', () => {
  assert.deepEqual(safePreview(null), { text: '', truncated: false })
  assert.deepEqual(safePreview(undefined), { text: '', truncated: false })
  assert.deepEqual(safePreview(''), { text: '', truncated: false })
  assert.deepEqual(safePreview('hello'), { text: 'hello', truncated: false })
})

test('超出上限按 code point 截断并追加省略号', () => {
  const { text, truncated } = safePreview('x'.repeat(100), 40)
  assert.equal(truncated, true)
  assert.equal(text.length, 41)
  assert.equal(text.slice(0, 40), 'x'.repeat(40))
  assert.equal(text.at(-1), '…')
})

test('emoji 代理对不被切成半截乱码', () => {
  const emoji = '🎉🚀'
  const { text, truncated } = safePreview(emoji + '尾', 1)
  assert.equal(truncated, true)
  // 截断后仍能完整还原第一个 emoji，不留下孤立代理对
  assert.equal(Array.from(text).length, 2)
  assert.equal(text, '🎉…')
})

test('普通字符与多字节中文混排不截断中间字符', () => {
  const { text, truncated } = safePreview('中文🇨🇳混排', 2)
  assert.equal(truncated, true)
  assert.equal(text, '中文…')
})

test('数字与非字符串输入按字符串处理', () => {
  assert.deepEqual(safePreview(12345, 3), { text: '123…', truncated: true })
})
