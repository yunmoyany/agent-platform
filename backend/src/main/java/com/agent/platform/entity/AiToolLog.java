package com.agent.platform.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("ai_tool_log")
public class AiToolLog {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long userId;
    private Long sessionId;
    private Long messageId;
    private String traceId;
    private String toolName;
    private String toolSource;
    /** Tool call input; credential patterns are masked and the content is truncated before persistence. */
    private String toolParams;
    /** Tool call output; credential patterns are masked and the content is truncated before persistence. */
    private String toolResult;
    private String status;
    /** Sanitized error summary; internal JDBC/IP/path literals are scrubbed before persistence. */
    private String errorMessage;
    private Long costTimeMs;
    private LocalDateTime createdTime;
}
