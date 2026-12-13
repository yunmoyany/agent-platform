package com.agent.platform.common;

import lombok.Getter;

@Getter
public enum ErrorCode {
    SUCCESS(200, "OK"),
    BAD_REQUEST(400, "请求参数无效"),
    UNAUTHORIZED(401, "未登录或登录已过期"),
    FORBIDDEN(403, "无权访问该资源"),
    NOT_FOUND(404, "资源不存在"),
    CONFLICT(409, "资源已存在或状态冲突"),
    TOO_MANY_REQUESTS(429, "请求过于频繁，请稍后再试"),
    INTERNAL_ERROR(500, "服务器内部错误"),
    MODEL_ERROR(5001, "大模型调用失败"),
    EMBEDDING_ERROR(5002, "向量化服务调用失败"),
    MCP_ERROR(5003, "MCP 服务连接或调用失败"),
    RAG_ERROR(5004, "知识库处理或检索失败");

    private final int code;
    private final String defaultMessage;

    ErrorCode(int code, String defaultMessage) {
        this.code = code;
        this.defaultMessage = defaultMessage;
    }
}
