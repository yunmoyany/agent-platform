package com.agent.platform.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("ai_model_provider")
public class AiModelProvider {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long userId;
    private String name;
    private String providerType;
    private String baseUrl;
    private String completionsPath;
    private String apiKeyEnc;
    private String defaultModel;
    private String modelsJson;
    private Integer isSystem;
    private Integer enabled;
    private LocalDateTime createdTime;
    private LocalDateTime updatedTime;
}
