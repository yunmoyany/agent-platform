package com.agent.platform.common;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 应用启动后幂等补齐 Text-to-SQL 只读账号的表级 SELECT 授权。
 *
 * <p>背景（首启时序冲突）：MySQL 官方镜像在数据卷为空时，会在后端应用启动、Flyway 建表
 * <strong>之前</strong>执行 {@code /docker-entrypoint-initdb.d/} 下的初始化 SQL。此时业务表
 * 尚未创建，init 脚本里的逐表 {@code GRANT SELECT} 会触发 ERROR 1146 并中止首启。因此
 * {@code ops/mysql/init/01-readonly-user.sql} 把逐表授权封装成一个
 * {@code SQL SECURITY DEFINER} 存储过程（仅对已存在的表授权，缺表跳过），并保留在库内。
 * 本 Runner 在 Flyway 建表完成、应用就绪后回调该过程，把 8 张白名单表的 SELECT 授权补齐。</p>
 *
 * <p>过程体内 GRANT 以 DEFINER(root) 权限执行，应用账号无需 GRANT OPTION；本 Runner 走主
 * 数据源（应用账号）连接即可。任何异常（例如已有数据卷部署、过程由 provision 脚本手动
 * 授权后不存在）都只记录 WARN，不阻断应用启动。</p>
 */
@Slf4j
@Component
public class ReadonlyGrantInitializer implements ApplicationRunner {

    /** 与 ops/mysql/init/01-readonly-user.sql 中创建的补齐过程名保持一致。 */
    static final String BACKFILL_PROCEDURE = "sp_agent_readonly_grant";

    private final JdbcTemplate jdbcTemplate;

    public ReadonlyGrantInitializer(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            jdbcTemplate.execute("CALL " + BACKFILL_PROCEDURE + "()");
            log.info("Read-only account SELECT grant backfill invoked via routine {}.",
                    BACKFILL_PROCEDURE);
        } catch (Exception e) {
            // 已有数据卷部署可能未创建该过程（授权由 provision-readonly-user.sql 手动完成）；
            // 连接暂不可用等也不应阻断启动。仅记录消息，不打印凭据或连接串。
            log.warn("Read-only account grant backfill skipped: {}", e.getMessage());
        }
    }
}
