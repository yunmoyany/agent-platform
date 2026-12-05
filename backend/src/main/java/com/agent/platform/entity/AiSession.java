package com.agent.platform.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonFormat;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 会话实体(阶段 3:会话记忆的载体)
 *
 * 一个会话 = 一次"多轮对话"。会话下挂着一串 ai_message 消息,
 * 历史持久化后:关掉页面再打开,还能继续之前的对话。
 */
@Data
@TableName("ai_session")
public class AiSession {

    /** 主键 ID(数据库自增) */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 会话标题:首条用户消息自动生成(取前 20 字) */
    private String title;

    /** 使用的模型,默认 glm-4-flash */
    private String model;

    /** 消息数(每次追加消息 +1,列表页可展示"共 N 条") */
    private Integer messageCount;

    /** 创建时间 */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime createdTime;

    /** 最后更新时间(会话列表按它倒序排序) */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime updatedTime;
}
