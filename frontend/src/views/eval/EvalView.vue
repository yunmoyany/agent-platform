<template>
  <div class="eval-layout">
    <!-- Left: Datasets + Explicit Target KB Picker -->
    <aside class="eval-sidebar">
      <div class="side-head">
        <span>RAG 评测集</span>
        <el-button size="small" type="primary" @click="createDialog = true">
          <el-icon><Plus /></el-icon> 新建
        </el-button>
      </div>

      <div class="seed-box">
        <div class="seed-label">基准集目标知识库</div>
        <el-select v-model="seedKbId" placeholder="请选择目标知识库" size="small" style="width: 100%">
          <el-option v-for="kb in kbs" :key="kb.id" :label="`#${kb.id} ${kb.name} (${kb.docCount} 篇)`" :value="kb.id" />
        </el-select>
        <el-button
          class="seed-btn"
          type="success"
          plain
          size="small"
          :disabled="!seedKbId"
          :loading="seeding"
          @click="seedJavaBenchmark"
        >
          <el-icon><MagicStick /></el-icon> 一键生成 Java 24 题基准集
        </el-button>
      </div>

      <div class="ds-list">
        <div
          v-for="ds in datasets"
          :key="ds.id"
          class="ds-item"
          :class="{ active: ds.id === activeDsId }"
          @click="selectDataset(ds.id)"
        >
          <div class="ds-main">
            <div class="ds-name">{{ ds.name }}</div>
            <div class="ds-sub">{{ ds.caseCount }} 条用例 · KB #{{ ds.kbId }}</div>
          </div>
          <el-icon class="del-icon" @click.stop="removeDataset(ds)"><Delete /></el-icon>
        </div>
        <el-empty v-if="!datasets.length" description="暂无评测集" :image-size="60" />
      </div>
    </aside>

    <!-- Right: Metrics Comparison + Cases -->
    <section class="eval-main">
      <div v-if="activeDs" class="eval-header">
        <div>
          <h2>{{ activeDs.name }}</h2>
          <p>{{ activeDs.description || '公平交替冷启动，对比纯向量 (Qdrant + 千问 v4) vs 关键词 (MySQL) vs RRF 混合检索' }}</p>
        </div>
        <div class="run-controls">
          <el-tooltip
            :content="corpusExport.ready ? '仅导出参考答案语料（不含题干），可上传至目标知识库进行公平评测' : '当前评测集存在缺少参考答案的旧用例，已禁用不完整语料导出'"
            placement="top"
          >
            <el-button size="small" :disabled="!corpusExport.ready" @click="exportCorpus">
              <el-icon><Download /></el-icon> 导出纯答案语料
            </el-button>
          </el-tooltip>
          <span class="ctrl-label">Top-K</span>
          <el-input-number v-model="runTopK" :min="1" :max="15" size="small" style="width: 92px" />
          <span class="ctrl-label">阈值</span>
          <el-input-number v-model="runThreshold" :min="0" :max="0.9" :step="0.05" :precision="2" size="small" style="width: 100px" />
          <el-switch v-model="runRerank" active-text="gte-rerank-v2 精排" size="small" />
          <el-button type="primary" :loading="running" @click="runEval">
            <el-icon><VideoPlay /></el-icon> 运行 3 路对比评测
          </el-button>
        </div>
      </div>

      <el-tabs v-model="activeTab">
        <!-- Tab 1: Benchmark Report -->
        <el-tab-pane label="量化评测报告" name="report">
          <div v-if="latestRun" class="report-wrap">
            <div class="compare-grid">
              <div class="metric-card">
                <div class="m-head">
                  <span class="m-title">纯向量检索 (Vector)</span>
                  <el-tag size="small" type="info">Qdrant + 千问 v4</el-tag>
                </div>
                <div class="m-row">
                  <div><div class="m-label">Recall@{{ latestRun.topK }}</div><div class="m-num">{{ latestRun.vectorRecall }}%</div></div>
                  <div><div class="m-label">MRR@{{ latestRun.topK }}</div><div class="m-num">{{ latestRun.vectorMrr }}</div></div>
                  <div><div class="m-label">平均耗时</div><div class="m-num">{{ latestRun.vectorAvgMs }}<small>ms</small></div></div>
                </div>
                <el-progress :percentage="Math.round((latestRun.vectorMrr || 0) * 100)" :show-text="false" :stroke-width="6" color="#52525b" class="m-bar" />
              </div>

              <div class="metric-card">
                <div class="m-head">
                  <span class="m-title">纯关键词检索 (Keyword)</span>
                  <el-tag size="small" type="warning">MySQL Lexical</el-tag>
                </div>
                <div class="m-row">
                  <div><div class="m-label">Recall@{{ latestRun.topK }}</div><div class="m-num">{{ latestRun.keywordRecall }}%</div></div>
                  <div><div class="m-label">MRR@{{ latestRun.topK }}</div><div class="m-num">{{ latestRun.keywordMrr }}</div></div>
                  <div><div class="m-label">平均耗时</div><div class="m-num">{{ latestRun.keywordAvgMs }}<small>ms</small></div></div>
                </div>
                <el-progress :percentage="Math.round((latestRun.keywordMrr || 0) * 100)" :show-text="false" :stroke-width="6" color="#f59e0b" class="m-bar" />
              </div>

              <div class="metric-card highlight">
                <div class="m-head">
                  <span class="m-title">Hybrid + 精排 (Two-Stage)</span>
                  <el-tag size="small" type="success">交替冷启动公平评测</el-tag>
                </div>
                <div class="m-row">
                  <div><div class="m-label">Recall@{{ latestRun.topK }}</div><div class="m-num primary">{{ latestRun.hybridRecall }}%</div></div>
                  <div><div class="m-label">MRR@{{ latestRun.topK }}</div><div class="m-num primary">{{ latestRun.hybridMrr }}</div></div>
                  <div><div class="m-label">平均耗时</div><div class="m-num">{{ latestRun.hybridAvgMs }}<small>ms</small></div></div>
                </div>
                <el-progress :percentage="Math.round((latestRun.hybridMrr || 0) * 100)" :show-text="false" :stroke-width="6" color="#18181b" class="m-bar" />
              </div>
            </div>

            <div class="card">
              <div class="card-head">
                <span class="card-title">逐题召回排名明细（共 {{ latestRun.totalCases }} 题 · 运行时间 {{ latestRun.createdTime }}）</span>
                <el-select v-if="runs.length > 1" v-model="selectedRunId" size="small" style="width: 240px">
                  <el-option v-for="r in runs" :key="r.id" :label="`Run #${r.id} · Top-${r.topK} · Hybrid ${r.hybridRecall}%`" :value="r.id" />
                </el-select>
              </div>
              <el-table :data="runDetails" stripe size="small">
                <el-table-column prop="query" label="评测问题" min-width="220" />
                <el-table-column prop="expectedKeyword" label="期望命中关键词" width="160">
                  <template #default="{ row }"><el-tag size="small" effect="plain">{{ row.expectedKeyword }}</el-tag></template>
                </el-table-column>
                <el-table-column label="Vector 排名" width="100">
                  <template #default="{ row }">
                    <el-tag size="small" :type="row.vectorRank > 0 ? 'success' : 'danger'">
                      {{ row.vectorRank > 0 ? `#${row.vectorRank}` : '未命中' }}
                    </el-tag>
                  </template>
                </el-table-column>
                <el-table-column label="Keyword 排名" width="110">
                  <template #default="{ row }">
                    <el-tag size="small" :type="row.keywordRank > 0 ? 'success' : 'danger'">
                      {{ row.keywordRank > 0 ? `#${row.keywordRank}` : '未命中' }}
                    </el-tag>
                  </template>
                </el-table-column>
                <el-table-column label="Hybrid RRF 排名" width="120">
                  <template #default="{ row }">
                    <el-tag size="small" :type="row.hybridRank > 0 ? 'primary' : 'danger'">
                      {{ row.hybridRank > 0 ? `#${row.hybridRank}` : '未命中' }}
                    </el-tag>
                  </template>
                </el-table-column>
                <el-table-column prop="topSnippet" label="Hybrid Top-1 片段摘要" min-width="210" show-overflow-tooltip />
              </el-table>
            </div>
          </div>
          <el-empty v-else description="可先点击「导出纯答案语料」上传到知识库，再运行「3 路对比评测」生成报告" :image-size="90" />
        </el-tab-pane>

        <!-- Tab 2: Manage Test Cases -->
        <el-tab-pane :label="`测试用例管理 (${cases.length})`" name="cases">
          <div class="card">
            <div class="add-case-bar">
              <el-input v-model="caseForm.query" placeholder="评测问题" />
              <el-input v-model="caseForm.expectedKeyword" placeholder="期望命中关键词（必填）" style="width: 210px" />
              <el-input v-model="caseForm.referenceAnswer" placeholder="参考答案段落（选填，用于语料导出）" style="width: 280px" />
              <el-button type="primary" @click="addCase">添加用例</el-button>
            </div>
            <el-table :data="cases" stripe>
              <el-table-column prop="id" label="ID" width="65" />
              <el-table-column prop="query" label="评测问题" min-width="220" />
              <el-table-column prop="expectedKeyword" label="期望关键词" width="165">
                <template #default="{ row }"><el-tag size="small">{{ row.expectedKeyword }}</el-tag></template>
              </el-table-column>
              <el-table-column prop="referenceAnswer" label="参考答案（导出语料源）" min-width="260" show-overflow-tooltip>
                <template #default="{ row }">
                  <span v-if="row.referenceAnswer">{{ row.referenceAnswer }}</span>
                  <el-tag v-else size="small" type="info" effect="plain">旧用例未填写</el-tag>
                </template>
              </el-table-column>
              <el-table-column label="操作" width="80">
                <template #default="{ row }">
                  <el-button link type="danger" size="small" @click="removeCase(row)">删除</el-button>
                </template>
              </el-table-column>
            </el-table>
          </div>
        </el-tab-pane>
      </el-tabs>
    </section>

    <el-dialog v-model="createDialog" title="新建 RAG 评测集" width="460px">
      <el-form :model="dsForm" label-width="96px">
        <el-form-item label="目标知识库" required>
          <el-select v-model="dsForm.kbId" style="width: 100%">
            <el-option v-for="kb in kbs" :key="kb.id" :label="`#${kb.id} ${kb.name} (${kb.docCount} 篇)`" :value="kb.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="评测集名称" required><el-input v-model="dsForm.name" /></el-form-item>
        <el-form-item label="描述"><el-input v-model="dsForm.description" type="textarea" :rows="2" /></el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createDialog = false">取消</el-button>
        <el-button type="primary" @click="createDataset">创建</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, reactive, computed, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import request from '../../api/request'
import { buildBenchmarkCorpus, resolveSeedKbId } from '../../utils/evalExport'

const kbs = ref([])
const seedKbId = ref(null)
const datasets = ref([])
const activeDsId = ref(null)
const cases = ref([])
const runs = ref([])
const selectedRunId = ref(null)
const activeTab = ref('report')

const runTopK = ref(5)
const runThreshold = ref(0.25)
const runRerank = ref(true)
const running = ref(false)
const seeding = ref(false)
const createDialog = ref(false)
// 竞态守卫（B-02）：数据集快速切换时旧响应不覆盖新数据
let dsSeq = 0

const dsForm = reactive({ kbId: null, name: '', description: '' })
const caseForm = reactive({ query: '', expectedKeyword: '', referenceAnswer: '' })

const activeDs = computed(() => datasets.value.find((d) => d.id === activeDsId.value))
const latestRun = computed(() => runs.value.find((r) => r.id === selectedRunId.value) || runs.value[0] || null)
const corpusExport = computed(() => buildBenchmarkCorpus(cases.value))
const runDetails = computed(() => {
  if (!latestRun.value?.detailsJson) return []
  try {
    return JSON.parse(latestRun.value.detailsJson)
  } catch {
    return []
  }
})

onMounted(async () => {
  const [kbList, dsList] = await Promise.all([request.get('/kb/bases'), request.get('/eval/datasets')])
  kbs.value = kbList || []
  datasets.value = dsList || []
  if (kbs.value.length) {
    seedKbId.value = kbs.value[0].id
    dsForm.kbId = kbs.value[0].id
  }
  if (datasets.value.length) await selectDataset(datasets.value[0].id)
})

async function selectDataset(id) {
  activeDsId.value = id
  const seq = ++dsSeq
  const [cList, rList] = await Promise.all([
    request.get(`/eval/datasets/${id}/cases`),
    request.get('/eval/runs', { params: { datasetId: id } }),
  ])
  // 响应返回前若已切换到其它数据集，丢弃旧结果（B-02）
  if (seq !== dsSeq || activeDsId.value !== id) return
  cases.value = cList || []
  runs.value = rList || []
  selectedRunId.value = runs.value[0]?.id || null
}

async function createDataset() {
  if (!dsForm.kbId || !dsForm.name.trim()) {
    ElMessage.warning('请选择知识库并输入名称')
    return
  }
  const created = await request.post('/eval/datasets', dsForm)
  createDialog.value = false
  dsForm.name = ''
  dsForm.description = ''
  datasets.value = (await request.get('/eval/datasets')) || []
  await selectDataset(created.id)
}

async function seedJavaBenchmark() {
  const targetKbId = resolveSeedKbId(seedKbId.value, kbs.value)
  if (!targetKbId) {
    ElMessage.warning('请先选择一个目标知识库')
    return
  }
  seeding.value = true
  try {
    const ds = await request.post('/eval/datasets/seed-java', null, { params: { kbId: targetKbId } })
    datasets.value = (await request.get('/eval/datasets')) || []
    await selectDataset(ds.id)
    ElMessage.success(`已为知识库 #${targetKbId} 生成 24 题基准评测集（含参考答案，可导出纯答案语料）`)
  } finally {
    seeding.value = false
  }
}

function exportCorpus() {
  if (!corpusExport.value.ready) {
    ElMessage.warning('当前评测集存在缺少参考答案的用例，无法导出完整语料')
    return
  }
  const blob = new Blob([corpusExport.value.content], { type: 'text/markdown;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = `rag-benchmark-corpus-ds${activeDsId.value}.md`
  a.click()
  URL.revokeObjectURL(url)
  ElMessage.success('已导出纯答案语料（不含题干），请上传至目标知识库后运行评测')
}

async function removeDataset(ds) {
  try {
    await ElMessageBox.confirm(`确认删除评测集「${ds.name}」及历史报告？`, '提示', { type: 'warning' })
  } catch {
    return // 用户取消 / 关闭弹窗
  }
  await request.delete(`/eval/datasets/${ds.id}`)
  datasets.value = (await request.get('/eval/datasets')) || []
  if (activeDsId.value === ds.id) {
    activeDsId.value = datasets.value[0]?.id || null
    if (activeDsId.value) await selectDataset(activeDsId.value)
    else { cases.value = []; runs.value = [] }
  }
}

async function addCase() {
  if (!activeDsId.value || !caseForm.query.trim() || !caseForm.expectedKeyword.trim()) {
    ElMessage.warning('请填写问题与期望关键词')
    return
  }
  await request.post(`/eval/datasets/${activeDsId.value}/cases`, caseForm)
  caseForm.query = ''
  caseForm.expectedKeyword = ''
  caseForm.referenceAnswer = ''
  datasets.value = (await request.get('/eval/datasets')) || []
  await selectDataset(activeDsId.value)
}

async function removeCase(row) {
  await request.delete(`/eval/datasets/${activeDsId.value}/cases/${row.id}`)
  datasets.value = (await request.get('/eval/datasets')) || []
  await selectDataset(activeDsId.value)
}

async function runEval() {
  if (!activeDsId.value) return
  running.value = true
  try {
    const run = await request.post(`/eval/datasets/${activeDsId.value}/run`, null, {
      params: { topK: runTopK.value, threshold: runThreshold.value, rerank: runRerank.value },
    })
    ElMessage.success(`评测完成！Hybrid Recall@${run.topK}: ${run.hybridRecall}% (MRR ${run.hybridMrr})`)
    await selectDataset(activeDsId.value)
    selectedRunId.value = run.id
    activeTab.value = 'report'
  } finally {
    running.value = false
  }
}
</script>

<style scoped>
.eval-layout {
  display: flex;
  height: 100%;
  background: var(--bg-canvas);
}
.eval-sidebar {
  width: 236px;
  background: var(--bg-surface);
  border-right: 1px solid var(--border);
  padding: 14px 10px;
  display: flex;
  flex-direction: column;
  gap: 10px;
  flex-shrink: 0;
}
.side-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  font-weight: 600;
  font-size: 13px;
  color: var(--text-main);
  padding: 0 4px;
}
.seed-box {
  background: var(--bg-surface);
  border: 1px solid var(--border);
  border-radius: 7px;
  padding: 10px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.seed-label {
  font-size: 11px;
  color: var(--text-muted);
  font-weight: 500;
}
.seed-btn {
  width: 100%;
  margin-left: 0 !important;
}
.ds-list {
  flex: 1;
  overflow-y: auto;
}
.ds-item {
  display: flex;
  align-items: center;
  padding: 8px 10px;
  border-radius: 6px;
  cursor: pointer;
  margin-bottom: 2px;
  color: var(--text-sub);
  transition: background 0.12s, color 0.12s;
}
.ds-item:hover {
  background: var(--bg-hover);
  color: var(--text-main);
}
.ds-item.active {
  background: var(--bg-active);
  color: var(--text-main);
}
.ds-main {
  flex: 1;
  min-width: 0;
}
.ds-name {
  font-size: 12.5px;
  font-weight: 500;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.ds-sub {
  font-size: 11px;
  color: var(--text-muted);
  margin-top: 2px;
}
.del-icon {
  visibility: hidden;
  color: var(--text-muted);
}
.ds-item:hover .del-icon {
  visibility: visible;
}
.del-icon:hover {
  color: var(--red);
}

.eval-main {
  flex: 1;
  min-width: 0;
  padding: 20px 24px;
  overflow-y: auto;
}
.eval-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 14px;
  margin-bottom: 16px;
  padding-bottom: 14px;
  border-bottom: 1px solid var(--border);
  flex-wrap: wrap;
}
.eval-header h2 {
  font-size: 17px;
  font-weight: 600;
  letter-spacing: -0.02em;
  color: var(--text-main);
}
.eval-header p {
  font-size: 12.5px;
  color: var(--text-sub);
  margin-top: 3px;
}
.run-controls {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.ctrl-label {
  font-size: 12px;
  color: var(--text-muted);
}

.compare-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(230px, 1fr));
  gap: 12px;
  margin-bottom: 14px;
}
.m-bar {
  margin-top: 12px;
}
.metric-card {
  background: var(--bg-surface);
  border: 1px solid var(--border);
  border-radius: 8px;
  padding: 15px;
}
.metric-card.highlight {
  border-color: var(--primary-border);
  background: #ffffff;
  box-shadow: 0 2px 8px rgba(0, 0, 0, 0.04);
}
.m-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  margin-bottom: 12px;
}
.m-title {
  font-weight: 600;
  font-size: 13px;
  color: var(--text-main);
  white-space: nowrap;
}
.m-row {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 8px;
}
.m-label {
  font-size: 11px;
  color: var(--text-muted);
}
.m-num {
  font-size: 20px;
  font-weight: 700;
  margin-top: 4px;
  font-family: ui-monospace, SFMono-Regular, monospace;
  color: var(--text-main);
}
.m-num.primary {
  color: var(--text-main);
}
.m-num small {
  font-size: 11px;
  font-weight: 500;
  color: var(--text-sub);
}

.card {
  background: var(--bg-surface);
  border: 1px solid var(--border);
  border-radius: 8px;
  padding: 16px;
}
.card-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 12px;
}
.card-title {
  font-weight: 600;
  font-size: 13.5px;
  color: var(--text-main);
}
.add-case-bar {
  display: flex;
  gap: 8px;
  margin-bottom: 12px;
  flex-wrap: wrap;
}
</style>
