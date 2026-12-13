package com.agent.platform.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("ai_eval_run")
public class AiEvalRun {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long userId;
    private Long datasetId;
    private Long kbId;
    private Integer topK;
    private Double threshold;
    private Integer totalCases;
    private Double vectorRecall;
    private Double keywordRecall;
    private Double hybridRecall;
    private Double vectorMrr;
    private Double keywordMrr;
    private Double hybridMrr;
    private Long vectorAvgMs;
    private Long keywordAvgMs;
    private Long hybridAvgMs;
    private String detailsJson;
    private LocalDateTime createdTime;
}
