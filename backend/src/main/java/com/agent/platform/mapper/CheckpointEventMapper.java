package com.agent.platform.mapper;

import com.agent.platform.entity.AiCheckpointEvent;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface CheckpointEventMapper extends BaseMapper<AiCheckpointEvent> {
}
