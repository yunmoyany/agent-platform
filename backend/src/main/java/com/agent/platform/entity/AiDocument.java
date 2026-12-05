package com.agent.platform.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonFormat;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 知识库文档(阶段 4:ai_document 表)
 *
 * 只存元数据(文件名/片段数/状态);向量本体在 SimpleVectorStore
 * 的本地持久化文件里,片段内容在 ai_chunk 表。
 */
@Data
@TableName("ai_document")
public class AiDocument {

    /** 主键 ID(数据库自增) */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 原始文件名 */
    private String filename;

    /** 切分后的片段数 */
    private Integer chunkCount;

    /** 0=处理中 1=已完成 2=失败 */
    private Integer status;

    /** 上传时间 */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime createdTime;
}
