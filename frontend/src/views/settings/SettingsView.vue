<template>
  <div class="settings-page">
    <div class="page-header">
      <div>
        <h2>API 模型与 MCP 扩展</h2>
        <p>选择常见大模型厂商或自由接入任意 OpenAI 兼容接口 / 中转站，密钥经 AES-256-GCM 加密存储</p>
      </div>
    </div>

    <el-tabs v-model="activeTab">
      <!-- Tab 1: Flexible Custom API Model Providers -->
      <el-tab-pane :label="`API 模型供应商 (${providers.length})`" name="providers">
        <div class="preset-strip">
          <div class="preset-left">
            <span class="strip-label">常用厂商：</span>
            <button
              v-for="pr in featuredPresets"
              :key="pr.providerType"
              class="preset-chip"
              @click="selectPresetAndConfigure(pr)"
            >
              <ProviderIcon :type="pr.providerType" :size="18" class="chip-ico" />
              <span>{{ pr.name }}</span>
            </button>
            <button class="preset-chip more-chip" @click="openVendorPicker">
              <span>全部 {{ presets.length }} 个厂商 / 自定义…</span>
            </button>
          </div>
          <el-button type="primary" @click="openVendorPicker">
            <el-icon><Plus /></el-icon> 添加供应商
          </el-button>
        </div>

        <div v-if="providers.length" class="provider-grid">
          <div v-for="p in providers" :key="p.id" class="provider-card">
            <div class="p-head">
              <ProviderIcon :type="p.providerType" :base-url="p.baseUrl" :name="p.name" :size="38" />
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
              <el-button size="small" plain :loading="testingId === p.id" @click="testProvider(p)">
                <el-icon><Connection /></el-icon> 测试连通
              </el-button>
              <el-button size="small" plain @click="openEditProvider(p)">编辑 / 管理模型</el-button>
              <el-button size="small" type="danger" plain @click="deleteProvider(p)">删除</el-button>
            </div>
          </div>
        </div>

        <div v-else class="empty-card">
          <el-empty description="尚未添加任何对话大模型 API，选择常见厂商或自定义 OpenAI 兼容接口 30 秒接入">
            <el-button type="primary" @click="openVendorPicker">选择模型供应商</el-button>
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
              <el-button size="small" plain :loading="syncingId === m.id" @click="syncMcp(m)">
                <el-icon><Refresh /></el-icon> 发现工具
              </el-button>
              <el-button size="small" plain @click="openMcpModal(m)">编辑</el-button>
              <el-button size="small" type="danger" plain @click="deleteMcp(m)">删除</el-button>
            </div>
          </div>
        </div>
      </el-tab-pane>
    </el-tabs>

    <!-- 2-Step Provider Modal: Step 1 Icon Vendor Picker -> Step 2 Configuration -->
    <el-dialog
      v-model="pDialog"
      :title="dialogTitle"
      :width="modalStep === 'pick' ? '680px' : '600px'"
    >
      <!-- STEP 1: Searchable Vendor Picker with Brand Icons -->
      <div v-if="modalStep === 'pick'" class="vendor-picker">
        <el-input
          v-model="vendorQuery"
          clearable
          placeholder="搜索供应商名称或域名，例如 deepseek、kimi、千问、openai、openrouter…"
          class="vendor-search"
        >
          <template #prefix>
            <el-icon><Search /></el-icon>
          </template>
        </el-input>

        <div class="cat-pills">
          <button
            v-for="c in categories"
            :key="c.key"
            class="cat-pill"
            :class="{ active: activeCategory === c.key }"
            @click="activeCategory = c.key"
          >
            <span>{{ c.label }}</span>
            <span class="cat-cnt">{{ c.count }}</span>
          </button>
        </div>

        <div class="vendor-grid">
          <button
            v-for="pr in filteredPresets"
            :key="pr.providerType"
            class="vendor-card"
            :class="{ custom: pr.providerType === 'CUSTOM' }"
            @click="selectPresetAndConfigure(pr)"
          >
            <ProviderIcon :type="pr.providerType" :size="36" />
            <div class="vendor-info">
              <div class="vendor-title">{{ pr.name }}</div>
              <div class="vendor-domain">{{ pr.domain || pr.baseUrl }}</div>
            </div>
            <el-icon class="vendor-arrow"><ArrowRight /></el-icon>
          </button>
        </div>

        <div v-if="!filteredPresets.length" class="vendor-empty">
          <span>未找到匹配的预置厂商，可直接添加</span>
          <el-button size="small" type="primary" @click="startCustomVendor">自定义 OpenAI 兼容接口</el-button>
        </div>
      </div>

      <!-- STEP 2: Configure Provider & Multi-Model Tags -->
      <div v-else>
        <div class="selected-banner">
          <ProviderIcon :type="pForm.providerType" :base-url="pForm.baseUrl" :name="pForm.name" :size="34" />
          <div class="selected-meta">
            <div class="selected-name">{{ pForm.name || '自定义 OpenAI 兼容供应商' }}</div>
            <div class="selected-sub">{{ pForm.providerType || 'CUSTOM' }} · OpenAI 兼容协议</div>
          </div>
          <el-button v-if="!pEditId" size="small" text @click="modalStep = 'pick'">
            ← 更换厂商
          </el-button>
        </div>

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
      </div>

      <template #footer v-if="modalStep === 'form'">
        <el-button @click="pDialog = false">取消</el-button>
        <el-button type="primary" :loading="savingProvider" @click="saveProvider">保存配置</el-button>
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
        <el-form-item label="自定义请求头（JSON，可选）">
          <el-input
            v-model="mForm.headersText"
            type="textarea"
            :rows="4"
            placeholder='{"Authorization": "Bearer ...", "X-Api-Key": "..."}'
          />
          <div class="chip-hint">`******` 为已保存的密钥掩码，保持不变将保留原凭证；填入新值则更新。敏感请求头不会明文回显。</div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="mDialog = false">取消</el-button>
        <el-button type="primary" :loading="savingMcp" @click="saveMcp">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, reactive, computed, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import request from '../../api/request'
import ProviderIcon from '../../components/ProviderIcon.vue'
import {
  sanitizeProviderPayload,
  validateProviderForm,
  validateMcpForm,
} from '../../utils/formRules'
import { isMaskedSecret } from '../../utils/settingsGuard.mjs'

const activeTab = ref('providers')
const providers = ref([])
const presets = ref([])
const mcpServers = ref([])
const syncingId = ref(null)
const testingId = ref(null)
const fetchingModels = ref(false)
const savingProvider = ref(false)
const savingMcp = ref(false)
const newModelInput = ref('')
let loadSeq = 0
// 供应商配置表单会话序号：切换厂商/编辑目标时自增，用于丢弃在途的旧目标响应（防串表单）。
let pFormSeq = 0

const pDialog = ref(false)
const modalStep = ref('pick')
const vendorQuery = ref('')
const activeCategory = ref('ALL')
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
  headersText: '',
})

/**
 * 将后端返回的 headers Map（敏感值已是 `******` 掩码）序列化为表单 JSON 文本。
 * 不做任何明文还原；null/空/非对象输入降级为空串。
 */
function serializeMcpHeaders(headers) {
  if (!headers || typeof headers !== 'object' || Array.isArray(headers)) return ''
  const entries = Object.entries(headers).filter(([, v]) => v != null)
  if (!entries.length) return ''
  return JSON.stringify(Object.fromEntries(entries), null, 2)
}

/**
 * 解析表单中的 headers JSON 文本。
 * - 空文本：返回 headers=undefined（提交时省略字段，后端按缺省/空整图保留已存凭证）；
 * - 合法对象：值统一转字符串；非法 JSON / 非对象：返回错误提示，不发请求。
 */
function parseMcpHeadersText(text) {
  const raw = (text || '').trim()
  if (!raw) return { ok: true, headers: undefined }
  let parsed
  try {
    parsed = JSON.parse(raw)
  } catch {
    return { ok: false, message: '自定义请求头不是合法 JSON，请检查后再保存' }
  }
  if (parsed == null || typeof parsed !== 'object' || Array.isArray(parsed)) {
    return { ok: false, message: '自定义请求头需为 JSON 对象，例如 {"Content-Type": "application/json"}' }
  }
  const headers = {}
  for (const [k, v] of Object.entries(parsed)) {
    headers[k] = v == null ? '' : String(v)
  }
  return { ok: true, headers }
}

const FEATURED_TYPES = ['DEEPSEEK', 'DASHSCOPE', 'MOONSHOT', 'OPENAI', 'OLLAMA']

const featuredPresets = computed(() => {
  const byType = new Map(presets.value.map((p) => [p.providerType, p]))
  const picked = FEATURED_TYPES.map((t) => byType.get(t)).filter(Boolean)
  return picked.length ? picked : presets.value.slice(0, 5)
})

const categories = computed(() => {
  const all = presets.value
  const countOf = (cat) => all.filter((p) => (p.category || 'CUSTOM') === cat).length
  return [
    { key: 'ALL', label: '全部', count: all.length },
    { key: 'CN', label: '国内厂商', count: countOf('CN') },
    { key: 'GLOBAL', label: '国际厂商', count: countOf('GLOBAL') },
    { key: 'PLATFORM', label: '聚合与本地', count: countOf('PLATFORM') },
    { key: 'CUSTOM', label: '自定义', count: countOf('CUSTOM') },
  ]
})

const filteredPresets = computed(() => {
  const q = vendorQuery.value.trim().toLowerCase()
  return presets.value.filter((pr) => {
    const catOk = activeCategory.value === 'ALL' || (pr.category || 'CUSTOM') === activeCategory.value
    if (!catOk) return false
    if (!q) return true
    const hay = `${pr.name || ''} ${pr.providerType || ''} ${pr.domain || ''} ${pr.baseUrl || ''}`.toLowerCase()
    return hay.includes(q)
  })
})

const dialogTitle = computed(() => {
  if (pEditId.value) return '编辑 API 模型供应商'
  return modalStep.value === 'pick' ? '选择模型供应商' : '配置 API 模型供应商'
})

onMounted(loadAll)

async function loadAll() {
  const seq = ++loadSeq
  const [pList, prList, mList] = await Promise.all([
    request.get('/providers'),
    request.get('/providers/presets'),
    request.get('/mcp'),
  ])
  // 连续刷新 / 切换视图后旧响应不得覆盖新列表
  if (seq !== loadSeq) return
  providers.value = pList || []
  presets.value = prList || []
  mcpServers.value = mList || []
}

function openVendorPicker() {
  pFormSeq += 1
  pEditId.value = null
  vendorQuery.value = ''
  activeCategory.value = 'ALL'
  modalStep.value = 'pick'
  pDialog.value = true
}

function selectPresetAndConfigure(preset) {
  pFormSeq += 1
  pEditId.value = null
  newModelInput.value = ''
  const models = Array.isArray(preset.models) ? [...preset.models] : preset.defaultModel ? [preset.defaultModel] : []
  Object.assign(pForm, {
    name: preset.providerType === 'CUSTOM' ? '' : preset.name,
    providerType: preset.providerType || 'CUSTOM',
    baseUrl: preset.providerType === 'CUSTOM' ? '' : preset.baseUrl,
    completionsPath: preset.completionsPath || '/v1/chat/completions',
    apiKey: '',
    defaultModel: preset.defaultModel || models[0] || '',
    models,
    enabled: true,
  })
  modalStep.value = 'form'
  pDialog.value = true
}

function startCustomVendor() {
  const customPreset = presets.value.find((p) => p.providerType === 'CUSTOM') || {
    name: '',
    providerType: 'CUSTOM',
    baseUrl: '',
    completionsPath: '/v1/chat/completions',
    defaultModel: '',
    models: [],
  }
  selectPresetAndConfigure(customPreset)
}

function openEditProvider(row) {
  pFormSeq += 1
  pEditId.value = row.id
  newModelInput.value = ''
  const models = Array.isArray(row.models) && row.models.length ? [...row.models] : row.defaultModel ? [row.defaultModel] : []
  Object.assign(pForm, {
    name: row.name,
    providerType: row.providerType || 'CUSTOM',
    baseUrl: row.baseUrl,
    completionsPath: row.completionsPath || '/v1/chat/completions',
    apiKey: '',
    defaultModel: row.defaultModel || models[0] || '',
    models,
    enabled: row.enabled,
  })
  modalStep.value = 'form'
  pDialog.value = true
}

function addCustomModel() {
  const raw = newModelInput.value.trim()
  if (!raw) return
  const parts = raw.split(/[\s,，]+/).map((s) => s.trim()).filter(Boolean)
  for (const m of parts) {
    if (!pForm.models.includes(m)) {
      pForm.models.push(m)
    }
  }
  if (!pForm.defaultModel && pForm.models.length) {
    pForm.defaultModel = pForm.models[0]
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
  if (fetchingModels.value) return
  if (!pForm.baseUrl.trim()) {
    ElMessage.warning('请先填写 API Base URL')
    return
  }
  const session = pFormSeq
  fetchingModels.value = true
  try {
    const list = (await request.post('/providers/fetch-models', {
      baseUrl: pForm.baseUrl.trim(),
      // 掩码占位不是真实 Key：不随拉模型请求回传
      apiKey: isMaskedSecret(pForm.apiKey) ? '' : pForm.apiKey.trim(),
    })) || []
    // 等待期间已切换厂商/编辑目标：丢弃旧响应，避免把旧目标的模型合并进新表单
    if (session !== pFormSeq) return
    if (!list.length) {
      ElMessage.warning('远端未返回可用模型，请手动输入模型 ID')
      return
    }
    const merged = Array.from(new Set([...pForm.models, ...list]))
    pForm.models = merged
    if (!pForm.defaultModel) pForm.defaultModel = merged[0]
    ElMessage.success(`成功拉取 ${list.length} 个模型，已合并到模型列表`)
  } finally {
    fetchingModels.value = false
  }
}

async function saveProvider() {
  if (savingProvider.value) return // 并发点击重复提交防护
  if (newModelInput.value.trim()) addCustomModel()
  const check = validateProviderForm(pForm)
  if (!check.ok) {
    ElMessage.warning(check.message)
    return
  }
  // 编辑时空 API Key 会被剔除（保留原密钥），避免误清空；字段统一 trim / 去重
  const payload = sanitizeProviderPayload(pForm, { isEdit: !!pEditId.value })
  // 后端回传的掩码占位（xxxx****xxxx / ****）视为未改动：从载荷剔除，绝不当新 Key 覆盖真 Key
  if (isMaskedSecret(payload.apiKey)) delete payload.apiKey
  savingProvider.value = true
  try {
    if (pEditId.value) await request.put(`/providers/${pEditId.value}`, payload)
    else await request.post('/providers', payload)
    ElMessage.success('API 模型供应商已保存')
    pDialog.value = false
    await loadAll()
  } finally {
    savingProvider.value = false
  }
}

async function deleteProvider(row) {
  try {
    await ElMessageBox.confirm(`确认删除供应商「${row.name}」？`, '提示', { type: 'warning' })
  } catch {
    return // 用户取消 / 关闭弹窗
  }
  await request.delete(`/providers/${row.id}`)
  ElMessage.success('已删除')
  await loadAll()
}

async function testProvider(row) {
  if (testingId.value) return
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
      headersText: serializeMcpHeaders(row.headers),
    })
  } else {
    mEditId.value = null
    Object.assign(mForm, { name: '', description: '', transportType: 'SSE', endpointUrl: '', enabled: true, headersText: '' })
  }
  mDialog.value = true
}

async function saveMcp() {
  if (savingMcp.value) return // 并发点击重复提交防护
  const check = validateMcpForm(mForm)
  if (!check.ok) {
    ElMessage.warning(check.message)
    return
  }
  const headersParsed = parseMcpHeadersText(mForm.headersText)
  if (!headersParsed.ok) {
    ElMessage.warning(headersParsed.message)
    return
  }
  const payload = {
    name: mForm.name.trim(),
    description: (mForm.description || '').trim(),
    transportType: (mForm.transportType || 'SSE').trim().toUpperCase(),
    endpointUrl: mForm.endpointUrl.trim(),
    enabled: mForm.enabled !== false,
  }
  // 空文本省略 headers 字段：后端对缺省/空整图保留已存凭证；掩码值原样回传由后端回填原值。
  if (headersParsed.headers !== undefined) payload.headers = headersParsed.headers
  savingMcp.value = true
  try {
    if (mEditId.value) await request.put(`/mcp/${mEditId.value}`, payload)
    else await request.post('/mcp', payload)
    ElMessage.success('MCP Server 已保存')
    mDialog.value = false
    await loadAll()
  } finally {
    savingMcp.value = false
  }
}

async function syncMcp(row) {
  if (syncingId.value) return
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
  try {
    await ElMessageBox.confirm(`确认删除 MCP Server「${row.name}」？`, '提示', { type: 'warning' })
  } catch {
    return // 用户取消 / 关闭弹窗
  }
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
  display: inline-flex;
  align-items: center;
  gap: 6px;
  background: #ffffff;
  border: 1px solid var(--border-strong);
  color: var(--text-main);
  padding: 4px 10px 4px 6px;
  border-radius: 6px;
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
  transition: background 0.12s, border-color 0.12s, box-shadow 0.12s;
}
.preset-chip:hover {
  border-color: var(--primary);
  box-shadow: 0 1px 4px rgba(0, 0, 0, 0.06);
}
.chip-ico {
  border: none !important;
  box-shadow: none !important;
  background: transparent !important;
}
.more-chip {
  padding: 4px 10px;
  color: var(--text-sub);
  background: var(--bg-elevated);
  border-color: transparent;
}
.more-chip:hover {
  color: var(--text-main);
  border-color: var(--border-strong);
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
  transition: border-color 0.14s, background 0.14s, box-shadow 0.14s;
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
.p-badge.mcp {
  width: 38px;
  height: 38px;
  border-radius: 9px;
  background: var(--amber-soft);
  border: 1px solid rgba(180, 83, 9, 0.22);
  color: var(--amber);
  font-weight: 700;
  font-size: 11px;
  font-family: ui-monospace, SFMono-Regular, monospace;
  display: flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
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

/* ===== Step 1: Icon Vendor Picker ===== */
.vendor-picker {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.cat-pills {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
.cat-pill {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 28px;
  padding: 0 10px;
  border-radius: 6px;
  border: 1px solid var(--border);
  background: var(--bg-surface);
  color: var(--text-sub);
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
  transition: background 0.12s, color 0.12s, border-color 0.12s;
}
.cat-pill:hover {
  color: var(--text-main);
  border-color: var(--border-strong);
}
.cat-pill.active {
  background: var(--primary);
  border-color: var(--primary);
  color: #ffffff;
}
.cat-cnt {
  font-size: 11px;
  opacity: 0.72;
  font-family: ui-monospace, SFMono-Regular, monospace;
}

.vendor-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 9px;
  max-height: 380px;
  overflow-y: auto;
  padding-right: 2px;
}
@media (max-width: 640px) {
  .vendor-grid {
    grid-template-columns: 1fr;
  }
}

.vendor-card {
  display: flex;
  align-items: center;
  gap: 11px;
  padding: 11px 12px;
  border-radius: 8px;
  border: 1px solid var(--border);
  background: #ffffff;
  text-align: left;
  cursor: pointer;
  transition: border-color 0.12s, background 0.12s, box-shadow 0.12s;
}
.vendor-card:hover {
  border-color: var(--primary);
  background: var(--bg-surface);
  box-shadow: 0 2px 6px rgba(0, 0, 0, 0.04);
}
.vendor-card.custom {
  border-style: dashed;
  background: var(--bg-surface);
}
.vendor-info {
  flex: 1;
  min-width: 0;
}
.vendor-title {
  font-size: 13.5px;
  font-weight: 600;
  color: var(--text-main);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.vendor-domain {
  font-size: 11.5px;
  color: var(--text-muted);
  margin-top: 2px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  font-family: ui-monospace, SFMono-Regular, monospace;
}
.vendor-arrow {
  color: var(--text-muted);
  opacity: 0;
  transition: opacity 0.12s, transform 0.12s;
}
.vendor-card:hover .vendor-arrow {
  opacity: 1;
  color: var(--text-main);
  transform: translateX(2px);
}
.vendor-empty {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 10px;
  padding: 28px 12px;
  font-size: 12.5px;
  color: var(--text-sub);
}

/* ===== Step 2: Selected Vendor Banner ===== */
.selected-banner {
  display: flex;
  align-items: center;
  gap: 11px;
  padding: 10px 12px;
  margin-bottom: 16px;
  border-radius: 8px;
  background: var(--bg-surface);
  border: 1px solid var(--border);
}
.selected-meta {
  flex: 1;
  min-width: 0;
}
.selected-name {
  font-size: 13.5px;
  font-weight: 600;
  color: var(--text-main);
}
.selected-sub {
  font-size: 11.5px;
  color: var(--text-muted);
  font-family: ui-monospace, SFMono-Regular, monospace;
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
