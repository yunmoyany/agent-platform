import test from 'node:test'
import assert from 'node:assert/strict'
import { buildBenchmarkCorpus, resolveSeedKbId } from './evalExport.js'

test('buildBenchmarkCorpus exports only reference answers without queries', () => {
  const cases = [
    { query: '问题一？', expectedKeyword: 'K1', referenceAnswer: '这是第一条完整参考答案，不含题干。' },
    { query: '问题二？', expectedKeyword: 'K2', referenceAnswer: '这是第二条完整参考答案，独立分段。' },
  ]
  const res = buildBenchmarkCorpus(cases)
  assert.equal(res.ready, true)
  assert.equal(res.missingCount, 0)
  assert.ok(res.content.includes('这是第一条完整参考答案'))
  assert.ok(res.content.includes('这是第二条完整参考答案'))
  assert.ok(!res.content.includes('问题一？'))
  assert.ok(!res.content.includes('问题二？'))
  assert.equal(res.content.trim().split('\n\n').length, 2)
})

test('buildBenchmarkCorpus disables export for legacy or incomplete datasets', () => {
  const legacy = [
    { query: '旧问题一？', expectedKeyword: 'K1', referenceAnswer: null },
    { query: '旧问题二？', expectedKeyword: 'K2' },
  ]
  const res1 = buildBenchmarkCorpus(legacy)
  assert.equal(res1.ready, false)
  assert.equal(res1.content, '')
  assert.equal(res1.missingCount, 2)

  const partial = [
    { query: '问题一？', expectedKeyword: 'K1', referenceAnswer: '完整答案' },
    { query: '问题二？', expectedKeyword: 'K2', referenceAnswer: '   ' },
  ]
  const res2 = buildBenchmarkCorpus(partial)
  assert.equal(res2.ready, false)
  assert.equal(res2.content, '')
  assert.equal(res2.missingCount, 1)
})

test('resolveSeedKbId returns explicitly selected second KB instead of hardcoding first', () => {
  const kbs = [
    { id: 10, name: 'KB-1' },
    { id: 25, name: 'KB-2' },
  ]
  assert.equal(resolveSeedKbId(25, kbs), 25)
  assert.equal(resolveSeedKbId(999, kbs), null)
  assert.equal(resolveSeedKbId(null, kbs), null)
})
