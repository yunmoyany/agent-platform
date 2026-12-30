package com.agent.platform.repro;

import com.agent.platform.common.BusinessException;
import com.agent.platform.mapper.McpServerMapper;
import com.agent.platform.service.McpClientService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/**
 * 对抗性回归测试：MCP 传输类型字段枚举校验契约。
 *
 * <p>对应审计报告：security-data.md B13（transportType 未限定为枚举集合，任意字符串都会落库，
 * 后续按字符串分派传输实现时可能走到非预期分支）。</p>
 *
 * <p>黑盒观测点：创建 MCP 服务时传入不在允许集合内的 transportType，必须以业务异常拒绝；
 * 合法枚举（SSE / STREAMABLE_HTTP）不受影响。</p>
 */
@Timeout(value = 20)
class McpTransportReproTest {

    @Test
    @DisplayName("B13: 未知 transportType 必须被拒绝")
    void unknownTransportTypeMustBeRejected() {
        McpServerMapper mapper = mock(McpServerMapper.class);
        McpClientService service = new McpClientService(mapper, new ObjectMapper());

        McpClientService.SaveMcpReq req = new McpClientService.SaveMcpReq();
        req.setName("bad-mcp");
        req.setTransportType("BOGUS_TRANSPORT");
        req.setEndpointUrl("https://api.deepseek.com");

        assertThrows(BusinessException.class, () -> service.create(1L, req));
    }
}
