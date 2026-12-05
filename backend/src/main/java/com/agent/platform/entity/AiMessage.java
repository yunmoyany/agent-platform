package com.agent.platform.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonFormat;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 消息实体(阶段 3:多轮记忆的原料)
 *
 * role 三值:
 *  - user      用户问题
 *  - assistant AI 回答(含 markdown)
 *  - tool      工具调用过程(为 ReAct 循环预留,阶段 5 日志会用上)
 *
 * 组装上下文时只取 user/assistant 两种,tool 消息是中间过程,不带入对话。
 */
@Data
@TableName("ai_message")
public class AiMessage {

    /** 主键 ID(数据库自增,同时作为消息先后顺序的排序依据) */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 所属会话 ID */
    private Long sessionId;

    /** 角色:user / assistant / tool */
    private String role;

    /** 消息内容 */
    private String content;

    /** 消息发送时间 */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime createdTime;
}
