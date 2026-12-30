package com.agent.platform.service.sandbox;

/**
 * Structured sandbox execution outcome. Field names form the public REST JSON contract.
 * Status values: COMPLETED, FAILED, TIMEOUT, DISABLED, DOCKER_UNAVAILABLE.
 */
public record SandboxRunResult(
        boolean success,
        String status,
        int exitCode,
        String stdout,
        String stderr,
        boolean stdoutTruncated,
        boolean stderrTruncated,
        long durationMs,
        String message
) {
}
