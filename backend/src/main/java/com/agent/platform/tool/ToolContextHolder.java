package com.agent.platform.tool;

/**
 * Thread-scoped execution context propagating authenticated tenant identity (`userId`)
 * into Spring AI `@Tool` invocations (e.g. Controlled Multi-Tenant Text-to-SQL).
 * Always bound and cleared inside a `try / finally` block by {@link ObservableToolCallback}.
 */
public final class ToolContextHolder {

    private static final ThreadLocal<Long> USER_ID = new ThreadLocal<>();

    private ToolContextHolder() {
    }

    public static void bind(Long userId) {
        if (userId != null) {
            USER_ID.set(userId);
        } else {
            USER_ID.remove();
        }
    }

    public static Long currentUserId() {
        return USER_ID.get();
    }

    public static void clear() {
        USER_ID.remove();
    }
}
