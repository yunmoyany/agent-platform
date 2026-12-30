package com.agent.platform.tool;

import com.agent.platform.common.BusinessException;
import com.agent.platform.security.SecurityUtils;
import com.agent.platform.service.sandbox.SandboxExecutionService;
import com.agent.platform.service.sandbox.SandboxRunResult;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/**
 * Agent-facing built-in tool wrapping {@link SandboxExecutionService}.
 *
 * <p>Tenant identity is resolved exclusively from {@link ToolContextHolder} (bound by
 * {@link ObservableToolCallback} from the authenticated turn context) or {@link SecurityUtils}
 * — never from model-supplied tool arguments, so a prompt-injection payload cannot run code as another user.</p>
 */
@Component
public class SandboxAgentTools {

    private static final int MAX_RETURNED_TEXT_CHARS = 32_000;

    private final SandboxExecutionService sandboxService;

    public SandboxAgentTools(SandboxExecutionService sandboxService) {
        this.sandboxService = sandboxService;
    }

    @Tool(description = "在 Docker 隔离沙箱中执行 Python 代码并返回标准输出与错误信息（适合精确数学计算、算法验证、数据格式处理；容器无外网且默认由管理员安全开关控制）。仅输出 print 打印的内容作为结果。")
    public String executeSandboxPython(
            @ToolParam(description = "完整可独立运行的 Python 代码，结果通过 print 输出") String code,
            @ToolParam(description = "可选超时秒数，省略或小于等于 0 时使用服务端默认值", required = false) Integer timeoutSeconds) {
        Long userId = resolveUserId();
        if (userId == null) {
            return "代码沙箱执行失败：无法确认当前登录用户身份，请重新登录后重试。";
        }

        SandboxRunResult r;
        try {
            r = sandboxService.runCode(userId, "python", code, timeoutSeconds);
        } catch (BusinessException be) {
            Integer codeNum = be.getErrorCode() != null ? be.getErrorCode().getCode() : 400;
            return "代码沙箱请求被拒绝（错误码 " + codeNum + "）：" + safeMsg(be.getMessage(), "参数或限流约束不满足")
                    + "。请调整请求后重试，不要高频重复调用。";
        } catch (Exception e) {
            // Never surface internal paths, JDBC URLs or stack details to the LLM / user.
            return "代码沙箱执行异常（内部原因已记录服务端日志），请稍后重试或改用其他方式解答。";
        }

        StringBuilder sb = new StringBuilder();
        sb.append("执行状态: ").append(r.status())
                .append(" | 成功: ").append(r.success())
                .append(" | exitCode: ").append(r.exitCode())
                .append(" | 耗时: ").append(r.durationMs()).append("ms\n");

        switch (r.status()) {
            case "COMPLETED" -> sb.append("代码已在隔离容器内成功执行完成。\n");
            case "FAILED" -> sb.append("代码在容器内抛出异常或非零退出。请阅读下方 stderr 定位错误后修正代码再试。\n");
            case "TIMEOUT" -> sb.append("代码执行超时已被强制终止，沙箱容器已清理。请优化算法或减少循环规模。\n");
            case "DISABLED" -> sb.append("提示：代码沙箱当前处于安全关闭状态，未执行任何代码。请改用纯推理回答，或告知用户联系管理员开启 app.sandbox.enabled。\n");
            case "DOCKER_UNAVAILABLE" -> sb.append("提示：当前运行环境的 Docker 沙箱不可用，未执行任何代码。请基于推理直接回答或告知用户稍后检查 Docker 服务。\n");
            default -> sb.append("执行结束。\n");
        }

        if (r.message() != null && !r.message().isBlank()) {
            sb.append("说明: ").append(r.message()).append('\n');
        }
        sb.append("标准输出(stdout)").append(r.stdoutTruncated() ? "（已截断，仅保留前段）" : "").append(":\n");
        sb.append(r.stdout() == null || r.stdout().isEmpty() ? "<空>\n" : r.stdout()).append('\n');
        sb.append("标准错误(stderr)").append(r.stderrTruncated() ? "（已截断，仅保留前段）" : "").append(":\n");
        sb.append(r.stderr() == null || r.stderr().isEmpty() ? "<空>\n" : r.stderr());

        String out = sb.toString();
        return out.length() <= MAX_RETURNED_TEXT_CHARS
                ? out : out.substring(0, MAX_RETURNED_TEXT_CHARS) + "\n...[结果过长已截断]";
    }

    private Long resolveUserId() {
        Long uid = ToolContextHolder.currentUserId();
        if (uid != null) return uid;
        try {
            return SecurityUtils.currentUserId();
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String safeMsg(String msg, String fallback) {
        if (msg == null || msg.isBlank()) return fallback;
        String singleLine = msg.replace('\r', ' ').replace('\n', ' ').trim();
        return singleLine.length() <= 200 ? singleLine : singleLine.substring(0, 200);
    }
}
