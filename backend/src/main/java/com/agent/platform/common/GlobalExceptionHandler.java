package com.agent.platform.common;

import jakarta.validation.ConstraintViolationException;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.validation.BindException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

import java.sql.SQLException;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<Result<Void>> handleBusiness(BusinessException ex) {
        ErrorCode ec = ex.getErrorCode();
        HttpStatus status = mapStatus(ec);
        log.warn("Business exception [{}]: {}", ec.getCode(), ex.getMessage());
        return ResponseEntity.status(status).body(Result.fail(ec, ex.getMessage()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Result<Void>> handleValidation(MethodArgumentNotValidException ex) {
        String msg = ex.getBindingResult().getFieldErrors().stream()
                .map(this::formatFieldError)
                .collect(Collectors.joining("; "));
        return ResponseEntity.badRequest().body(Result.fail(ErrorCode.BAD_REQUEST, msg));
    }

    /**
     * Form/command-object binding errors (non-body Bean Validation). `MethodArgumentNotValidException`
     * is a subclass and still matches its more specific handler above. Field names and developer
     * written validation messages are echoed; raw binding details are not.
     */
    @ExceptionHandler(BindException.class)
    public ResponseEntity<Result<Void>> handleBind(BindException ex) {
        String msg = ex.getBindingResult().getFieldErrors().stream()
                .map(this::formatFieldError)
                .collect(Collectors.joining("; "));
        if (msg.isBlank()) {
            msg = "请求参数绑定失败，请检查表单填写内容";
        }
        return ResponseEntity.badRequest().body(Result.fail(ErrorCode.BAD_REQUEST, msg));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Result<Void>> handleUnreadableBody(HttpMessageNotReadableException ex) {
        log.warn("Unreadable request body: {}", ex.getMessage());
        return ResponseEntity.badRequest().body(Result.fail(ErrorCode.BAD_REQUEST, "请求体格式不正确或缺少必填字段"));
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<Result<Void>> handleTypeMismatch(MethodArgumentTypeMismatchException ex) {
        log.warn("Argument type mismatch ({}): {}", ex.getName(), ex.getMessage());
        return ResponseEntity.badRequest().body(Result.fail(ErrorCode.BAD_REQUEST, "请求参数类型不正确，请检查后重试"));
    }

    @ExceptionHandler(MissingServletRequestPartException.class)
    public ResponseEntity<Result<Void>> handleMissingPart(MissingServletRequestPartException ex) {
        log.warn("Missing required multipart part: {}", ex.getRequestPartName());
        return ResponseEntity.badRequest().body(Result.fail(ErrorCode.BAD_REQUEST, "缺少必填的上传文件，请检查表单后重试"));
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<Result<Void>> handleMissingParameter(MissingServletRequestParameterException ex) {
        log.warn("Missing required request parameter: {}", ex.getParameterName());
        return ResponseEntity.badRequest().body(Result.fail(ErrorCode.BAD_REQUEST, "缺少必填请求参数，请检查后重试"));
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<Result<Void>> handleConstraint(ConstraintViolationException ex) {
        // Detailed violation message (field names, constraints) stays in the server log only.
        log.warn("Constraint violation: {}", ex.getMessage());
        return ResponseEntity.badRequest().body(Result.fail(ErrorCode.BAD_REQUEST, "请求参数校验未通过"));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Result<Void>> handleIllegalArg(IllegalArgumentException ex) {
        // Covers SafeSqlValidator / SafeUrlValidator / SafeMathEvaluator guards. Messages that
        // embed internal identifiers (table/column names, schema, internal IP/host/port) are
        // masked to the generic text; clean guard prompts (e.g. protocol scheme not allowed)
        // keep their developer-written message so the client knows which input was rejected.
        log.warn("Illegal argument rejected: {}", ex.getMessage());
        return ResponseEntity.badRequest().body(Result.fail(ErrorCode.BAD_REQUEST, safeGuardMessage(ex.getMessage())));
    }

    /**
     * Internal-identifier patterns that must never appear in a client-facing guard message.
     */
    private static final List<Pattern> LEAK_PATTERNS = List.of(
            Pattern.compile("ai_session|ai_message|ai_knowledge_base|ai_document|ai_tool_log|ai_agent|ai_eval_run|demo_city|sys_user"),
            Pattern.compile("jdbc:mysql"),
            Pattern.compile("agent_platform"),
            Pattern.compile("\\b3306\\b"),
            Pattern.compile("\\b\\d{1,3}(?:\\.\\d{1,3}){3}\\b")
    );

    private static final String GENERIC_ILLEGAL_ARG_MESSAGE = "请求参数不被允许或存在安全约束";

    private String safeGuardMessage(String raw) {
        if (raw == null || raw.isBlank()) {
            return GENERIC_ILLEGAL_ARG_MESSAGE;
        }
        String trimmed = raw.trim();
        for (Pattern leak : LEAK_PATTERNS) {
            if (leak.matcher(trimmed).find()) {
                return GENERIC_ILLEGAL_ARG_MESSAGE;
            }
        }
        return trimmed;
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<Result<Void>> handleDataIntegrity(DataIntegrityViolationException ex) {
        log.warn("Data integrity violation: {}", ex.getMessage());
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(Result.fail(ErrorCode.CONFLICT, "数据操作失败或约束冲突，请检查后重试"));
    }

    @ExceptionHandler(BadSqlGrammarException.class)
    public ResponseEntity<Result<Void>> handleBadSqlGrammar(BadSqlGrammarException ex) {
        log.error("Bad SQL grammar: {}", ex.getMessage());
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(Result.fail(ErrorCode.INTERNAL_ERROR, "查询语句不被允许或执行失败"));
    }

    @ExceptionHandler(SQLException.class)
    public ResponseEntity<Result<Void>> handleSqlException(SQLException ex) {
        log.error("SQL exception: {}", ex.getMessage());
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(Result.fail(ErrorCode.INTERNAL_ERROR, "数据操作执行失败，请稍后重试"));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<Result<Void>> handleMaxUpload(MaxUploadSizeExceededException ex) {
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                .body(Result.fail(ErrorCode.BAD_REQUEST, "上传文件超过大小限制（单文件最大 20MB）"));
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<Result<Void>> handleAccessDenied(AccessDeniedException ex) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(Result.fail(ErrorCode.FORBIDDEN, "权限不足"));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Result<Void>> handleOther(Exception ex) {
        String traceId = MDC.get(TraceIdFilter.TRACE_ID_KEY);
        log.error("Unhandled server exception [traceId={}]", traceId, ex);
        String clientMsg = (traceId != null && !traceId.isBlank())
                ? "系统内部异常，请稍后重试（TraceId: " + traceId + "）"
                : "系统内部异常，请稍后重试";
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(Result.fail(ErrorCode.INTERNAL_ERROR, clientMsg));
    }

    private String formatFieldError(FieldError err) {
        return err.getField() + ": " + (err.getDefaultMessage() == null ? "invalid" : err.getDefaultMessage());
    }

    private HttpStatus mapStatus(ErrorCode ec) {
        return switch (ec) {
            case BAD_REQUEST -> HttpStatus.BAD_REQUEST;
            case UNAUTHORIZED -> HttpStatus.UNAUTHORIZED;
            case FORBIDDEN -> HttpStatus.FORBIDDEN;
            case NOT_FOUND -> HttpStatus.NOT_FOUND;
            case CONFLICT -> HttpStatus.CONFLICT;
            case TOO_MANY_REQUESTS -> HttpStatus.TOO_MANY_REQUESTS;
            default -> HttpStatus.INTERNAL_SERVER_ERROR;
        };
    }
}
