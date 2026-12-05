package com.agent.platform.service;

import com.agent.platform.entity.AiSession;
import com.agent.platform.tool.AgentTools;
import com.agent.platform.tool.KnowledgeTools;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.Message;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.util.List;

/**
 * 对话服务(阶段 3:接入会话记忆;阶段 4:接入知识库工具)
 *
 * 一次完整对话的生命周期:
 *   1. 定位/创建会话(多会话)
 *   2. 从数据库取最近 N 条历史 → 拼进 prompt(记忆生效)
 *   3. 用户消息落库(重启不丢)
 *   4. 流式调用模型(带工具调用能力,ReAct 循环)
 *   5. AI 回答流式回显给前端,同时完整落库
 *
 * 工具调用注册在 .tools(agentTools, knowledgeTools),Spring AI 自动完成 ReAct 循环:
 *   模型说"我要调 queryCityInfo(武汉)" → 框架执行 → 结果回填 → 模型再组织回答
 */
@Slf4j
@Service
public class ChatService {

    /** Spring AI 对话门面:所有模型调用(普通/流式/带工具)都经由它 */
    private final ChatClient chatClient;
    /** 业务工具集:时间、计算器、查库、天气(ReAct 循环里可被模型调用的工具) */
    private final AgentTools agentTools;
    /** 知识库检索工具:模型自主决定何时检索 RAG 内容 */
    private final KnowledgeTools knowledgeTools;
    /** 会话记忆服务:历史消息读写、上下文组装 */
    private final HistoryService historyService;

    /** 构造器注入:对话客户端 + 两组工具 + 历史服务 */
    public ChatService(ChatClient chatClient, AgentTools agentTools,
                       KnowledgeTools knowledgeTools, HistoryService historyService) {
        this.chatClient = chatClient;
        this.agentTools = agentTools;
        this.knowledgeTools = knowledgeTools;
        this.historyService = historyService;
    }

    /**
     * 流式对话(带会话记忆 + 工具调用)
     *
     * @param message   用户输入
     * @param sessionId 会话 ID,为空则自动新建会话
     */
    public Flux<String> chatStream(String message, Long sessionId) {
        // 1. 会话兜底:前端没传 sessionId(或传了不存在的)就新建
        Long sid = sessionId;
        if (sid == null || historyService.getSession(sid) == null) {
            sid = historyService.createSession().getId();
            log.info("自动新建会话: id={}", sid);
        }
        // lambda(doOnComplete/doOnError)里要引用会话 ID,需要 effectively final,故拷贝一份
        final Long finalSid = sid;

        // 2. 用户消息落库(首条消息会自动生成会话标题)
        historyService.appendMessage(finalSid, "user", message);

        // 3. 组装最近 20 条历史作为上下文(记忆生效的关键一步)
        List<Message> history = historyService.buildHistory(finalSid, 20);
        log.info("会话 {} 携带历史 {} 条", finalSid, history.size());

        // 4. 流式调用:历史消息 + 当前问题 + 工具集
        StringBuilder full = new StringBuilder();
        return chatClient.prompt()
                .messages(history.toArray(new Message[0]))  // 之前的多轮对话
                .user(message)                               // 当前这轮问题
                .tools(agentTools, knowledgeTools)           // ⚡ 注册工具集:模型可自主决定调用
                .stream()
                .content()                                   // Flux<String>:每个元素是一个增量片段
                .doOnNext(full::append)
                // 5. 流结束后把完整回答落库(流式片段拼起来才是全文)
                .doOnComplete(() -> {
                    historyService.appendMessage(finalSid, "assistant", full.toString());
                    log.info("会话 {} 回答已完成并落库,共 {} 字", finalSid, full.length());
                })
                // 出错也留痕:把错误信息记成一条 assistant 消息,方便前端复原
                .doOnError(e -> {
                    log.error("会话 {} 回答失败: {}", finalSid, e.getMessage());
                    historyService.appendMessage(finalSid, "assistant",
                            "抱歉,AI 请求失败:" + e.getMessage());
                });
    }
}
