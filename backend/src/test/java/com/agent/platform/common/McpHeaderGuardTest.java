package com.agent.platform.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link McpHeaderGuard}: masking, update-time merge preservation, and defensive
 * JSON parsing. Internal runtime entities/DB records are never touched by these helpers.
 */
class McpHeaderGuardTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void sensitiveHeadersAreMaskedNonSensitiveKept() {
        Map<String, String> in = new LinkedHashMap<>();
        in.put("Authorization", "Bearer sk-abc123");
        in.put("X-Api-Key", "key-9");
        in.put("X-Token", "tok-42");
        in.put("Cookie", "session=abc");
        in.put("Content-Type", "application/json");
        in.put("Accept", "text/event-stream");

        Map<String, String> out = McpHeaderGuard.mask(in);

        assertThat(out.get("Authorization")).isEqualTo(McpHeaderGuard.MASK);
        assertThat(out.get("X-Api-Key")).isEqualTo(McpHeaderGuard.MASK);
        assertThat(out.get("X-Token")).isEqualTo(McpHeaderGuard.MASK);
        assertThat(out.get("Cookie")).isEqualTo(McpHeaderGuard.MASK);
        assertThat(out.get("Content-Type")).isEqualTo("application/json");
        assertThat(out.get("Accept")).isEqualTo("text/event-stream");
        // Input map must not be mutated.
        assertThat(in.get("Authorization")).isEqualTo("Bearer sk-abc123");
    }

    @Test
    void nullAndEmptyHeadersMaskToEmptyMapWithoutThrowing() {
        assertThat(McpHeaderGuard.mask(null)).isEmpty();
        assertThat(McpHeaderGuard.mask(Map.of())).isEmpty();
    }

    @Test
    void sensitiveNameHeuristicIsCaseInsensitive() {
        assertThat(McpHeaderGuard.isSensitive("Authorization")).isTrue();
        assertThat(McpHeaderGuard.isSensitive("API-KEY")).isTrue();
        assertThat(McpHeaderGuard.isSensitive("x-apikey")).isTrue();
        assertThat(McpHeaderGuard.isSensitive("X-Api_Key")).isTrue();
        assertThat(McpHeaderGuard.isSensitive("Secret-Token")).isTrue();
        assertThat(McpHeaderGuard.isSensitive("Password")).isTrue();
        assertThat(McpHeaderGuard.isSensitive("Cookie")).isTrue();
        assertThat(McpHeaderGuard.isSensitive("Content-Type")).isFalse();
        assertThat(McpHeaderGuard.isSensitive("Accept")).isFalse();
        assertThat(McpHeaderGuard.isSensitive(null)).isFalse();
        assertThat(McpHeaderGuard.isSensitive(" ")).isFalse();
    }

    @Test
    void maskedValueKeepsStoredOriginalOnUpdate() {
        Map<String, String> stored = Map.of(
                "Authorization", "Bearer real-secret",
                "X-Api-Key", "key-9",
                "Content-Type", "application/json");
        Map<String, String> incoming = new LinkedHashMap<>();
        incoming.put("Authorization", McpHeaderGuard.MASK);
        incoming.put("X-Api-Key", McpHeaderGuard.MASK);
        incoming.put("Content-Type", "application/json");

        Map<String, String> merged = McpHeaderGuard.mergeForUpdate(incoming, stored);

        assertThat(merged.get("Authorization")).isEqualTo("Bearer real-secret");
        assertThat(merged.get("X-Api-Key")).isEqualTo("key-9");
        assertThat(merged.get("Content-Type")).isEqualTo("application/json");
    }

    @Test
    void newSensitiveValueReplacesStoredValue() {
        Map<String, String> stored = Map.of("Authorization", "Bearer old-secret");
        Map<String, String> incoming = Map.of("Authorization", "Bearer new-xyz");

        Map<String, String> merged = McpHeaderGuard.mergeForUpdate(incoming, stored);

        assertThat(merged.get("Authorization")).isEqualTo("Bearer new-xyz");
    }

    @Test
    void absentIncomingHeadersPreserveStoredMap() {
        Map<String, String> stored = Map.of("Authorization", "Bearer real-secret");

        assertThat(McpHeaderGuard.mergeForUpdate(null, stored)).isEqualTo(stored);
        assertThat(McpHeaderGuard.mergeForUpdate(Map.of(), stored)).isEqualTo(stored);
    }

    @Test
    void maskedHeaderWithoutStoredOriginalIsDroppedNotPersistedAsMask() {
        Map<String, String> incoming = Map.of("Authorization", McpHeaderGuard.MASK);

        Map<String, String> merged = McpHeaderGuard.mergeForUpdate(incoming, Map.of());

        assertThat(merged).doesNotContainKey("Authorization");
    }

    @Test
    void parseHeadersDefensiveAgainstBadJson() {
        assertThat(McpHeaderGuard.parseHeaders(null, objectMapper)).isEmpty();
        assertThat(McpHeaderGuard.parseHeaders("  ", objectMapper)).isEmpty();
        assertThat(McpHeaderGuard.parseHeaders("not-json", objectMapper)).isEmpty();
        assertThat(McpHeaderGuard.parseHeaders("[1,2,3]", objectMapper)).isEmpty();
        assertThat(McpHeaderGuard.parseHeaders("{\"Authorization\":\"Bearer x\"}", null))
                .isEmpty();
        Map<String, String> parsed =
                McpHeaderGuard.parseHeaders("{\"Authorization\":\"Bearer x\",\"Content-Type\":\"application/json\"}", objectMapper);
        assertThat(parsed).containsEntry("Authorization", "Bearer x");
        assertThat(parsed).containsEntry("Content-Type", "application/json");
    }
}
