package com.agent.platform.toolguard;

import com.agent.platform.service.AgentCheckpointService;
import com.agent.platform.tool.AgentTools;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shared static/Reflection helpers for the Agent tool policy consistency guard.
 *
 * <p>Reads the catalog via the real static {@link AgentTools#catalog()} method, reads the
 * checkpoint resumable whitelist reflectively, and parses the Vue agent editor source text for
 * hardcoded approval / default tool arrays. No Spring context, no DB or frontend runtime.
 */
final class ToolPolicyGuardSupport {

    private ToolPolicyGuardSupport() {
    }

    static final Path AGENT_TOOLS_JAVA = Path.of("backend", "src", "main", "java",
            "com", "agent", "platform", "tool", "AgentTools.java");
    static final Path CHECKPOINT_SERVICE_JAVA = Path.of("backend", "src", "main", "java",
            "com", "agent", "platform", "service", "AgentCheckpointService.java");
    static final Path CHAT_SERVICE_JAVA = Path.of("backend", "src", "main", "java",
            "com", "agent", "platform", "service", "ChatService.java");
    static final Path AGENT_VUE = Path.of("frontend", "src", "views", "agents", "AgentView.vue");

    private static final Pattern APPROVAL_GROUP = Pattern.compile(
            "v-model=\"form\\.approvalTools\"([\\s\\S]*?)</el-checkbox-group>");
    private static final Pattern CHECKBOX_VALUE = Pattern.compile("value=\"([^\"]+)\"");
    private static final Pattern DEFAULT_ARRAY = Pattern.compile(
            "(enabledTools|approvalTools)\\s*:\\s*\\[([^\\]]*)\\]");
    private static final Pattern QUOTED = Pattern.compile("'([^']+)'");

    static Path repoRoot() {
        Path dir = Path.of("").toAbsolutePath();
        while (dir != null) {
            if (Files.isRegularFile(dir.resolve(AGENT_TOOLS_JAVA))) {
                return dir;
            }
            dir = dir.getParent();
        }
        throw new IllegalStateException("repository root not found");
    }

    static String read(Path rel) throws IOException {
        return Files.readString(repoRoot().resolve(rel), StandardCharsets.UTF_8);
    }

    /** Live catalog returned by the production static factory. */
    static List<Map<String, String>> catalog() {
        return AgentTools.catalog();
    }

    static Set<String> catalogKeys() {
        Set<String> keys = new LinkedHashSet<>();
        for (Map<String, String> entry : catalog()) {
            keys.add(entry.get("name"));
        }
        return keys;
    }

    /** Reflectively read the private static final RESUMABLE_TOOLS whitelist. */
    @SuppressWarnings("unchecked")
    static Set<String> resumableTools() throws Exception {
        Field field = AgentCheckpointService.class.getDeclaredField("RESUMABLE_TOOLS");
        field.setAccessible(true);
        return Set.copyOf((Set<String>) field.get(null));
    }

    /** Approval checkbox values hardcoded in the AgentView.vue HITL checkbox group. */
    static Set<String> vueApprovalValues() throws IOException {
        String vue = read(AGENT_VUE);
        Matcher group = APPROVAL_GROUP.matcher(vue);
        Set<String> values = new LinkedHashSet<>();
        if (group.find()) {
            Matcher v = CHECKBOX_VALUE.matcher(group.group(1));
            while (v.find()) {
                values.add(v.group(1));
            }
        }
        return values;
    }

    /** Every occurrence of a default enabledTools / approvalTools array in the Vue source. */
    static List<List<String>> vueDefaultArrays(String field) throws IOException {
        String vue = read(AGENT_VUE);
        List<List<String>> out = new ArrayList<>();
        Matcher m = DEFAULT_ARRAY.matcher(vue);
        while (m.find()) {
            if (!m.group(1).equals(field)) {
                continue;
            }
            String body = m.group(2);
            if (body.contains("...")) {
                continue; // edit-mode spread array (...(agent.approvalTools || [])), not a literal default
            }
            List<String> values = new ArrayList<>();
            Matcher q = QUOTED.matcher(body);
            while (q.find()) {
                values.add(q.group(1));
            }
            out.add(values);
        }
        return out;
    }
}
