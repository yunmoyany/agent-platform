-- =====================================================================
-- Text-to-SQL 专属只读数据库账号（MySQL 8.0）
--
-- 仅对 SafeSqlValidator 白名单内的 8 张分析/演示表授予 SELECT；
-- 严禁 GRANT SELECT ON agent_platform.* 全库授权，也禁止授予任何写权限。
-- 该账号不可访问 sys_user（密码哈希）与 ai_model_provider（api_key_enc 加密密钥列）。
--
-- 首启时序（重要）：MySQL 官方镜像在数据卷为空时，会在后端 Java 应用启动、Flyway 建表
-- 之前，于临时服务器阶段按文件名顺序执行 /docker-entrypoint-initdb.d/ 下的 .sql。
-- 此时 ai_session、ai_message 等 8 张业务表尚未由 Flyway V1/V2 创建，若对不存在的表
-- 直接执行表级 GRANT SELECT，MySQL 8.0 会报 ERROR 1146 (Table doesn't exist)，且
-- entrypoint 未加 --force，整条 initdb 中止、MySQL 容器首启退出 1。
--
-- 因此逐表 GRANT 被封装进一个 SQL SECURITY DEFINER(root) 存储过程：过程内部先查
-- information_schema.tables，仅对“已存在”的表授权；首启缺表时静默跳过，不报错。
-- 存储过程保留在库内，后端应用启动（Flyway 建表完成）后由
-- backend/.../common/ReadonlyGrantInitializer 回调该过程补齐授权。过程内 GRANT 以
-- DEFINER(root) 权限执行，应用账号无需 GRANT OPTION。
--
-- 已有数据卷的部署（initdb 只在空卷首启执行一次）请改用同级目录上一级的
-- ops/mysql/provision-readonly-user.sql 手动授权。
--
-- 安全提示：下方 'AgentReadOnly#2026!' 仅为开箱即用的开发默认密码；
-- 生产环境务必通过后端环境变量 SQL_READONLY_DB_PASSWORD 注入强密码，
-- 并用 provision-readonly-user.sql 的流程在库内同步更新该账号密码。
-- =====================================================================

CREATE USER IF NOT EXISTS 'agent_readonly'@'%' IDENTIFIED BY 'AgentReadOnly#2026!';

-- 防御性清权：回收任何历史残留权限及 GRANT OPTION（新建账号默认无任何权限）
REVOKE ALL PRIVILEGES, GRANT OPTION FROM 'agent_readonly'@'%';

-- 幂等补齐过程：遍历 8 张白名单表，仅对 information_schema 中已存在的表授予 SELECT；
-- 表尚不存在时跳过。表集合必须与 SafeSqlValidator.ALLOWED_TABLES 完全一致；
-- 单元测试 ReadOnlyGrantScriptTest / GrantWhitelistConsistencyTest 会解析本脚本并断言
-- 两侧集合相等。
DROP PROCEDURE IF EXISTS sp_agent_readonly_grant;

DELIMITER //
CREATE PROCEDURE sp_agent_readonly_grant()
    SQL SECURITY DEFINER
    COMMENT 'Idempotent backfill of SELECT grants on the 8 Text-to-SQL whitelist tables; skips tables that do not exist yet.'
BEGIN
    IF EXISTS (SELECT 1 FROM information_schema.tables
               WHERE table_schema = DATABASE() AND table_name = 'ai_session') THEN
        SET @grant_sql = 'GRANT SELECT ON agent_platform.ai_session TO ''agent_readonly''@''%''';
        PREPARE grant_stmt FROM @grant_sql;
        EXECUTE grant_stmt;
        DEALLOCATE PREPARE grant_stmt;
    END IF;

    IF EXISTS (SELECT 1 FROM information_schema.tables
               WHERE table_schema = DATABASE() AND table_name = 'ai_message') THEN
        SET @grant_sql = 'GRANT SELECT ON agent_platform.ai_message TO ''agent_readonly''@''%''';
        PREPARE grant_stmt FROM @grant_sql;
        EXECUTE grant_stmt;
        DEALLOCATE PREPARE grant_stmt;
    END IF;

    IF EXISTS (SELECT 1 FROM information_schema.tables
               WHERE table_schema = DATABASE() AND table_name = 'ai_knowledge_base') THEN
        SET @grant_sql = 'GRANT SELECT ON agent_platform.ai_knowledge_base TO ''agent_readonly''@''%''';
        PREPARE grant_stmt FROM @grant_sql;
        EXECUTE grant_stmt;
        DEALLOCATE PREPARE grant_stmt;
    END IF;

    IF EXISTS (SELECT 1 FROM information_schema.tables
               WHERE table_schema = DATABASE() AND table_name = 'ai_document') THEN
        SET @grant_sql = 'GRANT SELECT ON agent_platform.ai_document TO ''agent_readonly''@''%''';
        PREPARE grant_stmt FROM @grant_sql;
        EXECUTE grant_stmt;
        DEALLOCATE PREPARE grant_stmt;
    END IF;

    IF EXISTS (SELECT 1 FROM information_schema.tables
               WHERE table_schema = DATABASE() AND table_name = 'ai_tool_log') THEN
        SET @grant_sql = 'GRANT SELECT ON agent_platform.ai_tool_log TO ''agent_readonly''@''%''';
        PREPARE grant_stmt FROM @grant_sql;
        EXECUTE grant_stmt;
        DEALLOCATE PREPARE grant_stmt;
    END IF;

    IF EXISTS (SELECT 1 FROM information_schema.tables
               WHERE table_schema = DATABASE() AND table_name = 'ai_agent') THEN
        SET @grant_sql = 'GRANT SELECT ON agent_platform.ai_agent TO ''agent_readonly''@''%''';
        PREPARE grant_stmt FROM @grant_sql;
        EXECUTE grant_stmt;
        DEALLOCATE PREPARE grant_stmt;
    END IF;

    IF EXISTS (SELECT 1 FROM information_schema.tables
               WHERE table_schema = DATABASE() AND table_name = 'ai_eval_run') THEN
        SET @grant_sql = 'GRANT SELECT ON agent_platform.ai_eval_run TO ''agent_readonly''@''%''';
        PREPARE grant_stmt FROM @grant_sql;
        EXECUTE grant_stmt;
        DEALLOCATE PREPARE grant_stmt;
    END IF;

    IF EXISTS (SELECT 1 FROM information_schema.tables
               WHERE table_schema = DATABASE() AND table_name = 'demo_city') THEN
        SET @grant_sql = 'GRANT SELECT ON agent_platform.demo_city TO ''agent_readonly''@''%''';
        PREPARE grant_stmt FROM @grant_sql;
        EXECUTE grant_stmt;
        DEALLOCATE PREPARE grant_stmt;
    END IF;

    FLUSH PRIVILEGES;
END //
DELIMITER ;

-- 应用账号（默认 agent）在后端启动后可回调该过程；过程体内 GRANT 以 DEFINER(root)
-- 权限执行，因此这里只需授予应用账号对该过程的 EXECUTE 权限，无需 GRANT OPTION。
GRANT EXECUTE ON PROCEDURE agent_platform.sp_agent_readonly_grant TO 'agent'@'%';

-- 首启调用：此刻业务表尚未创建，过程内部逐表跳过，不报错；过程保留在库内供后端回调。
CALL sp_agent_readonly_grant();

FLUSH PRIVILEGES;
