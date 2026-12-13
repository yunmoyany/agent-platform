package com.agent.platform.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("ai_agent")
public class AiAgent {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long userId;
    private String name;
    private String avatar;
    private String description;
    private String systemPrompt;
    private Long providerId;
    private String modelName;
    private Double temperature;
    private Integer maxHistory;
    private String enabledToolsJson;
    private String approvalToolsJson;
    private String mcpServerIdsJson;
    private String kbIdsJson;
    private Integer ragTopK;
    private Double ragThreshold;
    private Integer isBuiltin;
    private LocalDateTime createdTime;
    private LocalDateTime updatedTime;
}
