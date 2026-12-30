package com.agent.platform.repro;

import com.agent.platform.common.SafeUrlValidator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 对抗性回归测试：SSRF 护栏（SafeUrlValidator）行为级契约。
 *
 * <p>对应审计报告：rag-kb.md KB-04（私有 IP 字面量兜底网段缺口）、security-data.md B11
 *（IPv4-mapped IPv6 映射地址、非标数字 IP 字面量绕过面）。</p>
 *
 * <p>断言只面向公开校验方法 validateModelBaseUrl / validateMcpEndpoint 的拒绝行为：
 * 对回环、私网、链路本地、元数据地址一律拒绝；公网合法 HTTPS 端点放行。
 * 修复者可在 DNS 解析、字面量归一化、IPv6 映射剥离等任意环节实现，只要语义达标。</p>
 */
@Timeout(value = 20)
class SsrfGuardReproTest {

    /**
     * B11 / KB-04：RFC-1918 的 172.16.0.0/12（172.16–172.31）属于私网段，必须被拦截。
     * 现有兜底字面量判断只覆盖 127./10./192.168./169.254./100.100./0.，遗漏整段 172.16/12。
     */
    @Test
    @DisplayName("B11: 172.16/12 私网地址必须被拦截")
    void private172Slash12AddressesMustBeBlocked() {
        assertThrows(IllegalArgumentException.class,
                () -> SafeUrlValidator.validateModelBaseUrl("http://172.16.0.5:8080/v1", "CUSTOM"));
        assertThrows(IllegalArgumentException.class,
                () -> SafeUrlValidator.validateModelBaseUrl("http://172.31.20.40/v1", "CUSTOM"));
    }

    /**
     * B11：IPv4-mapped IPv6 形式 `::ffff:127.0.0.1` 映射回环地址必须被识别并拦截。
     */
    @Test
    @DisplayName("B11: IPv4 映射 IPv6 回环地址必须被拦截")
    void ipv4MappedIpv6LoopbackMustBeBlocked() {
        assertThrows(IllegalArgumentException.class,
                () -> SafeUrlValidator.validateMcpEndpoint("http://[::ffff:127.0.0.1]:8083/rpc"));
    }

    /**
     * B11：IPv4-mapped IPv6 形式映射私网地址 `::ffff:10.20.30.40` 必须被拦截。
     */
    @Test
    @DisplayName("B11: IPv4 映射 IPv6 私网地址必须被拦截")
    void ipv4MappedIpv6PrivateMustBeBlocked() {
        assertThrows(IllegalArgumentException.class,
                () -> SafeUrlValidator.validateMcpEndpoint("http://[::ffff:10.20.30.40]/internal"));
    }

    /**
     * B11：非点分十进制数字字面量 `2130706433`（= 127.0.0.1 的十进制写法）不得绕过私网判断。
     */
    @Test
    @DisplayName("B11: 十进制数字回环字面量必须被拦截")
    void decimalNumericLoopbackLiteralMustBeBlocked() {
        assertThrows(IllegalArgumentException.class,
                () -> SafeUrlValidator.validateModelBaseUrl("http://2130706433/v1", "CUSTOM"));
    }

    /**
     * 正向守护：公网合法 HTTPS 端点必须照常放行（防止修复者把护栏改成全拒）。
     */
    @Test
    @DisplayName("正向: 公网 HTTPS 端点必须放行")
    void publicHttpsEndpointStillAllowed() {
        assertDoesNotThrow(() -> SafeUrlValidator.validateModelBaseUrl(
                "https://api.deepseek.com/compatible-mode/v1", "DEEPSEEK"));
    }
}
