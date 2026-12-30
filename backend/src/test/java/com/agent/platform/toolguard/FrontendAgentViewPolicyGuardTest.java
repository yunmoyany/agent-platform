package com.agent.platform.toolguard;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cross-layer guard between the backend tool catalog / HITL matching logic and the static
 * AgentView.vue agent editor:
 * <ul>
 *   <li>every backend risk=HIGH tool is selectable in the frontend HITL approval group (the user
 *       can never be forced to auto-release a high-risk tool);</li>
 *   <li>approval checkbox keys are real catalog tools or the reserved {@code __MCP__} meta
 *       constant, which must match the literal used by {@code ChatService};</li>
 *   <li>new-agent defaults do not opt into the sandbox executor;</li>
 *   <li>the static RAG tool option matches the backend RAG tool name.</li>
 * </ul>
 * Pure source-text parsing; no Vue runtime, no HTTP call.
 */
class FrontendAgentViewPolicyGuardTest {

    private static final String MCP_META = "__MCP__";

    @Test
    void backendHighRiskToolsAreSelectableInFrontendApprovalGroup() throws Exception {
        Set<String> approvalValues = ToolPolicyGuardSupport.vueApprovalValues();
        for (Map<String, String> entry : ToolPolicyGuardSupport.catalog()) {
            if ("HIGH".equals(entry.get("risk"))) {
                assertTrue(approvalValues.contains(entry.get("name")),
                        "backend HIGH tool " + entry.get("name") + " is missing from the frontend HITL approval options");
            }
        }
    }

    @Test
    void approvalCheckboxKeysAreKnownCatalogOrReservedMcpConstant() throws Exception {
        Set<String> catalogKeys = ToolPolicyGuardSupport.catalogKeys();
        Set<String> ghosts = new LinkedHashSet<>();
        for (String value : ToolPolicyGuardSupport.vueApprovalValues()) {
            if (MCP_META.equals(value)) {
                continue; // reserved meta constant meaning "approve all external MCP tools"
            }
            if (!catalogKeys.contains(value)) {
                ghosts.add(value);
            }
        }
        assertTrue(ghosts.isEmpty(), "approval checkbox keys with no catalog/backend counterpart: " + ghosts);
    }

    @Test
    void mcpMetaConstantIsAlignedBetweenBackendAndFrontend() throws Exception {
        String chatService = ToolPolicyGuardSupport.read(ToolPolicyGuardSupport.CHAT_SERVICE_JAVA);
        assertTrue(chatService.contains("approvalTools.contains(\"" + MCP_META + "\")"),
                "ChatService must match the reserved MCP approval constant");
        Set<String> approvalValues = ToolPolicyGuardSupport.vueApprovalValues();
        assertTrue(approvalValues.contains(MCP_META),
                "frontend approval group must expose the " + MCP_META + " meta option");
    }

    @Test
    void newAgentDefaultEnabledToolsDoNotEnableSandboxPython() throws Exception {
        List<List<String>> defaults = ToolPolicyGuardSupport.vueDefaultArrays("enabledTools");
        assertFalse(defaults.isEmpty(), "enabledTools default array should appear in AgentView.vue");
        for (List<String> enabled : defaults) {
            assertFalse(enabled.contains("executeSandboxPython"),
                    "new-agent default enabledTools must opt out of executeSandboxPython: " + enabled);
        }
    }

    @Test
    void newAgentDefaultApprovalToolsDocumentedBaseline() throws Exception {
        List<List<String>> defaults = ToolPolicyGuardSupport.vueDefaultArrays("approvalTools");
        assertFalse(defaults.isEmpty(), "approvalTools default array should appear in AgentView.vue");
        for (List<String> approval : defaults) {
            assertEquals(List.of("executeReadOnlySql"), approval,
                    "default approvalTools drifted from documented baseline");
        }
    }

    @Test
    void staticRagToolOptionMatchesBackendRagRegistration() throws Exception {
        String vue = ToolPolicyGuardSupport.read(ToolPolicyGuardSupport.AGENT_VUE);
        String chatService = ToolPolicyGuardSupport.read(ToolPolicyGuardSupport.CHAT_SERVICE_JAVA);
        assertTrue(vue.contains("searchKnowledgeBase"), "frontend static RAG option must use searchKnowledgeBase");
        assertTrue(chatService.contains(".name(\"searchKnowledgeBase\")"),
                "backend RAG tool callback must register the searchKnowledgeBase tool name");
    }
}
