package com.agent.platform.mapper;

import com.agent.platform.entity.AiChunk;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;

/**
 * 知识库片段 Mapper
 * 继承 MyBatis-Plus BaseMapper,单表 CRUD(含批量插入 insert(Collection))自动获得,无需手写 SQL
 */
public interface ChunkMapper extends BaseMapper<AiChunk> {
}
