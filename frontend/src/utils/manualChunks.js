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
  // 注意：element-plus / @element-plus/icons-vue 不走静态分组表，由
  // resolveElementPlusChunk 按组件依赖分层拆成多个小 chunk（见下方说明）。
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
 * Element Plus 组件分层表（layer N → chunk `element-plus-components-N`）。
 *
 * 背景：main.js 全量 `app.use(ElementPlus)`，组件本体打进单个 chunk 约 829KB
 * （gzip 260KB），触发 Vite 的 >500KB 体积告警。这里按组件目录
 * （element-plus/es/components/<组件名>/...）把组件拆到 7 个 chunk。
 *
 * 为什么按依赖层（layer）而不是随意分桶：Element Plus 组件之间存在跨组件引用
 * （如 select → popper/scrollbar，date-picker → time-picker），若随意分桶会让
 * chunk 之间互相 import 形成环，可能触发初始化顺序 / TDZ 问题。本表按
 * element-plus 2.9.x 的组件依赖 DAG 做最长路径分层：layer 0 为叶子组件，任一
 * 组件只依赖编号严格更小的层（同层之间没有 import 边）。因此 chunk 依赖图是
 * 有向无环的（高编号层 → 低编号层 → core），不存在 chunk 间循环依赖。
 * 同一组件的所有内部模块（src/、props、composables）始终落在同一 chunk。
 *
 * 维护说明：升级 element-plus 新增组件时，把组件名加入任意一层即可——只要它
 * 只依赖更小编号的层就不会成环；未登记的组件兜底归入 element-plus-extra
 * （只单向依赖各层，不与其他层互引），保证构建始终可完成且不产生 chunk 环。
 */
const ELEMENT_PLUS_COMPONENT_LAYERS = [
  // layer 0（叶子组件）
  ['base', 'collection', 'focus-trap', 'slot', 'tour-step', 'watermark'],
  // layer 1
  [
    'affix', 'anchor', 'anchor-link', 'aside', 'badge', 'breadcrumb-item', 'button-group',
    'carousel-item', 'check-tag', 'checkbox-button', 'collapse-item', 'collapse-transition',
    'config-provider', 'container', 'descriptions-item', 'divider', 'dropdown-item',
    'dropdown-menu', 'empty', 'footer', 'form', 'form-item', 'header', 'icon', 'infinite-scroll',
    'main', 'menu-item', 'menu-item-group', 'option', 'option-group', 'overlay', 'radio-button',
    'result', 'roving-focus-group', 'row', 'scrollbar', 'skeleton-item', 'space', 'splitter',
    'splitter-panel', 'statistic', 'step', 'sub-menu', 'tab-pane', 'timeline-item',
  ],
  // layer 2
  [
    'alert', 'backtop', 'breadcrumb', 'button', 'card', 'carousel', 'checkbox', 'col',
    'collapse', 'countdown', 'descriptions', 'dialog', 'image-viewer', 'input', 'input-otp',
    'link', 'loading', 'message', 'page-header', 'popper', 'progress', 'radio', 'rate',
    'segmented', 'skeleton', 'steps', 'switch', 'tag', 'text', 'timeline', 'virtual-list',
  ],
  // layer 3
  [
    'cascader-panel', 'checkbox-group', 'color-picker-panel', 'drawer', 'image',
    'input-number', 'message-box', 'notification', 'radio-group', 'table-column', 'table-v2',
    'tabs', 'tooltip', 'tour', 'tree', 'tree-v2', 'upload',
  ],
  // layer 4
  [
    'autocomplete', 'avatar', 'avatar-group', 'cascader', 'color-picker', 'dropdown',
    'input-tag', 'mention', 'menu', 'select-v2', 'slider', 'table', 'time-picker', 'transfer',
  ],
  // layer 5
  ['date-picker-panel', 'popover', 'select'],
  // layer 6（顶层复合组件）
  ['calendar', 'date-picker', 'pagination', 'popconfirm', 'time-select', 'tree-select'],
]

/** 组件名 → chunk 名 映射（layer N → element-plus-components-N） */
const ELEMENT_PLUS_COMPONENT_CHUNKS = new Map()
ELEMENT_PLUS_COMPONENT_LAYERS.forEach((names, layer) => {
  for (const name of names) {
    ELEMENT_PLUS_COMPONENT_CHUNKS.set(name, `element-plus-components-${layer}`)
  }
})

/** 未登记的新组件兜底 chunk */
const ELEMENT_PLUS_EXTRA_CHUNK = 'element-plus-extra'

/** 共享基础模块目录（不依赖任何组件，只被各层组件单向引用） */
const ELEMENT_PLUS_CORE_DIRS = ['hooks', 'utils', 'constants', 'directives', 'locale', '_virtual']

/** 匹配 element-plus 组件目录：node_modules/element-plus/es/components/<name>/... */
const ELEMENT_PLUS_COMPONENT_RE = /node_modules\/element-plus\/es\/components\/([^/]+)\//

/** 匹配 element-plus 共享基础模块：node_modules/element-plus/es/<dir>/... */
const ELEMENT_PLUS_CORE_RE = new RegExp(
  `node_modules/element-plus/es/(${ELEMENT_PLUS_CORE_DIRS.join('|')})/`
)

/** 图标包独立成 chunk（与组件本体解耦，便于缓存） */
const ELEMENT_PLUS_ICONS_PACKAGE = '@element-plus/icons-vue'

/**
 * 解析 Element Plus 相关的 chunk 名；非 element-plus / icons 包返回 null。
 * - @element-plus/icons-vue → element-plus-icons
 * - element-plus/es/components/<name>/... → element-plus-components-<layer>（未登记 → element-plus-extra）
 * - element-plus/es/(hooks|utils|constants|directives|locale|_virtual)/... → element-plus-core
 * - element-plus 入口/插件/安装器模块（es/index.mjs、es/component.mjs、es/plugin.mjs、
 *   es/defaults.mjs、es/make-installer.mjs 等）返回 null，由 Rollup 随应用入口打包：
 *   这些模块会 import 各层组件，若强行归入 core 会造成 core ↔ components 的 chunk 环。
 * @param {string} normalizedId 已归一化为正斜杠的模块 id
 * @param {string | null} pkg 包名
 * @returns {string | null}
 */
function resolveElementPlusChunk(normalizedId, pkg) {
  if (pkg === ELEMENT_PLUS_ICONS_PACKAGE) return 'element-plus-icons'
  if (pkg !== 'element-plus') return null
  const match = ELEMENT_PLUS_COMPONENT_RE.exec(normalizedId)
  if (match) {
    return ELEMENT_PLUS_COMPONENT_CHUNKS.get(match[1]) || ELEMENT_PLUS_EXTRA_CHUNK
  }
  if (ELEMENT_PLUS_CORE_RE.test(normalizedId)) return 'element-plus-core'
  return null
}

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
  const elementPlusChunk = resolveElementPlusChunk(normalizeId(id), pkg)
  if (elementPlusChunk) return elementPlusChunk
  for (const group of CHUNK_GROUPS) {
    if (group.packages.has(pkg)) return group.chunkName
  }
  return null
}
