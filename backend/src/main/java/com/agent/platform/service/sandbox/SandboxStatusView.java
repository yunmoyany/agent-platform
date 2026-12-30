package com.agent.platform.service.sandbox;

/** Public capability/limits view returned by GET /api/sandbox/status. */
public record SandboxStatusView(
        boolean enabled,
        boolean dockerAvailable,
        String language,
        int maxCodeChars,
        int maxTimeoutSeconds,
        int maxConcurrentContainers,
        int rateLimitPerMinute
) {
}
