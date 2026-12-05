package com.agent.platform.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 知识库片段(阶段 4:ai_chunk 表)
 *
 * 存片段文本 + 向量库里的 chunk_id,用于:
 *  - 删除文档时精确删除对应向量
 *  - 回答时展示"引用来源"(检索到的片段原文)
 */
@Data
@TableName("ai_chunk")
public class AiChunk {

    /** 主键 ID(数据库自增) */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 所属文档 ID(关联 ai_document.id) */
    private Long docId;

    /** 片段在文档内的序号(从 0 开始,决定引用展示顺序) */
    private Integer chunkIndex;

    /** 向量库中的文档 ID,格式 doc-{docId}-{index} */
    private String chunkId;

    /** 片段文本内容(检索命中后作为引用原文返回) */
    private String content;

    /** 入库时间 */
    private LocalDateTime createdTime;
}
