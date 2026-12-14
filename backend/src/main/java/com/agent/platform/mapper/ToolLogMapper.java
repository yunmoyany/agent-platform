package com.agent.platform.mapper;

import com.agent.platform.entity.AiToolLog;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;
import java.util.Map;

@Mapper
public interface ToolLogMapper extends BaseMapper<AiToolLog> {

    @Select("""
            SELECT
                COUNT(*) AS totalCalls,
                COALESCE(SUM(CASE WHEN status = 'SUCCESS' THEN 1 ELSE 0 END), 0) AS successCalls,
                COALESCE(ROUND(AVG(cost_time_ms)), 0) AS avgLatencyMs
            FROM ai_tool_log
            WHERE user_id = #{userId}
            """)
    Map<String, Object> summarizeByUser(@Param("userId") Long userId);

    @Select("""
            SELECT tool_name AS toolName, COUNT(*) AS cnt
            FROM ai_tool_log
            WHERE user_id = #{userId}
            GROUP BY tool_name
            ORDER BY cnt DESC
            LIMIT 8
            """)
    List<Map<String, Object>> topToolsByUser(@Param("userId") Long userId);
}
