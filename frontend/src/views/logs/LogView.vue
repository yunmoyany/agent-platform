<template>
  <div class="log-page">
    <!-- 工具调用日志表:智能体每次调用工具(如天气查询)的入参/结果/耗时都落在这里 -->
    <!-- 注意:当前仅为界面骨架,logs 恒为空数组,后端日志接口尚未接入 -->
    <div class="table-card">
      <el-table :data="logs" stripe>
        <el-table-column prop="id" label="ID" width="70" />
        <el-table-column prop="toolName" label="工具名" width="160" />
        <el-table-column prop="toolParams" label="入参" min-width="200" show-overflow-tooltip />
        <el-table-column prop="toolResult" label="结果" min-width="200" show-overflow-tooltip />
        <el-table-column prop="costTimeMs" label="耗时(ms)" width="110" />
        <el-table-column prop="createdTime" label="调用时间" width="180" />
      </el-table>
    </div>
  </div>
</template>

<script setup>
// 无接口调用:仅声明空数据源,表格结构先行
import { ref } from 'vue'

// 阶段 0:界面骨架,阶段 5 接入工具日志 API
// 工具调用日志列表(接入后端后填充;当前恒为空)
const logs = ref([])
</script>

<style scoped>
/* 页面容器:撑满内容区 */
.log-page {
  height: 100%;
  padding: 16px;
}

/* 表格卡片:白底圆角 + 内部滚动 */
.table-card {
  background: #fff;
  border-radius: 6px;
  padding: 14px;
  box-shadow: 0 1px 3px rgba(0, 0, 0, 0.06);
  height: 100%;
  overflow-y: auto;
}
</style>
