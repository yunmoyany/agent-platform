<template>
  <!-- 根组件:只提供路由出口,实际渲染哪个页面由 router 决定(MainLayout 布局下的子路由) -->
  <router-view />
</template>

<script setup>
// 根组件无业务逻辑:全局插件(Pinia / router / Element Plus)已在 main.js 中装配
</script>
