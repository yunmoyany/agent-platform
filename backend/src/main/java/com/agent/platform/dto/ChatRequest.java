package com.agent.platform.dto;

import lombok.Data;

/**
 * 对话请求(阶段 3:新增 sessionId,多会话支持)
 */
// Lombok @Data:自动生成 getter/setter,Spring MVC 借此把请求体 JSON 反序列化成该对象
@Data
public class ChatRequest {

    /** 用户输入的问题 */
    private String message;

    /** 会话 ID:传进来就在这个会话里聊;不传由后端自动新建 */
    private Long sessionId;
}
