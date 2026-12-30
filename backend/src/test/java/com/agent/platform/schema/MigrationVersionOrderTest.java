package com.agent.platform.schema;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Flyway 迁移脚本命名与版本号守护测试（纯文件系统扫描，不连库）。
 *
 * <p>覆盖：
 * <ul>
 *   <li>文件名格式必须匹配 {@code ^V\d+__[^/]+\.sql$}；</li>
 *   <li>版本号（V 后的数字）全局唯一，防止并行分支合并后出现两个 {@code V5}；</li>
 *   <li>版本号从 1 开始连续递增（Flyway 基线 0，建议不留版本空洞）。</li>
 * </ul>
 */
class MigrationVersionOrderTest {

    private static final Pattern FILE_NAME = Pattern.compile("^V(\\d+)__[^/]+\\.sql$");
    private static final Pattern VERSION = Pattern.compile("^V(\\d+)__");

    private static Path migrationDir;
    private static List<String> sqlFiles;

    @BeforeAll
    static void load() throws Exception {
        Path root = SchemaGuardSupport.locateModuleRoot();
        migrationDir = SchemaGuardSupport.migrationDir(root);
        assertTrue(Files.isDirectory(migrationDir), "迁移脚本目录不存在: " + migrationDir);
        sqlFiles = Files.list(migrationDir)
                .filter(p -> p.getFileName().toString().toLowerCase().endsWith(".sql"))
                .map(p -> p.getFileName().toString())
                .sorted()
                .toList();
    }

    @Test
    void flywayFileNamesMatchConvention() {
        assertFalse(sqlFiles.isEmpty(), "迁移脚本目录中没有 .sql 文件");
        List<String> bad = new ArrayList<>();
        for (String name : sqlFiles) {
            if (!FILE_NAME.matcher(name).matches()) {
                bad.add(name);
            }
        }
        assertTrue(bad.isEmpty(),
                "以下 Flyway 文件名不符合 V<版本号>__<描述>.sql 规范: " + bad);
    }

    @Test
    void flywayVersionsAreUnique() {
        Map<Long, List<String>> byVersion = new HashMap<>();
        for (String name : sqlFiles) {
            Matcher m = VERSION.matcher(name);
            if (m.find()) {
                long version = Long.parseLong(m.group(1));
                byVersion.computeIfAbsent(version, k -> new ArrayList<>()).add(name);
            }
        }
        List<String> duplicates = new ArrayList<>();
        for (Map.Entry<Long, List<String>> e : byVersion.entrySet()) {
            if (e.getValue().size() > 1) {
                duplicates.add("V" + e.getKey() + " -> " + e.getValue());
            }
        }
        assertTrue(duplicates.isEmpty(),
                "Flyway 版本号重复（并行分支合并撞车）: \n  - " + String.join("\n  - ", duplicates));
    }

    @Test
    void flywayVersionsAreContiguousFromOne() {
        Set<Long> versions = new HashSet<>();
        for (String name : sqlFiles) {
            Matcher m = VERSION.matcher(name);
            if (m.find()) {
                versions.add(Long.parseLong(m.group(1)));
            }
        }
        List<Long> gaps = new ArrayList<>();
        for (long v = 1; v <= versions.size(); v++) {
            if (!versions.contains(v)) {
                gaps.add(v);
            }
        }
        assertTrue(gaps.isEmpty(),
                "Flyway 版本号存在空洞（期望 1.." + versions.size() + " 连续），缺失版本: " + gaps);
        assertEquals(versions.size(), sqlFiles.size(), "版本号集合与文件数量不一致");
    }
}
