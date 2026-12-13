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
    private String toolParams;
    private String toolResult;
    private String status;
    private String errorMessage;
    private Long costTimeMs;
    private LocalDateTime createdTime;
}
