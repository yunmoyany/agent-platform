package com.agent.platform.mapper;

import com.agent.platform.entity.AiMessage;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;

/**
 * 消息表 Mapper
 * 继承 MyBatis-Plus BaseMapper,单表 CRUD 自动获得,无需手写 SQL
 */
public interface MessageMapper extends BaseMapper<AiMessage> {
}
