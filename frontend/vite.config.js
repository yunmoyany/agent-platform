import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

// AI 智能体平台前端:Vite + Vue3 + Element Plus
// dev 端口 5175,代理 /api 到后端 8083
export default defineConfig({
  // Vue3 单文件组件(.vue)编译插件
  plugins: [vue()],
  server: {
    // 开发服务器端口(与后端 8083 错开)
    port: 5175,
    proxy: {
      // 把 /api 开头的请求转发到 Spring Boot 后端,前端代码里只写相对路径即可
      '/api': {
        // 转发目标:后端服务地址
        target: 'http://localhost:8083',
        // 改写 Host 头为目标地址,避免后端因 Host 校验拒绝请求
        changeOrigin: true,
      },
    },
  },
  build: {
    rollupOptions: {
      output: {
        // 生产构建手动分包:UI 库与 Vue 生态各自一个 chunk,减小主包体积、提升缓存命中
        manualChunks: {
          'element-plus': ['element-plus'],
          'element-icons': ['@element-plus/icons-vue'],
          vue: ['vue', 'vue-router', 'pinia'],
        },
      },
    },
  },
})
