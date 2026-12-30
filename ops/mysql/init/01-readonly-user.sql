-- =====================================================================
-- Text-to-SQL 专属只读数据库账号（MySQL 8.0）
--
-- 仅对 SafeSqlValidator 白名单内的 8 张分析/演示表授予 SELECT；
-- 严禁 GRANT SELECT ON agent_platform.* 全库授权，也禁止授予任何写权限。
-- 该账号不可访问 sys_user（密码哈希）与 ai_model_provider（api_key_enc 加密密钥列）。
--
-- 适用场景：MySQL 数据卷为空、容器首次初始化时，MySQL 官方镜像会自动按文件名
-- 顺序执行 /docker-entrypoint-initdb.d/ 下的 .sql 脚本。
-- 已有数据卷的部署（initdb 只在空卷首启执行）请改用同级目录上一级的
-- ops/mysql/provision-readonly-user.sql 手动授权。
--
-- 安全提示：下方 'AgentReadOnly#2026!' 仅为开箱即用的开发默认密码；
-- 生产环境务必通过后端环境变量 SQL_READONLY_DB_PASSWORD 注入强密码，
-- 并用 provision-readonly-user.sql 的流程在库内同步更新该账号密码。
-- =====================================================================

CREATE USER IF NOT EXISTS 'agent_readonly'@'%' IDENTIFIED BY 'AgentReadOnly#2026!';

-- 防御性清权：回收任何历史残留权限及 GRANT OPTION（新建账号默认无任何权限）
REVOKE ALL PRIVILEGES, GRANT OPTION FROM 'agent_readonly'@'%';

-- 逐张白名单表授予只读 SELECT。表集合必须与 SafeSqlValidator.ALLOWED_TABLES
-- 完全一致；单元测试 ReadOnlyGrantScriptTest 会解析本脚本并断言两侧集合相等。
GRANT SELECT ON agent_platform.ai_session        TO 'agent_readonly'@'%';
GRANT SELECT ON agent_platform.ai_message        TO 'agent_readonly'@'%';
GRANT SELECT ON agent_platform.ai_knowledge_base TO 'agent_readonly'@'%';
GRANT SELECT ON agent_platform.ai_document      TO 'agent_readonly'@'%';
GRANT SELECT ON agent_platform.ai_tool_log      TO 'agent_readonly'@'%';
GRANT SELECT ON agent_platform.ai_agent          TO 'agent_readonly'@'%';
GRANT SELECT ON agent_platform.ai_eval_run      TO 'agent_readonly'@'%';
GRANT SELECT ON agent_platform.demo_city        TO 'agent_readonly'@'%';

FLUSH PRIVILEGES;
