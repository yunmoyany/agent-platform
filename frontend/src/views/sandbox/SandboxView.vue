<template>
  <div class="sandbox-page">
    <div class="page-header">
      <div>
        <h2>代码沙箱</h2>
        <p>在后端隔离容器中试运行代码；结果与退出码留档展示，不访问本机文件系统</p>
      </div>
    </div>

    <div class="card intro-card">
      <el-icon class="intro-icon"><Tools /></el-icon>
      <div class="intro-text">
        代码在后端隔离容器中执行，运行时长、并发槽位与调用频次受后端配额限制；输出仅按纯文本展示，不做 HTML 渲染。
      </div>
    </div>

    <!-- 运行状态卡片 -->
    <div class="card status-card">
      <div class="status-row">
        <el-tag :type="overallTagType">{{ overallLabel }}</el-tag>
        <span v-if="status" class="status-meta">
          语言：{{ status.language }} · 代码上限 {{ status.maxCodeChars }} 字符 · 最大超时 {{ status.maxTimeoutSeconds }}s · 限流 {{ status.rateLimitPerMinute }} 次/分钟 · 并发槽位 {{ status.maxConcurrentContainers }}
        </span>
      </div>
      <el-alert
        v-if="!status?.enabled"
        class="status-alert"
        type="info"
        :closable="false"
        title="沙箱默认关闭，需管理员配置 Docker 并开启"
      />
      <el-alert
        v-else-if="!status?.dockerAvailable"
        class="status-alert"
        type="warning"
        :closable="false"
        title="Docker 守护进程不可用，沙箱暂时无法执行代码"
      />
    </div>

    <!-- 代码输入卡片 -->
    <div class="card">
      <div class="editor-row">
        <span class="field-label">代码（{{ runtimeLanguage }}）</span>
        <el-input
          v-model="code"
          type="textarea"
          :rows="10"
          :maxlength="status?.maxCodeChars"
          placeholder="print(1+1)"
          resize="vertical"
        />
      </div>
      <div class="editor-row timeout-row">
        <span class="field-label">超时时间（秒）</span>
        <el-input-number v-model="timeoutSeconds" :min="1" :max="maxTimeout" :step="1" />
      </div>
      <div class="editor-actions">
        <el-button type="primary" :loading="running" :disabled="!canRun" @click="handleRun">
          <el-icon><VideoPlay /></el-icon> 运行代码
        </el-button>
        <span class="editor-hint" v-if="status && !status.enabled">功能已关闭</span>
        <span class="editor-hint" v-else-if="status && status.enabled && !status.dockerAvailable">Docker 不可用</span>
      </div>
    </div>

    <el-alert v-if="errorNotice" class="error-alert" type="error" :closable="false" :title="errorNotice" />

    <!-- 执行结果卡片 -->
    <div class="card" v-if="result">
      <div class="result-head">
        <el-tag :type="resultTagType(result.status)">{{ resultStatusLabel(result.status) }}</el-tag>
        <span class="result-meta">退出码：{{ result.exitCode ?? '—' }}</span>
        <span class="result-meta">耗时：{{ result.durationMs ?? '—' }} ms</span>
      </div>
      <div v-if="result.message" class="result-message">{{ previewText(result.message) }}</div>

      <div class="result-block">
        <div class="block-head">
          <span>标准输出 stdout</span>
          <el-tag v-if="result.stdoutTruncated" type="warning" size="small">输出已截断</el-tag>
        </div>
        <pre class="output-pre">{{ previewText(result.stdout) }}</pre>
      </div>
      <div class="result-block">
        <div class="block-head">
          <span>标准错误 stderr</span>
          <el-tag v-if="result.stderrTruncated" type="warning" size="small">输出已截断</el-tag>
        </div>
        <pre class="output-pre">{{ previewText(result.stderr) }}</pre>
      </div>
    </div>
  </div>
</template>

<script setup>
import { ref, computed, onMounted } from 'vue'
import { ElMessage } from 'element-plus'
import { fetchSandboxStatus, runSandboxCode } from '../../api/sandbox'
import { safePreview } from '../../utils/sbxViewGuard.mjs'

const DEFAULT_CODE = 'print(1+1)'

const status = ref(null)
const loadingStatus = ref(false)
const code = ref(DEFAULT_CODE)
const timeoutSeconds = ref(10)
const running = ref(false)
const result = ref(null)
const errorNotice = ref('')

const maxTimeout = computed(() => status.value?.maxTimeoutSeconds ?? 30)
const runtimeLanguage = computed(() => status.value?.language || 'python')

const canRun = computed(
  () => Boolean(status.value?.enabled) && Boolean(status.value?.dockerAvailable) && !running.value && !loadingStatus.value
)

const RESULT_TAG_TYPE = {
  COMPLETED: 'success',
  FAILED: 'danger',
  TIMEOUT: 'warning',
  DISABLED: 'info',
  DOCKER_UNAVAILABLE: 'danger',
}

function resultTagType(s) {
  return RESULT_TAG_TYPE[s] || 'info'
}

function resultStatusLabel(s) {
  const labels = {
    COMPLETED: '执行完成',
    FAILED: '执行失败',
    TIMEOUT: '执行超时',
    DISABLED: '功能关闭',
    DOCKER_UNAVAILABLE: 'Docker 不可用',
  }
  return labels[s] || s || '—'
}

const overallTagType = computed(() => {
  if (!status.value) return 'info'
  if (!status.value.enabled) return 'info'
  return status.value.dockerAvailable ? 'success' : 'danger'
})

const overallLabel = computed(() => {
  if (!status.value) return '加载中…'
  if (!status.value.enabled) return 'DISABLED'
  return status.value.dockerAvailable ? '可用' : 'DOCKER_UNAVAILABLE'
})

/** 展示层安全预览：截断超长输出，避免切断 emoji 代理对。 */
function previewText(v) {
  return safePreview(v ?? '').text
}

/** 提交前客户端校验：返回空串表示合法，否则为提示文案。 */
function validate() {
  const codeText = code.value
  const maxChars = status.value?.maxCodeChars ?? Number.MAX_SAFE_INTEGER
  const maxTimeoutSeconds = maxTimeout.value
  if (!codeText || !codeText.trim()) return '代码不能为空'
  if (codeText.length > maxChars) return `代码长度不能超过 ${maxChars} 字符`
  const timeout = Number(timeoutSeconds.value)
  if (!Number.isInteger(timeout) || timeout < 1 || timeout > maxTimeoutSeconds) {
    return `超时时间需为 1..${maxTimeoutSeconds} 的整数秒`
  }
  return ''
}

async function loadStatus() {
  loadingStatus.value = true
  errorNotice.value = ''
  try {
    const res = await fetchSandboxStatus()
    status.value = res || null
  } catch (e) {
    errorNotice.value = e?.message || '沙箱状态加载失败，请稍后再试'
  } finally {
    loadingStatus.value = false
  }
}

async function handleRun() {
  if (running.value) return
  const invalid = validate()
  if (invalid) {
    ElMessage.warning(invalid)
    return
  }
  running.value = true
  errorNotice.value = ''
  try {
    const res = await runSandboxCode({
      language: runtimeLanguage.value,
      code: code.value,
      timeoutSeconds: Number(timeoutSeconds.value),
    })
    result.value = res || null
  } catch (e) {
    result.value = null
    errorNotice.value = e?.message || '执行失败，请稍后再试'
  } finally {
    running.value = false
  }
}

onMounted(() => {
  loadStatus()
})

// 暴露给 Vitest 直测输入/校验逻辑；生产运行不受影响。
defineExpose({ code, timeoutSeconds, validate, handleRun })

</script>

<style scoped>
.sandbox-page {
  height: 100%;
  padding: 22px 26px;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 14px;
  background: var(--bg-canvas);
}
.page-header {
  padding-bottom: 14px;
  border-bottom: 1px solid var(--border);
}
.page-header h2 {
  font-size: 17px;
  font-weight: 600;
  letter-spacing: -0.02em;
  color: var(--text-main);
}
.page-header p {
  font-size: 12.5px;
  color: var(--text-sub);
  margin-top: 3px;
}
.card {
  background: var(--bg-surface);
  border: 1px solid var(--border);
  border-radius: 8px;
  padding: 16px;
}
.intro-card {
  display: flex;
  gap: 10px;
  align-items: flex-start;
}
.intro-icon {
  color: var(--amber);
  margin-top: 2px;
  flex-shrink: 0;
}
.intro-text {
  font-size: 12.5px;
  line-height: 1.7;
  color: var(--text-sub);
}
.status-row {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.status-meta {
  font-size: 12.5px;
  color: var(--text-sub);
}
.status-alert {
  margin-top: 10px;
}
.editor-row {
  margin-bottom: 12px;
}
.editor-row:last-of-type {
  margin-bottom: 0;
}
.field-label {
  display: block;
  font-size: 12px;
  color: var(--text-sub);
  margin-bottom: 6px;
}
.timeout-row {
  max-width: 240px;
}
.editor-actions {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-top: 12px;
}
.editor-hint {
  font-size: 12px;
  color: var(--text-muted);
}
.error-alert {
  margin-top: 2px;
}
.result-head {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  margin-bottom: 10px;
}
.result-meta {
  font-size: 12.5px;
  color: var(--text-main);
}
.result-message {
  font-size: 12.5px;
  color: var(--text-sub);
  margin-bottom: 10px;
}
.result-block {
  margin-top: 12px;
}
.block-head {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 12px;
  color: var(--text-sub);
  margin-bottom: 6px;
}
.output-pre {
  background: var(--bg-app);
  border: 1px solid var(--border);
  color: var(--text-main);
  padding: 12px;
  border-radius: 7px;
  white-space: pre-wrap;
  word-break: break-word;
  font-size: 12px;
  font-family: ui-monospace, SFMono-Regular, monospace;
  max-height: 240px;
  overflow-y: auto;
  margin: 0;
}
</style>
