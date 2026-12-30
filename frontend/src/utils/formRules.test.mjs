import test from 'node:test'
import assert from 'node:assert/strict'
import {
  sanitizeProviderPayload,
  validateProviderForm,
  validateAgentForm,
  validateMcpForm,
} from './formRules.js'

test('sanitizeProviderPayload：编辑时空 Key 被剔除，不覆盖原密钥', () => {
  const payload = sanitizeProviderPayload(
    {
      name: ' 我的中转站 ',
      providerType: ' custom ',
      baseUrl: ' https://example.com/v1/ ',
      completionsPath: 'chat/completions',
      apiKey: '   ',
      defaultModel: 'gpt-4o-mini',
      models: ['gpt-4o-mini', 'gpt-4o-mini'],
      enabled: true,
    },
    { isEdit: true },
  )
  assert.equal(payload.name, '我的中转站')
  assert.equal(payload.providerType, 'custom')
  assert.equal(payload.baseUrl, 'https://example.com/v1/')
  assert.equal(payload.completionsPath, '/chat/completions')
  assert.equal(payload.defaultModel, 'gpt-4o-mini')
  assert.deepEqual(payload.models, ['gpt-4o-mini'])
  assert.equal('apiKey' in payload, false)
  assert.equal(payload.enabled, true)
})

test('sanitizeProviderPayload：填写新 Key 时随载荷回传', () => {
  const payload = sanitizeProviderPayload(
    {
      name: 'DeepSeek',
      baseUrl: 'https://api.deepseek.com',
      apiKey: ' sk-abc123 ',
      models: ['deepseek-chat'],
    },
    { isEdit: true },
  )
  assert.equal(payload.apiKey, 'sk-abc123')
  assert.equal(payload.defaultModel, 'deepseek-chat')
  assert.equal(payload.completionsPath, '/v1/chat/completions')
})

test('sanitizeProviderPayload：新建场景空 Key 不进入载荷，默认模型回退首项', () => {
  const payload = sanitizeProviderPayload({
    name: 'Ollama 本地',
    providerType: 'OLLAMA',
    baseUrl: 'http://host.docker.internal:11434',
    models: ['qwen2.5:7b', 'llama3.1:8b'],
  })
  assert.equal('apiKey' in payload, false)
  assert.equal(payload.defaultModel, 'qwen2.5:7b')
  assert.deepEqual(payload.enabled, true)
})

test('validateProviderForm：名称 / Base URL / 模型 / 默认模型校验', () => {
  assert.equal(validateProviderForm({ name: 'x', baseUrl: 'https://a.com', models: ['m'], defaultModel: 'm' }).ok, true)
  assert.equal(validateProviderForm({ name: '', baseUrl: 'https://a.com', models: ['m'], defaultModel: 'm' }).ok, false)
  assert.equal(validateProviderForm({ name: 'x'.repeat(101), baseUrl: 'https://a.com', models: ['m'] }).ok, false)
  assert.equal(validateProviderForm({ name: 'x', baseUrl: '', models: ['m'] }).ok, false)
  assert.equal(validateProviderForm({ name: 'x', baseUrl: 'https://a.com', models: [] }).ok, false)
  assert.equal(validateProviderForm({ name: 'x', baseUrl: 'https://a.com', models: ['m'], defaultModel: '' }).ok, false)
})

test('validateAgentForm：名称必填且 ≤100，简介 ≤300，System Prompt 必填', () => {
  assert.equal(validateAgentForm({ name: '助手', systemPrompt: '你是助手' }).ok, true)
  assert.equal(validateAgentForm({ name: '', systemPrompt: 'x' }).ok, false)
  assert.equal(validateAgentForm({ name: 'x'.repeat(101), systemPrompt: 'x' }).ok, false)
  assert.equal(validateAgentForm({ name: 'x', description: 'd'.repeat(301), systemPrompt: 'x' }).ok, false)
  assert.equal(validateAgentForm({ name: 'x', systemPrompt: '  ' }).ok, false)
})

test('validateMcpForm：名称 / Endpoint 必填，长度上限 100 / 255 / 500', () => {
  assert.equal(validateMcpForm({ name: '高德', endpointUrl: 'https://mcp.example.com/sse' }).ok, true)
  assert.equal(validateMcpForm({ name: '', endpointUrl: 'https://mcp.example.com/sse' }).ok, false)
  assert.equal(validateMcpForm({ name: 'x'.repeat(101), endpointUrl: 'https://mcp.example.com/sse' }).ok, false)
  assert.equal(validateMcpForm({ name: 'x', description: 'd'.repeat(256), endpointUrl: 'https://mcp.example.com/sse' }).ok, false)
  assert.equal(validateMcpForm({ name: 'x', endpointUrl: '' }).ok, false)
  assert.equal(validateMcpForm({ name: 'x', endpointUrl: 'u'.repeat(501) }).ok, false)
})
