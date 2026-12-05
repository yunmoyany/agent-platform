package com.agent.platform.tool;

import com.agent.platform.service.KnowledgeService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 知识库工具(阶段 4)
 *
 * 把"知识库检索"包装成一个 @Tool:模型判断问题涉及文档内容时,
 * 自己决定调用它(和查天气/算数一样是 ReAct 循环的一环),
 * 检索结果带来源文件名,模型组织答案时就能"引用"了。
 */
@Slf4j
@Component
public class KnowledgeTools {

    /** 知识库服务:检索入口(内部走 向量化 → 相似度 top-k) */
    private final KnowledgeService knowledgeService;

    /** 构造器注入 KnowledgeService */
    public KnowledgeTools(KnowledgeService knowledgeService) {
        this.knowledgeService = knowledgeService;
    }

    /**
     * 工具:语义检索知识库
     * 模型判断问题与已上传文档相关时会自动调用;返回按相关度排序的片段(带来源文件名)
     *
     * @param query 检索关键词或完整问题
     * @return 拼接好的检索片段文本;无命中返回提示语
     */
    @Tool(description = "检索平台知识库,返回与问题最相关的文档片段(带来源文件名)。" +
            "适合回答涉及已上传知识库文档内容的问题;与知识库无关的问题不要调用。")
    public String searchKnowledgeBase(@ToolParam(description = "检索关键词或完整问题,越具体越好") String query) {
        // 与前端"测试检索"走同一套逻辑,返回条数取配置 kb.top-k(默认 3)
        List<KnowledgeService.KbHit> hits = knowledgeService.search(query, knowledgeService.getDefaultTopK());
        // 无命中时明确告知模型"没有找到",避免它凭知识编造文档内容
        if (hits.isEmpty()) {
            return "知识库中没有找到相关内容";
        }
        // 拼成"序号. [来源: 文件名] 片段内容"的清单,模型组织答案时可引用来源
        StringBuilder sb = new StringBuilder("知识库检索结果(按相关度排序):\n");
        for (int i = 0; i < hits.size(); i++) {
            KnowledgeService.KbHit h = hits.get(i);
            sb.append(i + 1).append(". [来源: ").append(h.filename()).append("] ")
                    .append(h.content()).append('\n');
        }
        return sb.toString().trim();
    }
}
