package com.agent.platform.hitlmask;

import com.agent.platform.common.ToolParamMasker;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pure unit tests for {@link ToolParamMasker}: structured JSON masking, regex fallback, code-point
 * safe truncation, boundary behavior and idempotency. No Spring / DB / network involved.
 */
class ToolParamMaskerTest {

    @Test
    void masksNestedJsonSecretsAndKeepsNonSensitiveValues() {
        String input = "{\"cityName\":\"武汉\",\"password\":\"P@ssw0rd!23\",\"token\":\"sk-abcdef123456\","
                + "\"nested\":{\"apiKey\":\"k-9999\",\"note\":\"keep-me\"},"
                + "\"Authorization\":\"Bearer abc123token\",\"tags\":[{\"secret\":\"v-1\"}]}";

        String out = ToolParamMasker.mask(input);

        assertFalse(out.contains("P@ssw0rd!23"), out);
        assertFalse(out.contains("sk-abcdef123456"), out);
        assertFalse(out.contains("k-9999"), out);
        assertFalse(out.contains("abc123token"), out);
        assertFalse(out.contains("v-1"), out);
        assertTrue(out.contains("\"cityName\":\"武汉\""), out);
        assertTrue(out.contains("\"note\":\"keep-me\""), out);
        assertTrue(out.contains(ToolParamMasker.MASK), out);
    }

    @Test
    void malformedJsonFallsBackToKvRegex() {
        String input = "password=secret123;token=tok-4567 api_key=ak-9001 note=city=武汉";

        String out = ToolParamMasker.mask(input);

        assertFalse(out.contains("secret123"), out);
        assertFalse(out.contains("tok-4567"), out);
        assertFalse(out.contains("ak-9001"), out);
        assertTrue(out.contains("city=武汉"), out);
    }

    @Test
    void bearerTokenIsMaskedEvenInPlainText() {
        String out = ToolParamMasker.mask("Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig");
        assertFalse(out.contains("eyJhbGciOiJIUzI1NiJ9"), out);
        assertTrue(out.contains("Bearer " + ToolParamMasker.MASK), out);
    }

    @Test
    void maskIsIdempotent() {
        String input = "{\"password\":\"plain-pw\",\"cityName\":\"武汉\"}";
        String once = ToolParamMasker.mask(input);
        String twice = ToolParamMasker.mask(once);
        assertEquals(once, twice);
    }

    @Test
    void nullAndEmptyAreHandled() {
        assertEquals("", ToolParamMasker.maskAndTruncate(null, 500));
        assertEquals("", ToolParamMasker.maskAndTruncate("", 500));
        assertNull(ToolParamMasker.mask(null));
    }

    @Test
    void truncationDoesNotSplitSurrogatePairs() {
        // 498 BMP chars then an emoji (1 code point, 2 UTF-16 chars); total 499 code points / 500 UTF-16.
        StringBuilder sb = new StringBuilder("x".repeat(498));
        sb.append("🚀");
        String input = sb.toString();

        for (int max = 490; max <= 501; max++) {
            String out = ToolParamMasker.maskAndTruncate(input, max);
            if (!out.isEmpty()) {
                char last = out.charAt(out.length() - 1);
                assertFalse(Character.isHighSurrogate(last), "dangling high surrogate at max=" + max);
                assertFalse(Character.isLowSurrogate(last) && out.length() == 1,
                        "dangling low surrogate at max=" + max);
            }
        }
        // Budget 500 code points: the whole emoji fits, no ellipsis, no split pair.
        String out500 = ToolParamMasker.maskAndTruncate(input, 500);
        assertEquals(500, out500.length());
        assertTrue(out500.endsWith("🚀"), out500);
        // Budget 498 code points: the emoji is dropped cleanly, tail is a plain BMP char + ellipsis.
        String out498 = ToolParamMasker.maskAndTruncate(input, 498);
        assertTrue(out498.endsWith("..."), out498);
        assertFalse(out498.contains("🚀"), out498);

        // Same safety at the 1000 and 2000 UTF-16 budgets.
        for (int budget : new int[]{1000, 2000}) {
            StringBuilder longInput = new StringBuilder("y".repeat(budget - 1));
            longInput.append("🚀");
            String out = ToolParamMasker.maskAndTruncate(longInput.toString(), budget);
            char last = out.charAt(out.length() - 1);
            assertFalse(Character.isHighSurrogate(last), "dangling high surrogate at budget=" + budget);
            assertTrue(out.endsWith("🚀") || out.endsWith("..."), out);
        }
    }

    @Test
    void secretAcrossTruncationBoundaryDoesNotLeakPrefix() {
        // Build a JSON object whose token value begins well before the 2000-char cut.
        StringBuilder pad = new StringBuilder("\"pad\":\"");
        for (int i = 0; i < 1900; i++) {
            pad.append("a");
        }
        pad.append("\",\"token\":\"");
        String secret = "SUPERSECRET-value-0123456789";
        pad.append(secret);
        pad.append("\",\"cityName\":\"武汉\"}");

        String out = ToolParamMasker.maskAndTruncate(pad.toString(), 2000);

        assertFalse(out.contains("SUPERSECRET"), "secret prefix leaked: " + out);
        assertTrue(out.contains(ToolParamMasker.MASK), out);
        assertTrue(out.contains("cityName"), out);
        assertTrue(out.length() <= 2003, "bounded by 2000 + ellipsis: " + out.length());
    }

    @Test
    void truncatedOutputKeepsEllipsisConvention() {
        String input = "{\"cityName\":\"" + "y".repeat(600) + "\"}";
        String out = ToolParamMasker.maskAndTruncate(input, 500);
        assertTrue(out.endsWith("..."), out);
        assertTrue(out.length() <= 503, out.length() + "");
    }
}
