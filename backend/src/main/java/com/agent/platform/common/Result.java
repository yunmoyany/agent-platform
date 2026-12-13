package com.agent.platform.common;

import lombok.Data;
import org.slf4j.MDC;

@Data
public class Result<T> {
    private int code;
    private String message;
    private T data;
    private String traceId;
    private long timestamp;

    public static <T> Result<T> ok(T data) {
        Result<T> r = new Result<>();
        r.code = ErrorCode.SUCCESS.getCode();
        r.message = ErrorCode.SUCCESS.getDefaultMessage();
        r.data = data;
        r.traceId = MDC.get(TraceIdFilter.TRACE_ID_KEY);
        r.timestamp = System.currentTimeMillis();
        return r;
    }

    public static Result<Void> ok() {
        return ok(null);
    }

    public static <T> Result<T> fail(ErrorCode errorCode, String message) {
        Result<T> r = new Result<>();
        r.code = errorCode.getCode();
        r.message = (message != null && !message.isBlank()) ? message : errorCode.getDefaultMessage();
        r.traceId = MDC.get(TraceIdFilter.TRACE_ID_KEY);
        r.timestamp = System.currentTimeMillis();
        return r;
    }

    public static <T> Result<T> fail(ErrorCode errorCode) {
        return fail(errorCode, errorCode.getDefaultMessage());
    }
}
