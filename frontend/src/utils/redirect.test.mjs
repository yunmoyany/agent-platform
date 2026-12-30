import test from 'node:test'
import assert from 'node:assert/strict'
import { isSafeInternalPath, sanitizeRedirect } from './redirect.js'

test('isSafeInternalPath 允许合法站内路径', () => {
  assert.equal(isSafeInternalPath('/chat'), true)
  assert.equal(isSafeInternalPath('/knowledge?a=1'), true)
  assert.equal(isSafeInternalPath('/eval/run?id=2#report'), true)
  assert.equal(isSafeInternalPath('/'), true)
})

test('isSafeInternalPath 拒绝外部协议与协议相对地址', () => {
  assert.equal(isSafeInternalPath('//evil.com'), false)
  assert.equal(isSafeInternalPath('/\\evil.com'), false)
  assert.equal(isSafeInternalPath('/\\\\evil.com'), false)
  assert.equal(isSafeInternalPath('https://evil.com'), false)
  assert.equal(isSafeInternalPath('http://evil.com'), false)
  assert.equal(isSafeInternalPath('javascript:alert(1)'), false)
  assert.equal(isSafeInternalPath('data:text/html,<script>alert(1)</script>'), false)
  assert.equal(isSafeInternalPath('mailto:evil@example.com'), false)
})

test('isSafeInternalPath 拒绝空值 / 非法类型', () => {
  assert.equal(isSafeInternalPath(''), false)
  assert.equal(isSafeInternalPath(null), false)
  assert.equal(isSafeInternalPath(undefined), false)
  assert.equal(isSafeInternalPath(123), false)
  assert.equal(isSafeInternalPath(['/chat']), false)
  assert.equal(isSafeInternalPath({ path: '/chat' }), false)
})

test('sanitizeRedirect 合法值原样返回，非法值回退默认', () => {
  assert.equal(sanitizeRedirect('/chat'), '/chat')
  assert.equal(sanitizeRedirect('/knowledge?a=1'), '/knowledge?a=1')
  assert.equal(sanitizeRedirect('//evil.com'), '/chat')
  assert.equal(sanitizeRedirect('https://evil.com'), '/chat')
  assert.equal(sanitizeRedirect('javascript:alert(1)'), '/chat')
  assert.equal(sanitizeRedirect(''), '/chat')
  assert.equal(sanitizeRedirect(null), '/chat')
})

test('sanitizeRedirect 数组取首项并校验，支持自定义 fallback', () => {
  assert.equal(sanitizeRedirect(['/logs']), '/logs')
  assert.equal(sanitizeRedirect(['//evil.com', '/chat'], '/login'), '/login')
  assert.equal(sanitizeRedirect([], '/login'), '/login')
})
