package com.agent.platform.mapper;

import com.agent.platform.entity.AiCheckpointStream;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface CheckpointStreamMapper extends BaseMapper<AiCheckpointStream> {

    /**
     * Row-locking read used by {@code CheckpointStreamService#appendEvent} to allocate the next
     * {@code seq} atomically inside a single transaction. MySQL InnoDB takes an exclusive row lock;
     * must only be called inside a transaction.
     */
    @Select("SELECT * FROM ai_checkpoint_stream WHERE checkpoint_key = #{checkpointKey} FOR UPDATE")
    AiCheckpointStream selectForUpdate(@Param("checkpointKey") String checkpointKey);
}
