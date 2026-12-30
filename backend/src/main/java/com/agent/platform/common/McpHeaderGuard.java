package com.agent.platform.common;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Credential-safe helpers for MCP server custom HTTP headers.
 *
 * <p>Design constraints:
 * <ul>
 *   <li>{@code headers_json} is persisted as an AES-256-GCM envelope via {@code CryptoUtil}
 *     (legacy plaintext JSON rows remain readable). Runtime MCP invocation and controller-side
 *     pre-update merging decrypt through {@code McpClientService}; this class only masks values on
 *     the controller-facing response copy and preserves stored values when the frontend submits
 *     the fixed mask back. It never writes a masked value into the entity or DB.</li>
 *   <li>A header name is treated as sensitive when it contains (case-insensitively) an
 *     authorization / api-key / token / secret / password / cookie token.</li>
 * </ul>
 */
public final class McpHeaderGuard {

    /** Fixed mask returned to the frontend; a submitted value equal to this means "keep the stored original". */
    public static final String MASK = "******";

    private static final String[] SENSITIVE_TOKENS = {
            "authorization", "api-key", "apikey", "api_key", "token", "secret", "password", "cookie"
    };

    private McpHeaderGuard() {
    }

    /** Case-insensitive heuristic: does this header name carry a credential? */
    public static boolean isSensitive(String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        for (String token : SENSITIVE_TOKENS) {
            if (lower.contains(token)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns a copied header map with sensitive values replaced by {@link #MASK}.
     * The input map is never mutated; null/empty input yields an empty map.
     */
    public static Map<String, String> mask(Map<String, String> headers) {
        Map<String, String> out = new LinkedHashMap<>();
        if (headers == null || headers.isEmpty()) {
            return out;
        }
        headers.forEach((k, v) -> out.put(k, isSensitive(k) ? MASK : v));
        return out;
    }

    /**
     * Builds the header map to persist on update.
     *
     * <p>Rules:
     * <ul>
     *   <li>A submitted header whose value equals {@link #MASK} keeps the stored original value;
     *     if nothing was stored for it, the key is dropped rather than persisting the mask literal.</li>
     *   <li>Non-sensitive / newly submitted values replace the stored entry.</li>
     *   <li>Keys absent from the submitted map are preserved from the stored map (an empty/null
     *     submitted map leaves the whole stored map intact, so an edit that does not resend headers
     *     does not wipe previously configured credentials).</li>
     * </ul>
     *
     * @param incoming headers submitted by the frontend (may be null/empty)
     * @param stored   headers persisted on the existing entity (may be null/empty)
     */
    public static Map<String, String> mergeForUpdate(Map<String, String> incoming, Map<String, String> stored) {
        Map<String, String> base = new LinkedHashMap<>();
        if (stored != null) {
            base.putAll(stored);
        }
        if (incoming == null || incoming.isEmpty()) {
            return base;
        }
        incoming.forEach((k, v) -> {
            if (MASK.equals(v)) {
                if (!base.containsKey(k)) {
                    // No original to preserve: do not persist the mask literal.
                    base.remove(k);
                }
            } else {
                base.put(k, v);
            }
        });
        return base;
    }

    /**
     * Defensive parse of the persisted headers JSON. Null/blank/non-JSON/non-string-value
     * payloads degrade to an empty map instead of throwing.
     */
    public static Map<String, String> parseHeaders(String json, ObjectMapper objectMapper) {
        if (json == null || json.isBlank() || objectMapper == null) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, String> parsed = objectMapper.readValue(json, new TypeReference<>() {});
            return parsed == null ? new LinkedHashMap<>() : new LinkedHashMap<>(parsed);
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }
}
