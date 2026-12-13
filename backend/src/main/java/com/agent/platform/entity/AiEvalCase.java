package com.agent.platform.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("ai_eval_case")
public class AiEvalCase {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long datasetId;
    private String query;
    private String expectedKeyword;
    private String expectedDocName;
    private String referenceAnswer;
    private LocalDateTime createdTime;
}
