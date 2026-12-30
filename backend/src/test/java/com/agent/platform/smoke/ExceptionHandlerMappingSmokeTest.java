package com.agent.platform.smoke;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.common.GlobalExceptionHandler;
import com.agent.platform.common.UnsafeUrlException;
import jakarta.validation.ConstraintViolationException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.method.annotation.ExceptionHandlerMethodResolver;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Verifies {@link GlobalExceptionHandler} handler mappings are internally consistent and resolved
 * by Spring's real {@link ExceptionHandlerMethodResolver} logic:
 *
 * <ul>
 *   <li>no exception type is declared by two handler methods (would be a merge-conflict leftover
 *       with ambiguous precedence);</li>
 *   <li>{@link UnsafeUrlException} (subclass of {@link IllegalArgumentException}) hits the
 *       dedicated {@code handleUnsafeUrl} handler, not the generic {@code handleIllegalArg};</li>
 *   <li>each guard/security exception resolves to its dedicated handler method.</li>
 * </ul>
 */
class ExceptionHandlerMappingSmokeTest {

    @Test
    void noExceptionTypeIsDeclaredByTwoHandlerMethods() {
        Map<Class<? extends Throwable>, List<Method>> declared = new HashMap<>();
        for (Method m : GlobalExceptionHandler.class.getDeclaredMethods()) {
            ExceptionHandler ann = m.getAnnotation(ExceptionHandler.class);
            if (ann == null) {
                continue;
            }
            for (Class<? extends Throwable> type : ann.value()) {
                declared.computeIfAbsent(type, k -> new ArrayList<>()).add(m);
            }
        }
        assertFalse(declared.isEmpty(), "GlobalExceptionHandler must declare at least one handler");
        List<String> duplicates = new ArrayList<>();
        for (Map.Entry<Class<? extends Throwable>, List<Method>> e : declared.entrySet()) {
            if (e.getValue().size() > 1) {
                duplicates.add(e.getKey().getName() + " -> "
                        + e.getValue().stream().map(Method::getName).toList());
            }
        }
        assertTrueEmpty(duplicates, "duplicate @ExceptionHandler mappings: " + duplicates);
    }

    @Test
    void unsafeUrlExceptionRoutesToDedicatedHandlerNotGenericIllegalArg() {
        ExceptionHandlerMethodResolver resolver = new ExceptionHandlerMethodResolver(GlobalExceptionHandler.class);
        Method method = resolver.resolveMethod(new UnsafeUrlException("仅允许 http / https 协议，已拦截: file"));
        assertNotNull(method);
        assertEquals("handleUnsafeUrl", method.getName(),
                "UnsafeUrlException must win over the IllegalArgumentException supertype handler");
    }

    @Test
    void guardAndSecurityExceptionsResolveToDedicatedHandlers() {
        ExceptionHandlerMethodResolver resolver = new ExceptionHandlerMethodResolver(GlobalExceptionHandler.class);

        assertEquals("handleIllegalArg", resolver.resolveMethod(new IllegalArgumentException("boom")).getName());
        assertEquals("handleBusiness", resolver.resolveMethod(new BusinessException(ErrorCode.BAD_REQUEST, "biz")).getName());
        assertEquals("handleConstraint", resolver.resolveMethod(
                new ConstraintViolationException("x 不能为空", Set.of())).getName());
        assertEquals("handleMissingPart", resolver.resolveMethod(
                new MissingServletRequestPartException("file")).getName());
        assertEquals("handleMissingParameter", resolver.resolveMethod(
                new MissingServletRequestParameterException("kbId", "Long")).getName());
        assertEquals("handleAccessDenied", resolver.resolveMethod(
                new AccessDeniedException("denied")).getName());
        assertEquals("handleOther", resolver.resolveMethod(new RuntimeException("unhandled")).getName());
    }

    private static void assertTrueEmpty(List<String> problems, String message) {
        assertEquals(0, problems.size(), message);
    }
}
