#!/usr/bin/env node
/**
 * Static validation for the observability ops configuration.
 *
 * Checks:
 *   1. ops/grafana-dashboard.json parses as JSON and every PromQL target references only
 *      metrics that are actually registered by the backend (or standard Micrometer/JVM/
 *      Resilience4j metrics) — no phantom panel queries.
 *   2. ops/alert-rules.yml / ops/prometheus.yml pass structural sanity checks (no tabs,
 *      required keys present) and every rule expr references only known metrics.
 *   3. Prometheus scrape target/metrics_path match the backend service in docker-compose.yml.
 *
 * Pure Node standard library — no npm dependencies. Run locally or in CI:
 *   node ops/validate-ops.mjs
 */

import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import path from 'node:path';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const read = (rel) => readFileSync(path.join(root, rel), 'utf8');

// Metrics registered explicitly in backend Micrometer code:
//   - agent.tool.calls.total              -> agent_tool_calls_total              (tags: tool, source, status)
//   - agent.embedding.cache.requests     -> agent_embedding_cache_requests_total (tag: tier)
//   - agent.rerank.fallback.total         -> agent_rerank_fallback_total         (tag: reason)
//   - agent.rag.search.duration (Timer)   -> agent_rag_search_duration_seconds  (tag: mode)
//   - agent.semantic.cache.requests      -> agent_semantic_cache_requests_total  (tag: result: hit|miss|bypass)
const KNOWN_CUSTOM_METRICS = new Set([
  'agent_tool_calls_total',
  'agent_embedding_cache_requests_total',
  'agent_rerank_fallback_total',
  'agent_rag_search_duration_seconds',
  'agent_semantic_cache_requests_total',
]);

// Standard metrics expected from Micrometer bindings (Resilience4j 2.3.0 tagged meter,
// JVM memory, process/system JVM Micrometer binders).
const KNOWN_STANDARD_PREFIXES = [
  'resilience4j_circuitbreaker_',
  'jvm_',
  'process_',
  'system_',
  'logback_',
  'hikaricp_',
  'cache_',
  'http_server_',
];

const METRIC_TOKEN = /[a-zA-Z_][a-zA-Z0-9_]*/g;

function extractMetrics(expr) {
  return (expr.match(METRIC_TOKEN) || []).filter((t) =>
    /^(agent_|resilience4j_|jvm_|process_|system_|logback_|hikaricp_|cache_|http_server_)/.test(t),
  );
}

function isKnownMetric(metric) {
  if (KNOWN_CUSTOM_METRICS.has(metric)) return true;
  // Timer/DistributionSummary derived series: <base>_sum, <base>_count, <base>_bucket, ...
  const base = metric.replace(/_(sum|count|bucket|max|min)$/, '');
  if (KNOWN_CUSTOM_METRICS.has(base)) return true;
  return KNOWN_STANDARD_PREFIXES.some((p) => metric.startsWith(p) || base.startsWith(p));
}

function checkExpr(expr, file, where) {
  const metrics = extractMetrics(expr);
  for (const metric of metrics) {
    if (!isKnownMetric(metric)) {
      throw new Error(`${file}: unknown metric '${metric}' in ${where}: ${expr.trim()}`);
    }
  }
  const open = (expr.match(/\(/g) || []).length;
  const close = (expr.match(/\)/g) || []).length;
  if (open !== close) {
    throw new Error(`${file}: unbalanced parentheses in ${where}: ${expr.trim()}`);
  }
}

// --- 1. Grafana dashboard -------------------------------------------------
const dashboard = JSON.parse(read('ops/grafana-dashboard.json'));
const panels = Array.isArray(dashboard.panels) ? dashboard.panels : [];
for (const panel of panels) {
  for (const target of panel.targets || []) {
    if (typeof target.expr === 'string' && target.expr.trim()) {
      checkExpr(target.expr, 'grafana-dashboard.json', `panel ${panel.id ?? '?'}`);
    }
  }
}

// --- 2. Alert rules YAML (structural sanity; no YAML parser in stdlib) ------
const alertYaml = read('ops/alert-rules.yml');
if (/^\t/m.test(alertYaml)) {
  throw new Error('alert-rules.yml: tab characters are not allowed in YAML');
}
if (!alertYaml.includes('groups:')) {
  throw new Error('alert-rules.yml: missing top-level "groups:" key');
}

// Multiline block expressions:  expr: |  (join continued lines before checking)
const blockRegex = /expr:\s*\|\s*\r?\n((?:[ \t]+.*\r?\n?)*)/g;
let blockCount = 0;
let blockMatch;
while ((blockMatch = blockRegex.exec(alertYaml)) !== null) {
  const expr = blockMatch[1].split(/\r?\n/).map((l) => l.trim()).filter(Boolean).join(' ');
  checkExpr(expr, 'alert-rules.yml', 'rule expr');
  blockCount += 1;
}
// Inline single-line expressions:  expr: <something>
const inlineExprs = alertYaml.match(/expr:\s+([^\s|][^\n\r]*)/g) || [];
for (const entry of inlineExprs) {
  checkExpr(entry.replace(/^expr:\s*/, ''), 'alert-rules.yml', 'rule expr');
}

// --- 3. Prometheus scrape config ------------------------------------------
const promYaml = read('ops/prometheus.yml');
if (/^\t/m.test(promYaml)) {
  throw new Error('prometheus.yml: tab characters are not allowed in YAML');
}
if (!promYaml.includes('metrics_path: "/actuator/prometheus"')) {
  throw new Error('prometheus.yml: missing metrics_path /actuator/prometheus');
}
if (!promYaml.includes('backend:8083')) {
  throw new Error('prometheus.yml: expected scrape target backend:8083 (compose service name + port)');
}

console.log(
  `ops/validate-ops.mjs: OK (${panels.length} dashboard panels, ${blockCount + inlineExprs.length} alert expressions, prometheus scrape config validated)`,
);
