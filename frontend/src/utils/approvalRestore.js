/**
 * HITL 待审批卡片刷新恢复的纯逻辑（B-06）。
 *
 * 后端 `GET /approvals`（ApprovalController#listRecent）返回当前用户最近 50 条单据，
 * 含已决策；前端在此按 `sessionId` + `PENDING` 过滤，并把单据匹配回助手消息。
 * 后端实体无 callId 持久化，匹配以 toolName 为准；匹配不到则挂到最近一条助手消息。
 */

/**
 * 筛出指定会话仍处于 PENDING 的审批单据。
 * @param {Array<object> | null | undefined} approvals 后端原始单据列表
 * @param {number | string} sessionId 目标会话 ID
 * @returns {Array<object>}
 */
export function filterSessionPending(approvals, sessionId) {
  if (!Array.isArray(approvals)) return []
  return approvals.filter(
    (a) => a && a.status === 'PENDING' && a.sessionId === sessionId
  )
}

/**
 * 把待审批单据匹配到消息列表中的助手消息。
 * @param {Array<object>} approvals 已按会话过滤的 PENDING 单据
 * @param {Array<object>} messages 当前会话消息列表（含 user / assistant）
 * @returns {Array<{ card: object, target: object }>}
 * 无助手消息时不产出卡片（避免在界面上伪造无法落库的可点击按钮）。
 */
export function matchApprovalCards(approvals, messages) {
  const assistantMsgs = messages.filter((m) => m.role === 'assistant')
  const result = []
  for (const apr of approvals) {
    const card = {
      approvalId: apr.id,
      callId: null,
      toolName: apr.toolName,
      source: apr.toolSource || 'BUILTIN',
      params: apr.toolParams || '{}',
      status: 'PENDING',
      submitting: false,
    }
    const idx = assistantMsgs.findIndex((m) =>
      (m.toolCalls || []).some((t) => t.toolName === apr.toolName)
    )
    const target = idx >= 0 ? assistantMsgs[idx] : assistantMsgs[assistantMsgs.length - 1]
    if (!target) continue
    result.push({ card, target })
  }
  return result
}
