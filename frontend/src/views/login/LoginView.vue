<template>
  <div class="login-shell">
    <div class="login-frame">
      <!-- Left Editorial Brand Panel -->
      <div class="brand-panel">
        <div class="badge-pill">v2.5 · Enterprise AI Workbench</div>
        <h1>Agent Platform</h1>
        <p class="subtitle">
          全栈可观测 AI 智能体平台：自由接入任意 OpenAI 兼容 API 模型，集成 ReAct 工具调用、HITL 人工审批、MCP 协议与两阶段神经网络精排 RAG。
        </p>

        <div class="feature-list">
          <div class="feat">
            <el-icon><Connection /></el-icon>
            <div>
              <strong>自由接入任意大模型 API</strong>
              <span>支持 DeepSeek / 通义千问 / OpenAI / 硅基流动 / OneAPI 中转站 / 本地 Ollama</span>
            </div>
          </div>
          <div class="feat">
            <el-icon><Collection /></el-icon>
            <div>
              <strong>两阶段 Hybrid RAG + 量化评测台</strong>
              <span>Qdrant HNSW + 千问 v4 (1024d) + gte-rerank-v2 精排，MRR@5 达 0.9792</span>
            </div>
          </div>
          <div class="feat">
            <el-icon><Lock /></el-icon>
            <div>
              <strong>HITL 高危审批 + 全链路可观测</strong>
              <span>受控只读 Text-to-SQL、SSE 实时审批卡片、OpenAPI 3 与 Prometheus 指标</span>
            </div>
          </div>
        </div>
      </div>

      <!-- Right Auth Form Panel -->
      <div class="form-panel">
        <div class="form-head">
          <h2>{{ mode === 'login' ? '欢迎回来' : '创建新账号' }}</h2>
          <p>{{ mode === 'login' ? '登录以管理你的自定义 API 模型、智能体与私有知识库' : '注册即自动分配专属个人知识库与隔离空间' }}</p>
        </div>

        <el-tabs v-model="mode" stretch class="auth-tabs">
          <el-tab-pane label="账号登录" name="login" />
          <el-tab-pane label="注册账号" name="register" />
        </el-tabs>

        <el-form :model="form" label-position="top" @submit.prevent="submit">
          <el-form-item label="用户名">
            <el-input v-model="form.username" placeholder="请输入用户名" size="large" />
          </el-form-item>
          <el-form-item v-if="mode === 'register'" label="昵称">
            <el-input v-model="form.nickname" placeholder="选填，默认同用户名" size="large" />
          </el-form-item>
          <el-form-item label="密码">
            <el-input v-model="form.password" type="password" show-password placeholder="至少 6 位密码" size="large" />
          </el-form-item>

          <el-button type="primary" size="large" class="submit-btn" :loading="loading" native-type="submit">
            {{ mode === 'login' ? '登录进入工作台' : '注册并开始使用' }}
          </el-button>
        </el-form>

        <div v-if="mode === 'login'" class="demo-bar">
          <span>演示账号 <code>admin / admin123</code></span>
          <el-button link type="primary" @click="fillDemo">一键填入并登录</el-button>
        </div>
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
const form = reactive({ username: '', password: '', nickname: '' })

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
    ElMessage.success(mode.value === 'login' ? '登录成功' : '注册成功，已初始化个人知识库')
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
.login-shell {
  width: 100%;
  height: 100%;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 24px;
  background: radial-gradient(circle at 12% 15%, #e0e7ff 0%, #f8fafc 45%, #f1f5f9 100%);
}

.login-frame {
  width: 900px;
  max-width: 100%;
  background: #fff;
  border-radius: 20px;
  overflow: hidden;
  display: grid;
  grid-template-columns: 1.1fr 0.9fr;
  box-shadow: 0 24px 60px rgba(15, 23, 42, 0.1);
  border: 1px solid var(--border);
}

.brand-panel {
  background: linear-gradient(155deg, #0b1120 0%, #1e1b4b 60%, #312e81 100%);
  color: #f8fafc;
  padding: 40px 36px;
  display: flex;
  flex-direction: column;
  justify-content: center;
}
.badge-pill {
  display: inline-flex;
  align-self: flex-start;
  font-size: 11.5px;
  font-weight: 600;
  padding: 4px 12px;
  border-radius: 999px;
  background: rgba(129, 140, 248, 0.2);
  color: #c7d2fe;
  border: 1px solid rgba(165, 180, 252, 0.25);
  margin-bottom: 18px;
}
.brand-panel h1 {
  font-size: 30px;
  font-weight: 800;
  letter-spacing: -0.02em;
  margin-bottom: 10px;
}
.subtitle {
  font-size: 13.5px;
  line-height: 1.7;
  color: #cbd5e1;
  margin-bottom: 28px;
}
.feature-list { display: flex; flex-direction: column; gap: 16px; }
.feat {
  display: flex;
  gap: 12px;
  align-items: flex-start;
}
.feat .el-icon {
  margin-top: 2px;
  color: #818cf8;
  font-size: 18px;
  flex-shrink: 0;
}
.feat strong { display: block; font-size: 13.5px; color: #f8fafc; margin-bottom: 2px; }
.feat span { font-size: 12px; color: #94a3b8; line-height: 1.5; }

.form-panel {
  padding: 38px 34px;
  display: flex;
  flex-direction: column;
  justify-content: center;
}
.form-head { margin-bottom: 18px; }
.form-head h2 { font-size: 22px; font-weight: 700; color: var(--text-main); }
.form-head p { font-size: 12.5px; color: var(--text-sub); margin-top: 4px; }
.auth-tabs { margin-bottom: 8px; }
.submit-btn { width: 100%; height: 42px; margin-top: 6px; font-weight: 600; }

.demo-bar {
  margin-top: 18px;
  padding-top: 14px;
  border-top: 1px solid var(--border-subtle);
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 12.5px;
  color: var(--text-sub);
}
.demo-bar code {
  background: var(--bg-subtle);
  padding: 2px 6px;
  border-radius: 5px;
  color: var(--primary);
  font-weight: 600;
}

@media (max-width: 780px) {
  .login-frame { grid-template-columns: 1fr; width: 420px; }
  .brand-panel { display: none; }
}
</style>
