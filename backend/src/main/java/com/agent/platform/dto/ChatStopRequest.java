package com.agent.platform.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * Request body for {@code POST /api/chat/stop}: explicitly stops an in-flight resumable stream
 * (distinct from a network disconnect, which enters the reconnect grace period).
 */
@Data
public class ChatStopRequest {

    @NotBlank(message = "checkpointKey 不能为空")
    @Size(max = 64, message = "checkpointKey 过长")
    private String checkpointKey;
}
