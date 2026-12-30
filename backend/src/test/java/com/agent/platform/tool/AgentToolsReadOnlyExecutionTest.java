package com.agent.platform.tool;

import com.agent.platform.mapper.CityMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.*;

/**
 * Verifies the Text-to-SQL execution path: validated SELECTs run through the dedicated
 * read-only {@link JdbcTemplate} wrapped by the SQL-tool {@link TransactionTemplate}, while
 * AST validation failures are rejected before touching any database resource.
 */
class AgentToolsReadOnlyExecutionTest {

    @AfterEach
    void clearContext() {
        ToolContextHolder.clear();
    }

    @Test
    void queryRunsThroughReadOnlyTxTemplateAndDedicatedJdbcTemplate() {
        CityMapper cityMapper = mock(CityMapper.class);
        JdbcTemplate sqlJdbc = mock(JdbcTemplate.class);
        TransactionTemplate tx = mock(TransactionTemplate.class);

        // 模拟事务模板：在回调内执行 SQL，不真正开启事务
        when(tx.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<?> callback = invocation.getArgument(0);
            return callback.doInTransaction(mock(TransactionStatus.class));
        });
        when(sqlJdbc.query(anyString(), any(ResultSetExtractor.class))).thenReturn(List.of(
                Map.of("tool_name", "web_search", "cnt", 5L)));

        AgentTools tools = new AgentTools(cityMapper, sqlJdbc, tx, new ObjectMapper());
        ToolContextHolder.bind(7L);

        String result = tools.executeReadOnlySql(
                "SELECT tool_name, COUNT(*) AS cnt FROM ai_tool_log GROUP BY tool_name");

        assertTrue(result.contains("web_search"), "结果应包含查询出的工具名: " + result);
        // 多租户重写条件必须进入最终 SQL
        verify(sqlJdbc).query(argThat((String sql) -> sql.contains("ai_tool_log.user_id = 7")),
                any(ResultSetExtractor.class));
        verify(tx).execute(any());
        verifyNoInteractions(cityMapper);
    }

    @Test
    void validatorFailureIsRejectedBeforeAnyDatabaseCall() {
        CityMapper cityMapper = mock(CityMapper.class);
        JdbcTemplate sqlJdbc = mock(JdbcTemplate.class);
        TransactionTemplate tx = mock(TransactionTemplate.class);

        AgentTools tools = new AgentTools(cityMapper, sqlJdbc, tx, new ObjectMapper());
        ToolContextHolder.bind(7L);

        String result = tools.executeReadOnlySql("SELECT * FROM sys_user");

        assertTrue(result.contains("失败"), "校验失败应返回错误提示: " + result);
        verifyNoInteractions(sqlJdbc);
        verifyNoInteractions(tx);
    }
}
