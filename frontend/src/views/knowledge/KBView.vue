<template>
  <div class="kb-page">
    <!-- 工具栏:上传知识文档(txt/md → 切分 → embedding → 建索引) -->
    <div class="toolbar">
      <!-- el-upload 用自定义 http-request 上传:不使用组件默认的 XHR 行为 -->
      <el-upload
        :show-file-list="false"
        accept=".txt,.md"
        :http-request="handleUpload"
        :disabled="uploading"
      >
        <button class="upload-btn" :disabled="uploading">
          <el-icon><Upload /></el-icon>
          <span>{{ uploading ? '上传中...' : '上传知识文档' }}</span>
        </button>
      </el-upload>
      <span class="tip">支持 txt / md,上传后自动切分 → 本地 embedding → 建立向量索引</span>
    </div>

    <!-- 文档列表:展示文件名、切片段数、处理状态、上传时间 -->
    <div class="card table-card">
      <div class="card-title">文档列表</div>
      <el-table :data="docs" stripe style="width: 100%">
        <el-table-column prop="id" label="ID" width="70" />
        <el-table-column prop="filename" label="文档名" min-width="200" />
        <el-table-column prop="chunkCount" label="片段数" width="100" />
        <!-- 状态列:后端 status 1=已完成(成功)、2=失败,其余按"处理中"展示 -->
        <el-table-column label="状态" width="110">
          <template #default="{ row }">
            <el-tag :type="row.status === 1 ? 'success' : row.status === 2 ? 'danger' : 'info'" effect="light" round>
              {{ row.status === 1 ? '已完成' : row.status === 2 ? '失败' : '处理中' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="createdTime" label="上传时间" width="180" />
        <!-- 操作列:删除文档(连带其向量片段) -->
        <el-table-column label="操作" width="100" fixed="right">
          <template #default="{ row }">
            <el-button type="danger" size="small" round @click="handleDelete(row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <!-- 测试检索:直观看到"问题 → 最相关片段",验证 RAG 链路 -->
    <div class="card search-card">
      <div class="card-title">测试检索</div>
      <div class="search-bar">
        <!-- 检索词输入:回车或点按钮触发;topK 固定取前 3 条 -->
        <el-input v-model="queryText" placeholder="输入一个问题,看知识库里最相关的片段" @keydown.enter="handleSearch" />
        <button class="search-btn" :disabled="!queryText.trim()" @click="handleSearch">
          <el-icon><Search /></el-icon>
          <span>检索</span>
        </button>
      </div>
      <!-- 命中结果:排名 + 相似度百分比 + 来源(文档名/片段序号)+ 片段正文 -->
      <div v-if="hits.length" class="hits">
        <div v-for="(h, i) in hits" :key="i" class="hit">
          <div class="hit-head">
            <span class="hit-rank">#{{ i + 1 }}</span>
            <span class="hit-score">{{ (h.score * 100).toFixed(1) }}%</span>
            <span class="hit-src">来源:{{ h.filename }} · 片段 {{ h.chunkIndex }}</span>
          </div>
          <div class="hit-content">{{ h.content }}</div>
        </div>
      </div>
      <!-- 检索过但无命中:空态提示 -->
      <el-empty v-else-if="searched" description="没有检索到相关内容" :image-size="60" />
    </div>
  </div>
</template>

<script setup>
// ============================================================
// 知识库页:RAG 链路的"文档管理 + 检索验证"
// 上传 → 后端切分/向量化入库;/kb/search 验证召回质量
// ============================================================
import { ref, onMounted } from 'vue'
import request from '../../api/request'

// 阶段 4:文档上传 → 本地 embedding → 检索 全链路
// 文档列表(后端 /kb/list 返回)
const docs = ref([])
// 上传中标记:禁用上传按钮,避免重复提交
const uploading = ref(false)
// 检索输入词
const queryText = ref('')
// 检索命中片段数组(score / filename / chunkIndex / content)
const hits = ref([])
// 是否已执行过检索:区分"未搜索"与"搜索无结果"两种空态
const searched = ref(false)

// 进页面即加载文档列表
onMounted(loadDocs)

// 拉取文档列表:GET /api/kb/list
async function loadDocs() {
  docs.value = (await request.get('/kb/list')) || []
}

// el-upload 自定义上传:FormData 送到后端,后端切分 + 向量化入库
// 上传接口是同步处理的:接口返回时切分/embedding/入库已完成(失败会置 status=2 并报错)
async function handleUpload({ file }) {
  uploading.value = true
  try {
    // multipart/form-data 上传原文件
    const form = new FormData()
    form.append('file', file)
    await request.post('/kb/upload', form, { headers: { 'Content-Type': 'multipart/form-data' } })
    // 上传成功后刷新列表,看到新文档的片段数与状态
    await loadDocs()
  } finally {
    // 无论成功失败都解除上传中状态
    uploading.value = false
  }
}

// 删除文档:DELETE /api/kb/{id},成功后刷新列表
async function handleDelete(row) {
  await request.delete(`/kb/${row.id}`)
  await loadDocs()
}

// 测试检索:GET /api/kb/search?q=xxx&topK=3,拿回最相关的 3 个片段
async function handleSearch() {
  searched.value = true
  hits.value = (await request.get('/kb/search', { params: { q: queryText.value, topK: 3 } })) || []
}
</script>

<style scoped>
/* ========== 页面容器 ========== */
.kb-page {
  height: 100%;
  padding: 20px;
  display: flex;
  flex-direction: column;
  gap: 14px;
  overflow-y: auto;
  background: linear-gradient(180deg, #f8f9fc 0%, #f3f4f8 100%);
}

/* ========== 上传工具栏 ========== */
.toolbar {
  display: flex;
  align-items: center;
  gap: 12px;
}

.upload-btn {
  display: flex;
  align-items: center;
  gap: 6px;
  height: 40px;
  padding: 0 18px;
  border: none;
  border-radius: 12px;
  background: var(--primary-grad);
  color: #fff;
  font-size: 14px;
  font-weight: 600;
  cursor: pointer;
  box-shadow: 0 4px 12px rgba(99, 102, 241, 0.35);
  transition: transform 0.15s ease;
}
.upload-btn:hover:not(:disabled) {
  transform: translateY(-1px);
}
.upload-btn:disabled {
  opacity: 0.6;
  cursor: wait;
}

.tip {
  color: #9ca3af;
  font-size: 13px;
}

/* ========== 卡片与标题(通用) ========== */
.card {
  background: #fff;
  border-radius: var(--radius-lg);
  padding: 18px;
  box-shadow: var(--shadow-card);
  border: 1px solid var(--border);
}

.card-title {
  font-size: 14px;
  font-weight: 700;
  margin-bottom: 12px;
  color: var(--text-main);
  display: flex;
  align-items: center;
  gap: 8px;
}
.card-title::before {
  content: '';
  width: 4px;
  height: 14px;
  border-radius: 2px;
  background: var(--primary-grad);
}

.search-bar {
  display: flex;
  gap: 10px;
}

.search-btn {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 5px;
  min-width: 84px;
  border: none;
  border-radius: 10px;
  background: var(--primary-grad);
  color: #fff;
  font-size: 13.5px;
  font-weight: 600;
  cursor: pointer;
  box-shadow: 0 3px 10px rgba(99, 102, 241, 0.3);
}
.search-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
  box-shadow: none;
}

/* ========== 检索命中结果 ========== */
.hits {
  margin-top: 14px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.hit {
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  padding: 12px 14px;
  background: #fafbff;
  transition: border-color 0.15s ease;
}
.hit:hover {
  border-color: #c7d2fe;
}

.hit-head {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 6px;
}

.hit-rank {
  width: 22px;
  height: 22px;
  border-radius: 50%;
  background: var(--primary-grad);
  color: #fff;
  font-size: 12px;
  font-weight: 700;
  display: flex;
  align-items: center;
  justify-content: center;
}

.hit-score {
  color: var(--primary);
  font-size: 12px;
  font-weight: 600;
}

.hit-src {
  color: #9ca3af;
  font-size: 12px;
}

.hit-content {
  font-size: 13px;
  line-height: 1.7;
  color: var(--text-main);
}
</style>
