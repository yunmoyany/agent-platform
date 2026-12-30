package com.agent.platform.metricguard;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Structural guard for {@code ops/grafana-dashboard.json}: the file must be valid JSON, expose a
 * non-empty panel list, and every panel must carry a title, a grid position and an expression
 * target. Pure JSON parsing, no Grafana connection.
 */
class DashboardJsonStructureGuardTest {

    private static JsonNode dashboard() throws Exception {
        String json = MetricGuardSupport.read(Path.of("ops", "grafana-dashboard.json"));
        return MetricGuardSupport.JSON.readTree(json);
    }

    @Test
    void dashboardJsonParsesAndExposesNonEmptyPanels() throws Exception {
        JsonNode dashboard = dashboard();
        assertNotNull(dashboard, "dashboard JSON must parse to a non-null tree");
        JsonNode panels = dashboard.path("panels");
        assertTrue(panels.isArray(), "dashboard must declare a panels array");
        assertFalse(panels.isEmpty(), "dashboard must define at least one panel");
        assertTrue(panels.size() >= 5, "expected the RAG/resilience dashboard to carry a handful of panels");
    }

    @Test
    void dashboardCarriesRequiredIdentityFields() throws Exception {
        JsonNode dashboard = dashboard();
        assertFalse(dashboard.path("title").asText().isBlank(), "dashboard must have a title");
        assertFalse(dashboard.path("uid").asText().isBlank(), "dashboard must have a uid");
    }

    @Test
    void everyPanelHasTitleAndGridPos() throws Exception {
        JsonNode panels = dashboard().path("panels");
        for (JsonNode panel : panels) {
            String title = panel.path("title").asText("");
            assertFalse(title.isBlank(), "panel " + panel.path("id").asText("?") + " must have a title");
            JsonNode grid = panel.path("gridPos");
            assertTrue(grid.isObject(), "panel[" + title + "] must declare a gridPos object");
            for (String coord : new String[]{"x", "y", "w", "h"}) {
                assertTrue(grid.has(coord), "panel[" + title + "] gridPos missing " + coord);
            }
        }
    }

    @Test
    void everyTargetExprIsTextualAndNonBlank() throws Exception {
        JsonNode panels = dashboard().path("panels");
        int targets = 0;
        for (JsonNode panel : panels) {
            JsonNode targetList = panel.path("targets");
            assertTrue(targetList.isArray() && !targetList.isEmpty(),
                    "panel[" + panel.path("title").asText("?") + "] must define at least one target");
            for (JsonNode target : targetList) {
                JsonNode expr = target.path("expr");
                assertTrue(expr.isTextual(), "panel[" + panel.path("title").asText("?") + "] target expr must be a string");
                assertFalse(expr.asText().isBlank(), "panel[" + panel.path("title").asText("?") + "] target expr must not be blank");
                targets++;
            }
        }
        assertTrue(targets >= panels.size(), "every panel should carry at least one queried target");
    }

    @Test
    void panelCountMatchesKnownObservabilitySurface() throws Exception {
        JsonNode panels = dashboard().path("panels");
        assertEquals(10, panels.size(), "dashboard panel count drifted; update the guard if the dashboard was extended");
    }
}
