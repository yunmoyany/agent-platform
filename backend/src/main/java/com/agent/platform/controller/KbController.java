package com.agent.platform.controller;

import com.agent.platform.entity.AiDocument;
import com.agent.platform.service.KnowledgeService;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * 知识库接口(阶段 4:上传 / 列表 / 删除 / 检索)
 */
@RestController
@RequestMapping("/api/kb")
public class KbController {

    /** 知识库业务逻辑(上传切分、向量检索、删除) */
    private final KnowledgeService knowledgeService;

    /** 构造器注入 KnowledgeService */
    public KbController(KnowledgeService knowledgeService) {
        this.knowledgeService = knowledgeService;
    }

    /** 上传文档(txt/md),上传后自动切分 + 向量化入库 */
    @PostMapping("/upload")
    public AiDocument upload(@RequestParam("file") MultipartFile file) throws IOException {
        return knowledgeService.upload(file);
    }

    /** 文档列表 */
    @GetMapping("/list")
    public List<AiDocument> list() {
        return knowledgeService.list();
    }

    /** 删除文档(向量 + 记录一起删) */
    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable Long id) {
        knowledgeService.delete(id);
        return Map.of("ok", true);
    }

    /** 语义检索(前端"测试检索"用,智能体内部走 searchKnowledgeBase 工具) */
    @GetMapping("/search")
    public List<KnowledgeService.KbHit> search(@RequestParam("q") String q,
                                               @RequestParam(value = "topK", defaultValue = "3") int topK) {
        return knowledgeService.search(q, topK);
    }
}
