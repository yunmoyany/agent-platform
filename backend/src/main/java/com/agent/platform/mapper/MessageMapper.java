package com.agent.platform.mapper;

import com.agent.platform.entity.AiMessage;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.Map;

@Mapper
public interface MessageMapper extends BaseMapper<AiMessage> {

    @Select("""
            SELECT
                COUNT(*) AS totalMessages,
                COALESCE(SUM(prompt_tokens), 0) AS promptTokens,
                COALESCE(SUM(completion_tokens), 0) AS completionTokens
            FROM ai_message
            WHERE user_id = #{userId} AND role = 'assistant'
            """)
    Map<String, Object> summarizeAssistantTokensByUser(@Param("userId") Long userId);
}
