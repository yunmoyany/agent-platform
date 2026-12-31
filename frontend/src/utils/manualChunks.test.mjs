import test from 'node:test'
import assert from 'node:assert/strict'
import { resolveManualChunk } from './manualChunks.js'

const toWindowsPath = (p) => p.split('/').join(String.fromCharCode(92))

test('Vue 生态（vue / vue-router / pinia）归入 vendor-vue（Unix 路径）', () => {
  assert.equal(resolveManualChunk('/project/node_modules/vue/dist/vue.runtime.esm-browser.js'), 'vendor-vue')
  assert.equal(resolveManualChunk('/project/node_modules/vue-router/dist/vue-router.mjs'), 'vendor-vue')
  assert.equal(resolveManualChunk('/project/node_modules/pinia/dist/pinia.mjs'), 'vendor-vue')
})

test('Element Plus 组件按依赖层拆入多个 chunk（不再落入单个超大 element-plus chunk）', () => {
  // layer 0：叶子组件
  assert.equal(resolveManualChunk('/project/node_modules/element-plus/es/components/base/index.mjs'), 'element-plus-components-0')
  assert.equal(resolveManualChunk('/project/node_modules/element-plus/es/components/watermark/src/watermark.mjs'), 'element-plus-components-0')
  // layer 1：基础表单/布局件
  assert.equal(resolveManualChunk('/project/node_modules/element-plus/es/components/icon/index.mjs'), 'element-plus-components-1')
  assert.equal(resolveManualChunk('/project/node_modules/element-plus/es/components/form/src/form.mjs'), 'element-plus-components-1')
  // layer 2：常用展示/输入件
  assert.equal(resolveManualChunk('/project/node_modules/element-plus/es/components/button/index.mjs'), 'element-plus-components-2')
  assert.equal(resolveManualChunk('/project/node_modules/element-plus/es/components/input/src/input.mjs'), 'element-plus-components-2')
  // layer 3：表格列/树/弹层等重型组件
  assert.equal(resolveManualChunk('/project/node_modules/element-plus/es/components/table-v2/index.mjs'), 'element-plus-components-3')
  assert.equal(resolveManualChunk('/project/node_modules/element-plus/es/components/tree/src/tree.mjs'), 'element-plus-components-3')
  assert.equal(resolveManualChunk('/project/node_modules/element-plus/es/components/tooltip/index.mjs'), 'element-plus-components-3')
  // layer 4：表格/时间选择/下拉等组合件
  assert.equal(resolveManualChunk('/project/node_modules/element-plus/es/components/table/src/table.mjs'), 'element-plus-components-4')
  assert.equal(resolveManualChunk('/project/node_modules/element-plus/es/components/time-picker/index.mjs'), 'element-plus-components-4')
  // layer 5：选择器/日期面板
  assert.equal(resolveManualChunk('/project/node_modules/element-plus/es/components/select/src/select.mjs'), 'element-plus-components-5')
  assert.equal(resolveManualChunk('/project/node_modules/element-plus/es/components/date-picker-panel/index.mjs'), 'element-plus-components-5')
  // layer 6：顶层复合组件
  assert.equal(resolveManualChunk('/project/node_modules/element-plus/es/components/date-picker/index.mjs'), 'element-plus-components-6')
  assert.equal(resolveManualChunk('/project/node_modules/element-plus/es/components/pagination/index.mjs'), 'element-plus-components-6')
})

test('Element Plus 组件 chunk 名与其依赖层固定对应，任意路径分隔符结果一致', () => {
  const cases = [
    ['/p/node_modules/element-plus/es/components/button/index.mjs', 'element-plus-components-2'],
    ['/p/node_modules/element-plus/es/components/select/src/select.mjs', 'element-plus-components-5'],
    ['/p/node_modules/element-plus/es/components/table/src/table.mjs', 'element-plus-components-4'],
    ['/p/node_modules/element-plus/es/components/date-picker/index.mjs', 'element-plus-components-6'],
  ]
  for (const [unixPath, expected] of cases) {
    assert.equal(resolveManualChunk(unixPath), expected)
    assert.equal(resolveManualChunk(toWindowsPath(unixPath)), expected)
  }
})

test('Element Plus 共享基础模块归入 element-plus-core，入口/安装器保持默认打包', () => {
  for (const sub of [
    'hooks/use-id/index.mjs',
    'hooks/use-namespace/index.mjs',
    'utils/dom/style.mjs',
    'utils/vue/icon.mjs',
    'constants/key.mjs',
    'directives/click-outside/index.mjs',
    'locale/lang/zh-cn.mjs',
    '_virtual/_plugin-vue_export-helper.mjs',
  ]) {
    assert.equal(
      resolveManualChunk(`/p/node_modules/element-plus/es/${sub}`),
      'element-plus-core',
      sub
    )
  }
  // 这些模块会 import 各层组件，必须保持默认打包，否则 core ↔ components 会形成 chunk 环
  for (const sub of ['index.mjs', 'component.mjs', 'plugin.mjs', 'defaults.mjs', 'make-installer.mjs']) {
    assert.equal(resolveManualChunk(`/p/node_modules/element-plus/es/${sub}`), null, sub)
  }
})

test('Element Plus 图标包独立为 element-plus-icons，未登记组件兜底 element-plus-extra', () => {
  assert.equal(resolveManualChunk('/project/node_modules/@element-plus/icons-vue/dist/index.mjs'), 'element-plus-icons')
  assert.equal(resolveManualChunk('/project/node_modules/element-plus/es/components/brand-new-widget/index.mjs'), 'element-plus-extra')
  // 任何组件都不应再落入旧的单一大 chunk 名
  assert.notEqual(resolveManualChunk('/project/node_modules/element-plus/es/components/table/index.mjs'), 'element-plus')
  assert.notEqual(resolveManualChunk('/project/node_modules/element-plus/es/index.mjs'), 'element-plus')
})

test('Element Plus 叶子依赖归入 element-plus-deps（Unix 路径）', () => {
  assert.equal(resolveManualChunk('/project/node_modules/@vueuse/core/index.mjs'), 'element-plus-deps')
  assert.equal(resolveManualChunk('/project/node_modules/@vueuse/shared/index.mjs'), 'element-plus-deps')
  assert.equal(resolveManualChunk('/project/node_modules/lodash-es/lodash.js'), 'element-plus-deps')
  assert.equal(resolveManualChunk('/project/node_modules/dayjs/dayjs.min.js'), 'element-plus-deps')
  assert.equal(resolveManualChunk('/project/node_modules/@floating-ui/dom/dist/floating-ui.dom.mjs'), 'element-plus-deps')
  assert.equal(resolveManualChunk('/project/node_modules/async-validator/dist-web/index.js'), 'element-plus-deps')
})

test('Markdown 渲染链（markdown-it / highlight.js / dompurify）归入 vendor-markdown', () => {
  assert.equal(resolveManualChunk('/project/node_modules/markdown-it/lib/index.mjs'), 'vendor-markdown')
  assert.equal(resolveManualChunk('/project/node_modules/highlight.js/lib/core/index.js'), 'vendor-markdown')
  assert.equal(resolveManualChunk('/project/node_modules/dompurify/dist/purify.es.mjs'), 'vendor-markdown')
})

test('axios 归入 vendor-axios', () => {
  assert.equal(resolveManualChunk('/project/node_modules/axios/index.js'), 'vendor-axios')
})

test('Windows 反斜杠路径同样正确分组（防御性处理）', () => {
  assert.equal(resolveManualChunk(toWindowsPath('/project/node_modules/vue/dist/vue.esm-browser.js')), 'vendor-vue')
  assert.equal(resolveManualChunk(toWindowsPath('/project/node_modules/vue-router/dist/vue-router.mjs')), 'vendor-vue')
  assert.equal(resolveManualChunk(toWindowsPath('/project/node_modules/element-plus/es/components/form/index.mjs')), 'element-plus-components-1')
  assert.equal(resolveManualChunk(toWindowsPath('/project/node_modules/element-plus/es/hooks/use-id/index.mjs')), 'element-plus-core')
  assert.equal(resolveManualChunk(toWindowsPath('/project/node_modules/@element-plus/icons-vue/dist/index.mjs')), 'element-plus-icons')
  assert.equal(resolveManualChunk(toWindowsPath('/project/node_modules/markdown-it/lib/index.mjs')), 'vendor-markdown')
  assert.equal(resolveManualChunk(toWindowsPath('/project/node_modules/@vueuse/core/index.mjs')), 'element-plus-deps')
})

test('业务 src 模块不分组，返回 null', () => {
  assert.equal(resolveManualChunk('/project/src/main.js'), null)
  assert.equal(resolveManualChunk('/project/src/utils/markdown.js'), null)
  assert.equal(resolveManualChunk('/project/src/views/chat/ChatView.vue'), null)
  assert.equal(resolveManualChunk(toWindowsPath('/project/src/utils/redirect.js')), null)
  assert.equal(resolveManualChunk(toWindowsPath('/project/src/views/login/LoginView.vue')), null)
})

test('包名精确匹配，前缀不互相误伤', () => {
  // vue 不应把 vue-router / vue-component-type-helpers 带进 vendor-vue
  assert.equal(resolveManualChunk('/project/node_modules/vue-router/dist/vue-router.mjs'), 'vendor-vue')
  assert.equal(resolveManualChunk('/project/node_modules/vue-component-type-helpers/dist/index.mjs'), 'element-plus-deps')
  // lodash 与 lodash-es 是两个独立包，均归入 element-plus-deps
  assert.equal(resolveManualChunk('/project/node_modules/lodash-es/lodash.js'), 'element-plus-deps')
  assert.equal(resolveManualChunk('/project/node_modules/lodash/lodash.js'), 'element-plus-deps')
})

test('未列入规则的第三方包与非法入参返回 null', () => {
  assert.equal(resolveManualChunk('/project/node_modules/foo-bar/index.js'), null)
  assert.equal(resolveManualChunk(null), null)
  assert.equal(resolveManualChunk(undefined), null)
  assert.equal(resolveManualChunk(''), null)
  assert.equal(resolveManualChunk(123), null)
  assert.equal(resolveManualChunk({ id: '/project/node_modules/vue/index.js' }), null)
})
