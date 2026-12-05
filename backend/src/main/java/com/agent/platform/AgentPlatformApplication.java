package com.agent.platform;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * AI 智能体平台 - 启动类
 *
 * 功能全景:
 *  - 对话(SSE 流式)
 *  - 工具调用(ReAct 循环)
 *  - RAG 知识库
 *  - 会话记忆
 */
@SpringBootApplication
// 扫描 com.agent.platform.mapper 包,把 MyBatis-Plus Mapper 接口批量注册为 Spring Bean
@MapperScan("com.agent.platform.mapper")
public class AgentPlatformApplication {

    /** 应用入口:启动 Spring 容器(内嵌 Tomcat,端口见 application.yml 的 8083) */
    public static void main(String[] args) {
        SpringApplication.run(AgentPlatformApplication.class, args);
    }
}
