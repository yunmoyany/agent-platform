import test from 'node:test'
import assert from 'node:assert/strict'
import {
  normalizePageAfterDelete,
  clampPage,
  clampNumber,
  extractPage,
} from './pageHelper.js'

test('normalizePageAfterDelete：当前页未满时保持原页', () => {
  assert.equal(normalizePageAfterDelete(1, 20, 18), 1)
  assert.equal(normalizePageAfterDelete(2, 20, 30), 2)
})

test('normalizePageAfterDelete：删掉当前页最后一条后回退上一页', () => {
  // 第 2 页（第 21~40 条）删掉最后一条，剩余 39 条，仍在第 2 页
  assert.equal(normalizePageAfterDelete(2, 20, 39), 2)
  // 剩余 20 条时只剩 1 页，第 2 页越界，回退第 1 页
  assert.equal(normalizePageAfterDelete(2, 20, 20), 1)
  // 第 2 页只剩 1 条时被删，剩余 19 条，应回退第 1 页
  assert.equal(normalizePageAfterDelete(2, 20, 19), 1)
})

test('normalizePageAfterDelete：空列表回到第 1 页，首页不退', () => {
  assert.equal(normalizePageAfterDelete(3, 20, 0), 1)
  assert.equal(normalizePageAfterDelete(1, 20, 0), 1)
  assert.equal(normalizePageAfterDelete(1, 20, 5), 1)
})

test('normalizePageAfterDelete：非法入参按安全默认值处理', () => {
  assert.equal(normalizePageAfterDelete(NaN, 20, 10), 1)
  // size 非法按 1 处理，第 2 页仍有效
  assert.equal(normalizePageAfterDelete(2, 0, 10), 2)
  assert.equal(normalizePageAfterDelete(2, 20, -3), 1)
})

test('clampPage：越界收敛到 [1, upper]', () => {
  assert.equal(clampPage(0, 50), 1)
  assert.equal(clampPage(-2, 50), 1)
  assert.equal(clampPage(99, 50), 50)
  assert.equal(clampPage(2, 0), 1)
  assert.equal(clampPage('3', 10), 3)
})

test('clampNumber：NaN / 非有限数回退默认值，有限值按区间收敛', () => {
  assert.equal(clampNumber(NaN, 0, 2, 0.7), 0.7)
  assert.equal(clampNumber('', 2, 60, 20), 20)
  assert.equal(clampNumber(null, 1, 15, 5), 5)
  assert.equal(clampNumber(3, 0, 2, 0.7), 2)
  assert.equal(clampNumber(-5, 0, 2, 0.7), 0)
  assert.equal(clampNumber(10, 2, 60, 20), 10)
  assert.equal(clampNumber('12', 2, 60, 20), 12)
})

test('extractPage：兼容 MyBatis-Plus Page / 裸数组 / 空响应', () => {
  assert.deepEqual(
    extractPage({ records: [{ id: 1 }], total: 42 }),
    { records: [{ id: 1 }], total: 42 },
  )
  assert.deepEqual(extractPage([{ id: 1 }, { id: 2 }]), {
    records: [{ id: 1 }, { id: 2 }],
    total: 2,
  })
  assert.deepEqual(extractPage({ list: [{ id: 1 }] }), {
    records: [{ id: 1 }],
    total: 1,
  })
  assert.deepEqual(extractPage(null), { records: [], total: 0 })
  assert.deepEqual(extractPage(undefined), { records: [], total: 0 })
})
