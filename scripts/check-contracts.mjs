#!/usr/bin/env node
/**
 * 全栈契约静态交叉校验脚本（纯 Node.js 标准库实现，无 Maven / 数据库 / 浏览器依赖）。
 *
 * 扫描后端 Spring MVC 接口、前端 HTTP 调用、前端路由、SSE 事件名、请求体字段名，
 * 做静态交叉比对，尽早发现「接口错位 Bug」：
 *   - A: HTTP API 端点匹配（方法 + 路径模板）
 *   - B: 前端路由可达性（router.push/replace / router-link / el-menu-item）
 *   - C: SSE 事件名一致性（后端发射 vs 前端消费）
 *   - D: 前端请求体字段名与后端 DTO/Entity 属性名对齐（启发式抽查）
 *   - E: 权限与匿名接口标注核对（仅汇总 INFO，不做断言）
 *
 * 用法：
 *   node scripts/check-contracts.mjs            # 默认模式：报告问题，退出码恒为 0
 *   node scripts/check-contracts.mjs --strict   # 严格模式：存在 ERROR 时退出码 1
 *
 * 路径以脚本所在目录解析 ../backend、../frontend，不依赖运行时 cwd。
 */

import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const SCRIPT_DIR = path.dirname(fileURLToPath(import.meta.url))
const ROOT = path.resolve(SCRIPT_DIR, '..')
const BACKEND_DIR = path.join(ROOT, 'backend', 'src', 'main')
const FRONTEND_DIR = path.join(ROOT, 'frontend', 'src')

const STRICT = process.argv.includes('--strict')

// ---------------------------------------------------------------------------
// 结果收集
// ---------------------------------------------------------------------------
const findings = { ERROR: [], WARN: [], INFO: [] }
const stats = {
  endpoints: 0,
  frontendCalls: 0,
  routes: 0,
  navTargets: 0,
  sseBackend: 0,
  sseFrontend: 0,
  backendFields: 0,
  bodyFields: 0,
}

function add(level, check, message, detail) {
  findings[level].push({ check, message, detail })
}

// ---------------------------------------------------------------------------
// 工具函数
// ---------------------------------------------------------------------------

/** 递归列出目录下指定扩展名文件，跳过依赖产物 / 测试目录。 */
function listFiles(dir, exts, opts = {}) {
  const out = []
  if (!fs.existsSync(dir)) return out
  const skipDirs = new Set(['node_modules', 'dist', 'target', '.git', 'build'])
  const walk = (cur) => {
    let entries
    try {
      entries = fs.readdirSync(cur, { withFileTypes: true })
    } catch {
      return
    }
    for (const ent of entries) {
      const full = path.join(cur, ent.name)
      if (ent.isDirectory()) {
        if (!skipDirs.has(ent.name)) walk(full)
        continue
      }
      if (opts.skipTest && /\.test\.(mjs|js|ts)$/.test(ent.name)) continue
      if (exts.some((e) => ent.name.endsWith(e))) out.push(full)
    }
  }
  walk(dir)
  return out
}

/** 剥离行注释与块注释，保留换行以维持行号；字符串内的内容不被误删。 */
function stripComments(src) {
  let out = ''
  let i = 0
  let state = null // null | "'" | '"' | '`'
  while (i < src.length) {
    const c = src[i]
    if (state) {
      if (c === '\\') {
        out += c + (src[i + 1] ?? '')
        i += 2
        continue
      }
      if (c === state) {
        state = null
        out += c
        i++
        continue
      }
      if (state === '`' && c === '$' && src[i + 1] === '{') {
        out += '${'
        i += 2
        let depth = 1
        while (i < src.length && depth > 0) {
          if (src[i] === '{') depth++
          else if (src[i] === '}') depth--
          out += src[i]
          i++
        }
        continue
      }
      out += c
      i++
      continue
    }
    if (c === '/' && src[i + 1] === '/') {
      while (i < src.length && src[i] !== '\n') {
        out += ' '
        i++
      }
      continue
    }
    if (c === '/' && src[i + 1] === '*') {
      out += '  '
      i += 2
      while (i < src.length && !(src[i] === '*' && src[i + 1] === '/')) {
        out += src[i] === '\n' ? '\n' : ' '
        i++
      }
      out += '  '
      i += 2
      continue
    }
    if (c === "'" || c === '"' || c === '`') {
      state = c
      out += c
      i++
      continue
    }
    out += c
    i++
  }
  return out
}

/** 由索引计算 1-based 行号（基于已剥离注释、保留换行的源码）。 */
function lineAt(src, index) {
  return src.slice(0, index).split('\n').length
}

/** 提取字符串字面量内容（单/双/反引号），模板插值归一化为 {var}。 */
function unquote(raw) {
  if (!raw) return ''
  const t = raw.trim()
  const q = t[0]
  if ((q === "'" || q === '"' || q === '`') && t[t.length - 1] === q) {
    return normalizeTemplate(t.slice(1, -1))
  }
  return normalizeTemplate(t)
}

/** 模板插值 `${...}` 归一化为 {var}，用于路径模板比对。 */
function normalizeTemplate(str) {
  return String(str).replace(/\$\{\s*[^}]*\s*\}/g, '{var}')
}

/** 路径归一化：去 query、去重复斜杠、去尾斜杠，参数段统一为 {var}。 */
function normalizePath(p) {
  let s = String(p).trim()
  s = s.split(/[?#]/)[0]
  s = s.replace(/\{[^}/]*\}/g, '{var}')
  s = s.replace(/\\/g, '/')
  s = s.replace(/\/+/g, '/')
  if (s.length > 1 && s.endsWith('/')) s = s.slice(0, -1)
  return s
}

function splitSegments(p) {
  return normalizePath(p).split('/').filter(Boolean)
}

/** 模板匹配：{var} 段匹配任意非空段。 */
function matchSegments(actualSegs, templateSegs) {
  if (actualSegs.length !== templateSegs.length) return false
  for (let i = 0; i < templateSegs.length; i++) {
    if (templateSegs[i] === '{var}') {
      if (actualSegs[i] === '') return false
    } else if (templateSegs[i] !== actualSegs[i]) {
      return false
    }
  }
  return true
}

function rel(p) {
  return path.relative(ROOT, p).replace(/\\/g, '/')
}

// ---------------------------------------------------------------------------
// 检查 A：后端 HTTP 端点集合
// ---------------------------------------------------------------------------

const METHOD_ANNOT = {
  GetMapping: 'GET',
  PostMapping: 'POST',
  PutMapping: 'PUT',
  DeleteMapping: 'DELETE',
  PatchMapping: 'PATCH',
}

const backendEndpoints = [] // { method, template, file, line }

function parseBackendEndpoints() {
  const controllers = listFiles(path.join(BACKEND_DIR, 'java', 'com', 'agent', 'platform', 'controller'), ['.java'])
  for (const file of controllers) {
    const raw = fs.readFileSync(file, 'utf8')
    const src = stripComments(raw)
    const classIdx = src.search(/\b(public\s+)?class\s+\w+/)
    const classPrefixMatch = src.match(/@RequestMapping\(\s*(?:value\s*=\s*)?"([^"]*)"/)
    const classPrefix =
      classPrefixMatch && classPrefixMatch.index < classIdx ? normalizeTemplate(classPrefixMatch[1]) : ''

    const re = /@(RestController|RequestMapping|GetMapping|PostMapping|PutMapping|DeleteMapping|PatchMapping)\b/g
    let m
    while ((m = re.exec(src))) {
      const name = m[1]
      const isClassLevel = name === 'RequestMapping' && m.index < classIdx
      if (name === 'RestController') continue
      if (isClassLevel) continue // 已作为前缀处理

      // 读取注解参数（括号内，允许跨行）
      const open = src.indexOf('(', m.index)
      let argText = ''
      if (open !== -1) {
        let depth = 0
        let j = open
        for (; j < src.length; j++) {
          if (src[j] === '(') depth++
          else if (src[j] === ')') {
            depth--
            if (depth === 0) break
          }
        }
        argText = src.slice(open + 1, j)
      }

      let method = METHOD_ANNOT[name]
      let pathVal = ''
      if (name === 'RequestMapping') {
        const mm = argText.match(/method\s*=\s*(?:RequestMethod\.)?(\w+)/)
        method = mm ? mm[1].toUpperCase() : null
        const pm = argText.match(/(?:value\s*=\s*)?"([^"]*)"/)
        pathVal = pm ? pm[1] : ''
      } else {
        const pm = argText.match(/(?:value\s*=\s*)?"([^"]*)"/)
        pathVal = pm ? pm[1] : ''
      }
      if (!method) continue

      const combined = normalizePath(path.join(classPrefix, normalizeTemplate(pathVal)).replace(/\\/g, '/'))
      backendEndpoints.push({ method, template: combined, file, line: lineAt(src, m.index) })
    }
  }
  stats.endpoints = backendEndpoints.length
}

// ---------------------------------------------------------------------------
// 检查 A：前端 HTTP 调用提取与比对
// ---------------------------------------------------------------------------

/** 允许列出的非 REST / 特殊调用（key: `METHOD path`，value: 原因）。 */
const API_WHITELIST = new Map([
  // 示例：['POST /api/example', '示例：第三方网关透传，不走本项目 Controller']
])

// 后端路径模板按方法建索引，便于快速匹配。
const endpointsByMethod = new Map()
function indexEndpoints() {
  for (const ep of backendEndpoints) {
    if (!endpointsByMethod.has(ep.method)) endpointsByMethod.set(ep.method, [])
    endpointsByMethod.get(ep.method).push(ep)
  }
}

function endpointMatches(method, url) {
  const segs = splitSegments(url)
  const list = endpointsByMethod.get(method) || []
  return list.some((ep) => matchSegments(segs, splitSegments(ep.template)))
}

const frontendCalls = [] // { method, url, file, line, snippet }

function extractFrontendCalls() {
  const files = listFiles(FRONTEND_DIR, ['.js', '.vue', '.mjs'], { skipTest: true })
  for (const file of files) {
    const raw = fs.readFileSync(file, 'utf8')
    const src = stripComments(raw)
    const lines = src.split('\n')

    // 1) request.get/post/put/delete/patch(url, ...)
    const verbRe = /request\.(get|post|put|delete|patch)\s*\(\s*(?:`([^`]*)`|'([^']*)'|"([^"]*)")/gi
    let m
    while ((m = verbRe.exec(src))) {
      const method = m[1].toUpperCase()
      const url = normalizeTemplate(m[2] ?? m[3] ?? m[4] ?? '')
      const line = lineAt(src, m.index)
      frontendCalls.push({ method, url: normalizeUrl(url), file, line, snippet: lines[line - 1]?.trim() })
    }

    // 2) request({ url: '...', method: '...' })
    const cfgRe = /request\(\s*\{[^}]*?url\s*:\s*(?:`([^`]*)`|'([^']*)'|"([^"]*)")[^}]*?method\s*:\s*['"]([A-Za-z]+)['"]/gis
    while ((m = cfgRe.exec(src))) {
      const url = normalizeTemplate(m[1] ?? m[2] ?? m[3] ?? '')
      const method = m[4].toUpperCase()
      const line = lineAt(src, m.index)
      frontendCalls.push({ method, url: normalizeUrl(url), file, line, snippet: lines[line - 1]?.trim() })
    }

    // 3) fetch(url, { method: ... })；未写 method 时浏览器默认 GET
    const fetchRe = /fetch\s*\(\s*(?:`([^`]*)`|'([^']*)'|"([^"]*)")([\s\S]{0,160}?)\)/g
    while ((m = fetchRe.exec(src))) {
      const url = normalizeTemplate(m[1] ?? m[2] ?? m[3] ?? '')
      const tail = m[4] || ''
      const mm = tail.match(/method\s*:\s*['"]([A-Za-z]+)['"]/)
      const method = mm ? mm[1].toUpperCase() : 'GET'
      const line = lineAt(src, m.index)
      frontendCalls.push({ method, url: normalizeUrl(url), file, line, snippet: lines[line - 1]?.trim() })
    }
  }
  stats.frontendCalls = frontendCalls.length
}

/** axios 实例 baseURL 为 '/api'，补齐前缀后再比对。 */
function normalizeUrl(u) {
  let s = normalizePath(u)
  if (!s.startsWith('/api')) s = '/api' + s
  return s
}

function checkApiCalls() {
  for (const call of frontendCalls) {
    const key = `${call.method} ${call.url}`
    if (API_WHITELIST.has(key)) continue
    if (endpointMatches(call.method, call.url)) continue
    add(
      'ERROR',
      'A-HTTP-API',
      `前端调用了后端不存在或 HTTP 方法不一致的接口：${key}`,
      { file: rel(call.file), line: call.line, snippet: call.snippet }
    )
  }
}

// ---------------------------------------------------------------------------
// 检查 B：前端路由可达性
// ---------------------------------------------------------------------------

const registeredRoutes = new Set()
const navTargets = [] // { path, file, line, snippet, dynamic }

function parseRoutes() {
  const routerFile = path.join(FRONTEND_DIR, 'router', 'index.js')
  if (!fs.existsSync(routerFile)) return
  const src = stripComments(fs.readFileSync(routerFile, 'utf8'))
  const re = /path\s*:\s*(?:`([^`]*)`|'([^']*)'|"([^"]*)")/g
  let m
  while ((m = re.exec(src))) {
    const p = normalizePath(m[1] ?? m[2] ?? m[3] ?? '')
    if (p) registeredRoutes.add(p)
  }
  stats.routes = registeredRoutes.size
}

function checkRoutes() {
  const files = listFiles(FRONTEND_DIR, ['.js', '.vue'], { skipTest: true })
  for (const file of files) {
    const raw = fs.readFileSync(file, 'utf8')
    const src = stripComments(raw)
    const lines = src.split('\n')

    // router.push(...) / router.replace(...)
    const navRe = /router\.(push|replace)\s*\(\s*(?:`([^`]*)`|'([^']*)'|"([^"]*)")/g
    let m
    while ((m = navRe.exec(src))) {
      const p = normalizePath(m[2] ?? m[3] ?? m[4] ?? '')
      const line = lineAt(src, m.index)
      navTargets.push({ path: p, file, line, snippet: lines[line - 1]?.trim(), dynamic: false })
    }
    // 动态跳转（变量/表达式）：记录但跳过断言
    const dynRe = /router\.(push|replace)\s*\(\s*([A-Za-z_$][A-Za-z0-9_$.]*(?:\([^)]*\))?)/g
    while ((m = dynRe.exec(src))) {
      const line = lineAt(src, m.index)
      navTargets.push({ path: null, file, line, snippet: lines[line - 1]?.trim(), dynamic: true })
    }

    // <router-link to="..."> 静态绑定；:to="变量" 为动态绑定，跳过断言
    const linkRe = /<router-link\b[^>]*?(?<!:)\bto\s*=\s*(?:"([^"]*)"|'([^']*)')/g
    while ((m = linkRe.exec(src))) {
      const p = normalizePath(m[1] ?? m[2] ?? '')
      const line = lineAt(src, m.index)
      navTargets.push({ path: p, file, line, snippet: lines[line - 1]?.trim(), dynamic: false })
    }
    // <el-menu-item index="/...">
    const menuRe = /<el-menu-item\b[^>]*\bindex\s*=\s*(?:"([^"]*)"|'([^']*)')/g
    while ((m = menuRe.exec(src))) {
      const p = normalizePath(m[1] ?? m[2] ?? '')
      const line = lineAt(src, m.index)
      navTargets.push({ path: p, file, line, snippet: lines[line - 1]?.trim(), dynamic: false })
    }
    // 导航配置对象中的 path: '...'（如 navItems 数组）
    const objRe = /\bpath\s*:\s*(?:`([^`]*)`|'([^']*)'|"([^"]*)")/g
    while ((m = objRe.exec(src))) {
      if (file.endsWith('router/index.js')) continue
      const p = normalizePath(m[1] ?? m[2] ?? m[3] ?? '')
      const line = lineAt(src, m.index)
      navTargets.push({ path: p, file, line, snippet: lines[line - 1]?.trim(), dynamic: false })
    }
  }

  stats.navTargets = navTargets.filter((t) => !t.dynamic).length

  for (const t of navTargets) {
    if (t.dynamic || !t.path) continue
    if (registeredRoutes.has(t.path)) continue
    // 兜底路由 /:pathMatch(.*)* 之外，未注册路径报 ERROR
    add(
      'ERROR',
      'B-ROUTE',
      `前端跳转到未注册的路由路径：${t.path}`,
      { file: rel(t.file), line: t.line, snippet: t.snippet }
    )
  }
}

// ---------------------------------------------------------------------------
// 检查 C：SSE 事件名一致性
// ---------------------------------------------------------------------------

const sseBackendEvents = new Set()
const sseFrontendEvents = new Set()

function collectSseEvents() {
  // 后端：ctx.emit("x")、.event("x")、ServerSentEvent.builder(...).event("x")
  const backendFiles = [
    path.join(BACKEND_DIR, 'java', 'com', 'agent', 'platform', 'service', 'ChatService.java'),
    path.join(BACKEND_DIR, 'java', 'com', 'agent', 'platform', 'tool', 'ObservableToolCallback.java'),
    path.join(BACKEND_DIR, 'java', 'com', 'agent', 'platform', 'tool', 'ToolExecutionContext.java'),
  ]
  const emitRe = /\bemit\s*\(\s*"([^"]+)"/g
  const eventRe = /\.event\s*\(\s*"([^"]+)"/g
  for (const file of backendFiles) {
    if (!fs.existsSync(file)) continue
    const src = stripComments(fs.readFileSync(file, 'utf8'))
    for (const re of [emitRe, eventRe]) {
      let m
      re.lastIndex = 0
      while ((m = re.exec(src))) sseBackendEvents.add(m[1])
    }
  }

  // 前端：case 'x' / event === 'x' / type === 'x' / eventName === 'x'
  const view = path.join(FRONTEND_DIR, 'views', 'chat', 'ChatView.vue')
  if (fs.existsSync(view)) {
    const src = stripComments(fs.readFileSync(view, 'utf8'))
    const patterns = [
      /case\s+'([^']+)'/g,
      /case\s+"([^"]+)"/g,
      /\b(?:event|eventName|type)\s*===\s*'([^']+)'/g,
      /\b(?:event|eventName|type)\s*===\s*"([^"]+)"/g,
    ]
    for (const re of patterns) {
      let m
      while ((m = re.exec(src))) sseFrontendEvents.add(m[1])
    }
  }
  stats.sseBackend = sseBackendEvents.size
  stats.sseFrontend = sseFrontendEvents.size
}

function checkSse() {
  for (const ev of sseBackendEvents) {
    if (!sseFrontendEvents.has(ev)) {
      add('WARN', 'C-SSE', `后端发射了前端未处理的 SSE 事件：${ev}（需人工确认是否有意忽略）`)
    }
  }
  for (const ev of sseFrontendEvents) {
    if (!sseBackendEvents.has(ev)) {
      add('WARN', 'C-SSE', `前端处理了后端从不发射的 SSE 事件：${ev}（排查改名遗留）`)
    }
  }
}

// ---------------------------------------------------------------------------
// 检查 D：请求体字段名与后端 DTO/Entity 属性对齐（启发式抽查）
// ---------------------------------------------------------------------------

const backendFields = new Set()
const frontendBodyKeys = []

function collectBackendFields() {
  const files = listFiles(path.join(BACKEND_DIR, 'java'), ['.java'])
  const fieldRe = /private\s+(?:[\w<>.,?\[\] ]+?)\s+(\w+)\s*[;=]/g
  const jsonPropRe = /@(?:JsonProperty|JsonAlias)\s*\(\s*"([^"]+)"/g
  for (const file of files) {
    const src = stripComments(fs.readFileSync(file, 'utf8'))
    let m
    while ((m = fieldRe.exec(src))) backendFields.add(m[1])
    while ((m = jsonPropRe.exec(src))) backendFields.add(m[1])
  }
  stats.backendFields = backendFields.size
}

/** 跳过 <style> 块，避免 CSS 键名进入字段比对。 */
function stripStyleBlocks(src) {
  return src.replace(/<style[\s\S]*?<\/style>/g, (m) => m.replace(/[^\n]/g, ' '))
}

/** 从开括号位置返回匹配的闭括号下标（不跨越字符串）。 */
function balancedEnd(src, openIdx) {
  let depth = 0
  let state = null
  for (let i = openIdx; i < src.length; i++) {
    const c = src[i]
    if (state) {
      if (c === '\\') { i++; continue }
      if (c === state) state = null
      continue
    }
    if (c === "'" || c === '"' || c === '`') { state = c; continue }
    if (c === '{') depth++
    else if (c === '}') { depth--; if (depth === 0) return i }
  }
  return -1
}

/** 提取平衡对象中的顶层 camelCase 键名。 */
function keysInObject(src, openIdx) {
  const end = balancedEnd(src, openIdx)
  if (end === -1) return []
  const body = src.slice(openIdx + 1, end)
  const keys = []
  let depth = 0
  let state = null
  let idStart = -1
  for (let i = 0; i < body.length; i++) {
    const c = body[i]
    if (state) {
      if (c === '\\') { i++; continue }
      if (c === state) state = null
      continue
    }
    if (c === "'" || c === '"' || c === '`') { state = c; continue }
    if (c === '{' || c === '(' || c === '[') depth++
    else if (c === '}' || c === ')' || c === ']') depth--
    else if (depth === 0) {
      if (/[A-Za-z_$]/.test(c)) {
        if (idStart === -1) idStart = i
      } else if (c === ':') {
        if (idStart !== -1) {
          const key = body.slice(idStart, i)
          if (/^[a-z][A-Za-z0-9]*$/.test(key)) keys.push(key)
        }
        idStart = -1
      } else if (c === ',') {
        idStart = -1
      }
    }
  }
  return keys
}

/** 按顶层逗号拆分调用实参，返回各实参区间。 */
function splitCallArgs(src, openParenIdx) {
  const args = []
  let depth = 0
  let state = null
  let start = openParenIdx + 1
  for (let i = openParenIdx; i < src.length; i++) {
    const c = src[i]
    if (state) {
      if (c === '\\') { i++; continue }
      if (c === state) state = null
      continue
    }
    if (c === "'" || c === '"' || c === '`') { state = c; continue }
    if (c === '(' || c === '{' || c === '[') depth++
    else if (c === ')' || c === '}' || c === ']') {
      depth--
      if (depth === 0) { args.push({ start, end: i }); break }
    } else if (depth === 1 && c === ',') {
      args.push({ start, end: i })
      start = i + 1
    }
  }
  return args
}

/** 在同文件内解析变量对应的响应式/对象定义，返回其开括号下标。 */
function resolveObjectDefinition(src, id) {
  const patterns = [
    new RegExp(`(?:const|let|var)\\s+${id}\\s*=\\s*(?:reactive|ref|computed)\\s*\\((\\{)`),
    new RegExp(`(?:const|let|var)\\s+${id}\\s*=\\s*(\\{)`),
  ]
  for (const re of patterns) {
    const m = re.exec(src)
    if (m) return m.index + m[0].lastIndexOf('{')
  }
  return -1
}

function collectFrontendBodyKeys() {
  const files = listFiles(FRONTEND_DIR, ['.js', '.vue', '.mjs'], { skipTest: true })
  for (const file of files) {
    const raw = stripStyleBlocks(fs.readFileSync(file, 'utf8'))
    const src = stripComments(raw)

    // request.post/put(url, body, ...)：仅取第二个实参作为请求体
    const callRe = /request\.(post|put)\s*\(/g
    let m
    while ((m = callRe.exec(src))) {
      const open = src.indexOf('(', m.index)
      if (open === -1) continue
      const args = splitCallArgs(src, open)
      if (args.length < 2) continue
      const bodyArg = src.slice(args[1].start, args[1].end).trim()
      const line = lineAt(src, args[1].start)
      if (bodyArg.startsWith('{')) {
        const openBrace = src.indexOf('{', args[1].start)
        for (const key of keysInObject(src, openBrace)) {
          frontendBodyKeys.push({ key, file, line })
        }
      } else if (/^[A-Za-z_$][A-Za-z0-9_$]*$/.test(bodyArg)) {
        const def = resolveObjectDefinition(src, bodyArg)
        if (def !== -1) {
          for (const key of keysInObject(src, def)) frontendBodyKeys.push({ key, file, line })
        }
      }
    }

    // fetch body: JSON.stringify({ ... })
    const jsRe = /JSON\.stringify\s*\(\s*\{/g
    while ((m = jsRe.exec(src))) {
      const openBrace = src.indexOf('{', m.index)
      const line = lineAt(src, openBrace)
      for (const key of keysInObject(src, openBrace)) frontendBodyKeys.push({ key, file, line })
    }
  }
  // 去重（保留首个位置用于定位）
  const seen = new Map()
  for (const b of frontendBodyKeys) {
    if (!seen.has(b.key)) seen.set(b.key, b)
  }
  frontendBodyKeys.length = 0
  frontendBodyKeys.push(...seen.values())
  stats.bodyFields = frontendBodyKeys.length
}

function checkBodyFields() {
  // 非 DTO 业务字段（查询参数、前端本地状态等），避免误报。
  const generic = new Set([
    'message', 'content', 'status', 'title', 'name', 'description', 'enabled', 'models',
    'note', 'approved', 'query', 'kbId', 'kbIds', 'id', 'modelName', 'messageId',
    'sessionId', 'agentId', 'providerId', 'providerType', 'baseUrl', 'completionsPath',
    'apiKey', 'defaultModel', 'transportType', 'endpointUrl', 'chunkSize', 'chunkOverlap',
    'enabledTools', 'approvalTools', 'mcpServerIds', 'ragTopK', 'ragThreshold', 'temperature',
    'maxHistory', 'systemPrompt', 'expectedKeyword', 'expectedDocName', 'referenceAnswer',
  ])
  for (const b of frontendBodyKeys) {
    if (backendFields.has(b.key)) continue
    if (generic.has(b.key)) continue
    add(
      'WARN',
      'D-FIELD',
      `前端请求体字段「${b.key}」未在后端 DTO/Entity 属性中找到（核对拼写或 @JsonProperty/@JsonAlias 映射）`,
      { file: rel(b.file), line: b.line }
    )
  }
}

// ---------------------------------------------------------------------------
// 检查 E：权限与匿名接口标注核对（仅 INFO 汇总）
// ---------------------------------------------------------------------------

function checkPermissions() {
  const controllers = listFiles(path.join(BACKEND_DIR, 'java', 'com', 'agent', 'platform', 'controller'), ['.java'])
  let preAuthorize = 0
  for (const file of controllers) {
    const src = stripComments(fs.readFileSync(file, 'utf8'))
    preAuthorize += (src.match(/@PreAuthorize/g) || []).length
  }

  const securityFile = path.join(BACKEND_DIR, 'java', 'com', 'agent', 'platform', 'security', 'SecurityConfig.java')
  const permitAll = []
  if (fs.existsSync(securityFile)) {
    const src = stripComments(fs.readFileSync(securityFile, 'utf8'))
    const block = src.match(/requestMatchers\(([\s\S]*?)\)/)
    if (block) {
      const re = /"([^"]+)"/g
      let m
      while ((m = re.exec(block[1]))) permitAll.push(m[1])
    }
  }

  add('INFO', 'E-PERMISSION', `后端 @RestController 控制器数量：${controllers.length}`)
  add('INFO', 'E-PERMISSION', `@PreAuthorize 注解数量：${preAuthorize}`)
  add('INFO', 'E-PERMISSION', `SecurityConfig permitAll 匿名路径：${permitAll.join(', ') || '（无）'}`)
}

// ---------------------------------------------------------------------------
// 主流程与输出
// ---------------------------------------------------------------------------

function main() {
  parseBackendEndpoints()
  indexEndpoints()
  extractFrontendCalls()
  parseRoutes()
  collectSseEvents()
  collectBackendFields()
  collectFrontendBodyKeys()

  checkApiCalls()
  checkRoutes()
  checkSse()
  checkBodyFields()
  checkPermissions()

  const order = ['ERROR', 'WARN', 'INFO']
  for (const level of order) {
    if (findings[level].length === 0) continue
    console.log(`\n=== ${level} (${findings[level].length}) ===`)
    for (const f of findings[level]) {
      console.log(`[${f.check}] ${f.message}`)
      if (f.detail && f.detail.file) {
        console.log(`    at ${f.detail.file}:${f.detail.line}${f.detail.snippet ? `  —  ${f.detail.snippet}` : ''}`)
      }
    }
  }

  console.log('\n=== 基线统计 ===')
  console.log(`  A 后端端点数: ${stats.endpoints}；前端 HTTP 调用数: ${stats.frontendCalls}`)
  console.log(`  B 注册路由数: ${stats.routes}；静态导航目标数: ${stats.navTargets}`)
  console.log(`  C 后端 SSE 事件数: ${stats.sseBackend}；前端消费事件数: ${stats.sseFrontend}`)
  console.log(`  D 后端字段名数: ${stats.backendFields}；前端请求体字段名数: ${stats.bodyFields}`)
  console.log(`  结果: ERROR=${findings.ERROR.length} WARN=${findings.WARN.length} INFO=${findings.INFO.length}`)

  if (STRICT && findings.ERROR.length > 0) {
    console.error('\n[strict] 存在 ERROR 级契约问题，退出码 1。')
    process.exit(1)
  }
  console.log('\n校验完成。')
  process.exit(0)
}

main()
