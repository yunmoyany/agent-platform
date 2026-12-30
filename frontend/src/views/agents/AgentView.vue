<template>
  <div class="page-wrap">
    <div class="page-header">
      <div>
        <h2>Agent 工坊</h2>
        <p>自定义智能体人设 Prompt、绑定多模型供应商、勾选内置/MCP 工具与专属知识库</p>
      </div>
      <el-button type="primary" @click="openEditor()">
        <el-icon><Plus /></el-icon> 新建智能体
      </el-button>
    </div>

    <div class="agent-grid">
      <div v-for="a in agents" :key="a.id" class="agent-card">
        <div class="card-top">
          <div class="card-icon">
            <el-icon :size="20"><MagicStick /></el-icon>
          </div>
          <div class="card-meta">
            <div class="card-name">
              <span>{{ a.name }}</span>
              <el-tag v-if="a.builtin" size="small" type="info" effect="plain">内置</el-tag>
            </div>
            <div class="card-model">{{ a.modelName || '跟随默认 API 模型' }} · T={{ a.temperature }}</div>
          </div>
        </div>

        <p class="card-desc">{{ a.description || '暂无描述' }}</p>

        <div class="card-tags">
          <el-tag v-for="t in a.enabledTools" :key="t" size="small" effect="light">{{ t }}</el-tag>
          <el-tag v-if="a.kbIds?.length" size="small" type="success">知识库 ×{{ a.kbIds.length }}</el-tag>
          <el-tag v-if="a.mcpServerIds?.length" size="small" type="warning">MCP ×{{ a.mcpServerIds.length }}</el-tag>
        </div>

        <div class="card-actions">
          <el-button size="small" type="primary" plain @click="router.push('/chat')">去对话</el-button>
          <el-button size="small" @click="openEditor(a)">{{ a.builtin ? '查看/复制' : '编辑' }}</el-button>
          <el-button v-if="!a.builtin" size="small" type="danger" plain @click="remove(a)">删除</el-button>
        </div>
      </div>
    </div>

    <el-dialog v-model="dialogVisible" :title="editingId ? '编辑智能体' : '新建智能体'" width="680px">
      <el-form :model="form" label-width="110px">
        <el-form-item label="名称" required>
          <el-input v-model="form.name" placeholder="例如：Java 架构评审助手" />
        </el-form-item>
        <el-form-item label="简介">
          <el-input v-model="form.description" placeholder="一句话说明这个智能体擅长什么" />
        </el-form-item>
        <el-form-item label="System Prompt" required>
          <el-input v-model="form.systemPrompt" type="textarea" :rows="4" placeholder="定义智能体角色、行为准则与输出风格" />
        </el-form-item>
        <el-row :gutter="14">
          <el-col :span="12">
            <el-form-item label="模型供应商">
              <el-select v-model="form.providerId" clearable placeholder="默认系统供应商" style="width: 100%" @change="onProviderChange">
                <el-option v-for="p in providers" :key="p.id" :label="`${p.name} (${p.defaultModel})`" :value="p.id" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="模型名称">
              <el-select
                v-model="form.modelName"
                filterable
                allow-create
                default-first-option
                clearable
                placeholder="留空则跟随所选供应商默认模型"
                style="width: 100%"
              >
                <el-option v-for="m in activeProviderModels" :key="m" :label="m" :value="m" />
              </el-select>
            </el-form-item>
          </el-col>
        </el-row>
        <el-row :gutter="14">
          <el-col :span="12">
            <el-form-item label="温度 (Temp)">
              <el-slider v-model="form.temperature" :min="0" :max="2" :step="0.1" show-input />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="历史记忆条数">
              <el-input-number v-model="form.maxHistory" :min="2" :max="60" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-form-item label="启用内置工具">
          <el-checkbox-group v-model="form.enabledTools">
            <el-checkbox v-for="t in toolCatalog" :key="t.name" :value="t.name">
              {{ t.label }} ({{ t.name }})
            </el-checkbox>
            <el-checkbox value="searchKnowledgeBase">知识库混合检索 (searchKnowledgeBase)</el-checkbox>
          </el-checkbox-group>
        </el-form-item>
        <el-form-item label="人工审批 HITL">
          <el-checkbox-group v-model="form.approvalTools">
            <el-checkbox value="executeReadOnlySql">Text-to-SQL 查询前需审批 (executeReadOnlySql)</el-checkbox>
            <el-checkbox value="executeSandboxPython">沙箱代码执行前需审批 (executeSandboxPython)</el-checkbox>
            <el-checkbox value="webSearch">联网搜索前需审批 (webSearch)</el-checkbox>
            <el-checkbox value="__MCP__">所有外部 MCP 工具调用前需审批 (__MCP__)</el-checkbox>
          </el-checkbox-group>
        </el-form-item>
        <el-form-item label="绑定知识库">
          <el-select v-model="form.kbIds" multiple clearable placeholder="可选：限定检索范围" style="width: 100%">
            <el-option v-for="kb in kbs" :key="kb.id" :label="`${kb.name} (${kb.docCount} 篇)`" :value="kb.id" />
          </el-select>
        </el-form-item>
        <el-row :gutter="14">
          <el-col :span="12">
            <el-form-item label="RAG Top-K">
              <el-input-number v-model="form.ragTopK" :min="1" :max="15" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="相似度阈值">
              <el-input-number v-model="form.ragThreshold" :min="0" :max="1" :step="0.05" :precision="2" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-form-item label="挂载 MCP 服务">
          <el-select v-model="form.mcpServerIds" multiple clearable placeholder="可选：接入外部 MCP 工具" style="width: 100%">
            <el-option v-for="m in mcpServers" :key="m.id" :label="`${m.name} (${m.tools?.length || 0} 工具)`" :value="m.id" />
          </el-select>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, reactive, computed, onMounted } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import request from '../../api/request'
import { clampNumber } from '../../utils/pageHelper'
import { validateAgentForm } from '../../utils/formRules'

const router = useRouter()
const agents = ref([])
const providers = ref([])
const kbs = ref([])
const mcpServers = ref([])
const toolCatalog = ref([])
const dialogVisible = ref(false)
const editingId = ref(null)
const saving = ref(false)
const removing = ref(false)
let loadSeq = 0

const form = reactive({
  name: '',
  description: '',
  systemPrompt: '',
  providerId: null,
  modelName: '',
  temperature: 0.7,
  maxHistory: 20,
  enabledTools: ['getCurrentTime', 'calculate', 'webSearch', 'inspectAnalyticsTables', 'executeReadOnlySql', 'getWeather', 'searchKnowledgeBase'],
  approvalTools: ['executeReadOnlySql'],
  kbIds: [],
  mcpServerIds: [],
  ragTopK: 5,
  ragThreshold: 0.35,
})

const activeProviderModels = computed(() => {
  const p = providers.value.find((x) => x.id === form.providerId) || providers.value[0]
  if (!p) return []
  return p.models?.length ? p.models : (p.defaultModel ? [p.defaultModel] : [])
})

onMounted(loadAll)

async function loadAll() {
  const seq = ++loadSeq
  const [a, p, k, m, tc] = await Promise.all([
    request.get('/agents'),
    request.get('/providers'),
    request.get('/kb/bases'),
    request.get('/mcp'),
    request.get('/chat/tools/catalog'),
  ])
  // 连续刷新时旧响应不得覆盖新列表
  if (seq !== loadSeq) return
  agents.value = a || []
  providers.value = p || []
  kbs.value = k || []
  mcpServers.value = m || []
  toolCatalog.value = tc || []
}

function openEditor(agent) {
  if (agent && !agent.builtin) {
    editingId.value = agent.id
    Object.assign(form, {
      name: agent.name,
      description: agent.description || '',
      systemPrompt: agent.systemPrompt || '',
      providerId: agent.providerId,
      modelName: agent.modelName || '',
      temperature: agent.temperature ?? 0.7,
      maxHistory: agent.maxHistory ?? 20,
      enabledTools: [...(agent.enabledTools || [])],
      approvalTools: [...(agent.approvalTools || [])],
      kbIds: [...(agent.kbIds || [])],
      mcpServerIds: [...(agent.mcpServerIds || [])],
      ragTopK: agent.ragTopK ?? 5,
      ragThreshold: agent.ragThreshold ?? 0.35,
    })
  } else if (agent && agent.builtin) {
    editingId.value = null
    Object.assign(form, {
      name: `${agent.name}（副本）`,
      description: agent.description || '',
      systemPrompt: agent.systemPrompt || '',
      providerId: agent.providerId,
      modelName: agent.modelName || '',
      temperature: agent.temperature ?? 0.7,
      maxHistory: agent.maxHistory ?? 20,
      enabledTools: [...(agent.enabledTools || [])],
      approvalTools: [...(agent.approvalTools || [])],
      kbIds: [...(agent.kbIds || [])],
      mcpServerIds: [...(agent.mcpServerIds || [])],
      ragTopK: agent.ragTopK ?? 5,
      ragThreshold: agent.ragThreshold ?? 0.35,
    })
  } else {
    editingId.value = null
    Object.assign(form, {
      name: '',
      description: '',
      systemPrompt: '你是一个专业、严谨的 AI 智能体助手。',
      providerId: providers.value[0]?.id || null,
      modelName: providers.value[0]?.defaultModel || '',
      temperature: 0.7,
      maxHistory: 20,
      enabledTools: ['getCurrentTime', 'calculate', 'webSearch', 'inspectAnalyticsTables', 'executeReadOnlySql', 'getWeather', 'searchKnowledgeBase'],
      approvalTools: ['executeReadOnlySql'],
      kbIds: [],
      mcpServerIds: [],
      ragTopK: 5,
      ragThreshold: 0.35,
    })
  }
  dialogVisible.value = true
}

function onProviderChange(pid) {
  const p = providers.value.find((x) => x.id === pid)
  if (p?.defaultModel) form.modelName = p.defaultModel
}

async function save() {
  if (saving.value) return // 并发点击重复提交防护
  const check = validateAgentForm(form)
  if (!check.ok) {
    ElMessage.warning(check.message)
    return
  }
  const payload = {
    name: form.name.trim(),
    description: (form.description || '').trim(),
    systemPrompt: (form.systemPrompt || '').trim(),
    providerId: form.providerId ?? null,
    modelName: (form.modelName || '').trim(),
    // 与后端 AgentService.applyFields 的收敛区间保持一致：temp [0,2]、maxHistory [2,60]、
    // ragTopK [1,15]、ragThreshold [0,1]；清空导致的 NaN 回退默认值，避免 400。
    temperature: clampNumber(form.temperature, 0, 2, 0.7),
    maxHistory: clampNumber(form.maxHistory, 2, 60, 20),
    enabledTools: [...(form.enabledTools || [])],
    approvalTools: [...(form.approvalTools || [])],
    kbIds: [...(form.kbIds || [])],
    mcpServerIds: [...(form.mcpServerIds || [])],
    ragTopK: clampNumber(form.ragTopK, 1, 15, 5),
    ragThreshold: clampNumber(form.ragThreshold, 0, 1, 0.35),
  }
  saving.value = true
  try {
    if (editingId.value) {
      await request.put(`/agents/${editingId.value}`, payload)
    } else {
      await request.post('/agents', payload)
    }
    ElMessage.success('保存成功')
    dialogVisible.value = false
    await loadAll()
  } finally {
    saving.value = false
  }
}

async function remove(agent) {
  if (removing.value) return
  try {
    await ElMessageBox.confirm(`确认删除智能体「${agent.name}」吗？`, '提示', { type: 'warning' })
  } catch {
    return // 用户取消 / 关闭弹窗
  }
  removing.value = true
  try {
    await request.delete(`/agents/${agent.id}`)
    ElMessage.success('已删除')
    await loadAll()
  } finally {
    removing.value = false
  }
}
</script>

<style scoped>
.page-wrap {
  height: 100%;
  padding: 22px 26px;
  overflow-y: auto;
  background: var(--bg-canvas);
}
.page-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 18px;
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

.agent-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(310px, 1fr));
  gap: 12px;
}
.agent-card {
  background: var(--bg-surface);
  border: 1px solid var(--border);
  border-radius: 8px;
  padding: 16px;
  display: flex;
  flex-direction: column;
  gap: 12px;
  transition: border-color 0.14s, background 0.14s;
}
.agent-card:hover {
  border-color: var(--border-strong);
  background: #ffffff;
  box-shadow: 0 2px 8px rgba(0, 0, 0, 0.04);
}
.card-top {
  display: flex;
  gap: 11px;
  align-items: center;
}
.card-icon {
  width: 34px;
  height: 34px;
  border-radius: 7px;
  background: var(--primary-light);
  border: 1px solid var(--border);
  color: var(--text-main);
  display: flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}
.card-name {
  display: flex;
  align-items: center;
  gap: 7px;
  font-weight: 600;
  font-size: 14px;
  color: var(--text-main);
}
.card-model {
  font-size: 11.5px;
  color: var(--text-muted);
  margin-top: 2px;
  font-family: ui-monospace, SFMono-Regular, monospace;
}
.card-desc {
  font-size: 12.5px;
  color: var(--text-sub);
  line-height: 1.6;
  min-height: 38px;
}
.card-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
}
.card-actions {
  margin-top: auto;
  padding-top: 10px;
  border-top: 1px solid var(--border-subtle);
  display: flex;
  gap: 7px;
}
</style>
