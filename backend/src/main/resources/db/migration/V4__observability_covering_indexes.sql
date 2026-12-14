-- =====================================================================
-- Agent Platform v2.8 Migration: Observability Covering Composite Indexes
-- Eliminates LONGTEXT row reads for dashboard KPI stats & accelerates
-- traceId-based message_id backfills.
-- =====================================================================

-- 1. Covering index for ToolLogService.stats() KPI + topTools push-down aggregation
CREATE INDEX idx_tool_log_user_stats
    ON ai_tool_log (user_id, status, cost_time_ms, tool_name);

-- 2. Composite index for ChatService -> ToolLogService.backfillMessageId()
CREATE INDEX idx_tool_log_backfill
    ON ai_tool_log (user_id, session_id, trace_id, message_id);

-- 3. Covering index for assistant token usage push-down aggregation (avoids LONGTEXT content reads)
CREATE INDEX idx_msg_user_role_tokens
    ON ai_message (user_id, role, prompt_tokens, completion_tokens);
