/**
 * Rollup manualChunks 分包分组工具（生产构建体积优化）。
 *
 * 设计约束：
 * - 只把 node_modules 下明确的第三方库归入独立 chunk；业务 src/ 模块一律返回 null，
 *   避免把互相引用的业务模块切进不同 chunk，造成 TDZ（ReferenceError: Cannot access
 *   before initialization）或 chunk 初始化顺序问题。
 * - 包名按 node_modules 后的第一段（作用域包取前两段）精确匹配，避免前缀误伤
 *   （例如 `vue` 不会匹配到 `vue-router`、`vue-component-type-helpers`）。
 * - id 在 Windows 下可能携带反斜杠分隔符，统一归一化为正斜杠后再解析。
 */

/** 分组规则：chunk 名 → 归入该 chunk 的第三方包名集合（按声明顺序匹配） */
const CHUNK_GROUPS = [
  {
    chunkName: 'vendor-vue',
    packages: new Set(['vue', 'vue-router', 'pinia']),
  },
  {
    chunkName: 'element-plus',
    packages: new Set(['element-plus', '@element-plus/icons-vue']),
  },
  {
    // Element Plus 的叶子运行时依赖单独成 chunk，与组件本体拆分以减小单个 chunk 体积；
    // 这些包只被 element-plus 引用，且不反向依赖 element-plus，不会形成 chunk 循环。
    chunkName: 'element-plus-deps',
    packages: new Set([
      '@vueuse/core',
      '@vueuse/shared',
      '@vueuse/metadata',
      'lodash-es',
      'lodash',
      'dayjs',
      '@floating-ui/dom',
      '@floating-ui/core',
      '@floating-ui/utils',
      '@popperjs/core',
      'async-validator',
      '@ctrl/tinycolor',
      'memoize-one',
      'normalize-wheel-es',
      'lodash-unified',
      'vue-component-type-helpers',
    ]),
  },
  {
    chunkName: 'vendor-markdown',
    packages: new Set(['markdown-it', 'highlight.js', 'dompurify']),
  },
  {
    chunkName: 'vendor-axios',
    packages: new Set(['axios']),
  },
]

/**
 * 归一化模块 id：Windows 反斜杠统一转为正斜杠。
 * @param {string} id
 * @returns {string}
 */
function normalizeId(id) {
  return id.replace(/\\/g, '/')
}

/**
 * 从模块 id 中解析出第三方包名；非 node_modules 资源返回 null。
 * @param {string} id
 * @returns {string | null}
 */
function resolvePackageName(id) {
  const normalized = normalizeId(id)
  const marker = 'node_modules/'
  const idx = normalized.indexOf(marker)
  if (idx === -1) return null
  const rest = normalized.slice(idx + marker.length)
  const segments = rest.split('/')
  if (!segments[0]) return null
  if (segments[0].startsWith('@')) {
    return segments[0] + '/' + segments[1]
  }
  return segments[0]
}

/**
 * Rollup `manualChunks(id)` 分组函数：返回 chunk 名则归入该 chunk，返回 null 保持默认打包。
 * @param {string} id Rollup 模块 id（绝对路径，可能是正斜杠或 Windows 反斜杠）
 * @returns {string | null}
 */
export function resolveManualChunk(id) {
  if (typeof id !== 'string' || !id) return null
  const pkg = resolvePackageName(id)
  if (!pkg) return null
  for (const group of CHUNK_GROUPS) {
    if (group.packages.has(pkg)) return group.chunkName
  }
  return null
}
