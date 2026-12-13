package com.agent.platform.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

@Data
public class ChatRequest {
    @NotBlank(message = "消息内容不能为空")
    @Size(max = 8000, message = "单次输入不能超过 8000 字符")
    private String message;

    private Long sessionId;
    private Long agentId;
    private Long providerId;
    private String modelName;
}
