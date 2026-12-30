/**
 * 分页与数值输入边界处理纯函数（无 Vue / 请求依赖，可单独单测）。
 *
 * 覆盖场景：
 * - 删除当前页最后一条记录后，页码应回退到仍有数据的最后一页（首页不退）；
 * - 页码 / 每页条数越界时收敛到合法范围；
 * - el-input-number / el-slider 清空后 v-model 可能为 NaN，提交前清洗为默认值或按区间收敛；
 * - 防御性提取后端 MyBatis-Plus Page 的 records / total。
 */

/**
 * 删除一条记录后计算应停留的页码。
 *
 * 规则：删除后若当前页已经超出总页数（典型：当前页最后一条记录被删掉），
 * 回退到删除后的最后一页；否则保持当前页。剩余条数为 0 时回到第 1 页。
 *
 * @param {number} currentPage 删除前页码（1 起）
 * @param {number} currentSize 每页条数
 * @param {number} remainingTotal 删除后剩余总条数
 * @returns {number} 应刷新的页码（1 起）
 */
export function normalizePageAfterDelete(currentPage, currentSize, remainingTotal) {
  const page = Number.isFinite(Number(currentPage)) ? Math.max(1, Math.floor(Number(currentPage))) : 1
  const size = Number.isFinite(Number(currentSize)) ? Math.max(1, Math.floor(Number(currentSize))) : 1
  const total = Number.isFinite(Number(remainingTotal)) ? Math.max(0, Math.floor(Number(remainingTotal))) : 0
  const totalPages = Math.max(1, Math.ceil(total / size))
  if (page > totalPages) return totalPages
  return page
}

/**
 * 将页码限制在 [1, total] 内；total 缺失或非正数时上限按 1 处理。
 * @param {number} page 候选页码
 * @param {number} total 总条数（可选）
 * @returns {number} 合法页码
 */
export function clampPage(page, total) {
  const p = Number.isFinite(Number(page)) ? Math.floor(Number(page)) : 1
  const max = Number.isFinite(Number(total)) && Number(total) > 0 ? Math.max(1, Math.floor(Number(total))) : 1
  return Math.min(Math.max(1, p), max)
}

/**
 * 清洗数值输入：空值 / NaN / 非有限数回退 fallback；有限值收敛到 [min, max]。
 *
 * @param {number|string|null|undefined} value 原始数值
 * @param {number} min 下界
 * @param {number} max 上界
 * @param {number} fallback 非法输入时的默认值
 * @returns {number} 合法数值
 */
export function clampNumber(value, min, max, fallback) {
  if (value == null || value === '' || typeof value === 'boolean') return fallback
  const n = Number(value)
  if (!Number.isFinite(n)) return fallback
  return Math.min(max, Math.max(min, n))
}

/**
 * 防御性提取后端分页响应的 records / total。
 * 兼容 MyBatis-Plus Page（{ records, total }）、裸数组、空响应等形态。
 *
 * @param {unknown} res 接口返回体
 * @returns {{ records: Array, total: number }}
 */
export function extractPage(res) {
  if (Array.isArray(res)) return { records: res, total: res.length }
  if (res && typeof res === 'object') {
    const records = Array.isArray(res.records)
      ? res.records
      : Array.isArray(res.list)
        ? res.list
        : []
    const total = Number.isFinite(Number(res.total)) ? Number(res.total) : records.length
    return { records, total }
  }
  return { records: [], total: 0 }
}
