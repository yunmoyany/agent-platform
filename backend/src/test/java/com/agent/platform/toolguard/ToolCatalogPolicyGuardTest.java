package com.agent.platform.toolguard;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Guard over {@link AgentTools#catalog()}: tool keys are unique and well-formed, high-risk
 * capabilities (SQL execution, code/shell execution, file writes) are marked HIGH, and the
 * HIGH-risk set matches the policy baseline.
 */
class ToolCatalogPolicyGuardTest {

    /** Capability keywords that force a tool to be risk=HIGH (never safely LOW). */
    private static final Pattern HIGH_CAPABILITY = Pattern.compile(
            "执行|Python|代码|Shell|脚本|文件写入|INSERT|UPDATE|DELETE|DROP|写库",
            Pattern.CASE_INSENSITIVE);

    private static final Set<String> EXPECTED_HIGH = Set.of("executeReadOnlySql", "executeSandboxPython");

    @Test
    void catalogExposesWellFormedToolsWithUniqueKeys() {
        List<Map<String, String>> catalog = ToolPolicyGuardSupport.catalog();
        assertFalse(catalog.isEmpty(), "catalog must expose at least one built-in tool");
        Set<String> keys = new LinkedHashSet<>();
        for (Map<String, String> entry : catalog) {
            for (String field : List.of("name", "label", "risk", "description")) {
                assertNotNull(entry.get(field), "catalog entry missing field " + field);
                assertFalse(entry.get(field).isBlank(), "catalog field " + field + " must not be blank");
            }
            assertTrue(keys.add(entry.get("name")), "duplicate tool key: " + entry.get("name"));
            assertTrue(entry.get("risk").matches("LOW|HIGH"),
                    "risk must be LOW or HIGH, got: " + entry.get("risk"));
        }
    }

    @Test
    void knownHighRiskToolsAreMarkedHigh() {
        Map<String, Map<String, String>> byKey = byKey();
        for (String high : EXPECTED_HIGH) {
            assertTrue(byKey.containsKey(high), "expected high-risk tool missing from catalog: " + high);
            assertEquals("HIGH", byKey.get(high).get("risk"),
                    "tool " + high + " must stay risk=HIGH");
        }
    }

    @Test
    void highCapabilityKeywordsMustNotBeMarkedLow() {
        List<String> violations = new ArrayList<>();
        for (Map<String, String> entry : ToolPolicyGuardSupport.catalog()) {
            String haystack = entry.get("name") + " " + entry.get("description");
            boolean highCapability = HIGH_CAPABILITY.matcher(haystack).find();
            if (highCapability && !"HIGH".equals(entry.get("risk"))) {
                violations.add(entry.get("name") + " [" + entry.get("risk") + "]: " + entry.get("description"));
            }
        }
        assertTrue(violations.isEmpty(), "high-capability tools must be marked HIGH:\n" + String.join("\n", violations));
    }

    @Test
    void lowRiskToolsCarryNoHighCapabilityKeyword() {
        List<String> violations = new ArrayList<>();
        for (Map<String, String> entry : ToolPolicyGuardSupport.catalog()) {
            if ("LOW".equals(entry.get("risk"))) {
                String haystack = entry.get("name") + " " + entry.get("description");
                if (HIGH_CAPABILITY.matcher(haystack).find()) {
                    violations.add(entry.get("name") + ": " + entry.get("description"));
                }
            }
        }
        assertTrue(violations.isEmpty(), "LOW tools unexpectedly advertise high-capability keywords:\n" + String.join("\n", violations));
    }

    @Test
    void catalogHighRiskSetMatchesPolicyBaseline() {
        Set<String> actual = new LinkedHashSet<>();
        for (Map<String, String> entry : ToolPolicyGuardSupport.catalog()) {
            if ("HIGH".equals(entry.get("risk"))) {
                actual.add(entry.get("name"));
            }
        }
        assertEquals(EXPECTED_HIGH, actual, "catalog HIGH-risk set drifted from the policy baseline");
    }

    @Test
    void catalogInventoryIsLockedToKnownBuiltins() {
        assertEquals(Set.of(
                "getCurrentTime", "calculate", "webSearch", "inspectAnalyticsTables",
                "executeReadOnlySql", "getWeather", "queryCityInfo", "executeSandboxPython"),
                ToolPolicyGuardSupport.catalogKeys(),
                "catalog inventory drifted; update the guard if a built-in tool was added/removed");
    }

    private static Map<String, Map<String, String>> byKey() {
        Map<String, Map<String, String>> byKey = new java.util.LinkedHashMap<>();
        for (Map<String, String> entry : ToolPolicyGuardSupport.catalog()) {
            byKey.put(entry.get("name"), entry);
        }
        return byKey;
    }
}
