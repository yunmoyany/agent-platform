<template>
  <span class="vendor-icon" :style="boxStyle" :title="resolvedKey">
    <!-- DeepSeek (Whale) -->
    <svg v-if="resolvedKey === 'DEEPSEEK'" viewBox="0 0 24 24" :width="svgSize" :height="svgSize" fill="none">
      <path d="M19.6 10.6c-1.1-.8-2.6-.7-3.6.1-.8-.9-2.2-1.5-3.9-1.5-3.4 0-6.1 2.2-6.1 5 0 2.7 2.5 4.8 5.9 4.8 3.6 0 6.2-2.1 6.8-5.1.8-.3 1.4-1 1.6-1.9.1-.6-.2-1.1-.7-1.4Z" fill="#4D6BFE" />
      <path d="M5.2 12.2c-1.2-.5-2-1.6-2-2.7 1.3.1 2.4.7 3 1.6.3-.9 1-1.6 2-1.9-.2 1.2.1 2.3.8 3.1" fill="#4D6BFE" opacity=".75" />
      <circle cx="14.2" cy="13.2" r="1.1" fill="#fff" />
    </svg>

    <!-- Qwen / DashScope (6-point geometric star) -->
    <svg v-else-if="resolvedKey === 'DASHSCOPE'" viewBox="0 0 24 24" :width="svgSize" :height="svgSize" fill="none">
      <g stroke="#615CED" stroke-width="2" stroke-linecap="round">
        <path d="M12 3.5v17M4.6 7.75l14.8 8.5M19.4 7.75l-14.8 8.5" />
      </g>
      <circle cx="12" cy="12" r="3" fill="#fff" stroke="#615CED" stroke-width="1.8" />
    </svg>

    <!-- Kimi / Moonshot (K + star dot) -->
    <svg v-else-if="resolvedKey === 'MOONSHOT'" viewBox="0 0 24 24" :width="svgSize" :height="svgSize" fill="none">
      <path d="M6.5 5.5v13M6.5 12l6.2-6.5M9.5 10.2l5.2 8.3" stroke="#3B5BFF" stroke-width="2.3" stroke-linecap="round" stroke-linejoin="round" />
      <circle cx="17.5" cy="6.8" r="2" fill="#3B5BFF" />
    </svg>

    <!-- Volcengine / Doubao (Mountain peaks) -->
    <svg v-else-if="resolvedKey === 'VOLCENGINE'" viewBox="0 0 24 24" :width="svgSize" :height="svgSize" fill="none">
      <path d="M3.5 18.5L10 6l4.2 7.4L16.8 9l3.7 9.5H3.5Z" fill="#1664FF" />
      <path d="M10 6l2.4 12.5H3.5L10 6Z" fill="#00B2FF" opacity=".82" />
    </svg>

    <!-- Zhipu GLM (Crisp Z) -->
    <svg v-else-if="resolvedKey === 'ZHIPU'" viewBox="0 0 24 24" :width="svgSize" :height="svgSize" fill="none">
      <path d="M5.5 6.5h13L6.2 17.5h12.3" stroke="#2B5AED" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round" />
      <circle cx="18.5" cy="6.5" r="1.5" fill="#00C4CC" />
    </svg>

    <!-- MiniMax (Coral soundwave) -->
    <svg v-else-if="resolvedKey === 'MINIMAX'" viewBox="0 0 24 24" :width="svgSize" :height="svgSize" fill="none">
      <path d="M4 13.5c0-3 1.5-5.5 2.5-5.5s1.8 7 3 7 1.8-9 3-9 1.8 10 3 10 1.6-6.5 2.6-6.5c.9 0 1.4 2 1.9 4" stroke="#F04462" stroke-width="2.1" stroke-linecap="round" stroke-linejoin="round" />
    </svg>

    <!-- Tencent Hunyuan (Geometric T-wing) -->
    <svg v-else-if="resolvedKey === 'HUNYUAN'" viewBox="0 0 24 24" :width="svgSize" :height="svgSize" fill="none">
      <path d="M4.5 7.5h15l-2 3.2H13l-2.4 7.8H7.2l2.4-7.8H4.5V7.5Z" fill="#0052D9" />
    </svg>

    <!-- Baidu Qianfan (Paw) -->
    <svg v-else-if="resolvedKey === 'QIANFAN'" viewBox="0 0 24 24" :width="svgSize" :height="svgSize" fill="none">
      <ellipse cx="7" cy="9.5" rx="1.6" ry="2.2" fill="#2932E1" />
      <ellipse cx="10.4" cy="7" rx="1.6" ry="2.3" fill="#2932E1" />
      <ellipse cx="14.2" cy="7.2" rx="1.6" ry="2.3" fill="#2932E1" />
      <ellipse cx="17.2" cy="10" rx="1.5" ry="2.1" fill="#2932E1" />
      <path d="M7.4 15.6c0-2.2 2.1-3.8 4.6-3.8s4.6 1.6 4.6 3.8c0 1.7-1.4 2.8-3 2.8-.8 0-1.1-.3-1.6-.3s-.8.3-1.6.3c-1.6 0-3-1.1-3-2.8Z" fill="#2932E1" />
    </svg>

    <!-- OpenAI (Emerald knot) -->
    <svg v-else-if="resolvedKey === 'OPENAI'" viewBox="0 0 24 24" :width="svgSize" :height="svgSize" fill="none">
      <g stroke="#10A37F" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">
        <circle cx="12" cy="8.2" r="3.4" />
        <circle cx="15.3" cy="10.1" r="3.4" />
        <circle cx="15.3" cy="13.9" r="3.4" />
        <circle cx="12" cy="15.8" r="3.4" />
        <circle cx="8.7" cy="13.9" r="3.4" />
        <circle cx="8.7" cy="10.1" r="3.4" />
      </g>
    </svg>

    <!-- Google Gemini (4-point sparkle) -->
    <svg v-else-if="resolvedKey === 'GEMINI'" viewBox="0 0 24 24" :width="svgSize" :height="svgSize" fill="none">
      <path d="M12 3c.7 5.2 3.8 8.3 9 9-5.2.7-8.3 3.8-9 9-.7-5.2-3.8-8.3-9-9 5.2-.7 8.3-3.8 9-9Z" fill="url(#gemGrad)" />
      <defs>
        <linearGradient id="gemGrad" x1="3" y1="3" x2="21" y2="21" gradientUnits="userSpaceOnUse">
          <stop stop-color="#4285F4" />
          <stop offset="0.55" stop-color="#9B72CB" />
          <stop offset="1" stop-color="#D96570" />
        </linearGradient>
      </defs>
    </svg>

    <!-- Anthropic Claude (Terracotta A\ mark) -->
    <svg v-else-if="resolvedKey === 'ANTHROPIC'" viewBox="0 0 24 24" :width="svgSize" :height="svgSize" fill="none">
      <path d="M6.2 18L10.3 6h2.2l4.1 12h-2.3l-.9-2.8H9.4L8.5 18H6.2Zm3.9-4.7h2.6L11.4 9l-1.3 4.3ZM14.6 6h2.2l3.4 12H18l-3.4-12Z" fill="#D97757" />
    </svg>

    <!-- OpenRouter (Routing arrows) -->
    <svg v-else-if="resolvedKey === 'OPENROUTER'" viewBox="0 0 24 24" :width="svgSize" :height="svgSize" fill="none">
      <path d="M4.5 12h5.2c1.8 0 2.8-4.5 5-4.5h4.3M4.5 12h5.2c1.8 0 2.8 4.5 5 4.5h4.3" stroke="#18181B" stroke-width="2" stroke-linecap="round" />
      <path d="M16.8 5.3L19.5 7.5l-2.7 2.2M16.8 14.3l2.7 2.2-2.7 2.2" stroke="#18181B" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" />
    </svg>

    <!-- SiliconFlow (Violet geometric S) -->
    <svg v-else-if="resolvedKey === 'SILICONFLOW'" viewBox="0 0 24 24" :width="svgSize" :height="svgSize" fill="none">
      <path d="M16.5 7.5c0-1.4-1.8-2.5-4.5-2.5S7.5 6.1 7.5 7.8c0 4 9 2.4 9 6.6 0 1.8-1.9 3.1-4.5 3.1s-4.5-1.1-4.5-2.6" stroke="#7C3AED" stroke-width="2.3" stroke-linecap="round" />
      <circle cx="16.8" cy="7.2" r="1.4" fill="#A78BFA" />
      <circle cx="7.2" cy="15.2" r="1.4" fill="#7C3AED" />
    </svg>

    <!-- Local Ollama (Minimalist llama) -->
    <svg v-else-if="resolvedKey === 'OLLAMA'" viewBox="0 0 24 24" :width="svgSize" :height="svgSize" fill="none">
      <path d="M8.5 5.2c-.8 0-1.3 1-1.3 2.4v2.1c-1.1.8-1.7 2-1.7 3.4 0 3.2 2.9 5.7 6.5 5.7s6.5-2.5 6.5-5.7c0-1.4-.6-2.6-1.7-3.4V7.6c0-1.4-.5-2.4-1.3-2.4-.9 0-1.6 1.1-1.8 2.6-.6-.2-1.1-.3-1.7-.3s-1.1.1-1.7.3c-.2-1.5-.9-2.6-1.8-2.6Z" stroke="#18181B" stroke-width="1.8" stroke-linejoin="round" />
      <circle cx="9.8" cy="12.6" r="1" fill="#18181B" />
      <circle cx="14.2" cy="12.6" r="1" fill="#18181B" />
      <path d="M10.7 15.2c.5.5 2.1.5 2.6 0" stroke="#18181B" stroke-width="1.5" stroke-linecap="round" />
    </svg>

    <!-- Custom / OpenAI-Compatible (Minimalist API Plug) -->
    <svg v-else viewBox="0 0 24 24" :width="svgSize" :height="svgSize" fill="none">
      <path d="M9 5v4M15 5v4M7 9h10v2.5a5 5 0 0 1-5 5v0a5 5 0 0 1-5-5V9ZM12 16.5V20" stroke="#525660" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" />
    </svg>
  </span>
</template>

<script setup>
import { computed } from 'vue'

const props = defineProps({
  type: { type: String, default: '' },
  baseUrl: { type: String, default: '' },
  name: { type: String, default: '' },
  size: { type: Number, default: 36 },
})

const KNOWN = new Set([
  'DEEPSEEK', 'DASHSCOPE', 'MOONSHOT', 'VOLCENGINE', 'ZHIPU',
  'MINIMAX', 'HUNYUAN', 'QIANFAN', 'OPENAI', 'GEMINI',
  'ANTHROPIC', 'OPENROUTER', 'SILICONFLOW', 'OLLAMA', 'CUSTOM',
])

const resolvedKey = computed(() => {
  const t = (props.type || '').toUpperCase().trim()
  if (KNOWN.has(t) && t !== 'CUSTOM') return t

  const hay = `${props.baseUrl || ''} ${props.name || ''}`.toLowerCase()
  if (hay.includes('deepseek')) return 'DEEPSEEK'
  if (hay.includes('dashscope') || hay.includes('qwen') || hay.includes('千问') || hay.includes('百炼')) return 'DASHSCOPE'
  if (hay.includes('moonshot') || hay.includes('kimi')) return 'MOONSHOT'
  if (hay.includes('volces') || hay.includes('volcengine') || hay.includes('doubao') || hay.includes('火山') || hay.includes('豆包')) return 'VOLCENGINE'
  if (hay.includes('bigmodel') || hay.includes('zhipu') || hay.includes('glm') || hay.includes('智谱')) return 'ZHIPU'
  if (hay.includes('minimax')) return 'MINIMAX'
  if (hay.includes('hunyuan') || hay.includes('tencent') || hay.includes('腾讯') || hay.includes('混元')) return 'HUNYUAN'
  if (hay.includes('qianfan') || hay.includes('baidu') || hay.includes('百度') || hay.includes('千帆')) return 'QIANFAN'
  if (hay.includes('openrouter')) return 'OPENROUTER'
  if (hay.includes('siliconflow') || hay.includes('硅基')) return 'SILICONFLOW'
  if (hay.includes('ollama') || hay.includes('11434')) return 'OLLAMA'
  if (hay.includes('generativelanguage') || hay.includes('gemini')) return 'GEMINI'
  if (hay.includes('anthropic') || hay.includes('claude')) return 'ANTHROPIC'
  if (hay.includes('openai')) return 'OPENAI'
  return 'CUSTOM'
})

const svgSize = computed(() => Math.round(props.size * 0.6))
const boxStyle = computed(() => ({
  width: `${props.size}px`,
  height: `${props.size}px`,
  borderRadius: `${Math.max(6, Math.round(props.size * 0.24))}px`,
}))
</script>

<style scoped>
.vendor-icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  background: #ffffff;
  border: 1px solid var(--border);
  box-shadow: 0 1px 2px rgba(0, 0, 0, 0.03);
  flex-shrink: 0;
}
</style>
