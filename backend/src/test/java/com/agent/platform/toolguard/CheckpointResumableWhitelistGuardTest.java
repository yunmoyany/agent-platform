package com.agent.platform.toolguard;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Guard over {@link AgentCheckpointService}'s {@code RESUMABLE_TOOLS} whitelist: only side-effect
 * free read-only built-ins may be checkpointed and resumed; the non-idempotent sandbox Python
 * executor must never be resumable (no cross-process replay), every whitelist entry must be a
 * real catalog key (no ghost entries), and the whitelist matches the documented baseline.
 */
class CheckpointResumableWhitelistGuardTest {

    /** Tools that produce external write / code-execution side effects and must not be resumable. */
    private static final Set<String> NON_RESUMABLE = Set.of("executeSandboxPython");

    private static final Set<String> DOCUMENTED_RESUMABLE = Set.of(
            "executeReadOnlySql", "calculate", "queryCityInfo", "getWeather",
            "webSearch", "getCurrentTime", "inspectAnalyticsTables");

    private static final Pattern RESUMABLE_BLOCK = Pattern.compile(
            "RESUMABLE_TOOLS\\s*=\\s*Set\\.of\\(([\\s\\S]*?)\\)");
    private static final Pattern QUOTED = Pattern.compile("\"([^\"]+)\"");

    @Test
    void sandboxPythonIsAbsentFromResumableWhitelist() throws Exception {
        Set<String> resumable = ToolPolicyGuardSupport.resumableTools();
        assertFalse(resumable.contains("executeSandboxPython"),
                "executeSandboxPython is non-idempotent and must NOT be resumable across checkpoint resume");
    }

    @Test
    void resumableToolsAreAllValidCatalogKeys() throws Exception {
        Set<String> catalogKeys = ToolPolicyGuardSupport.catalogKeys();
        List<String> ghosts = new java.util.ArrayList<>();
        for (String tool : ToolPolicyGuardSupport.resumableTools()) {
            if (!catalogKeys.contains(tool)) {
                ghosts.add(tool);
            }
        }
        assertTrue(ghosts.isEmpty(), "resumable whitelist contains ghost tools absent from catalog: " + ghosts);
    }

    @Test
    void resumableWhitelistCarriesNoWriteSideEffectTool() throws Exception {
        Set<String> resumable = ToolPolicyGuardSupport.resumableTools();
        Set<String> leaked = new LinkedHashSet<>();
        for (String tool : NON_RESUMABLE) {
            if (resumable.contains(tool)) {
                leaked.add(tool);
            }
        }
        for (String tool : resumable) {
            if (tool.startsWith("__")) {
                leaked.add(tool); // MCP / meta constants are never checkpoint-resumable
            }
        }
        assertTrue(leaked.isEmpty(), "non-resumable / write-side-effect tools leaked into whitelist: " + leaked);
    }

    @Test
    void resumableWhitelistMatchesDocumentedBaseline() throws Exception {

        assertEquals(DOCUMENTED_RESUMABLE, ToolPolicyGuardSupport.resumableTools(),
                "resumable whitelist drifted from the documented read-only baseline");
    }

    @Test
    void sourceLiteralBlockExcludesSandboxPython() throws Exception {
        String source = ToolPolicyGuardSupport.read(ToolPolicyGuardSupport.CHECKPOINT_SERVICE_JAVA);
        Matcher block = RESUMABLE_BLOCK.matcher(source);
        assertTrue(block.find(), "RESUMABLE_TOOLS Set.of(...) block not found in source");
        Set<String> literals = new LinkedHashSet<>();
        Matcher q = QUOTED.matcher(block.group(1));
        while (q.find()) {
            literals.add(q.group(1));
        }
        assertFalse(literals.contains("executeSandboxPython"),
                "source RESUMABLE_TOOLS block must not name executeSandboxPython");
        assertEquals(DOCUMENTED_RESUMABLE, literals,
                "source-level resumable literals drifted from baseline");
    }
}
