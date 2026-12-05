// ============================================================
// 应用入口:创建 Vue 实例 → 注册全局能力 → 挂载到 index.html 的 #app
// ============================================================

// 核心依赖:Vue3 运行时 / Pinia 状态管理 / Element Plus 组件库
import { createApp } from 'vue'
import { createPinia } from 'pinia'
import ElementPlus from 'element-plus'
import 'element-plus/dist/index.css'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import * as ElementPlusIconsVue from '@element-plus/icons-vue'
// 根组件与路由实例
import App from './App.vue'
import router from './router'
// 全局样式(设计变量 + 重置样式)
import './styles/index.css'

// 创建应用实例
const app = createApp(App)

// 全局注册 Element Plus 图标
// 遍历所有图标组件一次性注册,模板里可直接写 <ChatDotRound />,无需逐个 import
for (const [key, component] of Object.entries(ElementPlusIconsVue)) {
  app.component(key, component)
}

// 按顺序装配插件:Pinia(状态管理)→ router(路由)→ Element Plus(中文语言包)
app.use(createPinia())
app.use(router)
app.use(ElementPlus, { locale: zhCn })
// 挂载到页面 #app 节点,应用启动
app.mount('#app')
