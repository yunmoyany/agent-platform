package com.agent.platform.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("ai_mcp_server")
public class AiMcpServer {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long userId;
    private String name;
    private String description;
    private String transportType;
    private String endpointUrl;
    private String headersJson;
    private Integer enabled;
    private String lastSyncStatus;
    private String lastSyncError;
    private String toolsCacheJson;
    private LocalDateTime createdTime;
    private LocalDateTime updatedTime;
}
