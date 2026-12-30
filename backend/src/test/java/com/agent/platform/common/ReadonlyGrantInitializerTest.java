package com.agent.platform.common;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * Isolated unit tests for {@link ReadonlyGrantInitializer}: no real Spring context or database.
 */
class ReadonlyGrantInitializerTest {

    @Test
    void runInvokesBackfillProcedureOnPrimaryTemplate() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        ReadonlyGrantInitializer initializer = new ReadonlyGrantInitializer(jdbcTemplate);

        initializer.run(null);

        verify(jdbcTemplate).execute("CALL " + ReadonlyGrantInitializer.BACKFILL_PROCEDURE + "()");
    }

    @Test
    void runSwallowsBackfillFailureAndDoesNotBlockStartup() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        doThrow(new IllegalStateException("routine missing")).when(jdbcTemplate)
                .execute("CALL " + ReadonlyGrantInitializer.BACKFILL_PROCEDURE + "()");
        ReadonlyGrantInitializer initializer = new ReadonlyGrantInitializer(jdbcTemplate);

        // 已有数据卷部署或数据库暂不可用时，回退补齐失败不得阻断应用启动。
        assertDoesNotThrow(() -> initializer.run(null));
    }
}
