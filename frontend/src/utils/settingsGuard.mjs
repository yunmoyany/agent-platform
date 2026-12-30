/**
 * Settings 页安全/竞态守卫纯函数（与后端契约对齐）。
 *
 * 后端对照（只读参考，勿随本工具改动）：
 * - CryptoUtil.maskSecret：密钥 ≤8 位回传 `****`，否则回传 `前4 + **** + 后4`；
 * - ModelProviderService.applyFields：编辑时 apiKey 空白/null 保留已存加密密钥，
 *   只有显式非空才加密覆盖；掩码占位绝不能被当成新 Key 保存覆盖真 Key。
 */

/**
 * 后端短密钥掩码占位：`****`。
 */
export const SHORT_SECRET_MASK = '****'

/**
 * 判断提交的 apiKey 是否仍是后端回传的掩码占位（不是用户填写的真实新密钥）。
 *
 * 判定形态（与 maskSecret 一一对应）：
 * - 短密钥掩码：`****`；
 * - 长密钥掩码：`前4位可见 + **** + 后4位可见`。
 *
 * @param {unknown} value 表单中的 apiKey 输入
 * @returns {boolean} true 表示该值为掩码占位，应按“未改动”处理并从提交载荷剔除
 */
export function isMaskedSecret(value) {
  if (value == null) return false
  const raw = String(value).trim()
  if (!raw) return false
  if (raw === SHORT_SECRET_MASK) return true
  return /^\S{4}\*{4}\S{4}$/.test(raw)
}
