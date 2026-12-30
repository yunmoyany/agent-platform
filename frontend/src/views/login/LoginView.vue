<template>
  <div class="linear-auth">
    <div class="top-glow" aria-hidden="true" />

    <div class="auth-card">
      <div class="brand-head">
        <div class="brand-mark" aria-hidden="true">
          <svg width="22" height="22" viewBox="0 0 16 16" fill="none">
            <rect width="16" height="16" rx="4" fill="#18181B" />
            <path d="M4.2 10.8L10.8 4.2M4.2 7.5L7.5 4.2M7.5 11.8L11.8 7.5" stroke="#fff" stroke-width="1.5" stroke-linecap="round" />
          </svg>
        </div>
        <h1>Agent Platform</h1>
        <p>{{ mode === 'login' ? '登录以进入你的 AI 智能体工作台' : '创建账号并自动分配专属知识库空间' }}</p>
      </div>

      <div class="seg-tabs">
        <button class="seg-btn" :class="{ active: mode === 'login' }" @click="mode = 'login'">登录</button>
        <button class="seg-btn" :class="{ active: mode === 'register' }" @click="mode = 'register'">注册</button>
      </div>

      <el-form :model="form" label-position="top" @submit.prevent="submit">
        <el-form-item label="用户名">
          <el-input v-model="form.username" placeholder="输入用户名" />
        </el-form-item>
        <el-form-item v-if="mode === 'register'" label="昵称（选填）">
          <el-input v-model="form.nickname" placeholder="默认同用户名" />
        </el-form-item>
        <el-form-item label="密码">
          <el-input v-model="form.password" type="password" show-password placeholder="至少 6 位密码" />
        </el-form-item>

        <el-button type="primary" class="submit-btn" :loading="loading" native-type="submit">
          {{ mode === 'login' ? '继续登录' : '注册并进入' }}
        </el-button>
      </el-form>

      <div v-if="mode === 'login'" class="demo-row">
        <span>演示账号 <code>admin / admin123</code></span>
        <button class="demo-link" type="button" @click="fillDemo">一键填入</button>
      </div>
    </div>

    <div class="auth-foot">
      <span>v2.8 · OpenAI Compatible · Two-Stage RAG · HITL</span>
    </div>
  </div>
</template>

<script setup>
import { ref, reactive } from 'vue'
import { useRouter, useRoute } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useAuthStore } from '../../stores/auth'
import { sanitizeRedirect } from '../../utils/redirect'

const router = useRouter()
const route = useRoute()
const authStore = useAuthStore()

const mode = ref('login')
const loading = ref(false)
const form = reactive({ username: '', password: '', nickname: '' })

async function submit() {
  // 请求飞行中拒绝重复提交：防止狂点/连按回车产生并发登录，也天然规避两次响应乱序回填 token
  if (loading.value) return
  if (!form.username.trim() || !form.password) {
    ElMessage.warning('请填写用户名和密码')
    return
  }
  loading.value = true
  try {
    if (mode.value === 'login') {
      await authStore.login(form.username.trim(), form.password)
    } else {
      await authStore.register(form.username.trim(), form.password, form.nickname.trim())
    }
    ElMessage.success(mode.value === 'login' ? '登录成功' : '注册成功')
    router.replace(sanitizeRedirect(route.query.redirect))
  } finally {
    loading.value = false
  }
}

function fillDemo() {
  form.username = 'admin'
  form.password = 'admin123'
  submit()
}
</script>

<style scoped>
.linear-auth {
  position: relative;
  min-height: 100vh;
  background: var(--bg-app);
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  padding: 24px;
  overflow: hidden;
}

.top-glow {
  position: absolute;
  top: -120px;
  left: 50%;
  transform: translateX(-50%);
  width: 680px;
  height: 360px;
  background: radial-gradient(ellipse at center, rgba(24, 24, 27, 0.05), transparent 70%);
  pointer-events: none;
}

.auth-card {
  position: relative;
  width: 380px;
  max-width: 100%;
  background: var(--bg-canvas);
  border: 1px solid var(--border-strong);
  border-radius: 12px;
  padding: 28px 26px 24px;
  box-shadow: 0 12px 36px rgba(0, 0, 0, 0.06);
}

.brand-head {
  text-align: center;
  margin-bottom: 22px;
}
.brand-mark {
  display: inline-flex;
  margin-bottom: 12px;
}
.brand-head h1 {
  font-size: 19px;
  font-weight: 600;
  letter-spacing: -0.02em;
  color: var(--text-main);
  margin-bottom: 4px;
}
.brand-head p {
  font-size: 12.5px;
  color: var(--text-sub);
}

.seg-tabs {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 4px;
  padding: 3px;
  background: var(--bg-app);
  border: 1px solid var(--border);
  border-radius: 7px;
  margin-bottom: 18px;
}
.seg-btn {
  height: 30px;
  border: none;
  border-radius: 5px;
  background: transparent;
  color: var(--text-sub);
  font-size: 12.5px;
  font-weight: 500;
  cursor: pointer;
  transition: background 0.12s, color 0.12s;
}
.seg-btn.active {
  background: #ffffff;
  color: var(--text-main);
  box-shadow: 0 1px 2px rgba(0, 0, 0, 0.06);
}

.submit-btn {
  width: 100%;
  height: 36px;
  margin-top: 6px;
  font-size: 13px;
}

.demo-row {
  margin-top: 16px;
  padding-top: 14px;
  border-top: 1px solid var(--border-subtle);
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 12px;
  color: var(--text-sub);
}
.demo-row code {
  font-family: ui-monospace, SFMono-Regular, monospace;
  color: var(--text-main);
  background: var(--bg-elevated);
  padding: 1px 6px;
  border-radius: 4px;
}
.demo-link {
  border: none;
  background: transparent;
  color: var(--text-main);
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
}
.demo-link:hover {
  text-decoration: underline;
}

.auth-foot {
  margin-top: 20px;
  font-size: 11.5px;
  color: var(--text-muted);
  font-family: ui-monospace, SFMono-Regular, monospace;
}
</style>
