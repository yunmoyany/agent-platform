-- =====================================================================
-- 已有数据卷部署：手动创建/授权 Text-to-SQL 专属只读账号（MySQL 8.0）
--
-- 背景：Docker MySQL 镜像的 /docker-entrypoint-initdb.d/ 只在数据卷为空、
-- 容器首次启动时自动执行一次；已存在数据卷的部署不会再次运行 init 脚本，
-- 因此必须在库内手动执行本脚本完成授权（这是常见部署坑，两手都要准备）。
--
-- 执行方式（使用具备 GRANT 权限的 root/管理员账号）：
--   mysql -h <mysql-host> -P 3306 -u root -p agent_platform < ops/mysql/provision-readonly-user.sql
--
-- 执行前必改：
--   1. 将下方 <REPLACE_WITH_READONLY_PASSWORD> 替换为强密码；
--   2. 若数据库名不是默认 agent_platform，把 GRANT 语句中的 schema 名一并替换；
--   3. 后端环境变量保持一致：
--        SQL_READONLY_DB_USERNAME=agent_readonly
--        SQL_READONLY_DB_PASSWORD=<与上一步同一密码>
--
-- 权限边界：仅授予 8 张白名单表的 SELECT；不可访问 sys_user、
-- ai_model_provider 等敏感表，更无 DDL/DML/DCL 权限。
-- 表集合与 SafeSqlValidator.ALLOWED_TABLES 完全一致（单测做集合相等断言）。
-- =====================================================================

CREATE USER IF NOT EXISTS 'agent_readonly'@'%' IDENTIFIED BY '<REPLACE_WITH_READONLY_PASSWORD>';

-- 防御性清权：回收任何历史残留权限及 GRANT OPTION
REVOKE ALL PRIVILEGES, GRANT OPTION FROM 'agent_readonly'@'%';

GRANT SELECT ON agent_platform.ai_session        TO 'agent_readonly'@'%';
GRANT SELECT ON agent_platform.ai_message        TO 'agent_readonly'@'%';
GRANT SELECT ON agent_platform.ai_knowledge_base TO 'agent_readonly'@'%';
GRANT SELECT ON agent_platform.ai_document      TO 'agent_readonly'@'%';
GRANT SELECT ON agent_platform.ai_tool_log      TO 'agent_readonly'@'%';
GRANT SELECT ON agent_platform.ai_agent          TO 'agent_readonly'@'%';
GRANT SELECT ON agent_platform.ai_eval_run      TO 'agent_readonly'@'%';
GRANT SELECT ON agent_platform.demo_city        TO 'agent_readonly'@'%';

FLUSH PRIVILEGES;

-- 验证授权（应仅列出上述 8 张表的 SELECT）：
--   SHOW GRANTS FOR 'agent_readonly'@'%';
