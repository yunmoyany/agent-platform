package com.agent.platform.mapper;

import com.agent.platform.entity.AiAgent;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface AgentMapper extends BaseMapper<AiAgent> {
}
