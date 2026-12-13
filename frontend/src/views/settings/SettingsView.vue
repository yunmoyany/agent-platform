<template>
  <div class="settings-page">
    <div class="page-header">
      <div>
        <h2>模型供应商与 MCP 扩展</h2>
        <p>统一管理多模型 OpenAI 兼容端点（AES-256-GCM 加密存储）与外部 MCP 工具服务器</p>
      </div>
    </div>

    <el-tabs v-model="activeTab">
      <!-- Tab 1: Model Providers -->
      <el-tab-pane label="多模型供应商 (LLM)" name="providers">
        <div class="tab-toolbar">
          <div class="preset-bar">
            <span class="preset-label">快捷预设：</span>
            <el-button v-for="pr in presets" :key="pr.providerType" size="small" plain @click="openProviderFromPreset(pr)">
              + {{ pr.name }}
            </el-button>
          </div>
          <el-button type="primary" @click="openProviderModal()">新增自定义供应商</el-button>
        </div>

        <el-table :data="providers" stripe class="card-table">
          <el-table-column prop="name" label="名称" width="180" />
          <el-table-column prop="providerType" label="类型" width="120">
            <template #default="{ row }"><el-tag size="small">{{ row.providerType }}</el-tag></template>
          </el-table-column>
          <el-table-column prop="baseUrl" label="Base URL" min-width="240" show-overflow-tooltip />
          <el-table-column prop="defaultModel" label="默认模型" width="160" />
          <el-table-column label="API Key 状态" width="160">
            <template #default="{ row }">
              <el-tag v-if="row.hasApiKey" type="success" size="small">{{ row.apiKeyMasked }}</el-tag>
              <el-tag v-else type="warning" size="small">未填写 Key</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="210" fixed="right">
            <template #default="{ row }">
              <el-button link type="success" size="small" :loading="testingId === row.id" @click="testProvider(row)">
                测试连通
              </el-button>
              <el-button link type="primary" size="small" @click="openProviderModal(row)">编辑</el-button>
              <el-button link type="danger" size="small" @click="deleteProvider(row)">删除</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>

      <!-- Tab 2: MCP Servers -->
      <el-tab-pane label="MCP 工具服务器" name="mcp">
        <div class="tab-toolbar">
          <span class="preset-label">支持标准 MCP SSE 与 Streamable HTTP 协议，点击「发现工具」后即可在 Agent 工坊挂载</span>
          <el-button type="primary" @click="openMcpModal()">注册 MCP Server</el-button>
        </div>

        <el-table :data="mcpServers" stripe class="card-table">
          <el-table-column prop="name" label="服务名" width="160" />
          <el-table-column prop="transportType" label="协议" width="130">
            <template #default="{ row }"><el-tag size="small" type="warning">{{ row.transportType }}</el-tag></template>
          </el-table-column>
          <el-table-column prop="endpointUrl" label="端点地址" min-width="240" show-overflow-tooltip />
          <el-table-column label="已发现工具" width="120">
            <template #default="{ row }">
              <el-tag size="small" type="success">{{ row.tools?.length || 0 }} 个</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="同步状态" width="120">
            <template #default="{ row }">
              <el-tooltip v-if="row.lastSyncError" :content="row.lastSyncError" placement="top">
                <el-tag type="danger" size="small">FAILED</el-tag>
              </el-tooltip>
              <el-tag v-else :type="row.lastSyncStatus === 'OK' ? 'success' : 'info'" size="small">
                {{ row.lastSyncStatus || 'UNCHECKED' }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="210" fixed="right">
            <template #default="{ row }">
              <el-button link type="success" size="small" :loading="syncingId === row.id" @click="syncMcp(row)">
                发现工具
              </el-button>
              <el-button link type="primary" size="small" @click="openMcpModal(row)">编辑</el-button>
              <el-button link type="danger" size="small" @click="deleteMcp(row)">删除</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>
    </el-tabs>

    <!-- Provider Modal -->
    <el-dialog v-model="pDialog" :title="pEditId ? '编辑模型供应商' : '新增模型供应商'" width="540px">
      <el-form :model="pForm" label-width="120px">
        <el-form-item label="供应商名称" required><el-input v-model="pForm.name" /></el-form-item>
        <el-form-item label="类型"><el-input v-model="pForm.providerType" placeholder="ZHIPU / DEEPSEEK / DASHSCOPE / OPENAI / OLLAMA" /></el-form-item>
        <el-form-item label="Base URL" required><el-input v-model="pForm.baseUrl" placeholder="如 https://api.deepseek.com" /></el-form-item>
        <el-form-item label="Completions 路径"><el-input v-model="pForm.completionsPath" placeholder="/v1/chat/completions 或 /chat/completions" /></el-form-item>
        <el-form-item label="API Key">
          <el-input v-model="pForm.apiKey" type="password" show-password :placeholder="pEditId ? '留空表示保持原有密钥不变' : 'sk-...'" />
        </el-form-item>
        <el-form-item label="默认模型" required><el-input v-model="pForm.defaultModel" placeholder="如 glm-4-flash / deepseek-chat" /></el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="pDialog = false">取消</el-button>
        <el-button type="primary" @click="saveProvider">保存</el-button>
      </template>
    </el-dialog>

    <!-- MCP Modal -->
    <el-dialog v-model="mDialog" :title="mEditId ? '编辑 MCP Server' : '注册 MCP Server'" width="540px">
      <el-form :model="mForm" label-width="110px">
        <el-form-item label="名称" required><el-input v-model="mForm.name" placeholder="例如：GitHub / 高德地图 MCP" /></el-form-item>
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

const pDialog = ref(false)
const pEditId = ref(null)
const pForm = reactive({
  name: '',
  providerType: 'OPENAI_COMPATIBLE',
  baseUrl: '',
  completionsPath: '/v1/chat/completions',
  apiKey: '',
  defaultModel: '',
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
  Object.assign(pForm, {
    name: pr.name,
    providerType: pr.providerType,
    baseUrl: pr.baseUrl,
    completionsPath: pr.completionsPath,
    apiKey: '',
    defaultModel: pr.defaultModel,
    enabled: true,
  })
  pDialog.value = true
}

function openProviderModal(row) {
  if (row) {
    pEditId.value = row.id
    Object.assign(pForm, {
      name: row.name,
      providerType: row.providerType,
      baseUrl: row.baseUrl,
      completionsPath: row.completionsPath,
      apiKey: '',
      defaultModel: row.defaultModel,
      enabled: row.enabled,
    })
  } else {
    pEditId.value = null
    Object.assign(pForm, {
      name: '',
      providerType: 'OPENAI_COMPATIBLE',
      baseUrl: '',
      completionsPath: '/v1/chat/completions',
      apiKey: '',
      defaultModel: '',
      enabled: true,
    })
  }
  pDialog.value = true
}

async function saveProvider() {
  if (!pForm.name.trim() || !pForm.baseUrl.trim() || !pForm.defaultModel.trim()) {
    ElMessage.warning('请填写名称、Base URL 和默认模型')
    return
  }
  if (pEditId.value) await request.put(`/providers/${pEditId.value}`, pForm)
  else await request.post('/providers', pForm)
  ElMessage.success('模型配置已保存')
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
    Object.assign(mForm, {
      name: '',
      description: '',
      transportType: 'SSE',
      endpointUrl: '',
      enabled: true,
    })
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
}
.page-header { margin-bottom: 16px; }
.page-header h2 { font-size: 20px; font-weight: 700; }
.page-header p { font-size: 13px; color: var(--text-sub); margin-top: 4px; }

.tab-toolbar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 14px;
  gap: 12px;
  flex-wrap: wrap;
}
.preset-bar { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.preset-label { font-size: 13px; color: var(--text-sub); }
.card-table {
  border-radius: var(--radius-lg);
  overflow: hidden;
  border: 1px solid var(--border);
}
</style>
