<template>
  <div class="login-page">
    <div class="login-card">
      <div class="hero">
        <div class="logo">
          <el-icon :size="26"><Cpu /></el-icon>
        </div>
        <h1>Agent Platform v2.0</h1>
        <p>Spring AI ReAct · MCP · Hybrid RAG (Qdrant + 千问向量) · 全链路可观测</p>
      </div>

      <el-tabs v-model="mode" stretch>
        <el-tab-pane label="账号登录" name="login" />
        <el-tab-pane label="新用户注册" name="register" />
      </el-tabs>

      <el-form :model="form" label-position="top" @submit.prevent="submit">
        <el-form-item label="用户名">
          <el-input v-model="form.username" placeholder="请输入用户名" size="large" />
        </el-form-item>
        <el-form-item v-if="mode === 'register'" label="昵称">
          <el-input v-model="form.nickname" placeholder="选填，默认同用户名" size="large" />
        </el-form-item>
        <el-form-item label="密码">
          <el-input v-model="form.password" type="password" show-password placeholder="请输入密码（至少 6 位）" size="large" />
        </el-form-item>

        <el-button type="primary" size="large" class="submit-btn" :loading="loading" native-type="submit">
          {{ mode === 'login' ? '立即登录' : '注册并进入平台' }}
        </el-button>
      </el-form>

      <div v-if="mode === 'login'" class="demo-bar">
        <span>演示账号：<code>admin / admin123</code></span>
        <el-button link type="primary" @click="fillDemo">一键填入并登录</el-button>
      </div>
    </div>
  </div>
</template>

<script setup>
import { ref, reactive } from 'vue'
import { useRouter, useRoute } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useAuthStore } from '../../stores/auth'

const router = useRouter()
const route = useRoute()
const authStore = useAuthStore()

const mode = ref('login')
const loading = ref(false)
const form = reactive({
  username: '',
  password: '',
  nickname: '',
})

async function submit() {
  if (!form.username.trim() || !form.password) {
    ElMessage.warning('请填写用户名和密码')
    return
  }
  loading.value = true
  try {
    if (mode.value === 'login') {
      await authStore.login(form.username, form.password)
    } else {
      await authStore.register(form.username, form.password, form.nickname)
    }
    ElMessage.success(mode.value === 'login' ? '欢迎回来' : '注册成功')
    const redirect = typeof route.query.redirect === 'string' ? route.query.redirect : '/chat'
    router.replace(redirect)
  } finally {
    loading.value = false
  }
}

async function fillDemo() {
  form.username = 'admin'
  form.password = 'admin123'
  await submit()
}
</script>

<style scoped>
.login-page {
  width: 100%;
  height: 100%;
  display: flex;
  align-items: center;
  justify-content: center;
  background: radial-gradient(circle at 20% 20%, #e0e7ff 0%, #f5f7fb 45%, #ede9fe 100%);
  padding: 20px;
}

.login-card {
  width: 420px;
  max-width: 100%;
  background: #fff;
  border-radius: 18px;
  padding: 32px 30px 26px;
  box-shadow: 0 20px 50px rgba(15, 23, 42, 0.1);
  border: 1px solid rgba(226, 232, 240, 0.9);
}

.hero {
  text-align: center;
  margin-bottom: 20px;
}
.logo {
  width: 52px;
  height: 52px;
  border-radius: 15px;
  background: var(--primary-grad);
  color: #fff;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  margin-bottom: 12px;
  box-shadow: 0 8px 20px rgba(79, 70, 229, 0.35);
}
.hero h1 {
  font-size: 21px;
  font-weight: 700;
  color: var(--text-main);
}
.hero p {
  font-size: 12.5px;
  color: var(--text-sub);
  margin-top: 6px;
}

.submit-btn {
  width: 100%;
  margin-top: 6px;
  height: 44px;
  border-radius: 10px;
  background: var(--primary-grad);
  border: none;
  font-weight: 600;
}

.demo-bar {
  margin-top: 16px;
  padding-top: 14px;
  border-top: 1px solid var(--border);
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 12.5px;
  color: var(--text-sub);
}
.demo-bar code {
  background: #f1f5f9;
  padding: 2px 6px;
  border-radius: 5px;
  color: var(--primary);
}
</style>
