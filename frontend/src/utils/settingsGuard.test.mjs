import test from 'node:test'
import assert from 'node:assert/strict'
import { isMaskedSecret, SHORT_SECRET_MASK } from './settingsGuard.mjs'

test('isMaskedSecret：识别后端回传的短密钥掩码 `****`', () => {
  assert.equal(isMaskedSecret(SHORT_SECRET_MASK), true)
  assert.equal(isMaskedSecret('   ****   '), true)
})

test('isMaskedSecret：识别长密钥掩码 `前4****后4`', () => {
  assert.equal(isMaskedSecret('sk12wxyz'), false)
  assert.equal(isMaskedSecret('sk12****wxyz'), true)
  assert.equal(isMaskedSecret('abcd****0987'), true)
})

test('isMaskedSecret：真实密钥 / 空值 / 非掩码文本不误判', () => {
  assert.equal(isMaskedSecret('sk-abcdef1234567890'), false)
  assert.equal(isMaskedSecret('Bearer xyz-token'), false)
  assert.equal(isMaskedSecret(''), false)
  assert.equal(isMaskedSecret('   '), false)
  assert.equal(isMaskedSecret(null), false)
  assert.equal(isMaskedSecret(undefined), false)
})
