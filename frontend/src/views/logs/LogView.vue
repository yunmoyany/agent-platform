<template>
  <div class="log-page">
    <div class="page-header">
      <div>
        <h2>可观测与工具审计台</h2>
        <p>实时追踪智能体每一次内置工具 / RAG 检索 / MCP 外部工具调用的入参、结果、耗时与 Token 消耗</p>
      </div>
      <el-button @click="refreshAll">
        <el-icon><Refresh /></el-icon> 刷新数据
      </el-button>
    </div>

    <!-- KPI Cards -->
    <div class="kpi-grid">
      <div class="kpi-card">
        <div class="kpi-label">工具调用总次数</div>
        <div class="kpi-val">{{ stats.totalCalls ?? 0 }}</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">调用成功率</div>
        <div class="kpi-val green">{{ stats.successRate ?? 100 }}%</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">平均执行耗时</div>
        <div class="kpi-val">{{ stats.avgLatencyMs ?? 0 }} <small>ms</small></div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">累计 Token 消耗</div>
        <div class="kpi-val primary">{{ stats.totalTokens ?? 0 }}</div>
        <div class="kpi-sub">in {{ stats.promptTokens ?? 0 }} / out {{ stats.completionTokens ?? 0 }}</div>
      </div>
    </div>

    <!-- Top Tools -->
    <div v-if="stats.topTools?.length" class="card top-tools">
      <div class="card-title">高频工具排行</div>
      <div class="top-pills">
        <el-tag v-for="t in stats.topTools" :key="t.toolName" size="large" effect="light">
          <strong>{{ t.toolName }}</strong> · {{ t.count }} 次
        </el-tag>
      </div>
    </div>

    <!-- Tabs: Tool Audit Logs & HITL Approval History -->
    <div class="card">
      <el-tabs v-model="activeTab">
        <el-tab-pane label="工具调用审计日志" name="tools">
          <div class="filter-bar">
            <el-input v-model="filters.toolName" placeholder="按工具名搜索" clearable style="width: 220px" @keydown.enter="loadLogs(1)" />
            <el-select v-model="filters.toolSource" placeholder="工具来源" clearable style="width: 140px" @change="loadLogs(1)">
              <el-option label="内置工具" value="BUILTIN" />
              <el-option label="RAG 检索" value="RAG" />
              <el-option label="MCP 工具" value="MCP" />
            </el-select>
            <el-select v-model="filters.status" placeholder="执行状态" clearable style="width: 130px" @change="loadLogs(1)">
              <el-option label="SUCCESS" value="SUCCESS" />
              <el-option label="ERROR" value="ERROR" />
              <el-option label="REJECTED" value="REJECTED" />
            </el-select>
            <el-button type="primary" @click="loadLogs(1)">查询</el-button>
          </div>

          <el-table :data="logs" stripe v-loading="loading">
            <el-table-column prop="id" label="ID" width="60" />
            <el-table-column prop="toolName" label="工具名" width="165" />
            <el-table-column prop="toolSource" label="来源" width="90">
              <template #default="{ row }">
                <el-tag size="small" :type="row.toolSource === 'RAG' ? 'success' : row.toolSource === 'MCP' ? 'warning' : 'info'">
                  {{ row.toolSource }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="status" label="状态" width="95">
              <template #default="{ row }">
                <el-tag size="small" :type="row.status === 'SUCCESS' ? 'success' : row.status === 'REJECTED' ? 'warning' : 'danger'">{{ row.status }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="costTimeMs" label="耗时 (ms)" width="90" />
            <el-table-column prop="toolParams" label="入参摘要" min-width="170" show-overflow-tooltip />
            <el-table-column prop="traceId" label="TraceId" width="145" show-overflow-tooltip />
            <el-table-column prop="createdTime" label="调用时间" width="155" />
            <el-table-column label="详情" width="68" fixed="right">
              <template #default="{ row }">
                <el-button link type="primary" size="small" @click="openDetail(row)">查看</el-button>
              </template>
            </el-table-column>
          </el-table>

          <div class="pager">
            <el-pagination
              background
              layout="total, sizes, prev, pager, next"
              :total="total"
              :page-sizes="[10, 20, 50, 100]"
              :page-size="pageSize"
              :current-page="pageNum"
              @current-change="loadLogs"
              @size-change="onSizeChange"
            />
          </div>
        </el-tab-pane>

        <el-tab-pane :label="`HITL 人工审批记录 (${approvals.length})`" name="approvals">
          <el-table :data="approvals" stripe>
            <el-table-column prop="id" label="审批单号" width="165" />
            <el-table-column prop="toolName" label="高危工具" width="175" />
            <el-table-column prop="toolSource" label="来源" width="100">
              <template #default="{ row }">
                <el-tag size="small" type="warning">{{ row.toolSource }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="status" label="审批结论" width="110">
              <template #default="{ row }">
                <el-tag size="small" :type="row.status === 'APPROVED' ? 'success' : row.status === 'PENDING' ? 'warning' : 'danger'">
                  {{ row.status }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="toolParams" label="待审入参 / SQL" min-width="220" show-overflow-tooltip />
            <el-table-column prop="decisionNote" label="审批备注" width="160" show-overflow-tooltip />
            <el-table-column prop="createdTime" label="发起时间" width="165" />
            <el-table-column prop="decidedTime" label="决策时间" width="165" />
          </el-table>
        </el-tab-pane>
      </el-tabs>
    </div>

    <el-drawer v-model="drawerVisible" title="工具调用审计详情" size="520px" @close="activeRow = null">
      <div v-if="activeRow" class="detail-box">
        <el-descriptions :column="1" border size="small">
          <el-descriptions-item label="工具名">{{ activeRow.toolName }}</el-descriptions-item>
          <el-descriptions-item label="来源">{{ activeRow.toolSource }}</el-descriptions-item>
          <el-descriptions-item label="状态">{{ activeRow.status }}</el-descriptions-item>
          <el-descriptions-item label="耗时">{{ activeRow.costTimeMs }} ms</el-descriptions-item>
          <el-descriptions-item label="TraceId">{{ activeRow.traceId }}</el-descriptions-item>
          <el-descriptions-item label="调用时间">{{ activeRow.createdTime }}</el-descriptions-item>
        </el-descriptions>
        <h4>工具入参</h4>
        <pre class="json-pre">{{ activeRow.toolParams || '{}' }}</pre>
        <h4>返回结果</h4>
        <pre class="json-pre">{{ activeRow.toolResult || activeRow.errorMessage || '无' }}</pre>
      </div>
    </el-drawer>
  </div>
</template>

<script setup>
import { ref, reactive, onMounted } from 'vue'
import request from '../../api/request'
import { extractPage, normalizePageAfterDelete } from '../../utils/pageHelper'

const activeTab = ref('tools')
const stats = ref({})
const logs = ref([])
const approvals = ref([])
const loading = ref(false)
const pageNum = ref(1)
const pageSize = ref(20)
const total = ref(0)
const drawerVisible = ref(false)
const activeRow = ref(null)

let logsSeq = 0
let statsSeq = 0
let approvalsSeq = 0

const filters = reactive({
  toolName: '',
  toolSource: '',
  status: '',
})

onMounted(refreshAll)

async function refreshAll() {
  await Promise.all([loadStats(), loadLogs(1), loadApprovals()])
}

async function loadApprovals() {
  const seq = ++approvalsSeq
  const res = await request.get('/approvals')
  if (seq !== approvalsSeq) return
  approvals.value = res || []
}

async function loadStats() {
  const seq = ++statsSeq
  const res = await request.get('/logs/stats')
  if (seq !== statsSeq) return
  stats.value = res || {}
}

async function loadLogs(page = 1) {
  const seq = ++logsSeq
  pageNum.value = Number.isFinite(Number(page)) && Number(page) >= 1 ? Math.floor(Number(page)) : 1
  loading.value = true
  try {
    const res = await request.get('/logs/tools', {
      params: {
        toolName: filters.toolName || undefined,
        toolSource: filters.toolSource || undefined,
        status: filters.status || undefined,
        page: pageNum.value,
        size: pageSize.value,
      },
    })
    // 连续翻页 / 刷新时旧响应不得覆盖新列表
    if (seq !== logsSeq) return
    const { records, total: resTotal } = extractPage(res)
    total.value = resTotal
    // 当前页因过滤条件变化或删空后无数据时，回退到仍有数据的最后一页
    const back = normalizePageAfterDelete(pageNum.value, pageSize.value, resTotal)
    if (records.length === 0 && resTotal > 0 && back !== pageNum.value) {
      loadLogs(back)
      return
    }
    logs.value = records
  } finally {
    loading.value = false
  }
}

function onSizeChange(size) {
  pageSize.value = size
  loadLogs(1)
}

function openDetail(row) {
  activeRow.value = row
  drawerVisible.value = true
}
</script>

<style scoped>
.log-page {
  height: 100%;
  padding: 22px 26px;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 14px;
  background: var(--bg-canvas);
}
.page-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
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

.kpi-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(180px, 1fr));
  gap: 12px;
}
.kpi-card {
  background: var(--bg-surface);
  border: 1px solid var(--border);
  border-radius: 8px;
  padding: 15px 16px;
}
.kpi-label {
  font-size: 12px;
  color: var(--text-muted);
}
.kpi-val {
  font-size: 24px;
  font-weight: 700;
  margin-top: 6px;
  font-family: ui-monospace, SFMono-Regular, monospace;
  color: var(--text-main);
}
.kpi-val.green {
  color: var(--green);
}
.kpi-val.primary {
  color: var(--text-main);
}
.kpi-val small {
  font-size: 12px;
  font-weight: 500;
  color: var(--text-muted);
}
.kpi-sub {
  font-size: 11px;
  color: var(--text-muted);
  margin-top: 4px;
}

.card {
  background: var(--bg-surface);
  border: 1px solid var(--border);
  border-radius: 8px;
  padding: 16px;
}
.card-title {
  font-weight: 600;
  font-size: 13.5px;
  color: var(--text-main);
  margin-bottom: 10px;
}
.top-pills {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.filter-bar {
  display: flex;
  gap: 8px;
  margin-bottom: 12px;
  flex-wrap: wrap;
}
.pager {
  margin-top: 14px;
  display: flex;
  justify-content: flex-end;
}

.detail-box h4 {
  margin: 14px 0 6px;
  font-size: 12.5px;
  color: var(--text-sub);
}
.json-pre {
  background: var(--bg-surface);
  border: 1px solid var(--border);
  color: var(--text-main);
  padding: 12px;
  border-radius: 7px;
  white-space: pre-wrap;
  word-break: break-word;
  font-size: 12px;
  font-family: ui-monospace, SFMono-Regular, monospace;
  max-height: 280px;
  overflow-y: auto;
}
</style>
