package com.agent.platform.common;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Masks sensitive columns in read-only SQL result rows before they are handed back to the LLM.
 *
 * <p>Matching is by output column label and (when available) original source column name / AST-resolved
 * source column mapping, so {@code SELECT password AS nickname} or {@code SELECT *} are both covered.
 * Matching normalizes case, underscores, hyphens and whitespace. Non-sensitive columns and their values
 * are left untouched. Sensitive-column values (including nulls) are replaced with a fixed marker.</p>
 */
public final class SqlResultMasker {

    /** Fixed replacement written to every masked sensitive column. */
    public static final String MASK = "***MASKED***";

    private SqlResultMasker() {
    }

    public static List<Map<String, Object>> maskRows(List<Map<String, Object>> rows, Set<String> maskedColumns) {
        return maskRows(rows, maskedColumns, null);
    }

    /**
     * Returns a copy of {@code rows} with sensitive columns masked, consulting an optional mapping of
     * output label -> original/source column name (e.g. from JDBC metadata or AST projection analysis)
     * in addition to output labels, while keeping the displayed output key (alias) unchanged.
     */
    public static List<Map<String, Object>> maskRows(List<Map<String, Object>> rows, Set<String> maskedColumns,
                                                     Map<String, String> sourceByLabel) {
        if (rows == null || rows.isEmpty() || maskedColumns == null || maskedColumns.isEmpty()) {
            return rows == null ? new ArrayList<>() : rows;
        }
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            if (row == null) {
                out.add(new LinkedHashMap<>());
                continue;
            }
            Map<String, Object> masked = new LinkedHashMap<>(row.size());
            for (Map.Entry<String, Object> entry : row.entrySet()) {
                String column = entry.getKey();
                boolean sensitiveLabel = column != null && maskedColumns.contains(normalize(column));
                boolean sensitiveSource = column != null && sourceByLabel != null
                        && maskedColumns.contains(normalize(sourceByLabel.get(column)));
                masked.put(column, (sensitiveLabel || sensitiveSource) ? MASK : entry.getValue());
            }
            out.add(masked);
        }
        return out;
    }

    /** Normalizes a column name: lowercase, with underscores/hyphens/spaces removed. */
    public static String normalize(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replace("_", "").replace("-", "").replace(" ", "")
                .trim().toLowerCase(Locale.ROOT);
    }
}
