package com.agent.platform.schema;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Flyway 迁移脚本与 MyBatis-Plus 实体映射的一致性守护测试（纯静态解析，不连库）。
 *
 * <p>覆盖：
 * <ul>
 *   <li>每个实体对应的表在迁移脚本最终结构中存在；</li>
 *   <li>实体每个持久化字段映射出的列都存在于该表最终列集合；</li>
 *   <li>反向：表上 NOT NULL 且无默认值的列，实体必须有对应字段（自增主键/自动填充除外）；</li>
 *   <li>索引/唯一键引用的列必须存在于该表最终列集合；</li>
 *   <li>application.yml 中下划线转驼峰开关确实开启；</li>
 *   <li>Mapper 注解 SQL 引用的表名都在已知表集合内。</li>
 * </ul>
 */
class SchemaConsistencyGuardTest {

    private static Path root;
    private static Map<String, SchemaGuardSupport.TableSchema> schemas;
    private static List<SchemaGuardSupport.EntityMapping> entities;
    private static Path applicationYml;

    @BeforeAll
    static void loadSchema() throws Exception {
        root = SchemaGuardSupport.locateModuleRoot();
        Path migrationDir = SchemaGuardSupport.migrationDir(root);
        assertTrue(Files.isDirectory(migrationDir),
                "迁移脚本目录不存在: " + migrationDir);
        schemas = SchemaGuardSupport.parseAllMigrations(migrationDir);
        entities = SchemaGuardSupport.scanEntities(SchemaGuardSupport.entityDir(root));
        applicationYml = SchemaGuardSupport.applicationYml(root);
    }

    @Test
    void migrationScriptsAndEntitiesAreDiscovered() {
        assertFalse(schemas.isEmpty(), "迁移脚本中未解析到任何表");
        assertFalse(entities.isEmpty(), "未扫描到任何带 @TableName 的实体类");
        System.out.printf("[schema-guard] 解析到 DDL 表数量=%d, 实体数量=%d%n",
                schemas.size(), entities.size());
    }

    @Test
    void everyEntityMapsToExistingTable() {
        List<String> missing = new ArrayList<>();
        for (SchemaGuardSupport.EntityMapping entity : entities) {
            if (!schemas.containsKey(entity.tableName())) {
                missing.add(entity.simpleClassName() + " -> " + entity.tableName());
            }
        }
        assertTrue(missing.isEmpty(),
                "以下实体对应的表在迁移脚本中不存在: " + missing);
    }

    @Test
    void everyPersistentFieldColumnExistsInDdl() {
        List<String> mismatches = new ArrayList<>();
        for (SchemaGuardSupport.EntityMapping entity : entities) {
            SchemaGuardSupport.TableSchema table = schemas.get(entity.tableName());
            assertNotNull(table, "实体 " + entity.simpleClassName() + " 对应表缺失: " + entity.tableName());
            for (Map.Entry<String, String> e : entity.fieldToColumn().entrySet()) {
                String column = e.getValue();
                if (!table.columns().containsKey(column)) {
                    mismatches.add(entity.simpleClassName()
                            + " 字段 " + e.getKey() + " -> 列 " + column
                            + " 在表 " + table.name() + " 的最终列集合中不存在");
                }
            }
        }
        assertTrue(mismatches.isEmpty(),
                "实体字段与迁移列不一致: \n  - " + String.join("\n  - ", mismatches));
    }

    @Test
    void ddlNonNullColumnsAreCoveredByEntities() {
        List<String> gaps = new ArrayList<>();
        for (SchemaGuardSupport.EntityMapping entity : entities) {
            SchemaGuardSupport.TableSchema table = schemas.get(entity.tableName());
            assertNotNull(table);
            Set<String> entityColumns = new HashSet<>(entity.fieldToColumn().values());
            for (SchemaGuardSupport.ColumnDef column : table.columns().values()) {
                if (!column.notNullNoDefault()) {
                    continue; // 可空或有默认值，实体可以不映射
                }
                if (column.autoIncrement()) {
                    continue; // 自增主键，由数据库生成
                }
                if (!entityColumns.contains(column.name())) {
                    gaps.add(table.name() + " 列 " + column.name()
                            + " (NOT NULL 无默认值) 在实体 " + entity.simpleClassName() + " 中缺少对应字段");
                }
            }
        }
        assertTrue(gaps.isEmpty(),
                "表上 NOT NULL 无默认值的列未被实体覆盖: \n  - " + String.join("\n  - ", gaps));
    }

    @Test
    void indexColumnsExistInTable() {
        List<String> bad = new ArrayList<>();
        for (SchemaGuardSupport.TableSchema table : schemas.values()) {
            for (SchemaGuardSupport.IndexRef index : table.indexes()) {
                for (String column : index.columns()) {
                    if (!table.columns().containsKey(column)) {
                        bad.add("表 " + table.name() + " 索引 " + index.name()
                                + " 引用了不存在的列 " + column);
                    }
                }
            }
        }
        assertTrue(bad.isEmpty(),
                "索引引用了不存在的列: \n  - " + String.join("\n  - ", bad));
    }

    @Test
    void underscoreToCamelCaseIsEnabled() throws Exception {
        assertTrue(Files.isRegularFile(applicationYml), "application.yml 不存在: " + applicationYml);
        assertTrue(SchemaGuardSupport.isUnderscoreCamelCaseEnabled(applicationYml),
                "application.yml 未开启 mybatis-plus.configuration.map-underscore-to-camel-case: true，"
                        + "实体驼峰字段将无法正确映射下划线列");
    }

    @Test
    void mapperAnnotationSqlReferencesKnownTables() throws Exception {
        List<String> referenced = SchemaGuardSupport.mapperReferencedTables(SchemaGuardSupport.mapperDir(root));
        Set<String> unknown = new HashSet<>();
        for (String table : referenced) {
            if (!schemas.containsKey(table)) {
                unknown.add(table);
            }
        }
        assertTrue(unknown.isEmpty(),
                "Mapper 注解 SQL 引用了迁移脚本中不存在的表: " + unknown);
        System.out.printf("[schema-guard] Mapper 注解 SQL 引用表数量=%d, 未知表数量=%d%n",
                referenced.size(), unknown.size());
    }

    @Test
    void entityAndDdlCountsAreRecorded() {
        // 显式记录数量，便于 CI 日志核对；出现非预期增减时人工确认是否漏同步。
        System.out.printf("[schema-guard] 最终核对: DDL 表=%d, 实体=%d%n",
                schemas.size(), entities.size());
        assertTrue(schemas.size() >= 1 && entities.size() >= 1);
    }
}
