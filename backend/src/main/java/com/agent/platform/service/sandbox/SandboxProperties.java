package com.agent.platform.service.sandbox;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Configuration for the Docker-isolated Python sandbox.
 * Disabled by default ({@code app.sandbox.enabled=false}); operators must explicitly opt in.
 * Bound via relaxed rules (e.g. APP_SANDBOX_ENABLED=true) without requiring tracked yml edits.
 */
@Component
@ConfigurationProperties(prefix = "app.sandbox")
public class SandboxProperties {

    /** Master switch. Off by default so unconfigured hosts never execute untrusted code. */
    private boolean enabled = false;

    /** Container image; only safe reference characters are allowed (never CLI flags). */
    private String image = "python:3.12-alpine";

    /** Docker CLI binary name or absolute path (admin-only configuration, never from request). */
    private String dockerExecutable = "docker";

    /** Default execution timeout in seconds when request does not specify one. */
    private int timeoutSeconds = 10;

    /** Hard ceiling for per-request timeout in seconds. */
    private int maxTimeoutSeconds = 30;

    /** Maximum accepted source code length in characters. */
    private int maxCodeChars = 20_000;

    /** Maximum characters returned per output stream (stdout / stderr independently). */
    private int maxOutputChars = 16_000;

    /** Global maximum concurrent running sandbox containers on this instance. */
    private int maxConcurrentContainers = 4;

    /** Per-user sliding/fixed minute rate limit (keyed by authenticated userId, never IP headers). */
    private int rateLimitPerMinute = 20;

    private String memoryLimit = "256m";
    private String cpuLimit = "1.0";
    private int pidsLimit = 64;
    private int probeCacheSeconds = 15;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getImage() {
        return image;
    }

    public void setImage(String image) {
        this.image = image;
    }

    public String getDockerExecutable() {
        return dockerExecutable;
    }

    public void setDockerExecutable(String dockerExecutable) {
        this.dockerExecutable = dockerExecutable;
    }

    public int getTimeoutSeconds() {
        return timeoutSeconds;
    }

    public void setTimeoutSeconds(int timeoutSeconds) {
        this.timeoutSeconds = clamp(timeoutSeconds, 1, 120);
    }

    public int getMaxTimeoutSeconds() {
        return maxTimeoutSeconds;
    }

    public void setMaxTimeoutSeconds(int maxTimeoutSeconds) {
        this.maxTimeoutSeconds = clamp(maxTimeoutSeconds, 1, 120);
    }

    public int getMaxCodeChars() {
        return maxCodeChars;
    }

    public void setMaxCodeChars(int maxCodeChars) {
        this.maxCodeChars = clamp(maxCodeChars, 256, 200_000);
    }

    public int getMaxOutputChars() {
        return maxOutputChars;
    }

    public void setMaxOutputChars(int maxOutputChars) {
        this.maxOutputChars = clamp(maxOutputChars, 1_024, 200_000);
    }

    public int getMaxConcurrentContainers() {
        return maxConcurrentContainers;
    }

    public void setMaxConcurrentContainers(int maxConcurrentContainers) {
        this.maxConcurrentContainers = clamp(maxConcurrentContainers, 1, 32);
    }

    public int getRateLimitPerMinute() {
        return rateLimitPerMinute;
    }

    public void setRateLimitPerMinute(int rateLimitPerMinute) {
        this.rateLimitPerMinute = clamp(rateLimitPerMinute, 1, 600);
    }

    public String getMemoryLimit() {
        return memoryLimit;
    }

    public void setMemoryLimit(String memoryLimit) {
        this.memoryLimit = memoryLimit;
    }

    public String getCpuLimit() {
        return cpuLimit;
    }

    public void setCpuLimit(String cpuLimit) {
        this.cpuLimit = cpuLimit;
    }

    public int getPidsLimit() {
        return pidsLimit;
    }

    public void setPidsLimit(int pidsLimit) {
        this.pidsLimit = clamp(pidsLimit, 16, 512);
    }

    public int getProbeCacheSeconds() {
        return probeCacheSeconds;
    }

    public void setProbeCacheSeconds(int probeCacheSeconds) {
        this.probeCacheSeconds = clamp(probeCacheSeconds, 1, 300);
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
