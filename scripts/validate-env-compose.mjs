#!/usr/bin/env node
/**
 * 环境变量 / 配置一致性校验脚本（纯 Node 标准库，无第三方依赖）。
 *
 * 目的：在 CI 与本地上线前拦截以下典型配置错位：
 *   1. application.yml 引用了环境变量，但 compose 未向 backend 服务注入，且应用侧也无默认值兜底；
 *   2. compose 传给 backend 的变量名与 application.yml 实际 ${VAR} 名称对不上（命名漂移）；
 *   3. .env.example 未覆盖关键变量，新部署开箱即缺配置；
 *   4. MySQL 只读账号 / 主库账号 / Redis 的密码在 compose 默认值、init SQL 与后端默认值之间不一致；
 *   5. 仓库内残留可公开获取的开发默认弱密钥 / 弱密码。
 *
 * 安全约定：
 *   - 脚本只读，不修改任何项目文件；
 *   - 不读取、不打印根目录 .env（真实密钥）；所有比对输出中密码类值一律脱敏，只报「一致 / 不一致」；
 *   - 变量名以 application.yml 中实际书写的 ${VAR} 名称为准做集合对比（Spring relaxed binding 不做大小写/下划线归一）。
 *
 * 用法：
 *   node scripts/validate-env-compose.mjs            # 普通模式：ERROR 仅告警，退出码恒为 0
 *   node scripts/validate-env-compose.mjs --strict  # strict 模式：存在 ERROR 时退出码非零（供 CI 卡口）
 */

import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
// 脚本位于 <root>/scripts/ 下，项目根目录即脚本目录的上一级
const ROOT = path.resolve(__dirname, '..');

const args = process.argv.slice(2);
const STRICT = args.includes('--strict');

// ---------------------------------------------------------------------------
// 文件路径（相对项目根）
// ---------------------------------------------------------------------------
const APP_YML = 'backend/src/main/resources/application.yml';
const COMPOSE_FILES = ['docker-compose.yml', 'docker-compose.prebuilt.yml'];
const ENV_EXAMPLE = '.env.example';
const READONLY_SQL = 'ops/mysql/init/01-readonly-user.sql';

// ---------------------------------------------------------------------------
// 正则：与任务约定保持一致
//   application.yml（Spring）：${VAR} 或 ${VAR:default}
//   docker-compose（Compose）：${VAR}、${VAR:default} 或 ${VAR:-default}
// ---------------------------------------------------------------------------
const APP_PLACEHOLDER_RE = /\$\{([A-Z0-9_]+)(?::([^}]*))?\}/g;
const COMPOSE_PLACEHOLDER_RE = /\$\{([A-Z0-9_]+)(?::\-?([^}]*))?\}/g;
// 非全局版本：供 String.match 提取捕获组（全局正则下 match 不返回分组）
const COMPOSE_MATCH_RE = /\$\{([A-Z0-9_]+)(?::\-?([^}]*))?\}/;

// 已知基础设施类环境变量（compose 注入但不属于业务配置，不算错位）
const INFRA_ENV_KEYS = new Set(['TZ', 'JAVA_OPTS']);
// 敏感凭证类变量名（密码 / 密钥 / API Key / JWT 签名密钥 / 加密主密钥 / 令牌 / 凭证）
// 注意：API_KEY 必须保留命中，不可放行；仅凭 KEY 子串不放行
const SECRET_NAME_RE = /PASSWORD|SECRET|API_KEY|CRYPTO|TOKEN|CREDENTIAL/i;
// 明确非密钥的开关 / 数值参数（名称维度白名单排除）：
// 布尔开关（ENFORCE_*、*_ENABLED、*_FAIL_OPEN）与秒数 / 限流 / 端口 / 模型等数值参数
const NON_SECRET_NAME_RE = /^ENFORCE_|_ENABLED$|_FAIL_OPEN$|_TIMEOUT_SECONDS$|_EXPIRATION_SECONDS$|_PER_MINUTE$|_SECONDS$|_TIMEOUT$|_PORT$|_DIMENSION$|_MODEL$|_URL$|_DIR$|_COLLECTION$|_SIZE$|_LIMIT$|_DB$|_BATCH$|_THRESHOLD$|_TTL$|_MAX_|_EXPIRATION$|_EXPIRE$|^REDIS_DB/i;
// 值维度：布尔字面量 true/false、纯整数一律视为非敏感配置（双重保护，避免开关变量被误判为密钥）
const BOOL_VALUE_RE = /^(true|false)$/i;
const INT_VALUE_RE = /^-?\d+$/;
// 明显弱密码特征
const WEAK_VALUE_RE = /^(123456|password|admin123|root|changeme|12345678)$/i;

function isSecretVar(name) {
  return SECRET_NAME_RE.test(name) && !NON_SECRET_NAME_RE.test(name);
}

/** 默认值是否为非敏感字面量（布尔开关 / 纯整数），不参与密钥扫描 */
function isNonSensitiveValue(def) {
  return BOOL_VALUE_RE.test(def) || INT_VALUE_RE.test(def);
}

// ---------------------------------------------------------------------------
// 结果收集
// ---------------------------------------------------------------------------
const findings = { ERROR: [], WARN: [], INFO: [], OK: [] };
function push(level, message) {
  findings[level].push(message);
}

function readText(rel) {
  const p = path.join(ROOT, rel);
  if (!fs.existsSync(p)) return null;
  return fs.readFileSync(p, 'utf8');
}

/** 敏感值脱敏：只保留长度与是否为空，不回显真实内容 */
function mask(value) {
  if (value === undefined) return '<未设置>';
  if (value === null) return '<未设置>';
  if (value === '') return '<空字符串>';
  return `<redacted:${value.length}字符>`;
}

// ---------------------------------------------------------------------------
// 1. 解析 application.yml 中的 ${VAR:default} 占位符
// ---------------------------------------------------------------------------
function parseApplicationYml(text) {
  /** @type {Map<string, {default: string|null, hasDefault: boolean, lines: number[], nested: boolean}>} */
  const vars = new Map();
  const lines = text.split(/\r?\n/);
  lines.forEach((line, idx) => {
    let m;
    APP_PLACEHOLDER_RE.lastIndex = 0;
    while ((m = APP_PLACEHOLDER_RE.exec(line)) !== null) {
      const name = m[1];
      const rawDefault = m[2];
      const hasDefault = rawDefault !== undefined;
      const nested = hasDefault && /\$\{/.test(rawDefault); // 嵌套占位符，如 ${RERANK_API_KEY:${EMBEDDING_API_KEY:}}
      const entry = vars.get(name) ?? { default: null, hasDefault: false, lines: [], nested: false };
      entry.lines.push(idx + 1);
      entry.nested = entry.nested || nested;
      if (!entry.hasDefault) {
        entry.hasDefault = hasDefault;
        if (hasDefault) entry.default = rawDefault;
      }
      vars.set(name, entry);
    }
  });
  return vars;
}

// ---------------------------------------------------------------------------
// 2. 解析 docker-compose.yml（及可选的 docker-compose.prebuilt.yml）
//    返回：各服务 environment 段映射 + 全文件引用到的占位符变量及默认值
// ---------------------------------------------------------------------------
function parseCompose(text, sourceFile) {
  /** @type {Map<string, Map<string, {rawValue: string, line: number, placeholders: {name: string, default?: string}[]}>>} */
  const services = new Map();
  /** @type {Map<string, {default: string|undefined, lines: number[]}>} */
  const referenced = new Map();

  const lines = text.split(/\r?\n/);
  let currentService = null;
  let inEnvBlock = false;

  lines.forEach((line, idx) => {
    const lineno = idx + 1;

    // 顶层服务块：两空格缩进的 `name:`
    const svcMatch = line.match(/^  ([A-Za-z0-9_-]+):\s*$/);
    if (svcMatch) {
      currentService = svcMatch[1];
      inEnvBlock = false;
      services.set(currentService, services.get(currentService) ?? new Map());
      return;
    }

    // 全文件占位符收集（含 environment 段、command、healthcheck、端口映射等）
    let pm;
    COMPOSE_PLACEHOLDER_RE.lastIndex = 0;
    while ((pm = COMPOSE_PLACEHOLDER_RE.exec(line)) !== null) {
      const name = pm[1];
      const def = pm[2];
      const entry = referenced.get(name) ?? { default: undefined, lines: [] };
      entry.lines.push(lineno);
      if (entry.default === undefined && def !== undefined) entry.default = def;
      referenced.set(name, entry);
    }

    if (currentService == null) return;

    // 进入当前服务的 environment: 段
    if (/^    environment:\s*$/.test(line)) {
      inEnvBlock = true;
      return;
    }
    if (inEnvBlock) {
      const envLine = line.match(/^      ([A-Z0-9_]+):\s*(.*)$/);
      if (envLine) {
        const key = envLine[1];
        const rawValue = envLine[2].trim();
        const placeholders = [];
        let em;
        COMPOSE_PLACEHOLDER_RE.lastIndex = 0;
        while ((em = COMPOSE_PLACEHOLDER_RE.exec(rawValue)) !== null) {
          placeholders.push({ name: em[1], default: em[2] });
        }
        services.get(currentService).set(key, { rawValue, line: lineno, placeholders });
        return;
      }
      // 缩进回到四空格，说明已离开 environment 段
      if (/^    \S/.test(line)) inEnvBlock = false;
    }
  });

  return { services, referenced, sourceFile };
}

/** 取 compose 某服务 environment 条目；若值是引用另一变量的占位符，做一层解析 */
function resolveComposeDefault(serviceEntry, referenced) {
  if (!serviceEntry) return { name: null, default: undefined, line: null };
  const ph = serviceEntry.placeholders[0];
  if (!ph) return { name: null, default: undefined, line: serviceEntry.line };
  // 值形如 ${MYSQL_USER:-agent}：默认值优先取占位符自身默认，缺失时回退全文件引用表
  const def = ph.default !== undefined ? ph.default : referenced.get(ph.name)?.default;
  return { name: ph.name, default: def, line: serviceEntry.line };
}

// ---------------------------------------------------------------------------
// 3. 解析 .env.example 中列出的变量
// ---------------------------------------------------------------------------
function parseEnvExample(text) {
  /** @type {Map<string, number>} */
  const vars = new Map();
  text.split(/\r?\n/).forEach((line, idx) => {
    const m = line.match(/^\s*([A-Z0-9_]+)\s*=/);
    if (m) vars.set(m[1], idx + 1);
  });
  return vars;
}

// ---------------------------------------------------------------------------
// 4. 解析 init SQL 中 CREATE USER 的账号与密码字面量
// ---------------------------------------------------------------------------
function parseReadonlySql(text) {
  const lines = text.split(/\r?\n/);
  for (let i = 0; i < lines.length; i += 1) {
    const m = lines[i].match(
      /CREATE\s+USER\s+IF\s+NOT\s+EXISTS\s+'([^']+)'@'%'\s+IDENTIFIED\s+BY\s+'([^']+)'/i,
    );
    if (m) return { username: m[1], password: m[2], line: i + 1 };
  }
  return null;
}

// ===========================================================================
// 执行校验
// ===========================================================================
const appText = readText(APP_YML);
if (appText == null) {
  // application.yml 缺失属于阻断性问题
  console.error(`[ERROR] 找不到配置文件：${APP_YML}`);
  process.exit(STRICT ? 1 : 0);
}

const appVars = parseApplicationYml(appText);

/** 合并多个 compose 文件的服务 environment 与引用表 */
const composeServices = new Map();
const composeReferenced = new Map();
const parsedComposeFiles = [];
for (const rel of COMPOSE_FILES) {
  const text = readText(rel);
  if (text == null) continue;
  parsedComposeFiles.push(rel);
  const { services, referenced } = parseCompose(text, rel);
  for (const [svc, envMap] of services) {
    const merged = composeServices.get(svc) ?? new Map();
    for (const [k, v] of envMap) merged.set(k, v);
    composeServices.set(svc, merged);
  }
  for (const [k, v] of referenced) {
    const prev = composeReferenced.get(k) ?? { default: undefined, lines: [] };
    prev.lines.push(...v.lines);
    if (prev.default === undefined && v.default !== undefined) prev.default = v.default;
    composeReferenced.set(k, prev);
  }
}

const envExampleText = readText(ENV_EXAMPLE);
const envExampleVars = envExampleText != null ? parseEnvExample(envExampleText) : new Map();

const readonlySqlText = readText(READONLY_SQL);
const readonlySql = readonlySqlText != null ? parseReadonlySql(readonlySqlText) : null;

const backendEnv = composeServices.get('backend') ?? new Map();

console.log('============================================================');
console.log('环境变量 / 配置一致性校验');
console.log(`项目根目录: ${ROOT}`);
console.log(`application.yml: ${APP_YML}`);
console.log(`compose 文件: ${parsedComposeFiles.join(', ') || '(未找到)'}`);
console.log(`.env.example: ${ENV_EXAMPLE}（存在: ${envExampleText != null}）`);
console.log(`strict 模式: ${STRICT ? '开启（ERROR 退出码非零）' : '关闭'}`);
console.log('============================================================');

// ---------------------------------------------------------------------------
// A. application.yml 占位符清单
// ---------------------------------------------------------------------------
console.log('\n[A] application.yml 引用的环境变量清单');
for (const [name, entry] of [...appVars.entries()].sort()) {
  const def = entry.hasDefault ? `默认值 ${mask(entry.default)}` : '无默认值';
  const nested = entry.nested ? '（嵌套占位符）' : '';
  push('INFO', `application.yml:${entry.lines[0]} 引用 ${name}，${def}${nested}`);
  console.log(`  - ${name.padEnd(36)} ${def}${nested}`);
}

// ---------------------------------------------------------------------------
// B. compose -> backend 变量映射核对（以 application.yml 实际 ${VAR} 名称为准）
// ---------------------------------------------------------------------------
console.log('\n[B] compose 向 backend 服务注入的变量与 application.yml 映射核对');
const appVarNames = new Set(appVars.keys());

for (const [name, entry] of [...appVars.entries()].sort()) {
  if (backendEnv.has(name)) {
    const cmp = backendEnv.get(name);
    push('OK', `compose backend:${cmp.line} 注入 ${name}，与 application.yml:${entry.lines[0]} 对齐`);
    console.log(`  [OK]   ${name} -> compose backend:${cmp.line}`);
  } else if (entry.hasDefault) {
    const level = isSecretVar(name) ? 'WARN' : 'INFO';
    push(level, `application.yml:${entry.lines[0]} 引用 ${name}，但 compose 未向 backend 注入；回退应用侧默认值（${mask(entry.default)}）`);
    console.log(`  [${level === 'WARN' ? 'WARN' : 'INFO'}] ${name} 未由 compose 注入，依赖应用默认值`);
  } else {
    push('ERROR', `application.yml:${entry.lines[0]} 引用 ${name}，compose 未向 backend 注入且应用侧无默认值兜底，部署后将取不到配置`);
    console.log(`  [ERROR] ${name} 未注入且无默认值兜底`);
  }
}

// compose 注入了但应用未引用的变量（基础设施类除外）
for (const [key, entry] of [...backendEnv.entries()].sort()) {
  if (appVarNames.has(key) || INFRA_ENV_KEYS.has(key)) continue;
  push('INFO', `compose backend:${entry.line} 注入 ${key}，但 application.yml 未引用（确认是否为遗留配置）`);
  console.log(`  [INFO] ${key} 由 compose 注入但应用未引用`);
}

// ---------------------------------------------------------------------------
// C. .env.example 覆盖核对
// ---------------------------------------------------------------------------
console.log('\n[C] .env.example 对关键变量的覆盖核对');
const coveredByExample = new Set(envExampleVars.keys());
const unionVars = new Set([...appVars.keys(), ...composeReferenced.keys()]);

for (const name of [...unionVars].sort()) {
  const appEntry = appVars.get(name);
  const cmpEntry = composeReferenced.get(name);
  const hasAppDefault = appEntry?.hasDefault === true;
  const hasComposeDefault = cmpEntry?.default !== undefined;
  const hasAnyDefault = hasAppDefault || hasComposeDefault;

  // 该应用变量是否由 compose 注入，以及注入值引用的源变量名（如 DB_PASSWORD <- MYSQL_PASSWORD）
  const backendEntry = backendEnv.get(name);
  const composeSourceVar = backendEntry?.placeholders[0]?.name ?? null;
  const coveredViaCompose = composeSourceVar != null && coveredByExample.has(composeSourceVar);

  if (coveredByExample.has(name)) {
    push('OK', `.env.example:${envExampleVars.get(name)} 列出 ${name}`);
    console.log(`  [OK]   ${name} 已在 .env.example`);
  } else if (coveredViaCompose) {
    push('OK', `compose 以 ${composeSourceVar} 注入 ${name}，源变量 ${composeSourceVar} 已在 .env.example:${envExampleVars.get(composeSourceVar)}`);
    console.log(`  [OK]   ${name} 经 ${composeSourceVar} 注入，已被 .env.example 覆盖`);
  } else if (hasAnyDefault) {
    const level = isSecretVar(name) ? 'WARN' : 'INFO';
    push(level, `.env.example 未列出 ${name}；存在内置默认值（应用侧=${hasAppDefault}, compose侧=${hasComposeDefault}），生产建议在 .env.example 补充说明`);
    console.log(`  [${level === 'WARN' ? 'WARN' : 'INFO'}] ${name} 未在 .env.example，使用内置默认值`);
  } else {
    push('ERROR', `.env.example 未列出 ${name}，且应用侧 / compose 侧均无默认值兜底，新部署将缺失该配置`);
    console.log(`  [ERROR] ${name} 未列出且无默认值`);
  }
}

// ---------------------------------------------------------------------------
// D. 凭证一致性核对（只读账号 / 主库账号 / Redis）
// ---------------------------------------------------------------------------
console.log('\n[D] MySQL / Redis 凭证一致性核对（密码值已脱敏，仅报一致/不一致）');

const mysqlEnv = composeServices.get('mysql') ?? new Map();
const redisEnv = composeServices.get('redis') ?? new Map();

// D1. 只读 SQL 账号：compose backend 默认密码 vs init SQL CREATE USER 密码
console.log('\n  [D1] Text-to-SQL 只读账号（SQL_READONLY_DB_PASSWORD）');
const readonlyCmp = backendEnv.get('SQL_READONLY_DB_PASSWORD');
const readonlyResolved = resolveComposeDefault(readonlyCmp, composeReferenced);
if (readonlySql == null) {
  push('WARN', `未找到只读账号 init SQL：${READONLY_SQL}，跳过只读账号密码对齐核对`);
  console.log('  [WARN] 未找到 init SQL，跳过核对');
} else if (readonlyCmp == null) {
  push('WARN', 'compose backend 未配置 SQL_READONLY_DB_PASSWORD，跳过只读账号密码对齐核对');
  console.log('  [WARN] compose 未配置只读密码，跳过核对');
} else {
  const cmpPwd = readonlyResolved.default;
  const sqlPwd = readonlySql.password;
  const match = cmpPwd === sqlPwd;
  const msg = `compose backend:${readonlyCmp.line} 注入的只读账号默认密码 与 init SQL ${READONLY_SQL}:${readonlySql.line} CREATE USER 密码`;
  if (match) {
    push('OK', `${msg} 一致（compose=${mask(cmpPwd)}, SQL=${mask(sqlPwd)}）`);
    console.log(`  [OK]   只读账号密码一致（compose ${mask(cmpPwd)} / SQL ${mask(sqlPwd)}）`);
  } else {
    push('ERROR', `${msg} 不一致！新容器开箱即连不上 MySQL（compose=${mask(cmpPwd)}, SQL=${mask(sqlPwd)}）`);
    console.log(`  [ERROR] 只读账号密码不一致！compose=${mask(cmpPwd)} SQL=${mask(sqlPwd)}`);
  }
  // 只读账号用户名也顺带核对
  const readonlyUserCmp = backendEnv.get('SQL_READONLY_DB_USERNAME');
  if (readonlyUserCmp) {
    const ru = resolveComposeDefault(readonlyUserCmp, composeReferenced);
    const userMatch = (ru.default ?? readonlyUserCmp.rawValue) === readonlySql.username;
    if (userMatch) {
      push('OK', `只读账号用户名一致（compose backend:${readonlyUserCmp.line} = SQL:${readonlySql.line}，均为 ${readonlySql.username}）`);
      console.log(`  [OK]   只读账号用户名一致：${readonlySql.username}`);
    } else {
      push('ERROR', `只读账号用户名不一致：compose=${readonlyUserCmp.rawValue}，SQL=${readonlySql.username}`);
      console.log(`  [ERROR] 只读账号用户名不一致：compose=${readonlyUserCmp.rawValue} SQL=${readonlySql.username}`);
    }
  }
}

// D2. 主库账号：MySQL 服务 MYSQL_USER/MYSQL_PASSWORD 默认 vs 后端 DB_USERNAME/DB_PASSWORD 默认
console.log('\n  [D2] 主库账号（MYSQL_USER/MYSQL_PASSWORD vs DB_USERNAME/DB_PASSWORD）');
const mysqlUserCmp = resolveComposeDefault(mysqlEnv.get('MYSQL_USER'), composeReferenced);
const mysqlPwdCmp = resolveComposeDefault(mysqlEnv.get('MYSQL_PASSWORD'), composeReferenced);
const dbUserCmp = resolveComposeDefault(backendEnv.get('DB_USERNAME'), composeReferenced);
const dbPwdCmp = resolveComposeDefault(backendEnv.get('DB_PASSWORD'), composeReferenced);
const appDbUser = appVars.get('DB_USERNAME');
const appDbPwd = appVars.get('DB_PASSWORD');

function comparePair(label, cmpA, lineA, cmpB, lineB, appDefault) {
  const a = cmpA === undefined ? null : cmpA;
  const b = cmpB === undefined ? null : cmpB;
  const match = a === b;
  if (match) {
    const msg = `${label} 一致（compose 侧 ${mask(a)}，应用默认 ${mask(appDefault ?? null)}）`;
    push('OK', msg);
    console.log(`  [OK]   ${label}一致`);
  } else {
    push('ERROR', `${label} 不一致！lineA=${lineA}, lineB=${lineB}（composeA=${mask(a)}, composeB=${mask(b)}）`);
    console.log(`  [ERROR] ${label}不一致！lineA=${lineA} lineB=${lineB}`);
  }
  return match;
}

// 用户名：MySQL 服务定义 vs 后端 DB_USERNAME
comparePair('主库用户名（MYSQL_USER vs DB_USERNAME）', mysqlUserCmp.default, mysqlEnv.get('MYSQL_USER')?.line, dbUserCmp.default, backendEnv.get('DB_USERNAME')?.line, appDbUser?.default);
// 密码：MySQL 服务定义 vs 后端 DB_PASSWORD
comparePair('主库密码（MYSQL_PASSWORD vs DB_PASSWORD）', mysqlPwdCmp.default, mysqlEnv.get('MYSQL_PASSWORD')?.line, dbPwdCmp.default, backendEnv.get('DB_PASSWORD')?.line, appDbPwd?.default);
// 后端默认值与 compose 解析值对齐情况
if (appDbPwd && appDbPwd.hasDefault) {
  const appMatch = appDbPwd.default === (dbPwdCmp.default ?? appDbPwd.default);
  if (appMatch) {
    push('OK', '后端 DB_PASSWORD 应用默认值与 compose 注入值对齐');
  } else {
    push('WARN', '后端 DB_PASSWORD 应用默认值与 compose 注入值不一致，依赖 .env 覆盖时注意两端同步');
  }
}

// D3. Redis 密码：redis 服务 vs 后端 REDIS_PASSWORD
console.log('\n  [D3] Redis 密码（REDIS_PASSWORD）');
const redisSvcCmp = resolveComposeDefault(redisEnv.get('REDIS_PASSWORD'), composeReferenced);
// redis 服务的密码在 command 行（requirepass / healthcheck），单独扫描
let redisSvcPwdFromCommand;
const redisLines = (readText(COMPOSE_FILES[0]) ?? '').split(/\r?\n/);
redisLines.forEach((line, i) => {
  if (/--requirepass/.test(line) || /redis-cli -a/.test(line)) {
    const m = line.match(COMPOSE_MATCH_RE);
    if (m) redisSvcPwdFromCommand = { name: m[1], default: m[2], line: i + 1 };
  }
});
const redisBackendCmp = resolveComposeDefault(backendEnv.get('REDIS_PASSWORD'), composeReferenced);
const appRedisPwd = appVars.get('REDIS_PASSWORD');

const redisSvcPwd = redisSvcPwdFromCommand?.default ?? redisSvcCmp.default;
const redisBackendPwd = redisBackendCmp.default;
if (redisSvcPwd !== undefined && redisBackendPwd !== undefined) {
  if (redisSvcPwd === redisBackendPwd) {
    push('OK', `Redis 密码在 redis 服务（compose 行 ${redisSvcPwdFromCommand?.line}）与 backend（compose 行 ${backendEnv.get('REDIS_PASSWORD')?.line}）之间一致`);
    console.log('  [OK]   Redis 密码服务侧与 backend 侧一致');
  } else {
    push('ERROR', `Redis 密码不一致：redis 服务=${mask(redisSvcPwd)}，backend=${mask(redisBackendPwd)}，后端将无法认证 Redis`);
    console.log('  [ERROR] Redis 密码服务侧与 backend 侧不一致');
  }
} else {
  push('WARN', 'Redis 密码默认值解析不完整，跳过服务侧/后端侧对齐核对');
  console.log('  [WARN] Redis 密码解析不完整，跳过核对');
}
if (appRedisPwd?.hasDefault && appRedisPwd.default !== undefined) {
  if (appRedisPwd.default === (redisBackendPwd ?? appRedisPwd.default)) {
    push('OK', '后端 REDIS_PASSWORD 应用默认值与 compose 注入值对齐');
  } else {
    push('WARN', '后端 REDIS_PASSWORD 应用默认值与 compose 注入值不一致，注意两端同步');
  }
}

// ---------------------------------------------------------------------------
// E. 公开硬编码弱密钥 / 弱密码残留扫描
// ---------------------------------------------------------------------------
console.log('\n[E] 公开硬编码弱密钥 / 弱密码残留扫描');

function scanWeakSecrets(source, map) {
  for (const [name, entry] of map) {
    const def = entry.default;
    if (def === undefined || def === null || def === '') continue;
    if (!isSecretVar(name)) continue;
    if (/\$\{/.test(def)) continue; // 嵌套占位符（如 ${RERANK_API_KEY:${EMBEDDING_API_KEY:}}），非真实字面量
    if (isNonSensitiveValue(def)) continue; // 布尔开关 / 纯整数参数，非密钥
    const weak = WEAK_VALUE_RE.test(def);
    const where = `${source}:${entry.lines ? entry.lines[0] : entry.line}`;
    if (weak) {
      push('WARN', `[E] ${where} ${name} 使用明显弱密码默认值（${mask(def)}），生产必须替换为强随机值`);
      console.log(`  [WARN] ${where} ${name} 弱密码默认值`);
    } else {
      push('WARN', `[E] ${where} ${name} 存在随仓库公开的开发默认密钥（${mask(def)}）；生产环境必须通过 .env / 密钥管理服务注入强随机值，不得沿用内置值`);
      console.log(`  [WARN] ${where} ${name} 内置开发默认密钥，生产必须覆盖`);
    }
  }
}

scanWeakSecrets(APP_YML, appVars);
scanWeakSecrets('docker-compose', composeReferenced);

// 全量扫描明显弱密码字面量（123456 等）出现在任何配置默认值中
const weakLiteralRe = /123456|admin123/i;
for (const [rel, text] of [[APP_YML, appText], ...parsedComposeFiles.map((f) => [f, readText(f)])]) {
  if (text == null) continue;
  text.split(/\r?\n/).forEach((line, i) => {
    if (weakLiteralRe.test(line)) {
      push('WARN', `[E] ${rel}:${i + 1} 出现疑似弱密码字面量，请确认是否为公开弱口令`);
      console.log(`  [WARN] ${rel}:${i + 1} 疑似弱密码字面量`);
    }
  });
}

// ---------------------------------------------------------------------------
// 汇总
// ---------------------------------------------------------------------------
console.log('\n============================================================');
const counts = { ERROR: findings.ERROR.length, WARN: findings.WARN.length, INFO: findings.INFO.length, OK: findings.OK.length };
console.log(`汇总: ERROR=${counts.ERROR}  WARN=${counts.WARN}  INFO=${counts.INFO}  OK=${counts.OK}`);
console.log('============================================================');

if (counts.ERROR > 0) {
  console.log('\nERROR 明细：');
  findings.ERROR.forEach((m, i) => console.log(`  ${i + 1}. ${m}`));
}
if (counts.WARN > 0) {
  console.log('\nWARN 明细：');
  findings.WARN.forEach((m, i) => console.log(`  ${i + 1}. ${m}`));
}

if (STRICT && counts.ERROR > 0) {
  console.error(`\n校验未通过：存在 ${counts.ERROR} 个 ERROR（strict 模式退出码 1）`);
  process.exit(1);
}
if (counts.ERROR > 0) {
  console.error(`\n校验发现 ${counts.ERROR} 个 ERROR（非 strict 模式，退出码 0；CI 请使用 --strict 卡口）`);
}
process.exit(0);
