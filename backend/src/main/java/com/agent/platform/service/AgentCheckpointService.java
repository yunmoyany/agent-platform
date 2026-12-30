package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.common.ErrorTextSanitizer;
import com.agent.platform.entity.AiAgentCheckpoint;
import com.agent.platform.entity.AiMessage;
import com.agent.platform.mapper.AgentCheckpointMapper;
import com.agent.platform.mapper.MessageMapper;
import com.agent.platform.tool.AgentTools;
import com.agent.platform.tool.ToolContextHolder;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Persisted Agent Checkpoint state machine for long-running HITL approvals.
 *
 * <p>Problem solved: an approval that takes hours (or spans a process / SSE thread
 * restart) cannot block the original ReAct thread. The checkpoint survives in the DB
 * so an approved read-only tool can be resumed later through a dedicated endpoint,
 * with a one-shot CAS claim guaranteeing the approved tool runs at most once.
 *
 * <p><b>Resumable tool whitelist</b>: only side-effect-free built-in read-only tools
 * may be checkpointed; write tools / MCP tools are never tracked (see
 * {@link #RESUMABLE_TOOLS}). On resume the tenant identity is bound to
 * {@link ToolContextHolder} for the duration of the tool call and cleared in a
 * {@code finally} block.
 */
@Slf4j
@Service
public class AgentCheckpointService {

    // ==================== State machine constants ====================

    public static final String STATE_WAITING_APPROVAL = "WAITING_APPROVAL";
    public static final String STATE_APPROVED_PENDING_RESUME = "APPROVED_PENDING_RESUME";
    public static final String STATE_REJECTED = "REJECTED";
    public static final String STATE_EXPIRED = "EXPIRED";
    public static final String STATE_RESUMING = "RESUMING";
    public static final String STATE_RESUMED = "RESUMED";
    public static final String STATE_RESUME_FAILED = "RESUME_FAILED";

    /** States still eligible for timeout sweep. */
    private static final Set<String> SWEEPABLE_STATES = Set.of(STATE_WAITING_APPROVAL, STATE_APPROVED_PENDING_RESUME);

    /**
     * Upper bound on how long a {@code RESUMING} claim may remain active before the holding
     * process is assumed dead. Comfortably above the worst-case single read-only tool call
     * (web/search/weather read timeouts are ~12s; SQL query timeout is 7s).
     *
     * <p>Stuck rows are CAS-failed to {@link #STATE_RESUME_FAILED} — they are <b>never</b>
     * reverted to {@code APPROVED_PENDING_RESUME}: the tool may have partially executed, and a
     * silent retry would break the at-most-once resume guarantee.</p>
     */
    private static final Duration RESUMING_STUCK_TIMEOUT = Duration.ofMinutes(10);

    /** Terminal message stamped on a stuck RESUMING claim when the sweep fails it. */
    private static final String RESUMING_STUCK_ERROR = "进程中断，恢复未完成；为防止重复执行，不自动重试";

    /**
     * Built-in read-only tools that may be checkpointed and safely resumed.
     * No DB writes, no state mutation, no secondary HITL loop.
     */
    private static final Set<String> RESUMABLE_TOOLS = Set.of(
            "executeReadOnlySql", "calculate", "queryCityInfo", "getWeather",
            "webSearch", "getCurrentTime", "inspectAnalyticsTables");

    private static final int MAX_PARAMS_CHARS = 2000;
    private static final int MAX_RESULT_CHARS = 4000;
    private static final int MAX_ERROR_CHARS = 500;
    private static final int DEFAULT_LIST_LIMIT = 20;
    private static final int MAX_LIST_LIMIT = 100;

    private final AgentCheckpointMapper checkpointMapper;
    private final AgentTools agentTools;
    private final HistoryService historyService;
    private final ObjectMapper objectMapper;

    /** Optional seam for resume-result duplicate detection; null in isolated tests. */
    private MessageMapper messageMapper;

    private final long defaultTtlHours;
    private final int sweepBatchSize;
    private final boolean enabled;

    public AgentCheckpointService(AgentCheckpointMapper checkpointMapper,
                                  AgentTools agentTools,
                                  @Autowired(required = false) HistoryService historyService,
                                  ObjectMapper objectMapper,
                                  @Value("${app.checkpoint.ttl-hours:24}") long defaultTtlHours,
                                  @Value("${app.checkpoint.sweep-batch-size:200}") int sweepBatchSize,
                                  @Value("${app.checkpoint.enabled:true}") boolean enabled) {
        this.checkpointMapper = checkpointMapper;
        this.agentTools = agentTools;
        this.historyService = historyService;
        this.objectMapper = objectMapper;
        this.defaultTtlHours = Math.max(1, defaultTtlHours);
        this.sweepBatchSize = Math.max(1, sweepBatchSize);
        this.enabled = enabled;
    }

    /**
     * Optional setter injection for the message mapper (idempotency pre-check before writing the
     * resumed result back to the session). Kept as a setter so the 7-arg constructor used by all
     * existing isolated tests stays unchanged; absent mappers simply disable the pre-check.
     */
    @Autowired(required = false)
    public void setMessageMapper(MessageMapper messageMapper) {
        this.messageMapper = messageMapper;
    }

    // ==================== Creation ====================

    /**
     * Create a checkpoint waiting for approval.
     *
     * @param ttl       how long the checkpoint stays resumable; null uses the configured default (24h)
     * @return the persisted checkpoint, or {@code null} when the tool is not in the resumable
     *         whitelist (caller may treat null as "not tracked")
     */
    public AiAgentCheckpoint createWaitingApproval(Long userId, Long sessionId, String approvalId,
                                                    String toolName, String paramsJson, Duration ttl) {
        if (userId == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "userId 不能为空");
        }
        if (toolName == null || !RESUMABLE_TOOLS.contains(toolName)) {
            return null;
        }
        if (approvalId != null && !approvalId.isBlank()) {
            AiAgentCheckpoint existing = findByApprovalId(approvalId);
            if (existing != null) {
                return existing; // idempotent: one checkpoint per approval
            }
        }

        String checkpointKey = "chk_" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
        LocalDateTime now = LocalDateTime.now();
        Duration effectiveTtl = ttl != null ? ttl : Duration.ofHours(defaultTtlHours);

        AiAgentCheckpoint row = new AiAgentCheckpoint();
        row.setCheckpointKey(checkpointKey);
        row.setUserId(userId);
        row.setSessionId(sessionId);
        row.setApprovalId(approvalId);
        row.setToolName(toolName);
        row.setParamsJson(truncate(paramsJson, MAX_PARAMS_CHARS));
        row.setState(STATE_WAITING_APPROVAL);
        row.setCreatedAt(now);
        row.setUpdatedAt(now);
        row.setExpireAt(now.plus(effectiveTtl));

        try {
            checkpointMapper.insert(row);
        } catch (DuplicateKeyException dup) {
            // Concurrent duplicate for the same approval: return the already-persisted row.
            if (approvalId != null && !approvalId.isBlank()) {
                AiAgentCheckpoint existing = findByApprovalId(approvalId);
                if (existing != null) {
                    return existing;
                }
            }
            throw dup;
        }
        log.info("Agent checkpoint created: key={}, approval={}, user={}, tool={}",
                checkpointKey, approvalId, userId, toolName);
        return row;
    }

    // ==================== Approval resolution hook ====================

    /**
     * Transition a {@code WAITING_APPROVAL} checkpoint after the HITL approval is resolved.
     * Idempotent: repeated Pub/Sub broadcasts or double clicks do not raise conflicts; illegal
     * transitions are logged and the current state returned instead of throwing.
     */
    public AiAgentCheckpoint onApprovalResolved(String approvalId, boolean approved, String note) {
        if (approvalId == null || approvalId.isBlank()) {
            return null;
        }
        AiAgentCheckpoint row = findByApprovalId(approvalId);
        if (row == null) {
            log.debug("Checkpoint for approval {} not found (not tracked or already cleaned)", approvalId);
            return null;
        }
        String target = approved ? STATE_APPROVED_PENDING_RESUME : STATE_REJECTED;
        if (target.equals(row.getState())) {
            return row; // idempotent replay
        }
        if (!STATE_WAITING_APPROVAL.equals(row.getState())) {
            log.warn("Checkpoint {} in state {} cannot transition to {} (approval={})",
                    row.getCheckpointKey(), row.getState(), target, approvalId);
            return row;
        }

        String cleanNote = note == null ? "" : note.trim();
        LocalDateTime now = LocalDateTime.now();
        int updated = checkpointMapper.update(null,
                Wrappers.<AiAgentCheckpoint>lambdaUpdate()
                        .eq(AiAgentCheckpoint::getId, row.getId())
                        .eq(AiAgentCheckpoint::getState, STATE_WAITING_APPROVAL)
                        .set(AiAgentCheckpoint::getState, target)
                        .set(AiAgentCheckpoint::getDecisionNote, cleanNote)
                        .set(AiAgentCheckpoint::getUpdatedAt, now));
        if (updated == 0) {
            // Lost a race with another node: re-read and return the current DB state.
            AiAgentCheckpoint fresh = findByApprovalId(approvalId);
            return fresh != null ? fresh : row;
        }
        row.setState(target);
        row.setDecisionNote(cleanNote);
        row.setUpdatedAt(now);
        return row;
    }

    // ==================== Timeout sweep ====================

    /**
     * CAS a still-WAITING_APPROVAL checkpoint to {@code EXPIRED} when its approval times out or is cancelled.
     * Never expires an {@code APPROVED_PENDING_RESUME} checkpoint: time-based TTL expiry of already-approved
     * checkpoints belongs exclusively to the scheduled {@link #sweepExpired()} scan past {@code expire_at}.
     */
    public void expireIfStale(String approvalId) {
        if (approvalId == null || approvalId.isBlank()) {
            return;
        }
        AiAgentCheckpoint row = findByApprovalId(approvalId);
        if (row == null || !STATE_WAITING_APPROVAL.equals(row.getState())) {
            return;
        }
        checkpointMapper.update(null,
                Wrappers.<AiAgentCheckpoint>lambdaUpdate()
                        .eq(AiAgentCheckpoint::getId, row.getId())
                        .eq(AiAgentCheckpoint::getState, STATE_WAITING_APPROVAL)
                        .set(AiAgentCheckpoint::getState, STATE_EXPIRED)
                        .set(AiAgentCheckpoint::getDecisionNote, "审批已超时或取消")
                        .set(AiAgentCheckpoint::getUpdatedAt, LocalDateTime.now()));
    }

    /**
     * Atomically consumes a checkpoint for execution by the already-suspended live ReAct thread.
     *
     * <p>Without this handoff, approving a resumable HITL tool would leave an
     * {@code APPROVED_PENDING_RESUME} checkpoint behind while the live thread also executes the tool,
     * allowing manual {@code resumeApproved} to run the same tool a second time.</p>
     *
     * <p>Linearizable vs {@link #onApprovalResolved}: our CAS accepts both {@code WAITING_APPROVAL}
     * and {@code APPROVED_PENDING_RESUME} and commits before the live thread returns; {@code onApprovalResolved}
     * only accepts {@code WAITING_APPROVAL}. Whichever order the two CAS statements commit, the row ends
     * in {@code RESUMED} and no subsequent {@code onApprovalResolved} or manual resume can move it again.</p>
     *
     * @return {@code true} if the live thread owns execution; {@code false} if the resume path already claimed it
     */
    public boolean claimLiveExecution(String approvalId) {
        if (approvalId == null || approvalId.isBlank()) {
            return true;
        }
        AiAgentCheckpoint row = findByApprovalId(approvalId);
        if (row == null) {
            return true; // Not a checkpointed tool: nothing to double-execute.
        }
        String state = row.getState();
        if (STATE_RESUMING.equals(state) || STATE_RESUMED.equals(state) || STATE_RESUME_FAILED.equals(state)) {
            return false; // Resume path already claimed/executed (or attempted) this approval.
        }
        if (STATE_WAITING_APPROVAL.equals(state) || STATE_APPROVED_PENDING_RESUME.equals(state)) {
            int claimed = checkpointMapper.update(null,
                    Wrappers.<AiAgentCheckpoint>lambdaUpdate()
                            .eq(AiAgentCheckpoint::getId, row.getId())
                            .in(AiAgentCheckpoint::getState, List.of(STATE_WAITING_APPROVAL, STATE_APPROVED_PENDING_RESUME))
                            .set(AiAgentCheckpoint::getState, STATE_RESUMED)
                            .set(AiAgentCheckpoint::getResultText, "已由在线会话同步执行（无需手动恢复）")
                            .set(AiAgentCheckpoint::getUpdatedAt, LocalDateTime.now()));
            if (claimed > 0) {
                return true;
            }
            AiAgentCheckpoint fresh = findByApprovalId(approvalId);
            if (fresh == null) {
                return true;
            }
            String nowState = fresh.getState();
            return !STATE_RESUMING.equals(nowState) && !STATE_RESUMED.equals(nowState) && !STATE_RESUME_FAILED.equals(nowState);
        }
        // EXPIRED / REJECTED checkpoints must not be executed by the live thread either.
        return false;
    }

    /**
     * Periodic sweep: batch-expire checkpoints past {@code expire_at} that are still waiting
     * or approved-pending. Bounded batch size prevents a full-table update.
     */
    @Scheduled(fixedDelayString = "${app.checkpoint.sweep-interval-ms:300000}")
    public void sweepExpired() {
        if (!enabled) {
            return;
        }
        try {
            LocalDateTime now = LocalDateTime.now();
            List<AiAgentCheckpoint> stale = checkpointMapper.selectList(
                    Wrappers.<AiAgentCheckpoint>lambdaQuery()
                            .in(AiAgentCheckpoint::getState, SWEEPABLE_STATES)
                            .lt(AiAgentCheckpoint::getExpireAt, now)
                            .last("LIMIT " + sweepBatchSize));
            for (AiAgentCheckpoint row : stale) {
                checkpointMapper.update(null,
                        Wrappers.<AiAgentCheckpoint>lambdaUpdate()
                                .eq(AiAgentCheckpoint::getId, row.getId())
                                .in(AiAgentCheckpoint::getState, SWEEPABLE_STATES)
                                .set(AiAgentCheckpoint::getState, STATE_EXPIRED)
                                .set(AiAgentCheckpoint::getDecisionNote, "审批或恢复已超时")
                                .set(AiAgentCheckpoint::getUpdatedAt, LocalDateTime.now()));
            }
            if (!stale.isEmpty()) {
                log.info("Checkpoint sweep expired {} checkpoint(s)", stale.size());
            }

            // Stuck RESUMING claim: the holding process crashed between the one-shot resume claim
            // and the RESUMED / RESUME_FAILED transition. CAS-fail to RESUME_FAILED only; do not
            // roll back to APPROVED_PENDING_RESUME (at-most-once).
            LocalDateTime stuckThreshold = now.minus(RESUMING_STUCK_TIMEOUT);
            List<AiAgentCheckpoint> stuckResuming = checkpointMapper.selectList(
                    Wrappers.<AiAgentCheckpoint>lambdaQuery()
                            .eq(AiAgentCheckpoint::getState, STATE_RESUMING)
                            .lt(AiAgentCheckpoint::getUpdatedAt, stuckThreshold)
                            .last("LIMIT " + sweepBatchSize));
            int stuckFailed = 0;
            for (AiAgentCheckpoint row : stuckResuming) {
                if (!STATE_RESUMING.equals(row.getState())) {
                    continue; // defensive: DB query already filters, keep this guard for stale mocks/rows
                }
                int updated = checkpointMapper.update(null,
                        Wrappers.<AiAgentCheckpoint>lambdaUpdate()
                                .eq(AiAgentCheckpoint::getId, row.getId())
                                .eq(AiAgentCheckpoint::getState, STATE_RESUMING)
                                .set(AiAgentCheckpoint::getState, STATE_RESUME_FAILED)
                                .set(AiAgentCheckpoint::getLastError, RESUMING_STUCK_ERROR)
                                .set(AiAgentCheckpoint::getUpdatedAt, now));
                if (updated > 0) {
                    stuckFailed++;
                }
            }
            if (stuckFailed > 0) {
                log.info("Checkpoint sweep marked {} stuck RESUMING checkpoint(s) as RESUME_FAILED", stuckFailed);
            }
        } catch (Exception e) {
            log.warn("Checkpoint sweep failed: {}", e.getMessage());
        }
    }

    // ==================== Resume (user-triggered) ====================

    /**
     * Resume an approved checkpoint for the current user. A one-shot CAS claim
     * ({@code APPROVED_PENDING_RESUME -> RESUMING}) guarantees the approved tool runs at most
     * once; a second concurrent resume hits the CAS miss and is rejected with CONFLICT.
     *
     * @return map with {@code state} and {@code result} (friendly summary / error message)
     */
    public Map<String, Object> resumeApproved(Long userId, String checkpointKey) {
        if (userId == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        if (checkpointKey == null || checkpointKey.isBlank()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "checkpointKey 不能为空");
        }

        AiAgentCheckpoint row = checkpointMapper.selectOne(
                Wrappers.<AiAgentCheckpoint>lambdaQuery()
                        .eq(AiAgentCheckpoint::getCheckpointKey, checkpointKey)
                        .eq(AiAgentCheckpoint::getUserId, userId));
        // Defense-in-depth ownership re-check after fetch (the DB wrapper already filters by
        // userId; do not trust the row alone).
        if (row == null || !userId.equals(row.getUserId())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "恢复任务不存在或无权访问");
        }
        // Pre-CAS whitelist gate: a non-resumable tool must never claim the RESUMING slot or
        // bind the tenant context, even if a rogue row somehow reached an approved state.
        if (!RESUMABLE_TOOLS.contains(row.getToolName())) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "不可恢复执行的工具: " + row.getToolName());
        }
        if (row.getExpireAt() != null && row.getExpireAt().isBefore(LocalDateTime.now())) {
            throw new BusinessException(ErrorCode.CONFLICT, "任务已过期，请重新发起");
        }
        if (!STATE_APPROVED_PENDING_RESUME.equals(row.getState())) {
            throw new BusinessException(ErrorCode.CONFLICT, "当前状态不允许恢复: " + row.getState());
        }

        // One-shot CAS claim: APPROVED_PENDING_RESUME -> RESUMING (0 rows = already claimed / changed).
        int claimed = checkpointMapper.update(null,
                Wrappers.<AiAgentCheckpoint>lambdaUpdate()
                        .eq(AiAgentCheckpoint::getId, row.getId())
                        .eq(AiAgentCheckpoint::getState, STATE_APPROVED_PENDING_RESUME)
                        .set(AiAgentCheckpoint::getState, STATE_RESUMING)
                        .set(AiAgentCheckpoint::getUpdatedAt, LocalDateTime.now()));
        if (claimed == 0) {
            throw new BusinessException(ErrorCode.CONFLICT, "该任务已被恢复或状态已变更，请勿重复操作");
        }

        String result;
        try {
            ToolContextHolder.bind(userId);
            result = invokeResumableTool(row.getToolName(), row.getParamsJson());
        } catch (Exception e) {
            log.warn("Checkpoint resume tool failed [key={}]: {}", row.getCheckpointKey(), e.getMessage(), e);
            String err = safeResumeError(e);
            checkpointMapper.update(null,
                    Wrappers.<AiAgentCheckpoint>lambdaUpdate()
                            .eq(AiAgentCheckpoint::getId, row.getId())
                            .eq(AiAgentCheckpoint::getState, STATE_RESUMING)
                            .set(AiAgentCheckpoint::getState, STATE_RESUME_FAILED)
                            .set(AiAgentCheckpoint::getLastError, err)
                            .set(AiAgentCheckpoint::getUpdatedAt, LocalDateTime.now()));
            return Map.of("state", STATE_RESUME_FAILED, "result", "工具恢复执行失败: " + err);
        } finally {
            ToolContextHolder.clear();
        }

        String summary = truncate(result == null ? "" : result, MAX_RESULT_CHARS);
        int resumed = checkpointMapper.update(null,
                Wrappers.<AiAgentCheckpoint>lambdaUpdate()
                        .eq(AiAgentCheckpoint::getId, row.getId())
                        .eq(AiAgentCheckpoint::getState, STATE_RESUMING)
                        .set(AiAgentCheckpoint::getState, STATE_RESUMED)
                        .set(AiAgentCheckpoint::getResultText, summary)
                        .set(AiAgentCheckpoint::getUpdatedAt, LocalDateTime.now()));
        // Only the request that won the RESUMED CAS may write the result back to the session.
        if (resumed > 0) {
            appendAssistantMessage(row, summary);
        }
        return Map.of("state", STATE_RESUMED, "result", summary);
    }

    // ==================== Queries ====================

    public List<AiAgentCheckpoint> listMine(Long userId, String state, Integer limit) {
        if (userId == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        int safeLimit = limit == null ? DEFAULT_LIST_LIMIT : Math.max(1, Math.min(MAX_LIST_LIMIT, limit));
        var query = Wrappers.<AiAgentCheckpoint>lambdaQuery()
                .eq(AiAgentCheckpoint::getUserId, userId)
                .orderByDesc(AiAgentCheckpoint::getId)
                .last("LIMIT " + safeLimit);
        if (state != null && !state.isBlank()) {
            query.eq(AiAgentCheckpoint::getState, state.trim());
        }
        return checkpointMapper.selectList(query);
    }

    public AiAgentCheckpoint getMine(Long userId, String checkpointKey) {
        if (userId == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        if (checkpointKey == null || checkpointKey.isBlank()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "checkpointKey 不能为空");
        }
        AiAgentCheckpoint row = checkpointMapper.selectOne(
                Wrappers.<AiAgentCheckpoint>lambdaQuery()
                        .eq(AiAgentCheckpoint::getCheckpointKey, checkpointKey)
                        .eq(AiAgentCheckpoint::getUserId, userId));
        // Defense-in-depth ownership re-check after fetch (the DB wrapper already filters by userId).
        if (row == null || !userId.equals(row.getUserId())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "恢复任务不存在或无权访问");
        }
        return row;
    }

    // ==================== internals ====================

    private AiAgentCheckpoint findByApprovalId(String approvalId) {
        return checkpointMapper.selectOne(
                Wrappers.<AiAgentCheckpoint>lambdaQuery()
                        .eq(AiAgentCheckpoint::getApprovalId, approvalId));
    }

    private String invokeResumableTool(String toolName, String paramsJson) {
        JsonNode params = parseParams(paramsJson);
        return switch (toolName) {
            case "executeReadOnlySql" -> agentTools.executeReadOnlySql(textArg(params, "sql"));
            case "calculate" -> agentTools.calculate(textArg(params, "expression"));
            case "queryCityInfo" -> agentTools.queryCityInfo(textArg(params, "cityName"));
            case "getWeather" -> agentTools.getWeather(textArg(params, "cityName"));
            case "webSearch" -> agentTools.webSearch(textArg(params, "query"));
            case "getCurrentTime" -> agentTools.getCurrentTime();
            case "inspectAnalyticsTables" -> agentTools.inspectAnalyticsTables();
            default -> throw new BusinessException(ErrorCode.BAD_REQUEST, "不可恢复执行的工具: " + toolName);
        };
    }

    private JsonNode parseParams(String paramsJson) {
        if (paramsJson == null || paramsJson.isBlank()) {
            return objectMapper.createObjectNode();
        }
        try {
            JsonNode node = objectMapper.readTree(paramsJson);
            return node == null || !node.isObject() ? objectMapper.createObjectNode() : node;
        } catch (Exception e) {
            log.debug("Checkpoint params JSON unreadable, treated as empty: {}", e.getMessage());
            return objectMapper.createObjectNode();
        }
    }

    private static String textArg(JsonNode params, String key) {
        JsonNode node = params.get(key);
        return node == null || node.isNull() ? "" : node.asText("");
    }

    private void appendAssistantMessage(AiAgentCheckpoint row, String summary) {
        if (historyService == null || row.getSessionId() == null) {
            return;
        }
        try {
            if (alreadyPersisted(row)) {
                return;
            }
            String marker = resumeMarker(row.getCheckpointKey());
            String content = "[恢复执行 " + row.getToolName() + " (checkpoint: " + row.getCheckpointKey()
                    + " " + marker + ")]\n" + truncate(summary, MAX_RESULT_CHARS);
            historyService.appendAssistantMessage(row.getUserId(), row.getSessionId(), content,
                    null, null, 0, 0, 0L);
        } catch (Exception e) {
            log.warn("Append resumed result to session {} failed: {}", row.getSessionId(), e.getMessage());
        }
    }

    /**
     * Idempotency pre-check: a session message already carrying this checkpoint's marker must not be
     * written again. The 24-hex suffix (after {@code chk_}) contains no LIKE wildcard, so the LIKE
     * match is safe. Query is scoped to {@code sessionId + userId + assistant}.
     */
    private boolean alreadyPersisted(AiAgentCheckpoint row) {
        if (messageMapper == null || row.getCheckpointKey() == null) {
            return false;
        }
        try {
            Long count = messageMapper.selectCount(
                    Wrappers.<AiMessage>lambdaQuery()
                            .eq(AiMessage::getSessionId, row.getSessionId())
                            .eq(AiMessage::getUserId, row.getUserId())
                            .eq(AiMessage::getRole, "assistant")
                            .like(AiMessage::getContent, resumeMarker(row.getCheckpointKey())));
            return count != null && count > 0;
        } catch (Exception e) {
            // Fail open: a read failure must not suppress the resumed result; the one-shot CAS still
            // guarantees the tool ran at most once, and a possible duplicate here is worse than a
            // missing result.
            log.warn("Resume-result message existence check failed: {}", e.getMessage());
            return false;
        }
    }

    /** Stable LIKE-safe marker embedded in the resumed-result session message. */
    private static String resumeMarker(String checkpointKey) {
        String suffix = checkpointKey.startsWith("chk_") ? checkpointKey.substring(4) : checkpointKey;
        return "cp-" + suffix;
    }

    private String safeResumeError(Exception e) {
        String raw = e instanceof BusinessException ? e.getMessage() : null;
        return truncate(ErrorTextSanitizer.scrubSensitive(raw, "工具内部执行异常（详情已记录服务端日志）"), MAX_ERROR_CHARS);
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    /** Exposed for tests / diagnostics: whitelist check. */
    public static boolean isResumableTool(String toolName) {
        return toolName != null && RESUMABLE_TOOLS.contains(toolName);
    }

    /** Diagnostic list of resumable tools (console / docs only). */
    public static Set<String> resumableTools() {
        return Set.copyOf(RESUMABLE_TOOLS);
    }
}
