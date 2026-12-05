package com.agent.platform.mapper;

import com.agent.platform.entity.AiDocument;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;

/**
 * 知识库文档 Mapper
 * 继承 MyBatis-Plus BaseMapper,单表 CRUD 自动获得,无需手写 SQL
 */
public interface DocumentMapper extends BaseMapper<AiDocument> {
}
