<template>
  <div class="kb-layout">
    <!-- Left: Knowledge Base List -->
    <aside class="kb-sidebar">
      <div class="side-head">
        <span>知识库列表</span>
        <el-button size="small" type="primary" @click="kbDialogVisible = true">
          <el-icon><Plus /></el-icon> 新建
        </el-button>
      </div>
      <div class="kb-list">
        <div
          v-for="kb in kbs"
          :key="kb.id"
          class="kb-item"
          :class="{ active: kb.id === activeKbId }"
          @click="selectKb(kb.id)"
        >
          <div class="kb-item-main">
            <div class="kb-name">{{ kb.name }}</div>
            <div class="kb-sub">{{ kb.docCount }} 篇文档 · 块 {{ kb.chunkSize }}/{{ kb.chunkOverlap }}</div>
          </div>
          <el-icon class="del-icon" @click.stop="removeKb(kb)"><Delete /></el-icon>
        </div>
        <el-empty v-if="!kbs.length" description="请先创建知识库" :image-size="60" />
      </div>
    </aside>

    <!-- Right: Documents + Hybrid Search Playground -->
    <section class="kb-main">
      <div v-if="activeKb" class="kb-banner">
        <div>
          <h2>{{ activeKb.name }}</h2>
          <p>{{ activeKb.description || '支持 PDF / DOCX / MD / TXT 异步切片，千问 text-embedding-v4 (1024d) + Qdrant 混合检索' }}</p>
        </div>
        <el-upload
          :show-file-list="false"
          accept=".txt,.md,.pdf,.docx"
          :http-request="handleUpload"
          :disabled="uploading"
        >
          <el-button type="primary" :loading="uploading">
            <el-icon><Upload /></el-icon> 上传文档 (TXT/MD/PDF/DOCX)
          </el-button>
        </el-upload>
      </div>

      <!-- Document Table -->
      <div class="card">
        <div class="card-head">
          <span class="card-title">文档列表（异步切片入库）</span>
          <el-button size="small" text @click="loadDocs">刷新状态</el-button>
        </div>
        <el-table :data="docs" stripe>
          <el-table-column prop="filename" label="文件名" min-width="200" />
          <el-table-column prop="fileType" label="格式" width="80">
            <template #default="{ row }">
              <el-tag size="small" effect="plain">{{ (row.fileType || '').toUpperCase() }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="chunkCount" label="切片数" width="85" />
          <el-table-column label="入库状态" width="120">
            <template #default="{ row }">
              <el-tooltip v-if="row.errorMessage" :content="row.errorMessage" placement="top">
                <el-tag type="danger" effect="light">失败</el-tag>
              </el-tooltip>
              <el-tag v-else-if="row.status === 'COMPLETED'" type="success" effect="light">已完成</el-tag>
              <el-tag v-else-if="row.status === 'PROCESSING'" type="warning" effect="light">向量化中…</el-tag>
              <el-tag v-else type="info" effect="light">排队中</el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="createdTime" label="上传时间" width="175" />
          <el-table-column label="操作" width="200" fixed="right">
            <template #default="{ row }">
              <el-button size="small" link type="primary" :disabled="row.status !== 'COMPLETED'" @click="previewChunks(row)">
                切片预览
              </el-button>
              <el-button v-if="row.status === 'FAILED'" size="small" link type="warning"
                :disabled="retryingDocId === row.id" :loading="retryingDocId === row.id"
                @click="retryDoc(row)">
                重试
              </el-button>
              <el-button size="small" link type="danger" @click="removeDoc(row)">删除</el-button>
            </template>
          </el-table-column>
        </el-table>
      </div>

      <!-- Hybrid Search Playground -->
      <div class="card">
        <div class="card-head">
          <span class="card-title">混合检索调试台（Qdrant HNSW + MySQL 关键词 RRF 融合）</span>
        </div>
        <div class="search-controls">
          <el-input
            v-model="queryText"
            placeholder="输入测试问题，对比不同检索模式与阈值下的召回片段"
            @keydown.enter="handleSearch"
          />
          <el-select v-model="searchMode" style="width: 190px">
            <el-option label="两阶段混合 + 精排 (Rerank)" value="HYBRID_RERANK" />
            <el-option label="RRF 混合检索" value="HYBRID" />
            <el-option label="纯向量检索" value="VECTOR" />
            <el-option label="纯关键词检索" value="KEYWORD" />
          </el-select>
          <el-input-number v-model="searchTopK" :min="1" :max="15" style="width: 105px" />
          <el-input-number v-model="searchThreshold" :min="0" :max="0.95" :step="0.05" :precision="2" style="width: 110px" />
          <el-button type="primary" :loading="searching" :disabled="!queryText.trim()" @click="handleSearch">
            <el-icon><Search /></el-icon> 检索
          </el-button>
        </div>

        <div v-if="hits.length" class="hit-list">
          <div v-for="(h, i) in hits" :key="i" class="hit-item">
            <div class="hit-top">
              <span class="rank">#{{ i + 1 }}</span>
              <el-tag size="small" type="success">综合相关度 {{ (h.score * 100).toFixed(1) }}%</el-tag>
              <el-tag size="small" type="warning" effect="plain">{{ h.source }}</el-tag>
              <span class="hit-src">{{ h.filename }} · 片段 #{{ h.chunkIndex }}</span>
            </div>
            <div class="hit-body">{{ h.content }}</div>
          </div>
        </div>
        <el-empty v-else-if="searched" description="未命中达到阈值的文档片段" :image-size="60" />
      </div>
    </section>

    <!-- Create KB Dialog -->
    <el-dialog v-model="kbDialogVisible" title="新建知识库" width="460px">
      <el-form :model="kbForm" label-width="100px">
        <el-form-item label="知识库名称" required>
          <el-input v-model="kbForm.name" placeholder="例如：Spring AI 内部规范库" />
        </el-form-item>
        <el-form-item label="描述">
          <el-input v-model="kbForm.description" type="textarea" :rows="2" />
        </el-form-item>
        <el-form-item label="切片字数">
          <el-input-number v-model="kbForm.chunkSize" :min="150" :max="2000" :step="50" />
        </el-form-item>
        <el-form-item label="重叠字数">
          <el-input-number v-model="kbForm.chunkOverlap" :min="0" :max="400" :step="20" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="kbDialogVisible = false">取消</el-button>
        <el-button type="primary" @click="createKb">创建</el-button>
      </template>
    </el-dialog>

    <!-- Chunk Preview Drawer -->
    <el-drawer v-model="chunkDrawerVisible" :title="`切片预览 · ${previewDocName}`" size="560px">
      <div class="chunk-list">
        <div v-for="c in chunks" :key="c.id" class="chunk-card">
          <div class="chunk-head">
            <el-tag size="small">片段 #{{ c.chunkIndex }}</el-tag>
            <span>{{ c.charCount }} 字</span>
          </div>
          <div class="chunk-text">{{ c.content }}</div>
        </div>
      </div>
    </el-drawer>
  </div>
</template>

<script setup>
import { ref, reactive, computed, onMounted, onUnmounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import request from '../../api/request'

// 与后端 DocumentParserService.SUPPORTED 及 application.yml max-file-size 对齐
const ALLOWED_EXTENSIONS = ['txt', 'md', 'pdf', 'docx']
const MAX_FILE_SIZE = 20 * 1024 * 1024 // 单文件 20MB

const kbs = ref([])
const activeKbId = ref(null)
const docs = ref([])
const uploading = ref(false)
const retryingDocId = ref(null)
const kbDialogVisible = ref(false)
const chunkDrawerVisible = ref(false)
const previewDocName = ref('')
const chunks = ref([])

const queryText = ref('')
const searchMode = ref('HYBRID_RERANK')
const searchTopK = ref(5)
const searchThreshold = ref(0.25)
const searching = ref(false)
const searched = ref(false)
const hits = ref([])

let pollTimer = null
let pollingInFlight = false
// 竞态守卫（B-02）：请求序号 + 卸载标志，旧响应 / 卸载后不再回写状态
let kbSeq = 0
let disposed = false

const kbForm = reactive({
  name: '',
  description: '',
  chunkSize: 450,
  chunkOverlap: 80,
})

const activeKb = computed(() => kbs.value.find((k) => k.id === activeKbId.value))

onMounted(async () => {
  await loadKbs()
  if (kbs.value.length) {
    await selectKb(kbs.value[0].id)
  }
})

onUnmounted(() => {
  disposed = true
  stopPolling()
})

async function loadKbs() {
  const seq = ++kbSeq
  const list = await request.get('/kb/bases')
  if (disposed || seq !== kbSeq) return
  kbs.value = list || []
}

async function selectKb(id) {
  activeKbId.value = id
  hits.value = []
  searched.value = false
  // 切换知识库：先停掉旧 KB 的轮询，再由新 KB 的文档状态决定是否重启，避免定时器叠加
  stopPolling()
  await loadDocs()
}

async function loadDocs() {
  if (!activeKbId.value) return
  const seq = ++kbSeq
  const target = activeKbId.value
  const list = await request.get('/kb/documents', { params: { kbId: target } })
  // 响应返回前若已切换知识库或卸载，丢弃旧结果（B-02 / B-12）
  if (disposed || seq !== kbSeq || activeKbId.value !== target) return
  docs.value = list || []
  const hasPending = docs.value.some((d) => d.status === 'PENDING' || d.status === 'PROCESSING')
  if (hasPending) startPolling()
  else stopPolling()
}

function startPolling() {
  if (pollTimer) return
  pollTimer = setInterval(async () => {
    // 上一轮轮询尚未返回时跳过本周期，避免请求叠加
    if (pollingInFlight) return
    pollingInFlight = true
    try {
      await loadDocs()
      await loadKbs()
    } finally {
      pollingInFlight = false
    }
  }, 2500)
}

function stopPolling() {
  if (pollTimer) {
    clearInterval(pollTimer)
    pollTimer = null
  }
}

async function createKb() {
  if (!kbForm.name.trim()) {
    ElMessage.warning('请输入知识库名称')
    return
  }
  const created = await request.post('/kb/bases', kbForm)
  kbDialogVisible.value = false
  kbForm.name = ''
  kbForm.description = ''
  await loadKbs()
  await selectKb(created.id)
  ElMessage.success('知识库创建成功')
}

async function removeKb(kb) {
  try {
    await ElMessageBox.confirm(`确认删除知识库「${kb.name}」及其全部文档与向量索引？`, '高危操作', { type: 'warning' })
  } catch {
    return // 用户取消 / 关闭弹窗
  }
  await request.delete(`/kb/bases/${kb.id}`)
  ElMessage.success('知识库已删除')
  await loadKbs()
  if (activeKbId.value === kb.id) {
    activeKbId.value = kbs.value[0]?.id || null
    docs.value = []
    stopPolling()
    if (activeKbId.value) await loadDocs()
  }
}

async function handleUpload({ file }) {
  if (!activeKbId.value) return
  const ext = (file.name.split('.').pop() || '').toLowerCase()
  if (!ALLOWED_EXTENSIONS.includes(ext)) {
    ElMessage.warning(`不支持的文件格式 .${ext || '未知'}，仅支持 TXT / MD / PDF / DOCX`)
    return
  }
  if (file.size > MAX_FILE_SIZE) {
    ElMessage.warning('文件超过大小限制（单文件最大 20MB），请压缩或拆分后再上传')
    return
  }
  uploading.value = true
  try {
    const fd = new FormData()
    fd.append('file', file)
    await request.post(`/kb/bases/${activeKbId.value}/upload`, fd, {
      headers: { 'Content-Type': 'multipart/form-data' },
    })
    ElMessage.success('已上传，后台正在异步解析与千问向量化…')
    await loadDocs()
    await loadKbs()
  } finally {
    uploading.value = false
  }
}

async function previewChunks(doc) {
  previewDocName.value = doc.filename
  chunks.value = (await request.get(`/kb/documents/${doc.id}/chunks`)) || []
  chunkDrawerVisible.value = true
}

async function retryDoc(doc) {
  if (retryingDocId.value === doc.id) return
  retryingDocId.value = doc.id
  try {
    await request.post(`/kb/documents/${doc.id}/retry`)
    ElMessage.success('已重新提交异步解析与向量化任务')
    await loadDocs()
  } finally {
    retryingDocId.value = null
  }
}

async function removeDoc(doc) {
  try {
    await ElMessageBox.confirm(`确认删除文档「${doc.filename}」？（将同步清理 Qdrant 向量与磁盘文件）`, '提示', { type: 'warning' })
  } catch {
    return // 用户取消 / 关闭弹窗
  }
  await request.delete(`/kb/documents/${doc.id}`)
  ElMessage.success('已删除')
  await loadDocs()
  await loadKbs()
}

async function handleSearch() {
  if (!queryText.value.trim()) return
  searching.value = true
  searched.value = true
  try {
    hits.value = (await request.get('/kb/search', {
      params: {
        q: queryText.value.trim(),
        kbIds: activeKbId.value || undefined,
        topK: searchTopK.value,
        threshold: searchThreshold.value,
        mode: searchMode.value,
      },
    })) || []
  } finally {
    searching.value = false
  }
}
</script>

<style scoped>
.kb-layout {
  display: flex;
  height: 100%;
  background: var(--bg-canvas);
}
.kb-sidebar {
  width: 228px;
  background: var(--bg-surface);
  border-right: 1px solid var(--border);
  padding: 14px 10px;
  display: flex;
  flex-direction: column;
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
  margin-bottom: 10px;
}
.kb-list {
  flex: 1;
  overflow-y: auto;
}
.kb-item {
  display: flex;
  align-items: center;
  padding: 8px 10px;
  border-radius: 6px;
  cursor: pointer;
  margin-bottom: 2px;
  color: var(--text-sub);
  transition: background 0.12s, color 0.12s;
}
.kb-item:hover {
  background: var(--bg-hover);
  color: var(--text-main);
}
.kb-item.active {
  background: var(--bg-active);
  color: var(--text-main);
}
.kb-item-main {
  flex: 1;
  min-width: 0;
}
.kb-name {
  font-size: 13px;
  font-weight: 500;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.kb-sub {
  font-size: 11px;
  color: var(--text-muted);
  margin-top: 2px;
}
.del-icon {
  visibility: hidden;
  color: var(--text-muted);
}
.kb-item:hover .del-icon {
  visibility: visible;
}
.del-icon:hover {
  color: var(--red);
}

.kb-main {
  flex: 1;
  min-width: 0;
  padding: 20px 24px;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 14px;
}
.kb-banner {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 14px;
  padding-bottom: 14px;
  border-bottom: 1px solid var(--border);
}
.kb-banner h2 {
  font-size: 17px;
  font-weight: 600;
  letter-spacing: -0.02em;
  color: var(--text-main);
}
.kb-banner p {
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

.search-controls {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 12px;
}
.search-controls .el-input {
  flex: 1;
  min-width: 220px;
}
.hit-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.hit-item {
  border: 1px solid var(--border);
  border-radius: 7px;
  padding: 11px 13px;
  background: #ffffff;
}
.hit-top {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 6px;
}
.rank {
  background: var(--primary);
  border: 1px solid var(--primary);
  color: #ffffff;
  border-radius: 5px;
  padding: 1px 7px;
  font-size: 11px;
  font-weight: 600;
  font-family: ui-monospace, SFMono-Regular, monospace;
}
.hit-src {
  font-size: 11.5px;
  color: var(--text-muted);
  margin-left: auto;
  font-family: ui-monospace, SFMono-Regular, monospace;
}
.hit-body {
  font-size: 13px;
  line-height: 1.65;
  color: var(--text-main);
  white-space: pre-wrap;
}

.chunk-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.chunk-card {
  border: 1px solid var(--border);
  border-radius: 7px;
  padding: 12px;
  background: var(--bg-surface);
}
.chunk-head {
  display: flex;
  justify-content: space-between;
  font-size: 11.5px;
  color: var(--text-muted);
  font-family: ui-monospace, SFMono-Regular, monospace;
  margin-bottom: 6px;
}
.chunk-text {
  white-space: pre-wrap;
  font-size: 12.5px;
  line-height: 1.65;
  color: var(--text-main);
}
</style>
