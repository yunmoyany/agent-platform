package com.agent.platform.mapper;

import com.agent.platform.entity.AiSession;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

/**
 * 会话表 Mapper(MyBatis-Plus 单表 CRUD 全免费)
 * 继承 BaseMapper 后 insert/selectById/updateById/deleteById 直接可用
 */
public interface SessionMapper extends BaseMapper<AiSession> {

    /**
     * Atomic counter increment: avoids read-modify-write lost updates under concurrent turns.
     */
    @Update("UPDATE ai_session SET message_count = COALESCE(message_count, 0) + 1 WHERE id = #{id}")
    int incrementMessageCount(@Param("id") Long id);
}
