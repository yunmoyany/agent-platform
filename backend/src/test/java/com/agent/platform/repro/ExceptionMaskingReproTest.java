package com.agent.platform.repro;

import com.agent.platform.common.GlobalExceptionHandler;
import com.agent.platform.common.Result;
import jakarta.validation.ConstraintViolationException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.http.ResponseEntity;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 对抗性回归测试：全局异常处理（GlobalExceptionHandler）对外脱敏契约。
 *
 * <p>对应审计报告：security-data.md B14（IllegalArgumentException / ConstraintViolationException
 * 直接把内部 SQL 表名、列名、schema 名、内网 URL/主机名片段拼进响应 message 返回客户端）。</p>
 *
 * <p>黑盒观测点：直接调用公开 handler 方法，检查返回 ResponseEntity 的 body.message。
 * 正确行为：4xx 链路对外只回传通用、不含内部结构信息的提示；内部细节只允许写服务端日志。
 * 修复者可以选择固定文案或按错误类型白名单化，但响应体中不得出现下列内部标识。</p>
 */
@Timeout(value = 20)
class ExceptionMaskingReproTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    /**
     * B14：SQL 护栏抛出的 IllegalArgumentException 携带白名单表清单，
     * 响应 message 不得把 ai_session / ai_message 等内部表名泄露给客户端。
     */
    @Test
    @DisplayName("B14: SQL 护栏异常不得向客户端回传内部表名清单")
    void illegalArgMustNotLeakTableNames() {
        IllegalArgumentException ex = new IllegalArgumentException(
                "表 `sys_user` 不在允许的只读分析白名单内: [ai_session, ai_message, " +
                "ai_knowledge_base, ai_document, ai_tool_log, ai_agent, ai_eval_run, demo_city]");

        ResponseEntity<Result<Void>> resp = handler.handleIllegalArg(ex);

        assertEquals(400, resp.getStatusCode().value());
        String message = resp.getBody() == null ? "" : resp.getBody().getMessage();
        assertNotNull(message);
        for (String internalToken : new String[]{
                "ai_session", "ai_message", "ai_knowledge_base", "ai_document",
                "ai_tool_log", "ai_agent", "ai_eval_run", "demo_city", "sys_user"}) {
            assertFalse(message.contains(internalToken),
                    "响应 message 泄露内部标识 " + internalToken + ": " + message);
        }
    }

    /**
     * B14：携带内网主机/端口/库名的连接错误不得原样透传到客户端。
     */
    @Test
    @DisplayName("B14: 内部主机名/库名不得透传到响应 message")
    void illegalArgMustNotLeakInternalHostOrDb() {
        IllegalArgumentException ex = new IllegalArgumentException(
                "连接失败: jdbc:mysql://10.20.30.40:3306/agent_platform 不可达");

        ResponseEntity<Result<Void>> resp = handler.handleIllegalArg(ex);

        assertEquals(400, resp.getStatusCode().value());
        String message = resp.getBody() == null ? "" : resp.getBody().getMessage();
        assertFalse(message.contains("10.20.30.40"), "内网 IP 不得泄露: " + message);
        assertFalse(message.contains("agent_platform"), "内部库名不得泄露: " + message);
        assertFalse(message.contains("3306"), "内部端口不得泄露: " + message);
    }

    /**
     * B14：Bean 校验异常的原始消息（可能含内部字段路径）不得原样返回。
     */
    @Test
    @DisplayName("B14: 约束校验异常不得透传内部字段路径")
    void constraintViolationMustNotLeakFieldPath() {
        ConstraintViolationException ex = new ConstraintViolationException(
                "agent_platform.ai_session.user_id 不能为空", Set.of());

        ResponseEntity<Result<Void>> resp = handler.handleConstraint(ex);

        assertEquals(400, resp.getStatusCode().value());
        String message = resp.getBody() == null ? "" : resp.getBody().getMessage();
        assertFalse(message.contains("ai_session"), "内部表名不得泄露: " + message);
        assertFalse(message.contains("user_id"), "内部列名不得泄露: " + message);
        assertFalse(message.contains("agent_platform"), "内部 schema 名不得泄露: " + message);
    }
}
