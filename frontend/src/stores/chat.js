import { defineStore } from 'pinia'
import { ref, computed } from 'vue'
import request from '../api/request'

export const useChatStore = defineStore('chat', () => {
  const agents = ref([])
  const providers = ref([])
  const sessions = ref([])
  const selectedAgentId = ref(null)
  const currentSessionId = ref(null)
  const initialized = ref(false)

  const activeAgent = computed(
    () => agents.value.find((a) => a.id === selectedAgentId.value) || agents.value[0] || null
  )

  async function loadAgents() {
    const list = await request.get('/agents')
    agents.value = list || []
    if (agents.value.length && !agents.value.some((a) => a.id === selectedAgentId.value)) {
      selectedAgentId.value = agents.value[0].id
    }
  }

  async function loadProviders() {
    try {
      providers.value = (await request.get('/providers')) || []
    } catch {
      providers.value = []
    }
  }

  async function loadSessions() {
    try {
      sessions.value = (await request.get('/session/list')) || []
    } catch {
      sessions.value = []
    }
  }

  async function bootstrap() {
    await Promise.all([loadAgents(), loadSessions(), loadProviders()])
    initialized.value = true
  }

  async function createSession() {
    const s = await request.post('/session/create', {
      agentId: selectedAgentId.value,
      modelName: activeAgent.value?.modelName || '',
    })
    currentSessionId.value = s.id
    sessions.value = [s, ...sessions.value]
    return s
  }

  async function renameSession(session, newTitle) {
    const updated = await request.put(`/session/${session.id}/title`, { title: newTitle })
    const target = sessions.value.find((item) => item.id === session.id)
    if (target) target.title = updated.title
    return updated
  }

  async function deleteSession(id) {
    await request.delete(`/session/${id}`)
    sessions.value = sessions.value.filter((s) => s.id !== id)
    if (currentSessionId.value === id) {
      currentSessionId.value = sessions.value[0]?.id || null
    }
  }

  function reset() {
    agents.value = []
    providers.value = []
    sessions.value = []
    selectedAgentId.value = null
    currentSessionId.value = null
    initialized.value = false
  }

  return {
    agents,
    providers,
    sessions,
    selectedAgentId,
    currentSessionId,
    initialized,
    activeAgent,
    loadAgents,
    loadProviders,
    loadSessions,
    bootstrap,
    createSession,
    renameSession,
    deleteSession,
    reset,
  }
})
