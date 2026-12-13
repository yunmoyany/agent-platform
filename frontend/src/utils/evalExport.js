/**
 * Pure utility helpers for RAG Benchmark KB selection and answer-only corpus export.
 */

export function resolveSeedKbId(selectedKbId, kbs) {
  if (!Array.isArray(kbs) || kbs.length === 0) return null
  if (selectedKbId != null && kbs.some((k) => k.id === selectedKbId)) {
    return selectedKbId
  }
  return null
}

/**
 * Builds an answer-only Markdown corpus from saved eval cases.
 * Rules:
 *   - Never includes `query` text (prevents query-leakage inflation)
 *   - Returns `ready: false` if cases is empty OR any case lacks a non-blank `referenceAnswer`
 */
export function buildBenchmarkCorpus(cases) {
  if (!Array.isArray(cases) || cases.length === 0) {
    return { ready: false, content: '', missingCount: 0 }
  }
  const answers = []
  let missingCount = 0
  for (const c of cases) {
    const ans = typeof c?.referenceAnswer === 'string' ? c.referenceAnswer.trim() : ''
    if (!ans) {
      missingCount++
    } else {
      answers.push(ans)
    }
  }
  if (missingCount > 0) {
    return { ready: false, content: '', missingCount }
  }
  return {
    ready: true,
    content: answers.join('\n\n') + '\n',
    missingCount: 0,
  }
}
