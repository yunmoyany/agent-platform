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
 * <p>Matching is by column name (so {@code SELECT *} is covered too), normalized for case,
 * underscores, hyphens and whitespace. Non-sensitive columns and their values are left
 * untouched. Sensitive-column values are replaced with a fixed marker; null values on a
 * sensitive column are masked as well so the presence of a secret cannot be inferred.</p>
 */
public final class SqlResultMasker {

    /** Fixed replacement written to every masked sensitive column. */
    public static final String MASK = "***MASKED***";

    private SqlResultMasker() {
    }

    /**
     * Returns a copy of {@code rows} with sensitive columns masked. The input list and maps are
     * not mutated; {@code null} input is treated as an empty result.
     *
     * @param rows           query result rows (column name -> value)
     * @param maskedColumns normalized sensitive-column set (see {@code SqlToolProperties#normalizedMaskedColumns})
     */
    public static List<Map<String, Object>> maskRows(List<Map<String, Object>> rows, Set<String> maskedColumns) {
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
                if (column != null && maskedColumns.contains(normalize(column))) {
                    masked.put(column, MASK);
                } else {
                    masked.put(column, entry.getValue());
                }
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
