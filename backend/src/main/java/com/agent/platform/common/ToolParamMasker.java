package com.agent.platform.common;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Iterator;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Masks credential-looking values in tool-call parameter strings before they are published to SSE
 * events, stored in approval snapshots or recorded in audit history.
 *
 * <p>Pipeline: <b>mask first, truncate last</b> — masking runs on the full input so a secret sitting
 * across the truncation boundary cannot leak a plaintext prefix; truncation is code-point safe so a
 * surrogate pair (emoji) is never split into an illegal UTF-16 half. Non-sensitive values (e.g.
 * {@code sql}, {@code cityName}, {@code query}) are preserved so an approver can still read what the
 * tool was asked to do.</p>
 *
 * <p>JSON input is traversed structurally (nested objects / arrays included); malformed or plain-text
 * input falls back to regex patterns over {@code "key":"value"}, {@code key=value}, {@code key: value}
 * and {@code Authorization: Bearer xxx}.</p>
 */
public final class ToolParamMasker {

    /** Replacement written for every sensitive value. */
    public static final String MASK = "******";

    /** Sensitive field-name patterns; matched case-insensitively, tolerating underscores/hyphens. */
    private static final String SECRET_KEY =
            "password|passwd|pwd|token|apikey|api_key|api[_-]?key|secret|authorization|cookie"
                    + "|access_key|accesskey|client_secret|private_key|credential";

    private static final Pattern SECRET_KEY_PATTERN = Pattern.compile(SECRET_KEY, Pattern.CASE_INSENSITIVE);

    /** JSON string value: {@code "password": "secret"}. */
    private static final Pattern SECRET_JSON = Pattern.compile(
            "(\"(?:" + SECRET_KEY + ")\"\\s*:\\s*)\"([^\"]*)\"", Pattern.CASE_INSENSITIVE);

    /** Bare {@code key=value} / {@code key: value} credential fragment (quotes tolerated). */
    private static final Pattern SECRET_KV = Pattern.compile(
            "(?i)(" + SECRET_KEY + ")\\s*[=:]\\s*['\"]?(?!Bearer\\b)([^\\s,;&\"'\\\\]+)['\"]?");

    /** Authorization header bearer token. */
    private static final Pattern BEARER = Pattern.compile("(?i)Bearer\\s+[A-Za-z0-9._~+/=-]+");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ToolParamMasker() {
    }

    /**
     * Masks secrets then code-point-safe truncates to {@code maxChars}, appending {@code "..."} when
     * the bound is hit. {@code null} maps to {@code ""} (matching the existing display-truncate
     * convention).
     */
    public static String maskAndTruncate(String input, int maxChars) {
        String masked = mask(input);
        if (masked == null) {
            return "";
        }
        if (masked.length() <= maxChars) {
            return masked;
        }
        int end = masked.offsetByCodePoints(0, maxChars);
        return masked.substring(0, end) + "...";
    }

    /**
     * Masks secrets without truncating. Idempotent: a value already replaced with {@link #MASK} is
     * left unchanged.
     */
    public static String mask(String input) {
        if (input == null) {
            return null;
        }
        String s = input;
        try {
            JsonNode tree = MAPPER.readTree(s);
            // Only a full object/array is safe to reserialize; a scalar/partial parse keeps the raw
            // string for the regex fallback below so no plaintext fragment is dropped.
            if (tree != null && (tree.isObject() || tree.isArray())) {
                maskTree(tree);
                s = MAPPER.writeValueAsString(tree);
            }
        } catch (Exception ignore) {
            // Malformed JSON: keep the raw string and rely on the regex fallback below.
        }
        // Regex fallback (also applied to serialized JSON as defense in depth).
        s = BEARER.matcher(s).replaceAll("Bearer " + MASK);
        s = SECRET_JSON.matcher(s).replaceAll("$1\"" + MASK + "\"");
        s = SECRET_KV.matcher(s).replaceAll("$1=" + MASK);
        return s;
    }

    private static void maskTree(JsonNode node) {
        if (node.isObject()) {
            ObjectNode obj = (ObjectNode) node;
            Iterator<Map.Entry<String, JsonNode>> fields = obj.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                if (isSensitive(field.getKey())) {
                    obj.put(field.getKey(), MASK);
                } else {
                    maskTree(field.getValue());
                }
            }
        } else if (node.isArray()) {
            for (JsonNode child : node) {
                maskTree(child);
            }
        }
    }

    private static boolean isSensitive(String key) {
        return key != null && SECRET_KEY_PATTERN.matcher(key).find();
    }
}
