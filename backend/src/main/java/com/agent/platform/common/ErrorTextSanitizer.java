package com.agent.platform.common;

import java.util.regex.Pattern;

/**
 * Scrubs infrastructure details (JDBC URLs, HTTP endpoints with query credentials, internal IPs/ports,
 * local filesystem paths, password/token assignments) out of exception messages before they are shown
 * to end users, sent over SSE, persisted into user-visible chat history, or fed back into the LLM.
 *
 * <p>Short developer-curated business messages such as {@code "无权访问该智能体"} or
 * {@code "上游模型 500"} pass through unchanged.</p>
 */
public final class ErrorTextSanitizer {

    private static final int MAX_LEN = 300;

    private static final Pattern JDBC_PATTERN = Pattern.compile("(?i)jdbc:[^\\s,;)]+");
    private static final Pattern URL_PATTERN = Pattern.compile("(?i)\\b(?:https?|ftp|redis|amqps?|mongodb)://[^\\s,;)]+");
    private static final Pattern WIN_PATH_PATTERN = Pattern.compile("(?i)(?<![A-Za-z])[A-Za-z]:\\\\[^\\s,;)]+");
    private static final Pattern IPV4_PATTERN = Pattern.compile("(?<!\\w)(?:\\d{1,3}\\.){3}\\d{1,3}(?::\\d{1,5})?(?!\\w)");
    private static final Pattern IPV6_PATTERN = Pattern.compile("\\[[0-9A-Fa-f:]+\\](?::\\d{1,5})?");
    private static final Pattern SECRET_ASSIGN_PATTERN = Pattern.compile(
            "(?i)\\b(password|passwd|pwd|api[_-]?key|secret|token|access[_-]?key|authorization)\\b\\s*[=:]\\s*[^\\s,;]+");

    private ErrorTextSanitizer() {
    }

    public static String scrubSensitive(String raw, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String s = raw.replace('\r', ' ').replace('\n', ' ').replaceAll("\\s{2,}", " ").trim();
        if (s.isEmpty()) {
            return fallback;
        }
        s = JDBC_PATTERN.matcher(s).replaceAll("[数据源地址已隐藏]");
        s = URL_PATTERN.matcher(s).replaceAll("[服务地址已隐藏]");
        s = WIN_PATH_PATTERN.matcher(s).replaceAll("[本地路径已隐藏]");
        s = IPV4_PATTERN.matcher(s).replaceAll("[IP已隐藏]");
        s = IPV6_PATTERN.matcher(s).replaceAll("[IP已隐藏]");
        s = SECRET_ASSIGN_PATTERN.matcher(s).replaceAll("$1=[已脱敏]");
        return s.length() <= MAX_LEN ? s : s.substring(0, MAX_LEN) + "...";
    }
}
