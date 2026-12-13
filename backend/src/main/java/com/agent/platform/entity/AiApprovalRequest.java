package com.agent.platform.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("ai_approval_request")
public class AiApprovalRequest {
    @TableId(type = IdType.INPUT)
    private String id;
    private Long userId;
    private Long sessionId;
    private String traceId;
    private String toolName;
    private String toolSource;
    private String toolParams;
    private String status;
    private String decisionNote;
    private LocalDateTime createdTime;
    private LocalDateTime decidedTime;
}
