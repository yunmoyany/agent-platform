<template>
  <!-- 整体布局:左侧固定侧边栏 + 右侧内容区 -->
  <el-container class="layout">
    <!-- 侧边栏:logo + 菜单 -->
    <el-aside width="220px" class="sidebar">
      <!-- 平台 Logo 区:渐变图标 + 中英文名称 -->
      <div class="logo">
        <div class="logo-icon">
          <el-icon :size="20"><MagicStick /></el-icon>
        </div>
        <div class="logo-text">
          <span class="logo-name">智能体平台</span>
          <span class="logo-sub">Agent Platform</span>
        </div>
      </div>
      <!-- 导航菜单:router 模式,点击即跳转路由;default-active 跟随当前路径高亮 -->
      <el-menu
        router
        :default-active="$route.path"
        class="side-menu"
        background-color="transparent"
        text-color="var(--sidebar-text)"
        active-text-color="#ffffff"
      >
        <!-- 菜单项 index 即路由路径,与 router/index.js 中的路由一一对应 -->
        <el-menu-item index="/chat">
          <el-icon><ChatDotRound /></el-icon>
          <span>智能体对话</span>
        </el-menu-item>
        <el-menu-item index="/knowledge">
          <el-icon><Collection /></el-icon>
          <span>知识库</span>
        </el-menu-item>
        <el-menu-item index="/logs">
          <el-icon><Tickets /></el-icon>
          <span>工具日志</span>
        </el-menu-item>
      </el-menu>
      <!-- 侧边栏底部版本信息 -->
      <div class="sidebar-footer">v1.0 · 本地运行</div>
    </el-aside>

    <!-- 主内容区 -->
    <el-main class="main">
      <!-- 子页面渲染出口:chat 对话页 / knowledge 知识库页 / logs 日志页 -->
      <router-view />
    </el-main>
  </el-container>
</template>

<script setup>
// 纯布局组件:无业务状态,仅负责侧边导航与子路由出口
</script>

<style scoped>
/* ========== 整体布局 ========== */
.layout {
  height: 100%;
}

/* ========== 侧边栏 ========== */
.sidebar {
  background: linear-gradient(180deg, #0b1220 0%, #111c33 100%);
  display: flex;
  flex-direction: column;
  border-right: 1px solid rgba(148, 163, 184, 0.08);
}

/* ========== Logo ========== */
.logo {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 20px 18px 16px;
  border-bottom: 1px solid rgba(148, 163, 184, 0.08);
}

.logo-icon {
  width: 36px;
  height: 36px;
  border-radius: 10px;
  background: var(--primary-grad);
  display: flex;
  align-items: center;
  justify-content: center;
  color: #fff;
  box-shadow: 0 4px 12px rgba(99, 102, 241, 0.45);
  flex-shrink: 0;
}

.logo-text {
  display: flex;
  flex-direction: column;
  line-height: 1.25;
}

.logo-name {
  color: #fff;
  font-size: 15px;
  font-weight: 700;
  letter-spacing: 0.5px;
}

.logo-sub {
  color: #64748b;
  font-size: 10px;
  letter-spacing: 1px;
  text-transform: uppercase;
}

/* ========== 侧边菜单(含 Element Plus 内部结构样式覆盖,:deep 穿透 scoped) ========== */
.side-menu {
  border-right: none;
  flex: 1;
  padding-top: 10px;
}

.side-menu :deep(.el-menu-item) {
  height: 44px;
  margin: 4px 12px;
  border-radius: 10px;
  font-size: 13.5px;
  transition: all 0.2s ease;
}

.side-menu :deep(.el-menu-item.is-active) {
  background: var(--primary-grad);
  border-radius: 10px;
  box-shadow: 0 4px 14px rgba(99, 102, 241, 0.35);
}

.side-menu :deep(.el-menu-item:hover) {
  background: rgba(255, 255, 255, 0.06);
}

/* 侧边栏底部版本信息 */
.sidebar-footer {
  padding: 14px 18px;
  color: #475569;
  font-size: 11px;
}

/* ========== 主内容区(页面自身负责内边距与滚动) ========== */
.main {
  padding: 0;
  background: var(--app-bg);
  overflow: hidden;
}
</style>
