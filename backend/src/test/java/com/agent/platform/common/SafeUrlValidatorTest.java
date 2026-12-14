package com.agent.platform.common;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SafeUrlValidatorTest {

    @Test
    void allowsPublicHttpsApisAndNarrowLocalExemptions() {
        assertDoesNotThrow(() -> SafeUrlValidator.validateModelBaseUrl("https://api.deepseek.com", "DEEPSEEK"));
        assertDoesNotThrow(() -> SafeUrlValidator.validateModelBaseUrl("https://dashscope.aliyuncs.com/compatible-mode/v1", "DASHSCOPE"));
        assertDoesNotThrow(() -> SafeUrlValidator.validateMcpEndpoint("http://127.0.0.1:8083/api/mcp-builtin/rpc"));
        assertDoesNotThrow(() -> SafeUrlValidator.validateModelBaseUrl("http://host.docker.internal:11434", "OLLAMA"));
        assertDoesNotThrow(() -> SafeUrlValidator.validateModelBaseUrl("http://127.0.0.1:11434", "OLLAMA"));
    }

    @Test
    void blocksCloudMetadataInternalInfraPrivateIpsAndNonHttpSchemes() {
        // Cloud IMDS (AWS / GCP / Aliyun)
        assertThrows(IllegalArgumentException.class,
                () -> SafeUrlValidator.validateModelBaseUrl("http://169.254.169.254/latest/meta-data/", "CUSTOM"));
        assertThrows(IllegalArgumentException.class,
                () -> SafeUrlValidator.validateModelBaseUrl("http://100.100.100.200/latest/meta-data/", "CUSTOM"));
        assertThrows(IllegalArgumentException.class,
                () -> SafeUrlValidator.validateMcpEndpoint("http://metadata.google.internal/computeMetadata/v1/"));

        // Internal Docker infrastructure services
        assertThrows(IllegalArgumentException.class,
                () -> SafeUrlValidator.validateMcpEndpoint("http://mysql:3306"));
        assertThrows(IllegalArgumentException.class,
                () -> SafeUrlValidator.validateMcpEndpoint("http://redis:6379"));
        assertThrows(IllegalArgumentException.class,
                () -> SafeUrlValidator.validateMcpEndpoint("http://qdrant:6333/collections"));

        // Loopback & RFC-1918 private IPs for arbitrary endpoints
        assertThrows(IllegalArgumentException.class,
                () -> SafeUrlValidator.validateMcpEndpoint("http://127.0.0.1:8083/actuator/prometheus"));
        assertThrows(IllegalArgumentException.class,
                () -> SafeUrlValidator.validateModelBaseUrl("http://10.0.0.5:8080/v1", "CUSTOM"));
        assertThrows(IllegalArgumentException.class,
                () -> SafeUrlValidator.validateModelBaseUrl("http://192.168.1.10/v1", "CUSTOM"));
        assertThrows(IllegalArgumentException.class,
                () -> SafeUrlValidator.validateModelBaseUrl("http://127.0.0.1:6379", "OLLAMA"));

        // Dangerous schemes & credential-embedded URLs
        assertThrows(IllegalArgumentException.class,
                () -> SafeUrlValidator.validateModelBaseUrl("file:///etc/passwd", "CUSTOM"));
        assertThrows(IllegalArgumentException.class,
                () -> SafeUrlValidator.validateMcpEndpoint("gopher://127.0.0.1:6379/_INFO"));
        assertThrows(IllegalArgumentException.class,
                () -> SafeUrlValidator.validateModelBaseUrl("https://admin:secret@api.openai.com/v1", "OPENAI"));
    }
}
