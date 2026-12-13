<template>
  <div class="settings-page">
    <div class="page-header">
      <div>
        <h2>API 模型与 MCP 扩展</h2>
        <p>自由添加任意 OpenAI 兼容大模型 API（DeepSeek / 通义千问 / OpenAI / 硅基流动 / 中转站 / Ollama），密钥经 AES-256-GCM 加密存储</p>
      </div>
    </div>

    <el-tabs v-model="activeTab">
      <!-- Tab 1: Flexible Custom API Model Providers -->
      <el-tab-pane :label="`API 模型供应商 (${providers.length})`" name="providers">
        <div class="preset-strip">
          <div class="preset-left">
            <span class="strip-label">快捷添加模板：</span>
            <button
              v-for="pr in presets"
              :key="pr.providerType"
              class="preset-chip"
              @click="openProviderFromPreset(pr)"
            >
              + {{ pr.name }}
            </button>
          </div>
          <el-button type="primary" @click="openProviderModal()">
            <el-icon><Plus /></el-icon> 自定义 API 模型
          </el-button>
        </div>

        <div v-if="providers.length" class="provider-grid">
          <div v-for="p in providers" :key="p.id" class="provider-card">
            <div class="p-head">
              <div class="p-badge">{{ (p.providerType || 'API').slice(0, 3) }}</div>
              <div class="p-meta">
                <div class="p-name">
                  <span>{{ p.name }}</span>
                  <el-tag size="small" :type="p.hasApiKey || p.providerType === 'OLLAMA' ? 'success' : 'warning'" effect="light">
                    {{ p.hasApiKey ? p.apiKeyMasked : p.providerType === 'OLLAMA' ? '免 Key 本地' : '待填写 Key' }}
                  </el-tag>
                </div>
                <div class="p-url">{{ p.baseUrl }}{{ p.completionsPath }}</div>
              </div>
            </div>

            <div class="p-models">
              <div class="models-title">可用模型（共 {{ p.models?.length || 1 }} 个 · 默认高亮）</div>
              <div class="model-chips">
                <el-tag
                  v-for="m in (p.models && p.models.length ? p.models : [p.defaultModel])"
                  :key="m"
                  size="small"
                  :type="m === p.defaultModel ? 'primary' : 'info'"
                  :effect="m === p.defaultModel ? 'dark' : 'plain'"
                >
                  {{ m }}
                </el-tag>
              </div>
            </div>

            <div class="p-actions">
              <el-button size="small" type="success" plain :loading="testingId === p.id" @click="testProvider(p)">
                <el-icon><Connection /></el-icon> 测试连通
              </el-button>
              <el-button size="small" plain @click="openProviderModal(p)">编辑 / 管理模型</el-button>
              <el-button size="small" type="danger" plain @click="deleteProvider(p)">删除</el-button>
            </div>
          </div>
        </div>

        <div v-else class="empty-card">
          <el-empty description="尚未添加任何对话大模型 API，点击上方模板或「自定义 API 模型」30 秒接入">
            <el-button type="primary" @click="openProviderModal()">立即添加第一个 API 模型</el-button>
          </el-empty>
        </div>
      </el-tab-pane>

      <!-- Tab 2: MCP Servers -->
      <el-tab-pane :label="`MCP 工具服务器 (${mcpServers.length})`" name="mcp">
        <div class="preset-strip">
          <span class="strip-label">支持标准 MCP SSE 与 Streamable HTTP 协议，点击「发现工具」后即可在 Agent 工坊挂载</span>
          <el-button type="primary" @click="openMcpModal()">
            <el-icon><Plus /></el-icon> 注册 MCP Server
          </el-button>
        </div>

        <div class="provider-grid">
          <div v-for="m in mcpServers" :key="m.id" class="provider-card">
            <div class="p-head">
              <div class="p-badge mcp">MCP</div>
              <div class="p-meta">
                <div class="p-name">
                  <span>{{ m.name }}</span>
                  <el-tag size="small" type="warning" effect="plain">{{ m.transportType }}</el-tag>
                  <el-tag size="small" :type="m.lastSyncStatus === 'OK' ? 'success' : m.lastSyncStatus === 'FAILED' ? 'danger' : 'info'" effect="light">
                    {{ m.lastSyncStatus || 'UNCHECKED' }}
                  </el-tag>
                </div>
                <div class="p-url">{{ m.endpointUrl }}</div>
              </div>
            </div>

            <div class="p-models">
              <div class="models-title">已发现工具（{{ m.tools?.length || 0 }} 个）</div>
              <div v-if="m.tools?.length" class="model-chips">
                <el-tooltip v-for="t in m.tools" :key="t.name" :content="t.description || t.name" placement="top">
                  <el-tag size="small" type="success" effect="plain">{{ t.name }}</el-tag>
                </el-tooltip>
              </div>
              <div v-else class="empty-tip">{{ m.lastSyncError || '点击下方「发现工具」同步该 MCP 服务提供的工具清单' }}</div>
            </div>

            <div class="p-actions">
              <el-button size="small" type="primary" plain :loading="syncingId === m.id" @click="syncMcp(m)">
                <el-icon><Refresh /></el-icon> 发现工具
              </el-button>
              <el-button size="small" plain @click="openMcpModal(m)">编辑</el-button>
              <el-button size="small" type="danger" plain @click="deleteMcp(m)">删除</el-button>
            </div>
          </div>
        </div>
      </el-tab-pane>
    </el-tabs>

    <!-- Custom API Provider Modal -->
    <el-dialog v-model="pDialog" :title="pEditId ? '编辑 API 模型供应商' : '添加自定义 API 模型'" width="600px">
      <el-form :model="pForm" label-position="top">
        <el-row :gutter="14">
          <el-col :span="14">
            <el-form-item label="供应商名称" required>
              <el-input v-model="pForm.name" placeholder="例如：我的 DeepSeek / 公司中转站" />
            </el-form-item>
          </el-col>
          <el-col :span="10">
            <el-form-item label="标识类型">
              <el-input v-model="pForm.providerType" placeholder="DEEPSEEK / OPENAI / CUSTOM" />
            </el-form-item>
          </el-col>
        </el-row>

        <el-row :gutter="14">
          <el-col :span="16">
            <el-form-item label="API Base URL" required>
              <el-input v-model="pForm.baseUrl" placeholder="例如 https://api.deepseek.com 或 https://xxx.com/v1" />
            </el-form-item>
          </el-col>
          <el-col :span="8">
            <el-form-item label="Completions 路径">
              <el-input v-model="pForm.completionsPath" placeholder="/v1/chat/completions" />
            </el-form-item>
          </el-col>
        </el-row>

        <el-form-item label="API Key（AES-256-GCM 加密保存）">
          <el-input
            v-model="pForm.apiKey"
            type="password"
            show-password
            :placeholder="pEditId ? '留空表示保持原有密钥不变' : 'sk-...（本地 Ollama 可留空）'"
          />
        </el-form-item>

        <!-- Multi-Model Manager + Remote Auto-Fetch -->
        <el-form-item label="模型列表（可手动添加任意模型 ID，或直接从远程 /models 拉取）" required>
          <div class="model-editor">
            <div class="model-add-row">
              <el-input
                v-model="newModelInput"
                placeholder="输入任意模型名回车添加，如 deepseek-chat / gpt-4o / qwen-max"
                @keydown.enter.prevent="addCustomModel"
              />
              <el-button @click="addCustomModel">添加</el-button>
              <el-button type="primary" plain :loading="fetchingModels" @click="fetchRemoteModels">
                自动拉取 /models
              </el-button>
            </div>
            <div class="editable-chips">
              <el-tag
                v-for="m in pForm.models"
                :key="m"
                closable
                :type="m === pForm.defaultModel ? 'primary' : 'info'"
                :effect="m === pForm.defaultModel ? 'dark' : 'plain'"
                class="click-chip"
                @click="pForm.defaultModel = m"
                @close="removeModel(m)"
              >
                {{ m }} {{ m === pForm.defaultModel ? '★' : '' }}
              </el-tag>
              <span v-if="!pForm.models.length" class="empty-tip">暂无模型，请在上方输入添加或点击自动拉取</span>
            </div>
            <div class="chip-hint">提示：点击任意模型标签可将其设为该供应商的默认模型（带 ★ 标记）</div>
          </div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="pDialog = false">取消</el-button>
        <el-button type="primary" @click="saveProvider">保存配置</el-button>
      </template>
    </el-dialog>

    <!-- MCP Modal -->
    <el-dialog v-model="mDialog" :title="mEditId ? '编辑 MCP Server' : '注册 MCP Server'" width="540px">
      <el-form :model="mForm" label-position="top">
        <el-form-item label="服务名称" required><el-input v-model="mForm.name" placeholder="例如：高德地图 / GitHub MCP" /></el-form-item>
        <el-form-item label="描述"><el-input v-model="mForm.description" /></el-form-item>
        <el-form-item label="传输协议">
          <el-select v-model="mForm.transportType" style="width: 100%">
            <el-option label="SSE (Server-Sent Events)" value="SSE" />
            <el-option label="Streamable HTTP (JSON-RPC POST)" value="STREAMABLE_HTTP" />
          </el-select>
        </el-form-item>
        <el-form-item label="Endpoint URL" required>
          <el-input v-model="mForm.endpointUrl" placeholder="http://.../sse 或 https://.../mcp" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="mDialog = false">取消</el-button>
        <el-button type="primary" @click="saveMcp">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, reactive, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import request from '../../api/request'

const activeTab = ref('providers')
const providers = ref([])
const presets = ref([])
const mcpServers = ref([])
const syncingId = ref(null)
const testingId = ref(null)
const fetchingModels = ref(false)
const newModelInput = ref('')

const pDialog = ref(false)
const pEditId = ref(null)
const pForm = reactive({
  name: '',
  providerType: 'CUSTOM',
  baseUrl: '',
  completionsPath: '/v1/chat/completions',
  apiKey: '',
  defaultModel: '',
  models: [],
  enabled: true,
})

const mDialog = ref(false)
const mEditId = ref(null)
const mForm = reactive({
  name: '',
  description: '',
  transportType: 'SSE',
  endpointUrl: '',
  enabled: true,
})

onMounted(loadAll)

async function loadAll() {
  const [p, pr, m] = await Promise.all([
    request.get('/providers'),
    request.get('/providers/presets'),
    request.get('/mcp'),
  ])
  providers.value = p || []
  presets.value = pr || []
  mcpServers.value = m || []
}

function openProviderFromPreset(pr) {
  pEditId.value = null
  newModelInput.value = ''
  const models = Array.isArray(pr.models) && pr.models.length ? [...pr.models] : [pr.defaultModel]
  Object.assign(pForm, {
    name: pr.name,
    providerType: pr.providerType,
    baseUrl: pr.baseUrl,
    completionsPath: pr.completionsPath,
    apiKey: '',
    defaultModel: pr.defaultModel,
    models,
    enabled: true,
  })
  pDialog.value = true
}

function openProviderModal(row) {
  newModelInput.value = ''
  if (row) {
    pEditId.value = row.id
    const list = row.models?.length ? [...row.models] : (row.defaultModel ? [row.defaultModel] : [])
    Object.assign(pForm, {
      name: row.name,
      providerType: row.providerType,
      baseUrl: row.baseUrl,
      completionsPath: row.completionsPath,
      apiKey: '',
      defaultModel: row.defaultModel || list[0] || '',
      models: list,
      enabled: row.enabled,
    })
  } else {
    pEditId.value = null
    Object.assign(pForm, {
      name: '',
      providerType: 'CUSTOM',
      baseUrl: '',
      completionsPath: '/v1/chat/completions',
      apiKey: '',
      defaultModel: '',
      models: [],
      enabled: true,
    })
  }
  pDialog.value = true
}

function addCustomModel() {
  const val = newModelInput.value.trim()
  if (!val) return
  if (!pForm.models.includes(val)) {
    pForm.models.push(val)
  }
  if (!pForm.defaultModel) {
    pForm.defaultModel = val
  }
  newModelInput.value = ''
}

function removeModel(m) {
  pForm.models = pForm.models.filter((x) => x !== m)
  if (pForm.defaultModel === m) {
    pForm.defaultModel = pForm.models[0] || ''
  }
}

async function fetchRemoteModels() {
  if (!pForm.baseUrl.trim()) {
    ElMessage.warning('请先填写 Base URL')
    return
  }
  fetchingModels.value = true
  try {
    const ids = await request.post('/providers/fetch-models', {
      baseUrl: pForm.baseUrl.trim(),
      apiKey: pForm.apiKey.trim(),
    })
    if (!ids?.length) {
      ElMessage.warning('远程 /models 返回为空，请手动添加模型名')
      return
    }
    const merged = Array.from(new Set([...pForm.models, ...ids.slice(0, 15)]))
    pForm.models = merged
    if (!pForm.defaultModel) pForm.defaultModel = merged[0]
    ElMessage.success(`拉取成功！已加入 ${Math.min(ids.length, 15)} 个模型（共发现 ${ids.length} 个）`)
  } finally {
    fetchingModels.value = false
  }
}

async function saveProvider() {
  if (newModelInput.value.trim()) addCustomModel()
  if (!pForm.name.trim() || !pForm.baseUrl.trim() || !pForm.models.length) {
    ElMessage.warning('请填写名称、Base URL，并至少添加一个模型 ID')
    return
  }
  if (!pForm.defaultModel) pForm.defaultModel = pForm.models[0]
  if (pEditId.value) await request.put(`/providers/${pEditId.value}`, pForm)
  else await request.post('/providers', pForm)
  ElMessage.success('API 模型配置已保存')
  pDialog.value = false
  await loadAll()
}

async function deleteProvider(row) {
  await ElMessageBox.confirm(`确认删除供应商「${row.name}」？`, '提示', { type: 'warning' })
  await request.delete(`/providers/${row.id}`)
  ElMessage.success('已删除')
  await loadAll()
}

async function testProvider(row) {
  testingId.value = row.id
  try {
    const res = await request.post(`/providers/${row.id}/test`)
    ElMessage.success(`连通正常！模型 ${res.model}，响应耗时 ${res.latencyMs} ms`)
  } finally {
    testingId.value = null
  }
}

function openMcpModal(row) {
  if (row) {
    mEditId.value = row.id
    Object.assign(mForm, {
      name: row.name,
      description: row.description || '',
      transportType: row.transportType || 'SSE',
      endpointUrl: row.endpointUrl,
      enabled: row.enabled,
    })
  } else {
    mEditId.value = null
    Object.assign(mForm, { name: '', description: '', transportType: 'SSE', endpointUrl: '', enabled: true })
  }
  mDialog.value = true
}

async function saveMcp() {
  if (!mForm.name.trim() || !mForm.endpointUrl.trim()) {
    ElMessage.warning('请填写名称与 Endpoint URL')
    return
  }
  if (mEditId.value) await request.put(`/mcp/${mEditId.value}`, mForm)
  else await request.post('/mcp', mForm)
  ElMessage.success('MCP Server 已保存')
  mDialog.value = false
  await loadAll()
}

async function syncMcp(row) {
  syncingId.value = row.id
  try {
    const res = await request.post(`/mcp/${row.id}/sync`)
    ElMessage.success(`同步成功，共发现 ${res.tools?.length || 0} 个工具`)
    await loadAll()
  } finally {
    syncingId.value = null
  }
}

async function deleteMcp(row) {
  await ElMessageBox.confirm(`确认删除 MCP Server「${row.name}」？`, '提示', { type: 'warning' })
  await request.delete(`/mcp/${row.id}`)
  ElMessage.success('已删除')
  await loadAll()
}
</script>

<style scoped>
.settings-page {
  height: 100%;
  padding: 22px 26px;
  overflow-y: auto;
  background: var(--bg-canvas);
}
.page-header {
  margin-bottom: 16px;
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

.preset-strip {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  margin-bottom: 16px;
  padding: 10px 14px;
  background: var(--bg-surface);
  border: 1px solid var(--border);
  border-radius: 8px;
}
.preset-left {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.strip-label {
  font-size: 12px;
  color: var(--text-muted);
  font-weight: 500;
  margin-right: 4px;
}
.preset-chip {
  background: #ffffff;
  border: 1px solid var(--border-strong);
  color: var(--text-main);
  padding: 4px 10px;
  border-radius: 6px;
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
  transition: background 0.12s, border-color 0.12s, color 0.12s;
}
.preset-chip:hover {
  background: var(--primary);
  border-color: var(--primary);
  color: #ffffff;
}

.provider-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(340px, 1fr));
  gap: 12px;
}
.provider-card {
  background: var(--bg-surface);
  border: 1px solid var(--border);
  border-radius: 8px;
  padding: 16px;
  display: flex;
  flex-direction: column;
  gap: 12px;
  transition: border-color 0.14s, background 0.14s;
}
.provider-card:hover {
  border-color: var(--border-strong);
  background: #ffffff;
  box-shadow: 0 2px 8px rgba(0, 0, 0, 0.04);
}
.p-head {
  display: flex;
  gap: 11px;
  align-items: flex-start;
}
.p-badge {
  width: 34px;
  height: 34px;
  border-radius: 7px;
  background: var(--primary-light);
  border: 1px solid var(--border);
  color: var(--text-main);
  font-weight: 700;
  font-size: 11px;
  font-family: ui-monospace, SFMono-Regular, monospace;
  display: flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}
.p-badge.mcp {
  background: var(--amber-soft);
  border-color: rgba(251, 191, 36, 0.28);
  color: var(--amber);
}
.p-meta {
  flex: 1;
  min-width: 0;
}
.p-name {
  display: flex;
  align-items: center;
  gap: 7px;
  flex-wrap: wrap;
  font-size: 14px;
  font-weight: 600;
  color: var(--text-main);
}
.p-url {
  font-size: 11.5px;
  color: var(--text-muted);
  margin-top: 3px;
  word-break: break-all;
  font-family: ui-monospace, SFMono-Regular, monospace;
}

.p-models {
  background: #ffffff;
  border: 1px solid var(--border);
  border-radius: 7px;
  padding: 9px 11px;
}
.models-title {
  font-size: 11px;
  font-weight: 500;
  color: var(--text-muted);
  margin-bottom: 7px;
}
.model-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
}
.empty-tip {
  font-size: 12px;
  color: var(--text-muted);
}

.p-actions {
  margin-top: auto;
  display: flex;
  gap: 7px;
  flex-wrap: wrap;
  padding-top: 10px;
  border-top: 1px solid var(--border-subtle);
}
.empty-card {
  background: var(--bg-surface);
  border: 1px dashed var(--border-strong);
  border-radius: 8px;
  padding: 36px;
}

.model-editor {
  width: 100%;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.model-add-row {
  display: flex;
  gap: 8px;
}
.editable-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  padding: 9px 10px;
  border-radius: 7px;
  background: var(--bg-surface);
  border: 1px solid var(--border);
  min-height: 42px;
  align-items: center;
}
.click-chip {
  cursor: pointer;
}
.chip-hint {
  font-size: 11.5px;
  color: var(--text-muted);
}
</style>
