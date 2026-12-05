// ============================================================
// axios 统一封装:所有业务页共用一个实例 + 统一的错误提示
// ============================================================
import axios from 'axios'
import { ElMessage } from 'element-plus'

// 统一 axios 实例:后端 baseURL 走 vite 代理 /api
const request = axios.create({
  // 统一前缀 /api,由 vite.config.js 的 proxy 转发到后端 8083
  baseURL: '/api',
  // 请求超时 30s(注意:聊天流式接口用原生 fetch,不走这个实例)
  timeout: 30000,
})

// 响应拦截:统一处理业务错误
request.interceptors.response.use(
  (response) => {
    const res = response.data
    // 兼容带 code 的统一返回体:code === 0 时按业务失败处理(弹错并 reject)
    if (res && typeof res === 'object' && 'code' in res) {
      if (res.code === 0) {
        ElMessage.error(res.msg || '请求失败')
        return Promise.reject(new Error(res.msg || '请求失败'))
      }
    }
    // 其余情况直接返回 data,调用方拿到即为业务数据(无需再 .data)
    return res
  },
  (error) => {
    // 网络层异常(断网 / 超时 / 5xx):统一弹提示后继续抛出,由调用方决定后续处理
    ElMessage.error(error.message || '网络异常')
    return Promise.reject(error)
  }
)

export default request
