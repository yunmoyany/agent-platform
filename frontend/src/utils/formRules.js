/**
 * 表单校验与提交载荷清洗纯函数，规则与后端 DTO 校验注解
 * （@NotBlank / @Size / @NotNull 等）及 Service 归属/默认值逻辑保持一致。
 *
 * 后端契约对照：
 * - AgentService.SaveAgentReq：name @NotBlank @Size(max=100)，description @Size(max=300)，
 *   temperature 收敛 [0,2]，maxHistory [2,60]，ragTopK [1,15]，ragThreshold [0,1]。
 * - ModelProviderService.SaveProviderReq：name @NotBlank @Size(max=100)，
 *   baseUrl @NotBlank @Size(max=255)，defaultModel @NotBlank @Size(max=100)；
 *   编辑时 apiKey 留空表示保留已存密钥（不覆盖），空 Key 不应随请求提交。
 * - McpClientService.SaveMcpReq：name @NotBlank @Size(max=100)，
 *   description @Size(max=255)，endpointUrl @NotBlank @Size(max=500)。
 */

const trimStr = (v) => (typeof v === 'string' ? v.trim() : v == null ? '' : String(v))

/**
 * 清洗供应商提交载荷。
 *
 * - 字符串统一 trim；编辑时 API Key 留空表示保留后端已存密钥，前端剔除该字段，
 *   避免把空串当修改提交而误清空 Key；新建时 Key 可为空（Ollama / 后续补填）。
 * - completionsPath 补齐前导斜杠并给默认值；models 去重保序。
 * - defaultModel 缺失时回退首个模型；enabled 缺省视为启用。
 *
 * @param {object} input 原始表单对象
 * @param {{ isEdit?: boolean }} opts isEdit=true 表示编辑已有供应商
 * @returns {object} 可直接提交的载荷
 */
export function sanitizeProviderPayload(input, opts = {}) {
  const { isEdit = false } = opts
  const models = Array.isArray(input.models)
    ? [...new Set(input.models.map((m) => trimStr(m)).filter(Boolean))]
    : []

  let defaultModel = trimStr(input.defaultModel)
  if (!defaultModel && models.length) defaultModel = models[0]

  let completionsPath = trimStr(input.completionsPath) || '/v1/chat/completions'
  if (completionsPath && !completionsPath.startsWith('/')) {
    completionsPath = `/${completionsPath}`
  }

  const payload = {
    name: trimStr(input.name),
    providerType: trimStr(input.providerType) || 'CUSTOM',
    baseUrl: trimStr(input.baseUrl),
    completionsPath,
    defaultModel,
    models,
    enabled: input.enabled !== false,
  }

  const apiKey = trimStr(input.apiKey)
  // 仅当显式填写时才回传新 Key；编辑留空表示保留后端已存密钥，
  // 空 Key 字段直接剔除（JSON.stringify 会省略 undefined），避免误清空。
  if (apiKey) payload.apiKey = apiKey

  return payload
}

/**
 * 校验供应商表单（与后端 SaveProviderReq 一致）。
 * @param {object} form 表单对象
 * @returns {{ ok: boolean, message: string }}
 */
export function validateProviderForm(form) {
  const name = trimStr(form.name)
  const baseUrl = trimStr(form.baseUrl)
  const models = Array.isArray(form.models) ? form.models : []

  if (!name) return { ok: false, message: '请填写供应商名称' }
  if (name.length > 100) return { ok: false, message: '供应商名称最长 100 字符' }
  if (!baseUrl) return { ok: false, message: '请填写 API Base URL' }
  if (baseUrl.length > 255) return { ok: false, message: 'Base URL 最长 255 字符' }
  if (!models.length) return { ok: false, message: '请至少添加一个模型 ID（可手动输入或自动拉取）' }
  if (!trimStr(form.defaultModel)) return { ok: false, message: '请选择默认模型' }
  return { ok: true }
}

/**
 * 校验智能体表单（与后端 SaveAgentReq 一致）。
 * @param {object} form 表单对象
 * @returns {{ ok: boolean, message: string }}
 */
export function validateAgentForm(form) {
  const name = trimStr(form.name)
  if (!name) return { ok: false, message: '请填写智能体名称' }
  if (name.length > 100) return { ok: false, message: '智能体名称最长 100 字符' }
  if (form.description != null && trimStr(form.description).length > 300) {
    return { ok: false, message: '简介最长 300 字符' }
  }
  if (!trimStr(form.systemPrompt)) return { ok: false, message: '请填写 System Prompt' }
  return { ok: true }
}

/**
 * 校验 MCP Server 表单（与后端 SaveMcpReq 一致）。
 * @param {object} form 表单对象
 * @returns {{ ok: boolean, message: string }}
 */
export function validateMcpForm(form) {
  const name = trimStr(form.name)
  const endpointUrl = trimStr(form.endpointUrl)
  if (!name) return { ok: false, message: '请填写 MCP 服务名称' }
  if (name.length > 100) return { ok: false, message: '服务名称最长 100 字符' }
  if (form.description != null && trimStr(form.description).length > 255) {
    return { ok: false, message: '描述最长 255 字符' }
  }
  if (!endpointUrl) return { ok: false, message: '请填写 Endpoint URL' }
  if (endpointUrl.length > 500) return { ok: false, message: 'Endpoint URL 最长 500 字符' }
  return { ok: true }
}
